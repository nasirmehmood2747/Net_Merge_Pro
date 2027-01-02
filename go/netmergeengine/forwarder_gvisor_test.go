//go:build gvisor && unix

package netmergeengine

import (
	"bytes"
	"context"
	"encoding/binary"
	"io"
	"net"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

// gVisorClientStack simulates an Android app speaking IPv4 TCP/UDP/DNS through peerFd
// into the real NetMergePro gVisorPacketStack + tunPump pipeline.
type gVisorClientStack struct {
	s    *stack.Stack
	ep   *channel.Endpoint
	pump *tunPump
	once sync.Once
}

func newGVisorClientStack(t *testing.T, peerFd int) *gVisorClientStack {
	t.Helper()
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	ep := channel.New(256, DefaultMTU, "")
	if err := s.CreateNIC(1, ep); err != nil {
		ep.Close()
		s.Destroy()
		t.Fatalf("client CreateNIC failed: %s", err.String())
	}
	clientAddr := tcpip.ProtocolAddress{
		Protocol: ipv4.ProtocolNumber,
		AddressWithPrefix: tcpip.AddressWithPrefix{
			Address:   tcpip.AddrFrom4([4]byte{10, 89, 0, 2}),
			PrefixLen: 24,
		},
	}
	if err := s.AddProtocolAddress(1, clientAddr, stack.AddressProperties{}); err != nil {
		ep.Close()
		s.Destroy()
		t.Fatalf("client AddProtocolAddress failed: %s", err.String())
	}
	s.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: 1}})

	pump, err := newTunPump(peerFd, tunPumpConfig{
		mtu:              DefaultMTU,
		inboundQueueSize: 256,
		callbacks: tunPumpCallbacks{
			onInboundIPv4: func(raw []byte) {
				if len(raw) < ipv4MinHeaderSize {
					return
				}
				pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(raw)})
				ep.InjectInbound(ipv4.ProtocolNumber, pkt)
				pkt.DecRef()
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
		},
	})
	if err != nil {
		ep.Close()
		s.Destroy()
		t.Fatalf("client newTunPump failed: %v", err)
	}
	if err := pump.Start(); err != nil {
		pump.Stop()
		ep.Close()
		s.Destroy()
		t.Fatalf("client pump.Start failed: %v", err)
	}
	cs := &gVisorClientStack{s: s, ep: ep, pump: pump}
	t.Cleanup(cs.Close)
	return cs
}

func (c *gVisorClientStack) Close() {
	c.once.Do(func() {
		c.pump.Stop()
		for {
			pkt := c.ep.Read()
			if pkt == nil {
				break
			}
			pkt.DecRef()
		}
		c.ep.Close()
		c.s.Destroy()
		c.s.Wait()
	})
}

func waitForCondition(t *testing.T, timeout time.Duration, desc string, fn func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if fn() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", desc)
}

