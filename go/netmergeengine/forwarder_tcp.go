//go:build gvisor && unix

package netmergeengine

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/waiter"
)

type forwarderConfig struct {
	tcpDialTimeout  time.Duration
	tcpIdleTimeout  time.Duration
	udpIdleTimeout  time.Duration
	dnsTimeout      time.Duration
	dnsMaxRetries   int
	maxTcpFlows     int
	maxUdpFlows     int
	maxPendingDns   int
	dnsPortOverride int // Internal test-only override (0 in production).
	udpPortOverride int // Internal test-only override (0 in production).
}

func defaultForwarderConfig() forwarderConfig {
	return forwarderConfig{
		tcpDialTimeout: defaultTcpDialTimeout,
		tcpIdleTimeout: defaultTcpIdleTimeout,
		udpIdleTimeout: defaultUdpIdleTimeout,
		dnsTimeout:     defaultDnsTimeout,
		dnsMaxRetries:  defaultDnsMaxRetries,
		maxTcpFlows:    defaultMaxTcpFlows,
		maxUdpFlows:    defaultMaxUdpFlows,
		maxPendingDns:  maxPendingDnsQueries,
	}
}

func isTimeoutErr(err error) bool {
	var netErr net.Error
	return errors.As(err, &netErr) && netErr.Timeout()
}

func writeAllWithDeadline(conn net.Conn, data []byte, timeout time.Duration) error {
	remaining := data
	for len(remaining) > 0 {
		if timeout > 0 {
			_ = conn.SetWriteDeadline(time.Now().Add(timeout))
		}
		n, err := conn.Write(remaining)
		if err != nil {
			return err
		}
		if n <= 0 {
			return io.ErrShortWrite
		}
		remaining = remaining[n:]
	}
	return nil
}

type tcpForwarder struct {
	ctx      context.Context
	cancel   context.CancelFunc
	cb       HostCallback
	metrics  *MetricsCollector
	sessions *SessionRegistry
	policy   *PolicyStore
	cfg      forwarderConfig

	fwd *tcp.Forwarder

	acceptMu sync.RWMutex
	closed   bool
	wg       sync.WaitGroup

	activeSlots atomic.Int64
	seq         atomic.Int64
}

func newTcpForwarder(
	s *stack.Stack,
	parentCtx context.Context,
	cb HostCallback,
	metrics *MetricsCollector,
	sessions *SessionRegistry,
	policy *PolicyStore,
	cfg forwarderConfig,
) *tcpForwarder {
	if cfg.maxTcpFlows <= 0 {
		cfg.maxTcpFlows = defaultMaxTcpFlows
	}
	if cfg.tcpDialTimeout <= 0 {
		cfg.tcpDialTimeout = defaultTcpDialTimeout
	}
	if cfg.tcpIdleTimeout <= 0 {
		cfg.tcpIdleTimeout = defaultTcpIdleTimeout
	}
	ctx, cancel := context.WithCancel(parentCtx)
	f := &tcpForwarder{
		ctx:      ctx,
		cancel:   cancel,
		cb:       cb,
		metrics:  metrics,
		sessions: sessions,
		policy:   policy,
		cfg:      cfg,
	}
	f.fwd = tcp.NewForwarder(s, 0, cfg.maxTcpFlows, f.handleRequest)
	return f
}

func (f *tcpForwarder) HandlePacket(id stack.TransportEndpointID, pkt *stack.PacketBuffer) bool {
	return f.fwd.HandlePacket(id, pkt)
}

func (f *tcpForwarder) BeginStop() {
	f.acceptMu.Lock()
	f.closed = true
	f.cancel()
	f.acceptMu.Unlock()
}

func (f *tcpForwarder) Wait() {
	f.wg.Wait()
}

func (f *tcpForwarder) acquireSlot() bool {
	for {
		cur := f.activeSlots.Load()
		if cur >= int64(f.cfg.maxTcpFlows) {
			return false
		}
		if f.activeSlots.CompareAndSwap(cur, cur+1) {
			return true
		}
	}
}

func (f *tcpForwarder) releaseSlot() {
	f.activeSlots.Add(-1)
}

func (f *tcpForwarder) updateActiveCounts() {
	if f.sessions == nil || f.metrics == nil {
		return
	}
	tcpCount, udpCount := f.sessions.counts()
	f.metrics.SetActiveCounts(tcpCount, udpCount)
}

func (f *tcpForwarder) handleRequest(r *tcp.ForwarderRequest) {
	id := r.ID()
	srcIp := id.RemoteAddress.String()
	srcPort := int(id.RemotePort)
	dstIp := id.LocalAddress.String()
	dstPort := int(id.LocalPort)

	if !isValidIPv4(srcIp) || !isValidIPv4(dstIp) {
		if f.metrics != nil {
			f.metrics.packetsDropped.Add(1)
		}
		r.Complete(true)
		return
	}

	f.acceptMu.RLock()
	if f.closed || f.ctx.Err() != nil {
		f.acceptMu.RUnlock()
		r.Complete(true)
		return
	}
	if !f.acquireSlot() {
		f.acceptMu.RUnlock()
		if f.metrics != nil {
			f.metrics.packetsDropped.Add(1)
		}
		safeLog(f.cb, "W", "TCP flow dropped: max concurrent flows reached")
		r.Complete(true)
		return
	}
	f.wg.Add(1)
	f.acceptMu.RUnlock()

	go f.serveRequest(r, srcIp, srcPort, dstIp, dstPort)
}

