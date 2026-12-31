//go:build gvisor && unix

package netmergeengine

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"sync/atomic"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

const (
	isGVisorBuild       = true
	defaultNICID        = tcpip.NICID(1)
	tcpBufMinBytes      = 4 * 1024
	tcpBufDefaultBytes  = 64 * 1024
	tcpBufMaxBytes      = 1024 * 1024
	b31EnginePhaseLabel = "Phase B3.1 (gVisor IPv4 Stack Core & TUN Pump — Forwarding Pending B3.2)"
	b31StackBackend     = "gvisor-netstack-core"
)

var errIpv6OnlyNotSupported = errors.New("IPv6-only mode is not supported in Phase B3.1; enable IPv4")

func defaultPacketStackFactory() PacketStackFactory {
	return newGVisorPacketStack
}

func buildEngineInfo() EngineInfo {
	return EngineInfo{
		Version:               PhaseVersion,
		Phase:                 b31EnginePhaseLabel,
		StackBackend:          b31StackBackend,
		ForwardingImplemented: false, // Phase B3.1 builds stack core & TUN pump only; TCP/UDP forwarders land in B3.2.
		SupportsIpv6:          false, // Strictly IPv4-only until end-to-end IPv6 routing & DNS are implemented.
		DefaultMtu:            DefaultMTU,
		Requires16KbAlignment: true,
		ApplicationIdTarget:   "com.nextgenfix.netmergepro",
	}
}

// gVisorPacketStack owns an IPv4-only gVisor stack.Stack, a bounded channel.Endpoint,
// and a tunPump operating on a duplicated copy of EngineConfig.TunFd.
//
// In Phase B3.1, TCP/UDP forwarding handlers are intentionally not wired yet, so
// IsForwardingImplemented() strictly returns false.
type gVisorPacketStack struct {
	cfg      EngineConfig
	cb       HostCallback
	metrics  *MetricsCollector
	sessions *SessionRegistry
	policy   *PolicyStore

	netstack *stack.Stack
	endpoint *channel.Endpoint
	pump     *tunPump

	mu       sync.Mutex
	started  bool
	stopped  bool
	stopOnce sync.Once

	injectMu             sync.RWMutex
	endpointClosed       atomic.Bool
	closeEndpointOnce    sync.Once
	endpointCloseCount   atomic.Int32
	injectAfterClose     atomic.Int64
	drainedOutboundCount atomic.Int64
	onInjectedHook       func()
}

func newGVisorPacketStack(
	config EngineConfig,
	callback HostCallback,
	metrics *MetricsCollector,
	sessions *SessionRegistry,
	policy *PolicyStore,
) (PacketStack, error) {
	if err := config.Validate(); err != nil {
		return nil, err
	}
	if config.EnableIpv6 && !config.EnableIpv4 {
		return nil, errIpv6OnlyNotSupported
	}
	if config.EnableIpv6 {
		safeLog(callback, "W", "IPv6 requested but unsupported in Phase B3.1; operating strictly in IPv4-only mode")
	}

	// Strictly IPv4-only network protocol registration; IPv6 is intentionally excluded.
	s := stack.New(stack.Options{
		NetworkProtocols: []stack.NetworkProtocolFactory{
			ipv4.NewProtocol,
		},
		TransportProtocols: []stack.TransportProtocolFactory{
			tcp.NewProtocol,
			udp.NewProtocol,
		},
	})

	sackOpt := tcpip.TCPSACKEnabled(true)
	if tcpErr := s.SetTransportProtocolOption(tcp.ProtocolNumber, &sackOpt); tcpErr != nil {
		s.Destroy()
		return nil, fmt.Errorf("enable TCP SACK failed: %s", tcpErr.String())
	}
	rxRange := tcpip.TCPReceiveBufferSizeRangeOption{
		Min:     tcpBufMinBytes,
		Default: tcpBufDefaultBytes,
		Max:     tcpBufMaxBytes,
	}
	if tcpErr := s.SetTransportProtocolOption(tcp.ProtocolNumber, &rxRange); tcpErr != nil {
		s.Destroy()
		return nil, fmt.Errorf("configure TCP receive buffer range failed: %s", tcpErr.String())
	}
	txRange := tcpip.TCPSendBufferSizeRangeOption{
		Min:     tcpBufMinBytes,
		Default: tcpBufDefaultBytes,
		Max:     tcpBufMaxBytes,
	}
	if tcpErr := s.SetTransportProtocolOption(tcp.ProtocolNumber, &txRange); tcpErr != nil {
		s.Destroy()
		return nil, fmt.Errorf("configure TCP send buffer range failed: %s", tcpErr.String())
	}

	ep := channel.New(defaultPacketQueueSize, uint32(config.Mtu), "")
	if tcpErr := s.CreateNIC(defaultNICID, ep); tcpErr != nil {
		ep.Close()
		s.Destroy()
		return nil, fmt.Errorf("create gVisor NIC failed: %s", tcpErr.String())
	}
	if tcpErr := s.SetPromiscuousMode(defaultNICID, true); tcpErr != nil {
		ep.Close()
		s.Destroy()
		return nil, fmt.Errorf("enable promiscuous mode failed: %s", tcpErr.String())
	}
	if tcpErr := s.SetSpoofing(defaultNICID, true); tcpErr != nil {
		ep.Close()
		s.Destroy()
		return nil, fmt.Errorf("enable spoofing failed: %s", tcpErr.String())
	}
	s.SetRouteTable([]tcpip.Route{
		{
			Destination: header.IPv4EmptySubnet,
			NIC:         defaultNICID,
		},
	})

	gs := &gVisorPacketStack{
		cfg:      config,
		cb:       callback,
		metrics:  metrics,
		sessions: sessions,
		policy:   policy,
		netstack: s,
		endpoint: ep,
	}

	pump, err := newTunPump(config.TunFd, tunPumpConfig{
		mtu:              config.Mtu,
		inboundQueueSize: defaultPacketQueueSize,
		metrics:          metrics,
		callback:         callback,
		callbacks: tunPumpCallbacks{
			onInboundIPv4: func(raw []byte) {
				gs.injectInboundIPv4(raw)
			},
			readOutbound: func(ctx context.Context) ([]byte, func()) {
				pkt := ep.ReadContext(ctx)
				if pkt == nil {
					return nil, nil
				}
				view := pkt.ToView()
				if view == nil {
					pkt.DecRef()
					return nil, nil
				}
				return view.AsSlice(), func() {
					view.Release()
					pkt.DecRef()
				}
			},
			// Do NOT call ep.Close() from onWakeClose: channel.Endpoint.ReadContext(ctx)
			// unblocks directly on ctx cancellation, so closing the endpoint only after
			// pump.Stop() completes wg.Wait() guarantees zero InjectInbound/ReadContext
			// access during or after endpoint closure.
		},
	})
	if err != nil {
		gs.closeEndpoint()
		s.Destroy()
		s.Wait()
		return nil, err
	}
	gs.pump = pump
	return gs, nil
}

