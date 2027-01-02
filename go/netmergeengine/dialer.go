//go:build unix

package netmergeengine

import (
	"context"
	"errors"
	"fmt"
	"net"
	"strconv"
	"strings"
	"syscall"
	"time"
)

const (
	defaultTcpDialTimeout = 10 * time.Second
	defaultTcpIdleTimeout = 5 * time.Minute
	defaultUdpIdleTimeout = 2 * time.Minute
	defaultCopyBufSize    = 32 * 1024
	defaultMaxTcpFlows    = 256
	defaultMaxUdpFlows    = 256
	defaultMaxUdpPayload  = 8192
	maxReallocateAttempts = 1
)

var (
	errFlowDenied       = errors.New("flow denied by HostCallback")
	errInvalidFlowIP    = errors.New("invalid or unsupported non-IPv4 destination address")
	errInvalidNetwork   = errors.New("selected network is empty, unavailable, or VPN-owned")
	errProtectFailed    = errors.New("VpnService.protect failed")
	errBindFailed       = errors.New("Network.bindSocket failed")
	errNoNetwork        = errors.New("selected Android network unavailable")
	errNoDnsTarget      = errors.New("no valid IPv4 DNS target available")
	errInvalidBindState = errors.New("unexpected ProtectAndBind return code")
)

type flowAllocation struct {
	decision   FlowDecision
	targetIp   string
	targetPort int
	isDns      bool
}

func safeAllocateFlow(
	cb HostCallback,
	isTcp bool,
	isDns bool,
	srcIp string,
	srcPort int,
	dstIp string,
	dstPort int,
) (decision *FlowDecision, err error) {
	if cb == nil {
		return nil, ErrNilHostCallback
	}
	defer func() {
		if r := recover(); r != nil {
			err = fmt.Errorf("AllocateFlow panic recovered: %v", r)
			decision = nil
		}
	}()
	return cb.AllocateFlow(isTcp, isDns, srcIp, srcPort, dstIp, dstPort)
}

func safeReallocateExcluding(
	cb HostCallback,
	isTcp bool,
	isDns bool,
	dstIp string,
	dstPort int,
	excludedCsv string,
) (decision *FlowDecision, err error) {
	if cb == nil {
		return nil, ErrNilHostCallback
	}
	defer func() {
		if r := recover(); r != nil {
			err = fmt.Errorf("ReallocateExcluding panic recovered: %v", r)
			decision = nil
		}
	}()
	return cb.ReallocateExcluding(isTcp, isDns, dstIp, dstPort, excludedCsv)
}

func safeProtectAndBind(cb HostCallback, fd int, networkId string, isTcp bool) (code int) {
	if cb == nil {
		return ErrCodeNoNetwork
	}
	defer func() {
		if r := recover(); r != nil {
			code = ErrCodePanic
		}
	}()
	return cb.ProtectAndBind(fd, networkId, isTcp)
}

func safeOnFlowEstablished(cb HostCallback, sessionId, networkId string) {
	if cb == nil {
		return
	}
	defer func() { _ = recover() }()
	cb.OnFlowEstablished(sessionId, networkId)
}

func safeOnFlowClosed(cb HostCallback, sessionId, networkId, result, reason string, bytesSent, bytesRecv int64) {
	if cb == nil {
		return
	}
	defer func() { _ = recover() }()
	cb.OnFlowClosed(sessionId, networkId, result, reason, bytesSent, bytesRecv)
}

func safeOnFlowFailed(cb HostCallback, networkId, stage, reason string) {
	if cb == nil {
		return
	}
	defer func() { _ = recover() }()
	cb.OnFlowFailed(networkId, stage, reason)
}

func safeOnDnsEvent(cb HostCallback, networkId, eventType string) {
	if cb == nil {
		return
	}
	defer func() { _ = recover() }()
	cb.OnDnsEvent(networkId, eventType)
}

func validateSelectedNetwork(policy *PolicyStore, networkId string) bool {
	trimmed := strings.TrimSpace(networkId)
	if trimmed == "" {
		return false
	}
	if desc, ok := policy.lookupNetwork(trimmed); ok {
		if desc.IsVpn || !desc.IsAvailable {
			return false
		}
	}
	return true
}

func resolveFlowTargetIp(decision FlowDecision, isDns bool, policy *PolicyStore, dstIp string) (string, error) {
	if isDns {
		target := resolveDnsTargetIp(decision, policy, dstIp)
		if target == "" {
			return "", errNoDnsTarget
		}
		return target, nil
	}
	if strings.TrimSpace(decision.EffectiveDstIp) != "" {
		if !isValidIPv4(decision.EffectiveDstIp) {
			return "", errInvalidFlowIP
		}
		return strings.TrimSpace(decision.EffectiveDstIp), nil
	}
	if !isValidIPv4(dstIp) {
		return "", errInvalidFlowIP
	}
	return strings.TrimSpace(dstIp), nil
}