func (f *tcpForwarder) serveRequest(r *tcp.ForwarderRequest, srcIp string, srcPort int, dstIp string, dstPort int) {
	defer f.wg.Done()
	defer f.releaseSlot()
	defer func() {
		if rec := recover(); rec != nil {
			msg := fmt.Sprintf("tcpForwarder panic recovered: %v", rec)
			if f.metrics != nil {
				f.metrics.RecordEngineError(msg)
			}
			safeLog(f.cb, "E", msg)
		}
	}()

	completed := false
	completeReq := func(rst bool) {
		if !completed {
			completed = true
			r.Complete(rst)
		}
	}
	defer completeReq(true)

	// Dial protected & bound upstream BEFORE completing the 3-way handshake so
	// denied or refused flows receive a clean TCP RST immediately.
	upstream, alloc, dialErr := dialBoundSocket(
		f.ctx, true, false, srcIp, srcPort, dstIp, dstPort, 0,
		f.cb, f.metrics, f.policy, f.cfg.tcpDialTimeout,
	)
	if dialErr != nil {
		return
	}

	var closeUpstreamOnce sync.Once
	closeUpstream := func() {
		closeUpstreamOnce.Do(func() {
			_ = upstream.Close()
		})
	}

	if f.ctx.Err() != nil {
		closeUpstream()
		return
	}

	var wq waiter.Queue
	ep, terr := r.CreateEndpoint(&wq)
	if terr != nil {
		closeUpstream()
		safeOnFlowFailed(f.cb, alloc.decision.NetworkId, "accept", terr.String())
		return
	}
	completeReq(false)

	client := gonet.NewTCPConn(&wq, ep)

	var closeOnce sync.Once
	closeAll := func() {
		closeOnce.Do(func() {
			_ = client.Close()
			closeUpstream()
		})
	}
	defer closeAll()

	sessionId := alloc.decision.SessionId
	if sessionId == "" {
		sessionId = fmt.Sprintf("go-tcp-%d", f.seq.Add(1))
	}

	info := ActiveConnectionInfo{
		SessionId:        sessionId,
		Protocol:         "TCP",
		IsDns:            false,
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
	var reasonMu sync.Mutex
	closeResult := "CLOSED"
	closeReason := "eof"
	setReason := func(result, reason string) {
		reasonMu.Lock()
		if closeReason == "eof" {
			closeResult = result
			closeReason = reason
		}
		reasonMu.Unlock()
	}

	idleTimeout := f.cfg.tcpIdleTimeout
	var copyWg sync.WaitGroup
	copyWg.Add(2)

	// Client (gVisor) -> Upstream (protected Android Network socket).
	go func() {
		defer copyWg.Done()
		defer func() {
			if rec := recover(); rec != nil {
				setReason("ERROR", "panic")
				closeAll()
			}
		}()
		buf := make([]byte, defaultCopyBufSize)
		for {
			_ = client.SetReadDeadline(time.Now().Add(idleTimeout))
			n, err := client.Read(buf)
			if n > 0 {
				if werr := writeAllWithDeadline(upstream, buf[:n], idleTimeout); werr != nil {
					setReason("ERROR", "upstream-write-error")
					closeAll()
					return
				}
				bytesSent.Add(int64(n))
				if f.metrics != nil {
					f.metrics.bytesTransmitted.Add(int64(n))
				}
			}
			if err != nil {
				if errors.Is(err, io.EOF) {
					if tcpUp, ok := upstream.(*net.TCPConn); ok {
						_ = tcpUp.CloseWrite()
					} else {
						closeAll()
					}
					return
				}
				if isTimeoutErr(err) {
					setReason("CLOSED", "idle-timeout")
				} else {
					setReason("ERROR", "client-read-error")
				}
				closeAll()
				return
			}
		}
	}()

	// Upstream (protected Android Network socket) -> Client (gVisor).
	go func() {
		defer copyWg.Done()
		defer func() {
			if rec := recover(); rec != nil {
				setReason("ERROR", "panic")
				closeAll()
			}
		}()
		buf := make([]byte, defaultCopyBufSize)
		for {
			_ = upstream.SetReadDeadline(time.Now().Add(idleTimeout))
			n, err := upstream.Read(buf)
			if n > 0 {
				if werr := writeAllWithDeadline(client, buf[:n], idleTimeout); werr != nil {
					setReason("ERROR", "client-write-error")
					closeAll()
					return
				}
				bytesRecv.Add(int64(n))
				if f.metrics != nil {
					f.metrics.bytesReceived.Add(int64(n))
					f.metrics.upstreamResponses.Add(1)
				}
			}
			if err != nil {
				if errors.Is(err, io.EOF) {
					_ = client.CloseWrite()
					return
				}
				if isTimeoutErr(err) {
					setReason("CLOSED", "idle-timeout")
				} else {
					setReason("ERROR", "upstream-read-error")
				}
				closeAll()
				return
			}
		}
	}()

	copyWg.Wait()

	if closedByExternal.Load() {
		setReason("CLOSED", "network-or-engine-stop")
	}

	reasonMu.Lock()
	finalResult := closeResult
	finalReason := closeReason
	reasonMu.Unlock()

	safeOnFlowClosed(f.cb, sessionId, alloc.decision.NetworkId, finalResult, finalReason, bytesSent.Load(), bytesRecv.Load())
}
