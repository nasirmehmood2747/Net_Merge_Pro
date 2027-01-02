//go:build gvisor && unix

package netmergeengine

import (
	"context"
	"fmt"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"
)

type udpForwarder struct {
	ctx      context.Context
	cancel   context.CancelFunc
	cb       HostCallback
	metrics  *MetricsCollector
	sessions *SessionRegistry
	policy   *PolicyStore
	cfg      forwarderConfig

	fwd *udp.Forwarder

	acceptMu sync.RWMutex
	closed   bool
	wg       sync.WaitGroup

	activeSlots atomic.Int64
	seq         atomic.Int64
}

func newUdpForwarder(
	s *stack.Stack,
	parentCtx context.Context,
	cb HostCallback,
	metrics *MetricsCollector,
	sessions *SessionRegistry,
	policy *PolicyStore,
	cfg forwarderConfig,
) *udpForwarder {
	if cfg.maxUdpFlows <= 0 {
		cfg.maxUdpFlows = defaultMaxUdpFlows
	}
	if cfg.tcpDialTimeout <= 0 {
		cfg.tcpDialTimeout = defaultTcpDialTimeout
	}
	if cfg.udpIdleTimeout <= 0 {
		cfg.udpIdleTimeout = defaultUdpIdleTimeout
	}
	if cfg.dnsTimeout <= 0 {
		cfg.dnsTimeout = defaultDnsTimeout
	}
	if cfg.dnsMaxRetries < 0 {
		cfg.dnsMaxRetries = 0
	}
	if cfg.maxPendingDns <= 0 {
		cfg.maxPendingDns = maxPendingDnsQueries
	}
	ctx, cancel := context.WithCancel(parentCtx)
	f := &udpForwarder{
		ctx:      ctx,
		cancel:   cancel,
		cb:       cb,
		metrics:  metrics,
		sessions: sessions,
		policy:   policy,
		cfg:      cfg,
	}
	f.fwd = udp.NewForwarder(s, f.handleRequest)
	return f
}

func (f *udpForwarder) HandlePacket(id stack.TransportEndpointID, pkt *stack.PacketBuffer) bool {
	return f.fwd.HandlePacket(id, pkt)
}

func (f *udpForwarder) BeginStop() {
	f.acceptMu.Lock()
	f.closed = true
	f.cancel()
	f.acceptMu.Unlock()
}

func (f *udpForwarder) Wait() {
	f.wg.Wait()
}

func (f *udpForwarder) acquireSlot() bool {
	for {
		cur := f.activeSlots.Load()
		if cur >= int64(f.cfg.maxUdpFlows) {
			return false
		}
		if f.activeSlots.CompareAndSwap(cur, cur+1) {
			return true
		}
	}
}

func (f *udpForwarder) releaseSlot() {
	f.activeSlots.Add(-1)
}

func (f *udpForwarder) updateActiveCounts() {
	if f.sessions == nil || f.metrics == nil {
		return
	}
	tcpCount, udpCount := f.sessions.counts()
	f.metrics.SetActiveCounts(tcpCount, udpCount)
}

// handleRequest adapts the internal acceptRequest decision to the
// func(*udp.ForwarderRequest) signature required by gVisor's udp.NewForwarder.
func (f *udpForwarder) handleRequest(r *udp.ForwarderRequest) {
	_ = f.acceptRequest(r)
}

func (f *udpForwarder) acceptRequest(r *udp.ForwarderRequest) bool {
	id := r.ID()
	srcIp := id.RemoteAddress.String()
	srcPort := int(id.RemotePort)
	dstIp := id.LocalAddress.String()
	dstPort := int(id.LocalPort)

	if !isValidIPv4(srcIp) || !isValidIPv4(dstIp) {
		if f.metrics != nil {
			f.metrics.packetsDropped.Add(1)
		}
		return false
	}

	isDns := isDnsPort(dstPort)

	f.acceptMu.RLock()
	if f.closed || f.ctx.Err() != nil {
		f.acceptMu.RUnlock()
		return false
	}
	if !f.acquireSlot() {
		f.acceptMu.RUnlock()
		if f.metrics != nil {
			f.metrics.packetsDropped.Add(1)
		}
		safeLog(f.cb, "W", "UDP flow dropped: max concurrent flows reached")
		return false
	}

	var wq waiter.Queue
	ep, terr := r.CreateEndpoint(&wq)
	if terr != nil {
		f.releaseSlot()
		f.acceptMu.RUnlock()
		if f.metrics != nil {
			f.metrics.packetsDropped.Add(1)
		}
		safeOnFlowFailed(f.cb, "", "accept", terr.String())
		return false
	}
	f.wg.Add(1)
	f.acceptMu.RUnlock()

	client := gonet.NewUDPConn(&wq, ep)
	go f.serveSession(client, isDns, srcIp, srcPort, dstIp, dstPort)
	return true
}

