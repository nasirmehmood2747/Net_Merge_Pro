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
	b32EnginePhaseLabel = "Phase B3.2 (gVisor IPv4 TCP/UDP/DNS Forwarding — Pending CI & Device Verification)"
	b32StackBackend     = "gvisor-netstack-tcp-udp-dns"
)

var errIpv6OnlyNotSupported = errors.New("IPv6-only mode is not supported in Phase B3.2; enable IPv4")

func defaultPacketStackFactory() PacketStackFactory {
	return newGVisorPacketStack
}

func buildEngineInfo() EngineInfo {
	return EngineInfo{
		Version:               PhaseVersion,
		Phase:                 b32EnginePhaseLabel,
		StackBackend:          b32StackBackend,
		ForwardingImplemented: true,  // Phase B3.2 wires real IPv4 TCP, UDP, and DNS-over-UDP forwarders.
		SupportsIpv6:          false, // Strictly IPv4-only until end-to-end IPv6 routing & DNS are implemented.
		DefaultMtu:            DefaultMTU,
		Requires16KbAlignment: true,
		ApplicationIdTarget:   "com.nextgenfix.netmergepro",
	}
}

// gVisorPacketStack owns an IPv4-only gVisor stack.Stack, TCP/UDP/DNS forwarders,
// a bounded channel.Endpoint, and a tunPump operating on a duplicated EngineConfig.TunFd.
type gVisorPacketStack struct {
	cfg      EngineConfig
	cb       HostCallback
	metrics  *MetricsCollector
	sessions *SessionRegistry
	policy   *PolicyStore

	netstack  *stack.Stack
	endpoint  *channel.Endpoint
	pump      *tunPump
	tcpFwd    *tcpForwarder
	udpFwd    *udpForwarder
	fwdCtx    context.Context
	fwdCancel context.CancelFunc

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
	return newGVisorPacketStackWithConfig(config, callback, metrics, sessions, policy, defaultForwarderConfig())
}

func newGVisorPacketStackWithConfig(
	config EngineConfig,
	callback HostCallback,
	metrics *MetricsCollector,
	sessions *SessionRegistry,
	policy *PolicyStore,
	fwdCfg forwarderConfig,
) (PacketStack, error) {
	if err := config.Validate(); err != nil {
		return nil, err
	}
	if config.EnableIpv6 && !config.EnableIpv4 {
		return nil, errIpv6OnlyNotSupported
	}
	if config.EnableIpv6 {
		safeLog(callback, "W", "IPv6 requested but unsupported in Phase B3.2; operating strictly in IPv4-only mode")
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

	fwdCtx, fwdCancel := context.WithCancel(context.Background())
	tcpFwd := newTcpForwarder(s, fwdCtx, callback, metrics, sessions, policy, fwdCfg)
	udpFwd := newUdpForwarder(s, fwdCtx, callback, metrics, sessions, policy, fwdCfg)
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpFwd.HandlePacket)
	s.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)

	gs := &gVisorPacketStack{
		cfg:       config,
		cb:        callback,
		metrics:   metrics,
		sessions:  sessions,
		policy:    policy,
		netstack:  s,
		endpoint:  ep,
		tcpFwd:    tcpFwd,
		udpFwd:    udpFwd,
		fwdCtx:    fwdCtx,
		fwdCancel: fwdCancel,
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
		gs.tcpFwd.BeginStop()
		gs.udpFwd.BeginStop()
		gs.fwdCancel()
		gs.tcpFwd.Wait()
		gs.udpFwd.Wait()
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

		// 1. Stop accepting new flows and cancel all in-flight dials.
		if g.tcpFwd != nil {
			g.tcpFwd.BeginStop()
		}
		if g.udpFwd != nil {
			g.udpFwd.BeginStop()
		}
		if g.fwdCancel != nil {
			g.fwdCancel()
		}
		// 2. Close active client/upstream sockets immediately so blocked reads/writes unblock.
		if g.sessions != nil {
			g.sessions.CloseAll()
		}
		// 3. Stop TUN pump workers (readLoop, injectLoop, writeLoop) and close dupFd.
		if g.pump != nil {
			g.pump.Stop()
		}
		// 4. Wait for all TCP, UDP, and DNS flow workers to exit completely.
		if g.tcpFwd != nil {
			g.tcpFwd.Wait()
		}
		if g.udpFwd != nil {
			g.udpFwd.Wait()
		}
		// 5. Drain pending outbound PacketBuffers and close channel.Endpoint strictly once.
		g.closeEndpoint()
		// 6. Destroy netstack only after every pump and forwarding worker has exited.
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

// IsForwardingImplemented returns true for the gVisor-tagged Phase B3.2 build
// because IPv4 TCP, UDP, and DNS-over-UDP forwarding handlers are wired.
func (g *gVisorPacketStack) IsForwardingImplemented() bool {
	return true
}