func TestGVisorTcpBidirectionalHalfCloseAndNetworkLoss(t *testing.T) {
	goroutinesBefore := runtime.NumGoroutine()

	// Local loopback TCP server supporting echo + half-close trailing response.
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("tcp listen failed: %v", err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				data, _ := io.ReadAll(conn)
				if len(data) > 0 {
					_, _ = conn.Write(append([]byte("echo:"), data...))
				}
			}(c)
		}
	}()
	_, portStr, _ := net.SplitHostPort(ln.Addr().String())
	serverPort, _ := strconv.Atoi(portStr)

	// Use non-loopback RFC 5737 TEST-NET-2 IP on the gVisor TUN path (matching the
	// UDP/DNS tests). gVisor drops packets with 127.0.0.0/8 destinations arriving on
	// non-loopback NICs as martians; EffectiveDstIp rewrites the outbound socket
	// target to the local loopback test server without weakening production routing.
	const tcpVirtualDstIp = "198.51.100.20"
	tcpVirtualDstAddr := tcpip.AddrFrom4([4]byte{198, 51, 100, 20})

	tunFd, peerFd := makeDgramSocketPair(t)
	var currentNet atomic.Value
	currentNet.Store("net-wifi")
	cb := &mockForwardCallback{
		allocateFn: func(isTcp, isDns bool, _ string, _ int, dstIp string, _ int) (*FlowDecision, error) {
			if !isTcp || isDns {
				t.Errorf("expected TCP non-DNS AllocateFlow, got isTcp=%v isDns=%v", isTcp, isDns)
			}
			if dstIp != tcpVirtualDstIp {
				t.Errorf("expected virtual dstIp=%s, got %s", tcpVirtualDstIp, dstIp)
			}
			return &FlowDecision{Allow: true, NetworkId: currentNet.Load().(string), EffectiveDstIp: "127.0.0.1"}, nil
		},
	}
	metrics := &MetricsCollector{}
	sessions := newSessionRegistry()
	policy := newPolicyStore()
	_ = policy.SetNetworks(`[
		{"networkId":"net-wifi","networkType":"WIFI","isAvailable":true,"isVpn":false},
		{"networkId":"net-cell","networkType":"MOBILE","isAvailable":true,"isVpn":false}
	]`)

	ps, err := newGVisorPacketStackWithConfig(*DefaultEngineConfig(tunFd), cb, metrics, sessions, policy, defaultForwarderConfig())
	if err != nil {
		t.Fatalf("newGVisorPacketStackWithConfig failed: %v", err)
	}
	gs := ps.(*gVisorPacketStack)
	if err := gs.Start(); err != nil {
		t.Fatalf("gs.Start failed: %v", err)
	}
	defer func() { _ = gs.Stop() }()

	client := newGVisorClientStack(t, peerFd)

	// 1. Bidirectional transfer + TCP half-close (CloseWrite sends FIN; server replies after EOF).
	dstAddr := tcpip.FullAddress{NIC: 1, Addr: tcpVirtualDstAddr, Port: uint16(serverPort)}
	conn, err := gonet.DialTCP(client.s, dstAddr, ipv4.ProtocolNumber)
	if err != nil {
		cb.mu.Lock()
		est, cls, fld := len(cb.established), len(cb.closed), len(cb.failed)
		cb.mu.Unlock()
		t.Fatalf("client DialTCP failed: %v (alloc=%d bind=%d est=%d closed=%d failed=%d)",
			err, cb.allocCallCount.Load(), cb.bindCallCount.Load(), est, cls, fld)
	}
	payload := []byte("hello-b32-tcp-half-close")
	if _, err := conn.Write(payload); err != nil {
		_ = conn.Close()
		t.Fatalf("client Write failed: %v", err)
	}
	if err := conn.CloseWrite(); err != nil {
		_ = conn.Close()
		t.Fatalf("client CloseWrite failed: %v", err)
	}
	resp, err := io.ReadAll(conn)
	_ = conn.Close()
	if err != nil {
		t.Fatalf("client ReadAll after CloseWrite failed: %v", err)
	}
	if want := append([]byte("echo:"), payload...); !bytes.Equal(resp, want) {
		t.Fatalf("TCP half-close echo mismatch: got=%q want=%q", string(resp), string(want))
	}

	waitForCondition(t, 2*time.Second, "TCP flow closed callback", func() bool {
		cb.mu.Lock()
		defer cb.mu.Unlock()
		return len(cb.closed) == 1
	})
	if snap := metrics.Snapshot(); snap.BytesTransmitted < int64(len(payload)) || snap.BytesReceived < int64(len(resp)) {
		t.Fatalf("expected real TCP byte counters, got %+v", snap)
	}

	// 2. Network loss closes pinned flow without migrating; new flow selects healthy network.
	holdLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("hold listen failed: %v", err)
	}
	defer holdLn.Close()
	go func() {
		for {
			c, err := holdLn.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()
	_, holdPortStr, _ := net.SplitHostPort(holdLn.Addr().String())
	holdPort, _ := strconv.Atoi(holdPortStr)
	holdAddr := tcpip.FullAddress{NIC: 1, Addr: tcpVirtualDstAddr, Port: uint16(holdPort)}

	pinnedConn, err := gonet.DialTCP(client.s, holdAddr, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatalf("pinned DialTCP failed: %v", err)
	}
	defer pinnedConn.Close()
	waitForCondition(t, 2*time.Second, "pinned TCP session registered", func() bool {
		return sessions.TCPCount() == 1
	})

	// Simulate losing net-wifi: close pinned sessions and switch scheduler to net-cell.
	closedCount := gs.CloseNetworkSessions("net-wifi")
	if closedCount != 1 {
		t.Fatalf("expected 1 pinned net-wifi TCP flow closed, got %d", closedCount)
	}
	currentNet.Store("net-cell")

	conn2, err := gonet.DialTCP(client.s, dstAddr, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatalf("new-flow DialTCP on net-cell failed: %v", err)
	}
	_, _ = conn2.Write([]byte("cell"))
	_ = conn2.CloseWrite()
	resp2, _ := io.ReadAll(conn2)
	_ = conn2.Close()
	if string(resp2) != "echo:cell" {
		t.Fatalf("expected new flow echo on net-cell, got %q", string(resp2))
	}

	waitForCondition(t, 2*time.Second, "net-cell flow established", func() bool {
		cb.mu.Lock()
		defer cb.mu.Unlock()
		for _, e := range cb.established {
			if len(e) >= 8 && e[len(e)-8:] == "net-cell" {
				return true
			}
		}
		return false
	})

	client.Close()
	_ = gs.Stop()

	if got := sessions.TCPCount(); got != 0 {
		t.Fatalf("expected 0 active TCP sessions after stop, got %d", got)
	}
	cb.mu.Lock()
	t.Logf("TCP lifecycle diagnostics: alloc=%d bind=%d established=%d closed=%d failed=%d",
		cb.allocCallCount.Load(), cb.bindCallCount.Load(), len(cb.established), len(cb.closed), len(cb.failed))
	cb.mu.Unlock()

	deadline := time.Now().Add(300 * time.Millisecond)
	for runtime.NumGoroutine() > goroutinesBefore+2 && time.Now().Before(deadline) {
		runtime.Gosched()
	}
	if got := runtime.NumGoroutine(); got > goroutinesBefore+2 {
		t.Fatalf("possible goroutine leak after TCP tests: before=%d after=%d", goroutinesBefore, got)
	}
}

func TestGVisorTcpConnectionRefusedAndMaxFlowSaturation(t *testing.T) {
	// Pick an unused closed local port by opening and closing a listener.
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen failed: %v", err)
	}
	_, portStr, _ := net.SplitHostPort(ln.Addr().String())
	closedPort, _ := strconv.Atoi(portStr)
	_ = ln.Close()

	// Non-loopback virtual IPv4 destination (rewritten to 127.0.0.1 via EffectiveDstIp)
	// so gVisor does not drop the SYN as a loopback martian packet.
	tcpVirtualDstAddr := tcpip.AddrFrom4([4]byte{198, 51, 100, 20})

	tunFd, peerFd := makeDgramSocketPair(t)
	cb := &mockForwardCallback{
		allocateFn: func(bool, bool, string, int, string, int) (*FlowDecision, error) {
			return &FlowDecision{Allow: true, NetworkId: "net-wifi", EffectiveDstIp: "127.0.0.1"}, nil
		},
	}
	metrics := &MetricsCollector{}
	sessions := newSessionRegistry()
	cfg := defaultForwarderConfig()
	cfg.tcpDialTimeout = 500 * time.Millisecond
	cfg.maxTcpFlows = 1

	ps, err := newGVisorPacketStackWithConfig(*DefaultEngineConfig(tunFd), cb, metrics, sessions, newPolicyStore(), cfg)
	if err != nil {
		t.Fatalf("newGVisorPacketStackWithConfig failed: %v", err)
	}
	gs := ps.(*gVisorPacketStack)
	if err := gs.Start(); err != nil {
		t.Fatalf("gs.Start failed: %v", err)
	}
	defer func() { _ = gs.Stop() }()

	client := newGVisorClientStack(t, peerFd)
	dst := tcpip.FullAddress{NIC: 1, Addr: tcpVirtualDstAddr, Port: uint16(closedPort)}
	conn, err := gonet.DialTCP(client.s, dst, ipv4.ProtocolNumber)
	if err == nil {
		_ = conn.Close()
		t.Fatalf("expected connection refused for closed local port")
	}
	if strings.Contains(strings.ToLower(err.Error()), "timed out") {
		t.Fatalf("expected immediate TCP reset/refused, got timeout: %v", err)
	}
	waitForCondition(t, 2*time.Second, "TCP connect failure callback", func() bool {
		cb.mu.Lock()
		defer cb.mu.Unlock()
		return len(cb.failed) >= 1
	})
	cb.mu.Lock()
	if len(cb.failed) != 1 || cb.failed[0].stage != "connect" {
		gotFailed := append([]flowFailedEvent(nil), cb.failed...)
		cb.mu.Unlock()
		t.Fatalf("expected exactly one connect failure callback, got %+v", gotFailed)
	}
	if len(cb.established) != 0 {
		gotEst := append([]string(nil), cb.established...)
		cb.mu.Unlock()
		t.Fatalf("refused flow must not emit OnFlowEstablished, got %+v", gotEst)
	}
	cb.mu.Unlock()
	if cb.allocCallCount.Load() != 1 || cb.bindCallCount.Load() != 1 {
		t.Fatalf("expected alloc=1 bind=1 for refused flow, got alloc=%d bind=%d",
			cb.allocCallCount.Load(), cb.bindCallCount.Load())
	}
	// Wait for deferred releaseSlot() after RST so the next dial starts cleanly.
	waitForCondition(t, 2*time.Second, "TCP slot released after refused flow", func() bool {
		return gs.tcpFwd.activeSlots.Load() == 0 && sessions.TCPCount() == 0
	})

	// Saturation test: occupy the sole TCP slot, verify a second flow is dropped.
	holdLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("hold listen failed: %v", err)
	}
	defer holdLn.Close()
	go func() {
		for {
			c, err := holdLn.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(io.Discard, conn)
			}(c)
		}
	}()
	_, holdPortStr, _ := net.SplitHostPort(holdLn.Addr().String())
	holdPort, _ := strconv.Atoi(holdPortStr)
	holdDst := tcpip.FullAddress{NIC: 1, Addr: tcpVirtualDstAddr, Port: uint16(holdPort)}

	c1, err := gonet.DialTCP(client.s, holdDst, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatalf("first flow DialTCP failed: %v", err)
	}
	defer c1.Close()
	waitForCondition(t, 2*time.Second, "first TCP session active", func() bool {
		return sessions.TCPCount() == 1
	})

	// Second flow exceeds maxTcpFlows=1 and must be RST/dropped.
	c2, err := gonet.DialTCP(client.s, holdDst, ipv4.ProtocolNumber)
	if err == nil {
		_ = c2.Close()
		t.Fatalf("second flow should have been rejected when maxTcpFlows=1")
	}
	if metrics.Snapshot().PacketsDropped < 1 {
		t.Fatalf("expected PacketsDropped >= 1 on TCP flow saturation")
	}
	cb.mu.Lock()
	t.Logf("TCP refused/saturation diagnostics: alloc=%d bind=%d established=%d failed=%d dropped=%d",
		cb.allocCallCount.Load(), cb.bindCallCount.Load(), len(cb.established), len(cb.failed), metrics.Snapshot().PacketsDropped)
	cb.mu.Unlock()
}

