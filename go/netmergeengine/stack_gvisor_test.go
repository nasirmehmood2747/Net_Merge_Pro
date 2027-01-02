//go:build gvisor && unix

package netmergeengine

import (
	"bytes"
	"encoding/json"
	"errors"
	"runtime"
	"sync"
	"sync/atomic"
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
	if !info.ForwardingImplemented {
		t.Fatalf("Phase B3.2 gVisor build must report ForwardingImplemented=true")
	}
	if info.SupportsIpv6 {
		t.Fatalf("Phase B3.2 must still report SupportsIpv6=false (IPv4-only)")
	}
	if info.StackBackend != b32StackBackend {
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
	if !snap.ForwardingImplemented {
		t.Fatalf("metrics must report ForwardingImplemented=true in Phase B3.2 gVisor build")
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
	if !gs.IsForwardingImplemented() {
		t.Fatalf("IsForwardingImplemented must be true in Phase B3.2 gVisor build")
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

// Test B (Phase B3.1.1): Continuous InjectInbound + concurrent Stop.
// Verifies shutdown completes without deadlock/panic/race/leak, ep.Close() executes
// strictly once after all pump workers exit, and no InjectInbound runs after closure.
func TestGVisorStackContinuousInjectInboundAndConcurrentStop(t *testing.T) {
	goroutinesBefore := runtime.NumGoroutine()
	v4 := makeIPv4Packet([4]byte{10, 89, 0, 2}, [4]byte{1, 1, 1, 1}, 17, []byte("stress-v4"))

	for cycle := 0; cycle < 5; cycle++ {
		tunFd, peerFd := makeDgramSocketPair(t)
		cb := &fakeCallback{}
		metrics := &MetricsCollector{}
		sessions := newSessionRegistry()
		policy := newPolicyStore()

		ps, err := newGVisorPacketStack(*DefaultEngineConfig(tunFd), cb, metrics, sessions, policy)
		if err != nil {
			t.Fatalf("cycle %d newGVisorPacketStack failed: %v", cycle, err)
		}
		gs := ps.(*gVisorPacketStack)

		var injectedCount atomic.Int64
		injectActive := make(chan struct{})
		var activeOnce sync.Once
		gs.onInjectedHook = func() {
			if injectedCount.Add(1) >= 5 {
				activeOnce.Do(func() { close(injectActive) })
			}
		}

		if err := gs.Start(); err != nil {
			t.Fatalf("cycle %d gs.Start failed: %v", cycle, err)
		}

		stopFeed := make(chan struct{})
		var feedWg sync.WaitGroup
		feedWg.Add(1)
		go func() {
			defer feedWg.Done()
			for {
				select {
				case <-stopFeed:
					return
				default:
					err := unix.Send(peerFd, v4, unix.MSG_DONTWAIT)
					if err != nil {
						if errors.Is(err, unix.EAGAIN) || errors.Is(err, unix.EWOULDBLOCK) {
							runtime.Gosched()
							continue
						}
						return
					}
				}
			}
		}()

		select {
		case <-injectActive:
		case <-time.After(2 * time.Second):
			close(stopFeed)
			feedWg.Wait()
			_ = gs.Stop()
			t.Fatalf("cycle %d timed out waiting for active InjectInbound traffic", cycle)
		}

		// Trigger 4 concurrent Stop() calls while injection is actively running.
		stopDone := make(chan struct{})
		go func() {
			defer close(stopDone)
			var stopWg sync.WaitGroup
			for i := 0; i < 4; i++ {
				stopWg.Add(1)
				go func() {
					defer stopWg.Done()
					_ = gs.Stop()
				}()
			}
			stopWg.Wait()
		}()

		select {
		case <-stopDone:
		case <-time.After(2 * time.Second):
			close(stopFeed)
			t.Fatalf("cycle %d concurrent Stop() deadlocked during active InjectInbound", cycle)
		}

		close(stopFeed)
		feedDone := make(chan struct{})
		go func() {
			defer close(feedDone)
			feedWg.Wait()
		}()
		select {
		case <-feedDone:
		case <-time.After(2 * time.Second):
			t.Fatalf("cycle %d feeder goroutine did not exit", cycle)
		}

		if gs.pump.activeWorkers.Load() != 0 {
			t.Fatalf("cycle %d expected 0 active workers after Stop, got %d", cycle, gs.pump.activeWorkers.Load())
		}
		if gs.endpointCloseCount.Load() != 1 {
			t.Fatalf("cycle %d expected ep.Close() strictly once, got %d", cycle, gs.endpointCloseCount.Load())
		}
		if !gs.endpointClosed.Load() {
			t.Fatalf("cycle %d expected endpointClosed == true", cycle)
		}
		if gs.injectAfterClose.Load() != 0 {
			t.Fatalf("cycle %d saw %d InjectInbound attempts after endpoint closure", cycle, gs.injectAfterClose.Load())
		}
		if gs.pump.dupClosedCount.Load() != 1 {
			t.Fatalf("cycle %d expected dupFd closed once, got %d", cycle, gs.pump.dupClosedCount.Load())
		}
		if !gs.IsForwardingImplemented() {
			t.Fatalf("cycle %d ForwardingImplemented must be true in Phase B3.2 gVisor build", cycle)
		}
		if snap := metrics.Snapshot(); snap.EngineErrors != 0 {
			t.Fatalf("cycle %d unexpected recovered engine errors: %d", cycle, snap.EngineErrors)
		}
		if _, err := unix.FcntlInt(uintptr(tunFd), unix.F_GETFL, 0); err != nil {
			t.Fatalf("cycle %d original Kotlin-owned tunFd must remain open: %v", cycle, err)
		}

		// Calling injectInboundIPv4 directly after Stop must be safely ignored without touching ep.
		gs.injectInboundIPv4(v4)
		if gs.injectAfterClose.Load() != 1 {
			t.Fatalf("cycle %d expected post-close inject guard to reject call, got %d", cycle, gs.injectAfterClose.Load())
		}
	}

	deadline := time.Now().Add(250 * time.Millisecond)
	for runtime.NumGoroutine() > goroutinesBefore+1 && time.Now().Before(deadline) {
		runtime.Gosched()
	}
	if got := runtime.NumGoroutine(); got > goroutinesBefore+1 {
		t.Fatalf("possible goroutine leak: before=%d after=%d", goroutinesBefore, got)
	}
}

func TestGVisorStackPendingOutboundDrainedBeforeClose(t *testing.T) {
	tunFd, _ := makeDgramSocketPair(t)
	ps, err := newGVisorPacketStack(*DefaultEngineConfig(tunFd), &fakeCallback{}, &MetricsCollector{}, newSessionRegistry(), newPolicyStore())
	if err != nil {
		t.Fatalf("newGVisorPacketStack failed: %v", err)
	}
	gs := ps.(*gVisorPacketStack)

	for i := 0; i < 2; i++ {
		outPkt := makeIPv4Packet([4]byte{1, 1, 1, 1}, [4]byte{10, 89, 0, 2}, 17, []byte("queued"))
		pkb := stack.NewPacketBuffer(stack.PacketBufferOptions{
			Payload: buffer.MakeWithData(outPkt),
		})
		var list stack.PacketBufferList
		list.PushBack(pkb)
		written, tcpErr := gs.endpoint.WritePackets(list)
		pkb.DecRef()
		if tcpErr != nil || written != 1 {
			t.Fatalf("enqueue %d failed: written=%d err=%v", i, written, tcpErr)
		}
	}

	if err := gs.Stop(); err != nil {
		t.Fatalf("gs.Stop failed: %v", err)
	}
	if gs.drainedOutboundCount.Load() != 2 {
		t.Fatalf("expected 2 pending outbound PacketBuffers drained before Close, got %d", gs.drainedOutboundCount.Load())
	}
	if gs.endpointCloseCount.Load() != 1 {
		t.Fatalf("expected ep.Close() strictly once, got %d", gs.endpointCloseCount.Load())
	}
	if !gs.endpointClosed.Load() {
		t.Fatalf("expected endpointClosed == true")
	}
}