func (f *udpForwarder) serveSession(client *gonet.UDPConn, isDns bool, srcIp string, srcPort int, dstIp string, dstPort int) {
	defer f.wg.Done()
	defer f.releaseSlot()
	defer func() {
		if rec := recover(); rec != nil {
			msg := fmt.Sprintf("udpForwarder panic recovered: %v", rec)
			if f.metrics != nil {
				f.metrics.RecordEngineError(msg)
			}
			safeLog(f.cb, "E", msg)
		}
	}()

	var closeClientOnce sync.Once
	closeClient := func() {
		closeClientOnce.Do(func() {
			_ = client.Close()
		})
	}
	defer closeClient()

	portOverride := f.cfg.udpPortOverride
	if isDns {
		portOverride = f.cfg.dnsPortOverride
	}

	upstream, alloc, dialErr := dialBoundSocket(
		f.ctx, false, isDns, srcIp, srcPort, dstIp, dstPort, portOverride,
		f.cb, f.metrics, f.policy, f.cfg.tcpDialTimeout,
	)
	if dialErr != nil {
		return
	}

	var closeOnce sync.Once
	closeAll := func() {
		closeOnce.Do(func() {
			closeClient()
			_ = upstream.Close()
		})
	}
	defer closeAll()

	sessionId := alloc.decision.SessionId
	if sessionId == "" {
		sessionId = fmt.Sprintf("go-udp-%d", f.seq.Add(1))
	}
	proto := "UDP"
	if isDns {
		proto = "DNS/UDP"
	}

	info := ActiveConnectionInfo{
		SessionId:        sessionId,
		Protocol:         proto,
		IsDns:            isDns,
		LocalEndpoint:    fmt.Sprintf("%s:%d", srcIp, srcPort),
		RemoteEndpoint:   fmt.Sprintf("%s:%d", alloc.targetIp, alloc.targetPort),
		DestinationIp:    alloc.targetIp,
		DestinationPort:  alloc.targetPort,
		NetworkId:        alloc.decision.NetworkId,
		State:            "ESTABLISHED",
		StartedAtEpochMs: time.Now().UnixMilli(),
	}

	var closedByExternal atomic.Bool
	if f.sessions != nil {
		f.sessions.Register(info, func() {
			closedByExternal.Store(true)
			closeAll()
		})
		f.updateActiveCounts()
	}
	defer func() {
		if f.sessions != nil {
			f.sessions.Unregister(sessionId)
			f.updateActiveCounts()
		}
	}()

	if f.metrics != nil {
		f.metrics.upstreamEstablished.Add(1)
	}
	safeOnFlowEstablished(f.cb, sessionId, alloc.decision.NetworkId)

	var bytesSent, bytesRecv atomic.Int64
	var result, reason string
	if isDns {
		result, reason = f.runDnsSession(client, upstream, alloc.decision.NetworkId, closeAll, &bytesSent, &bytesRecv)
	} else {
		result, reason = f.runUdpSession(client, upstream, closeAll, &bytesSent, &bytesRecv)
	}

	if closedByExternal.Load() {
		result = "CLOSED"
		reason = "network-or-engine-stop"
	}
	safeOnFlowClosed(f.cb, sessionId, alloc.decision.NetworkId, result, reason, bytesSent.Load(), bytesRecv.Load())
}