func TestGVisorUdpForwardingIdleExpiryAndDnsTransactionMatching(t *testing.T) {
	// 1. Local UDP echo server.
	udpSrv, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("udp listen failed: %v", err)
	}
	defer udpSrv.Close()
	go func() {
		buf := make([]byte, 2048)
		for {
			n, addr, err := udpSrv.ReadFrom(buf)
			if err != nil {
				return
			}
			_, _ = udpSrv.WriteTo(append([]byte("udp:"), buf[:n]...), addr)
		}
	}()
	_, udpPortStr, _ := net.SplitHostPort(udpSrv.LocalAddr().String())
	udpSrvPort, _ := strconv.Atoi(udpPortStr)

	// 2. Local mock DNS server: echoes valid response with same TxID for normal queries,
	// injects a bogus wrong-TxID packet first on 0xAAAA, and drops 0xDEAD to test timeout.
	dnsSrv, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("dns listen failed: %v", err)
	}
	defer dnsSrv.Close()
	go func() {
		buf := make([]byte, 2048)
		for {
			n, addr, err := dnsSrv.ReadFrom(buf)
			if err != nil {
				return
			}
			if n < dnsHeaderSize {
				continue
			}
			txID := binary.BigEndian.Uint16(buf[0:2])
			if txID == 0xDEAD {
				// Simulate unresponsive DNS server (must trigger timeout, never fabricated reply).
				continue
			}
			if txID == 0xAAAA {
				// Send a wrong-TxID response first; forwarder MUST drop it.
				bogus := buildDnsMessage(0xBBBB, true, buf[dnsHeaderSize:n])
				_, _ = dnsSrv.WriteTo(bogus, addr)
			}
			resp := buildDnsMessage(txID, true, buf[dnsHeaderSize:n])
			_, _ = dnsSrv.WriteTo(resp, addr)
		}
	}()
	_, dnsPortStr, _ := net.SplitHostPort(dnsSrv.LocalAddr().String())
	dnsSrvPort, _ := strconv.Atoi(dnsPortStr)

	tunFd, peerFd := makeDgramSocketPair(t)
	cb := &mockForwardCallback{
		allocateFn: func(isTcp, isDns bool, _ string, _ int, _ string, _ int) (*FlowDecision, error) {
			if isTcp {
				t.Errorf("unexpected TCP AllocateFlow in UDP/DNS test")
			}
			return &FlowDecision{Allow: true, NetworkId: "net-wifi", EffectiveDstIp: "127.0.0.1"}, nil
		},
	}
	metrics := &MetricsCollector{}
	cfg := defaultForwarderConfig()
	cfg.udpIdleTimeout = 200 * time.Millisecond
	cfg.dnsTimeout = 120 * time.Millisecond
	cfg.udpPortOverride = udpSrvPort
	cfg.dnsPortOverride = dnsSrvPort

	ps, err := newGVisorPacketStackWithConfig(*DefaultEngineConfig(tunFd), cb, metrics, newSessionRegistry(), newPolicyStore(), cfg)
	if err != nil {
		t.Fatalf("newGVisorPacketStackWithConfig failed: %v", err)
	}
	gs := ps.(*gVisorPacketStack)
	if err := gs.Start(); err != nil {
		t.Fatalf("gs.Start failed: %v", err)
	}
	defer func() { _ = gs.Stop() }()

	client := newGVisorClientStack(t, peerFd)

	// Ordinary UDP bidirectional forwarding + idle expiration.
	udpDst := &tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{198, 51, 100, 10}), Port: 4444}
	uConn, err := gonet.DialUDP(client.s, nil, udpDst, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatalf("client DialUDP failed: %v", err)
	}
	if _, err := uConn.Write([]byte("ping")); err != nil {
		_ = uConn.Close()
		t.Fatalf("client UDP Write failed: %v", err)
	}
	_ = uConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	uBuf := make([]byte, 128)
	n, err := uConn.Read(uBuf)
	if err != nil || string(uBuf[:n]) != "udp:ping" {
		_ = uConn.Close()
		t.Fatalf("unexpected UDP echo: n=%d err=%v data=%q", n, err, string(uBuf[:n]))
	}
	_ = uConn.Close()

	// Wait for idle expiry of UDP session.
	waitForCondition(t, 2*time.Second, "UDP idle expiration", func() bool {
		cb.mu.Lock()
		defer cb.mu.Unlock()
		for _, c := range cb.closed {
			if c.reason == "idle-timeout" {
				return true
			}
		}
		return false
	})

	// DNS over UDP: multiple concurrent queries, wrong-TxID dropped, timeout counted.
	dnsDst := &tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{8, 8, 8, 8}), Port: 53}
	dConn, err := gonet.DialUDP(client.s, nil, dnsDst, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatalf("client DialUDP(DNS) failed: %v", err)
	}
	defer dConn.Close()

	q1 := buildDnsMessage(0xAAAA, false, []byte{3, 'w', 'w', 'w', 0, 0, 1, 0, 1})
	q2 := buildDnsMessage(0x1111, false, []byte{3, 'a', 'p', 'i', 0, 0, 1, 0, 1})
	qTimeout := buildDnsMessage(0xDEAD, false, []byte{3, 's', 'l', 'o', 0, 0, 1, 0, 1})
	for _, q := range [][]byte{q1, q2, qTimeout} {
		if _, err := dConn.Write(q); err != nil {
			t.Fatalf("DNS query write failed: %v", err)
		}
	}

	gotTx := map[uint16]bool{}
	_ = dConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	dBuf := make([]byte, 512)
	for len(gotTx) < 2 {
		dn, err := dConn.Read(dBuf)
		if err != nil {
			t.Fatalf("DNS response read failed (got=%v): %v", gotTx, err)
		}
		txID, isResp, ok := parseDnsMessageHeader(dBuf[:dn])
		if !ok || !isResp {
			t.Fatalf("received invalid DNS response")
		}
		if txID == 0xBBBB || txID == 0xDEAD {
			t.Fatalf("received forbidden DNS response txID=0x%x", txID)
		}
		gotTx[txID] = true
	}
	if !gotTx[0xAAAA] || !gotTx[0x1111] {
		t.Fatalf("missing expected DNS responses: %v", gotTx)
	}

	waitForCondition(t, 2*time.Second, "DNS timeout accounted", func() bool {
		return metrics.Snapshot().DnsTimeouts >= 1
	})

	snap := metrics.Snapshot()
	if snap.DnsQueriesSent < 3 || snap.DnsResponsesReceived < 2 || snap.DnsReceiveErrors < 1 || snap.DnsTimeouts < 1 {
		t.Fatalf("unexpected DNS counters: %+v", snap)
	}
}
