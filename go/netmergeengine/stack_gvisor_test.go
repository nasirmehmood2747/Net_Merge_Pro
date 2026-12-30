//go:build gvisor && unix

package netmergeengine

import (
	"bytes"
	"encoding/json"
	"errors"
	"sync"
	"testing"
	"time"

	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

func TestGVisorStackCoreLifecycleAndEngineInfo(t *testing.T) {
	tunFd, peerFd := makeDgramSocketPair(t)
	cb := &fakeCallback{}

	var info EngineInfo
	if err := json.Unmarshal([]byte(GetEngineInfo()), &info); err != nil {
		t.Fatalf("invalid GetEngineInfo JSON: %v", err)
	}
	if info.ForwardingImplemented {
		t.Fatalf("Phase B3.1 must report ForwardingImplemented=false")
	}
	if info.SupportsIpv6 {
		t.Fatalf("Phase B3.1 must report SupportsIpv6=false")
	}
	if info.StackBackend != b31StackBackend {
		t.Fatalf("unexpected stackBackend: %s", info.StackBackend)
	}

	eng := NewEngine(nil)
	cfg := DefaultEngineConfig(tunFd)
	if err := eng.Start(cfg, cb); err != nil {
		t.Fatalf("gVisor core Start failed: %v", err)
	}
	if !eng.IsRunning() {
		t.Fatalf("expected IsRunning() == true")
	}

	// Duplicate Start must be rejected cleanly.
	if err := eng.Start(cfg, cb); !errors.Is(err, ErrAlreadyRunning) {
		t.Fatalf("expected ErrAlreadyRunning, got %v", err)
	}

	// Verify IPv4 packet injection and IPv6 drop accounting through the real gVisor stack.
	v4 := makeIPv4Packet([4]byte{10, 89, 0, 2}, [4]byte{1, 1, 1, 1}, 17, []byte("gvisor-v4"))
	v6 := makeIPv6Packet([]byte("gvisor-v6"))
	if _, err := unix.Write(peerFd, v4); err != nil {
		t.Fatalf("write IPv4 failed: %v", err)
	}
	if _, err := unix.Write(peerFd, v6); err != nil {
		t.Fatalf("write IPv6 failed: %v", err)
	}

	deadline := time.Now().Add(2 * time.Second)
	var snap MetricsSnapshot
	for time.Now().Before(deadline) {
		_ = json.Unmarshal([]byte(eng.GetMetrics()), &snap)
		if snap.Ipv4PacketsReceived >= 1 && snap.Ipv6PacketsReceived >= 1 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if snap.ForwardingImplemented {
		t.Fatalf("metrics must report ForwardingImplemented=false in Phase B3.1")
	}
	if snap.Ipv4PacketsReceived < 1 || snap.Ipv6PacketsReceived < 1 || snap.PacketsDropped < 1 {
		t.Fatalf("expected IPv4 injected and IPv6 dropped, got %+v", snap)
	}

	eng.Stop()
	eng.Stop() // idempotent
	if eng.IsRunning() {
		t.Fatalf("expected IsRunning() == false after Stop")
	}

	// Original caller TUN FD must remain alive after engine shutdown.
	alive := []byte("still-open")
	if _, err := unix.Write(peerFd, alive); err != nil {
		t.Fatalf("peerFd write failed: %v", err)
	}
	buf := make([]byte, 32)
	n, err := unix.Read(tunFd, buf)
	if err != nil || !bytes.Equal(buf[:n], alive) {
		t.Fatalf("original tunFd was unexpectedly closed or corrupted: n=%d err=%v", n, err)
	}
}

func TestGVisorStackOutboundPacketRetrievalAndIpv6OnlyRejection(t *testing.T) {
	tunFd, peerFd := makeDgramSocketPair(t)
	cb := &fakeCallback{}
	metrics := &MetricsCollector{}
	sessions := newSessionRegistry()
	policy := newPolicyStore()

	// IPv6-only must be rejected explicitly in Phase B3.1.
	ipv6Only := DefaultEngineConfig(tunFd)
	ipv6Only.EnableIpv4 = false
	ipv6Only.EnableIpv6 = true
	if _, err := newGVisorPacketStack(*ipv6Only, cb, metrics, sessions, policy); !errors.Is(err, errIpv6OnlyNotSupported) {
		t.Fatalf("expected errIpv6OnlyNotSupported, got %v", err)
	}

	// Build real gVisor stack and push an IPv4 packet out through channel.Endpoint -> tunPump -> peerFd.
	ps, err := newGVisorPacketStack(*DefaultEngineConfig(tunFd), cb, metrics, sessions, policy)
	if err != nil {
		t.Fatalf("newGVisorPacketStack failed: %v", err)
	}
	gs := ps.(*gVisorPacketStack)
	if gs.IsForwardingImplemented() {
		t.Fatalf("IsForwardingImplemented must stay false in Phase B3.1")
	}
	if err := gs.Start(); err != nil {
		t.Fatalf("gs.Start failed: %v", err)
	}
	defer func() { _ = gs.Stop() }()

	outPkt := makeIPv4Packet([4]byte{1, 1, 1, 1}, [4]byte{10, 89, 0, 2}, 17, []byte("out-from-gvisor"))
	pkb := stack.NewPacketBuffer(stack.PacketBufferOptions{
		Payload: buffer.MakeWithData(outPkt),
	})
	defer pkb.DecRef()
	var list stack.PacketBufferList
	list.PushBack(pkb)
	written, tcpErr := gs.endpoint.WritePackets(list)
	if tcpErr != nil || written != 1 {
		t.Fatalf("endpoint.WritePackets failed: written=%d err=%v", written, tcpErr)
	}

	readBuf := make([]byte, DefaultMTU)
	n, err := unix.Read(peerFd, readBuf)
	if err != nil {
		t.Fatalf("failed reading outbound packet from peerFd: %v", err)
	}
	if !bytes.Equal(readBuf[:n], outPkt) {
		t.Fatalf("outbound packet bytes mismatch")
	}
}

func TestGVisorStackConcurrentStartStopAndRepeatCycles(t *testing.T) {
	tunFd, _ := makeDgramSocketPair(t)
	cb := &fakeCallback{}
	eng := NewEngine(nil)

	for cycle := 0; cycle < 5; cycle++ {
		var wg sync.WaitGroup
		wg.Add(2)
		go func() {
			defer wg.Done()
			_ = eng.Start(DefaultEngineConfig(tunFd), cb)
		}()
		go func() {
			defer wg.Done()
			time.Sleep(5 * time.Millisecond)
			eng.Stop()
		}()
		wg.Wait()
		eng.Stop()
		if eng.IsRunning() {
			t.Fatalf("cycle %d left engine running after concurrent Stop", cycle)
		}
	}
}