// dialBoundSocket allocates an upstream Android network through HostCallback, opens an
// IPv4 TCP or UDP socket, invokes ProtectAndBind strictly after socket creation and before
// connect()/send(), and handles at most one ReallocateExcluding retry on ErrCodeNoNetwork.
//
// Never dials unprotected sockets, never accepts VPN/unavailable networks, and never
// silently migrates an established connection to another network.
func dialBoundSocket(
	ctx context.Context,
	isTcp bool,
	isDns bool,
	srcIp string,
	srcPort int,
	dstIp string,
	dstPort int,
	targetPortOverride int,
	cb HostCallback,
	metrics *MetricsCollector,
	policy *PolicyStore,
	dialTimeout time.Duration,
) (net.Conn, *flowAllocation, error) {
	if !isValidIPv4(dstIp) {
		return nil, nil, errInvalidFlowIP
	}
	if dialTimeout <= 0 {
		dialTimeout = defaultTcpDialTimeout
	}

	decision, err := safeAllocateFlow(cb, isTcp, isDns, srcIp, srcPort, dstIp, dstPort)
	if err != nil {
		safeOnFlowFailed(cb, "", "allocate", err.Error())
		return nil, nil, fmt.Errorf("%w: %v", errFlowDenied, err)
	}
	if decision == nil || !decision.Allow {
		reason := "denied"
		netId := ""
		if decision != nil {
			if decision.Reason != "" {
				reason = decision.Reason
			}
			netId = strings.TrimSpace(decision.NetworkId)
		}
		safeOnFlowFailed(cb, netId, "allocate", reason)
		return nil, nil, fmt.Errorf("%w: %s", errFlowDenied, reason)
	}

	excluded := make([]string, 0, 2)
	excludedSet := make(map[string]bool, 2)
	current := *decision
	current.NetworkId = strings.TrimSpace(current.NetworkId)

	network := "udp4"
	if isTcp {
		network = "tcp4"
	}

	for attempt := 0; attempt <= maxReallocateAttempts; attempt++ {
		if !validateSelectedNetwork(policy, current.NetworkId) {
			if metrics != nil {
				metrics.RecordBindFailure()
			}
			safeOnFlowFailed(cb, current.NetworkId, "bind", errInvalidNetwork.Error())
			return nil, nil, errInvalidNetwork
		}

		targetIp, targetErr := resolveFlowTargetIp(current, isDns, policy, dstIp)
		if targetErr != nil {
			safeOnFlowFailed(cb, current.NetworkId, "resolve", targetErr.Error())
			return nil, nil, targetErr
		}

		targetPort := dstPort
		if targetPortOverride > 0 {
			targetPort = targetPortOverride
		}
		targetAddr := net.JoinHostPort(targetIp, strconv.Itoa(targetPort))

		var bindErr error
		netId := current.NetworkId
		dialer := net.Dialer{
			Timeout: dialTimeout,
			Control: func(_ string, _ string, rawConn syscall.RawConn) error {
				var code int
				ctrlErr := rawConn.Control(func(fd uintptr) {
					code = safeProtectAndBind(cb, int(fd), netId, isTcp)
				})
				if ctrlErr != nil {
					bindErr = ctrlErr
					return ctrlErr
				}
				switch code {
				case ErrCodeOk:
					return nil
				case ErrCodeProtectFailed:
					if metrics != nil {
						metrics.RecordProtectFailure()
					}
					bindErr = errProtectFailed
					return errProtectFailed
				case ErrCodeNoNetwork:
					if metrics != nil {
						metrics.RecordBindFailure()
					}
					bindErr = errNoNetwork
					return errNoNetwork
				case ErrCodeBindFailed:
					if metrics != nil {
						metrics.RecordBindFailure()
					}
					bindErr = errBindFailed
					return errBindFailed
				default:
					if metrics != nil {
						metrics.RecordBindFailure()
					}
					bindErr = fmt.Errorf("%w: code=%d", errInvalidBindState, code)
					return bindErr
				}
			},
		}

		conn, dialErr := dialer.DialContext(ctx, network, targetAddr)
		if dialErr == nil {
			return conn, &flowAllocation{
				decision:   current,
				targetIp:   targetIp,
				targetPort: targetPort,
				isDns:      isDns,
			}, nil
		}

		if errors.Is(bindErr, errNoNetwork) && attempt < maxReallocateAttempts && ctx.Err() == nil {
			if !excludedSet[netId] {
				excludedSet[netId] = true
				excluded = append(excluded, netId)
			}
			alt, reallocErr := safeReallocateExcluding(cb, isTcp, isDns, dstIp, dstPort, strings.Join(excluded, ","))
			if reallocErr == nil && alt != nil && alt.Allow {
				altNetId := strings.TrimSpace(alt.NetworkId)
				if altNetId != "" && !excludedSet[altNetId] && validateSelectedNetwork(policy, altNetId) {
					current = *alt
					current.NetworkId = altNetId
					continue
				}
			}
		}

		stage := "connect"
		if bindErr != nil {
			stage = "bind"
		}
		safeOnFlowFailed(cb, netId, stage, dialErr.Error())
		if bindErr != nil {
			return nil, nil, bindErr
		}
		return nil, nil, dialErr
	}

	return nil, nil, errNoNetwork
}