func (f *udpForwarder) runUdpSession(
	client *gonet.UDPConn,
	upstream net.Conn,
	closeAll func(),
	bytesSent *atomic.Int64,
	bytesRecv *atomic.Int64,
) (string, string) {
	idleTimeout := f.cfg.udpIdleTimeout
	var lastActivity atomic.Int64
	lastActivity.Store(time.Now().UnixNano())

	var reasonMu sync.Mutex
	result := "CLOSED"
	reason := "eof"
	setReason := func(res, rsn string) {
		reasonMu.Lock()
		if reason == "eof" {
			result = res
			reason = rsn
		}
		reasonMu.Unlock()
	}

	var wg sync.WaitGroup
	wg.Add(2)

	// Client -> Upstream
	go func() {
		defer wg.Done()
		defer closeAll()
		defer func() {
			if recover() != nil {
				setReason("ERROR", "panic")
			}
		}()
		buf := make([]byte, defaultMaxUdpPayload)
		for {
			_ = client.SetReadDeadline(time.Now().Add(idleTimeout))
			n, err := client.Read(buf)
			if n > 0 {
				lastActivity.Store(time.Now().UnixNano())
				_ = upstream.SetWriteDeadline(time.Now().Add(idleTimeout))
				if _, werr := upstream.Write(buf[:n]); werr != nil {
					setReason("ERROR", "upstream-write-error")
					return
				}
				bytesSent.Add(int64(n))
				if f.metrics != nil {
					f.metrics.bytesTransmitted.Add(int64(n))
				}
			}
			if err != nil {
				if isTimeoutErr(err) {
					if time.Since(time.Unix(0, lastActivity.Load())) >= idleTimeout {
						setReason("CLOSED", "idle-timeout")
						return
					}
					continue
				}
				setReason("CLOSED", "client-closed")
				return
			}
		}
	}()

	// Upstream -> Client
	go func() {
		defer wg.Done()
		defer closeAll()
		defer func() {
			if recover() != nil {
				setReason("ERROR", "panic")
			}
		}()
		buf := make([]byte, defaultMaxUdpPayload)
		for {
			_ = upstream.SetReadDeadline(time.Now().Add(idleTimeout))
			n, err := upstream.Read(buf)
			if n > 0 {
				lastActivity.Store(time.Now().UnixNano())
				_ = client.SetWriteDeadline(time.Now().Add(idleTimeout))
				if _, werr := client.Write(buf[:n]); werr != nil {
					setReason("ERROR", "client-write-error")
					return
				}
				bytesRecv.Add(int64(n))
				if f.metrics != nil {
					f.metrics.bytesReceived.Add(int64(n))
					f.metrics.upstreamResponses.Add(1)
				}
			}
			if err != nil {
				if isTimeoutErr(err) {
					if time.Since(time.Unix(0, lastActivity.Load())) >= idleTimeout {
						setReason("CLOSED", "idle-timeout")
						return
					}
					continue
				}
				setReason("ERROR", "upstream-read-error")
				return
			}
		}
	}()

	wg.Wait()
	return result, reason
}

func (f *udpForwarder) expireDnsQueries(tracker *dnsTracker, networkId string, now time.Time) {
	expired := tracker.Expire(now)
	if expired <= 0 {
		return
	}
	if f.metrics != nil {
		f.metrics.dnsTimeouts.Add(int64(expired))
	}
	for i := 0; i < expired; i++ {
		safeOnDnsEvent(f.cb, networkId, "TIMEOUT")
	}
}