func (g *gVisorPacketStack) injectInboundIPv4(raw []byte) {
	if len(raw) < ipv4MinHeaderSize {
		return
	}
	g.injectMu.RLock()
	if g.endpointClosed.Load() || g.endpoint == nil {
		g.injectAfterClose.Add(1)
		g.injectMu.RUnlock()
		return
	}
	pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
		Payload: buffer.MakeWithData(raw),
	})
	g.endpoint.InjectInbound(ipv4.ProtocolNumber, pkt)
	pkt.DecRef()
	hook := g.onInjectedHook
	g.injectMu.RUnlock()
	if hook != nil {
		hook()
	}
}

func (g *gVisorPacketStack) closeEndpoint() {
	g.closeEndpointOnce.Do(func() {
		g.injectMu.Lock()
		g.endpointClosed.Store(true)
		if g.endpoint != nil {
			// Release all pending outbound PacketBuffer references before closing.
			for {
				pkt := g.endpoint.Read()
				if pkt == nil {
					break
				}
				pkt.DecRef()
				g.drainedOutboundCount.Add(1)
			}
			g.endpoint.Close()
			g.endpointCloseCount.Add(1)
		}
		g.injectMu.Unlock()
	})
}

func (g *gVisorPacketStack) Start() error {
	g.mu.Lock()
	if g.stopped {
		g.mu.Unlock()
		return errTunPumpStopped
	}
	if g.started {
		g.mu.Unlock()
		return ErrAlreadyRunning
	}
	g.started = true
	g.mu.Unlock()

	if err := g.pump.Start(); err != nil {
		_ = g.Stop()
		return err
	}
	return nil
}

func (g *gVisorPacketStack) Stop() error {
	g.stopOnce.Do(func() {
		g.mu.Lock()
		g.stopped = true
		g.mu.Unlock()

		if g.pump != nil {
			g.pump.Stop()
		}
		g.closeEndpoint()
		if g.netstack != nil {
			g.netstack.Destroy()
			g.netstack.Wait()
		}
		if g.sessions != nil {
			g.sessions.CloseAll()
		}
	})
	return nil
}

func (g *gVisorPacketStack) CloseNetworkSessions(networkId string) int {
	if g.sessions == nil {
		return 0
	}
	return g.sessions.CloseByNetwork(networkId)
}

func (g *gVisorPacketStack) CloseSessionById(sessionId string) bool {
	if g.sessions == nil {
		return false
	}
	return g.sessions.CloseById(sessionId)
}

// IsForwardingImplemented strictly returns false in Phase B3.1 because TCP and UDP
// transport forwarders are intentionally deferred to Phase B3.2.
func (g *gVisorPacketStack) IsForwardingImplemented() bool {
	return false
}