func (f *udpForwarder) runDnsSession(
	client *gonet.UDPConn,
	upstream net.Conn,
	networkId string,
	closeAll func(),
	bytesSent *atomic.Int64,
	bytesRecv *atomic.Int64,
) (string, string) {
	idleTimeout := f.cfg.udpIdleTimeout
	dnsTimeout := f.cfg.dnsTimeout
	tracker := newDnsTracker(f.cfg.maxPendingDns)
	defer tracker.Close()

	var lastActivity atomic.Int64
	lastActivity.Store(time.Now().UnixNano())

	var reasonMu sync.Mutex
	result := "CLOSED"
	reason := "eof"
	setReason := func(res, rsn string) {
		reasonMu.Lock()
		if reason == "eof" {
			result = res
			reason = rsn
		}
		reasonMu.Unlock()
	}

	var wg sync.WaitGroup
	wg.Add(2)

	// Client DNS queries -> Upstream
	go func() {
		defer wg.Done()
		defer closeAll()
		defer func() {
			if recover() != nil {
				setReason("ERROR", "panic")
			}
		}()
		buf := make([]byte, maxDnsPacketSize)
		for {
			_ = client.SetReadDeadline(time.Now().Add(idleTimeout))
			n, err := client.Read(buf)
			if n > 0 {
				txID, isResp, ok := parseDnsMessageHeader(buf[:n])
				if !ok || isResp {
					if f.metrics != nil {
						f.metrics.packetsDropped.Add(1)
						f.metrics.dnsReceiveErrors.Add(1)
					}
					safeOnDnsEvent(f.cb, networkId, "FAILURE")
				} else if !tracker.Register(txID, time.Now(), dnsTimeout) {
					if f.metrics != nil {
						f.metrics.packetsDropped.Add(1)
						f.metrics.dnsReceiveErrors.Add(1)
					}
					safeOnDnsEvent(f.cb, networkId, "FAILURE")
				} else {
					var sendErr error
					for attempt := 0; attempt <= f.cfg.dnsMaxRetries; attempt++ {
						if f.ctx.Err() != nil {
							tracker.Remove(txID)
							return
						}
						_ = upstream.SetWriteDeadline(time.Now().Add(dnsTimeout))
						_, sendErr = upstream.Write(buf[:n])
						if sendErr == nil {
							break
						}
					}
					if sendErr != nil {
						tracker.Remove(txID)
						if f.metrics != nil {
							f.metrics.dnsReceiveErrors.Add(1)
						}
						safeOnDnsEvent(f.cb, networkId, "FAILURE")
						setReason("ERROR", "dns-send-error")
						return
					}
					lastActivity.Store(time.Now().UnixNano())
					bytesSent.Add(int64(n))
					if f.metrics != nil {
						f.metrics.bytesTransmitted.Add(int64(n))
						f.metrics.dnsQueriesSent.Add(1)
					}
					safeOnDnsEvent(f.cb, networkId, "QUERY")
					// Wake upstream reader so it applies the new query's shorter expiry deadline.
					_ = upstream.SetReadDeadline(time.Now().Add(dnsTimeout))
				}
			}
			if err != nil {
				if isTimeoutErr(err) {
					f.expireDnsQueries(tracker, networkId, time.Now())
					if tracker.PendingCount() == 0 && time.Since(time.Unix(0, lastActivity.Load())) >= idleTimeout {
						setReason("CLOSED", "idle-timeout")
						return
					}
					continue
				}
				setReason("CLOSED", "client-closed")
				return
			}
		}
	}()

	// Upstream DNS responses -> Client (strictly validated against pending transaction IDs).
	go func() {
		defer wg.Done()
		defer closeAll()
		defer func() {
			if recover() != nil {
				setReason("ERROR", "panic")
			}
		}()
		buf := make([]byte, maxDnsPacketSize)
		for {
			now := time.Now()
			f.expireDnsQueries(tracker, networkId, now)

			deadline := now.Add(idleTimeout)
			if earliest, ok := tracker.EarliestExpiry(); ok && earliest.Before(deadline) {
				deadline = earliest
			}
			_ = upstream.SetReadDeadline(deadline)

			n, err := upstream.Read(buf)
			if n > 0 {
				if _, matched := tracker.MatchResponse(buf[:n], time.Now()); !matched {
					if f.metrics != nil {
						f.metrics.packetsDropped.Add(1)
						f.metrics.dnsReceiveErrors.Add(1)
					}
					safeOnDnsEvent(f.cb, networkId, "FAILURE")
				} else {
					_ = client.SetWriteDeadline(time.Now().Add(dnsTimeout))
					if _, werr := client.Write(buf[:n]); werr != nil {
						setReason("ERROR", "dns-client-write-error")
						return
					}
					lastActivity.Store(time.Now().UnixNano())
					bytesRecv.Add(int64(n))
					if f.metrics != nil {
						f.metrics.bytesReceived.Add(int64(n))
						f.metrics.upstreamResponses.Add(1)
						f.metrics.dnsResponsesReceived.Add(1)
					}
					safeOnDnsEvent(f.cb, networkId, "RESPONSE")
				}
			}
			if err != nil {
				if isTimeoutErr(err) {
					f.expireDnsQueries(tracker, networkId, time.Now())
					if tracker.PendingCount() == 0 && time.Since(time.Unix(0, lastActivity.Load())) >= idleTimeout {
						setReason("CLOSED", "idle-timeout")
						return
					}
					continue
				}
				setReason("ERROR", "dns-upstream-read-error")
				return
			}
		}
	}()

	wg.Wait()
	f.expireDnsQueries(tracker, networkId, time.Now())
	return result, reason
}
