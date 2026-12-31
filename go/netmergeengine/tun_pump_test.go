//go:build unix

package netmergeengine

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"runtime"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

func makeDgramSocketPair(t *testing.T) (tunFd int, peerFd int) {
	t.Helper()
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM, 0)
	if err != nil {
		t.Fatalf("Socketpair failed: %v", err)
	}
	t.Cleanup(func() {
		_ = unix.Close(fds[0])
		_ = unix.Close(fds[1])
	})
	return fds[0], fds[1]
}

func makeIPv4Packet(src, dst [4]byte, proto byte, payload []byte) []byte {
	totalLen := ipv4MinHeaderSize + len(payload)
	pkt := make([]byte, totalLen)
	pkt[0] = 0x45 // Version 4, IHL 5 (20 bytes)
	binary.BigEndian.PutUint16(pkt[2:4], uint16(totalLen))
	pkt[8] = 64 // TTL
	pkt[9] = proto
	copy(pkt[12:16], src[:])
	copy(pkt[16:20], dst[:])
	csum := ipv4HeaderChecksum(pkt[:ipv4MinHeaderSize])
	binary.BigEndian.PutUint16(pkt[10:12], csum)
	copy(pkt[ipv4MinHeaderSize:], payload)
	return pkt
}

func ipv4HeaderChecksum(hdr []byte) uint16 {
	var sum uint32
	for i := 0; i+1 < len(hdr); i += 2 {
		sum += uint32(binary.BigEndian.Uint16(hdr[i : i+2]))
	}
	for sum>>16 != 0 {
		sum = (sum & 0xffff) + (sum >> 16)
	}
	return ^uint16(sum)
}

func makeIPv6Packet(payload []byte) []byte {
	pkt := make([]byte, 40+len(payload))
	pkt[0] = 0x60 // Version 6
	binary.BigEndian.PutUint16(pkt[4:6], uint16(len(payload)))
	pkt[6] = 17 // UDP
	pkt[7] = 64 // Hop limit
	copy(pkt[40:], payload)
	return pkt
}

func TestTunPumpDupOwnershipAndOriginalFdPreserved(t *testing.T) {
	tunFd, peerFd := makeDgramSocketPair(t)

	origFlagsBefore, err := unix.FcntlInt(uintptr(tunFd), unix.F_GETFL, 0)
	if err != nil {
		t.Fatalf("F_GETFL before failed: %v", err)
	}

	var hookCalls atomic.Int32
	pump, err := newTunPump(tunFd, tunPumpConfig{
		mtu:              DefaultMTU,
		inboundQueueSize: 16,
		metrics:          &MetricsCollector{},
		callbacks: tunPumpCallbacks{
			onDupClosed: func() {
				hookCalls.Add(1)
			},
		},
	})
	if err != nil {
		t.Fatalf("newTunPump failed: %v", err)
	}
	if pump.dupFd == tunFd {
		t.Fatalf("dupFd must be distinct from caller's original FD")
	}

	origFlagsAfterNew, err := unix.FcntlInt(uintptr(tunFd), unix.F_GETFL, 0)
	if err != nil {
		t.Fatalf("F_GETFL after newTunPump failed: %v", err)
	}
	if origFlagsBefore != origFlagsAfterNew {
		t.Fatalf("newTunPump mutated shared open-file-description flags: before=0x%x after=0x%x", origFlagsBefore, origFlagsAfterNew)
	}

	if err := pump.Start(); err != nil {
		t.Fatalf("pump.Start failed: %v", err)
	}

	// Concurrent idempotent Stop() must close dupFd strictly once.
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			pump.Stop()
		}()
	}
	wg.Wait()

	if pump.dupClosedCount.Load() != 1 || hookCalls.Load() != 1 {
		t.Fatalf("expected dupFd closed exactly once, got count=%d hook=%d", pump.dupClosedCount.Load(), hookCalls.Load())
	}

	// Original caller FD must still be open and usable for read/write.
	sentinel := []byte("orig-fd-alive")
	if _, err := unix.Write(peerFd, sentinel); err != nil {
		t.Fatalf("write to peerFd failed: %v", err)
	}
	buf := make([]byte, 32)
	n, err := unix.Read(tunFd, buf)
	if err != nil {
		t.Fatalf("original tunFd must remain readable after pump.Stop(), got err=%v", err)
	}
	if !bytes.Equal(buf[:n], sentinel) {
		t.Fatalf("unexpected sentinel from original tunFd: %q", string(buf[:n]))
	}
}

func TestTunPumpIPv4InboundOutboundAndIPv6DropAccounting(t *testing.T) {
	tunFd, peerFd := makeDgramSocketPair(t)
	metrics := &MetricsCollector{}

	receivedCh := make(chan []byte, 4)
	outboundCh := make(chan []byte, 4)
	releasedCh := make(chan struct{}, 1)
	var released atomic.Int32

	pump, err := newTunPump(tunFd, tunPumpConfig{
		mtu:              DefaultMTU,
		inboundQueueSize: 16,
		metrics:          metrics,
		callbacks: tunPumpCallbacks{
			onInboundIPv4: func(pkt []byte) {
				cp := append([]byte(nil), pkt...)
				receivedCh <- cp
			},
			readOutbound: func(ctx context.Context) ([]byte, func()) {
				select {
				case <-ctx.Done():
					return nil, nil
				case pkt := <-outboundCh:
					return pkt, func() {
						released.Add(1)
						select {
						case releasedCh <- struct{}{}:
						default:
						}
					}
				}
			},
		},
	})
	if err != nil {
		t.Fatalf("newTunPump failed: %v", err)
	}
	if err := pump.Start(); err != nil {
		t.Fatalf("pump.Start failed: %v", err)
	}
	defer pump.Stop()

	ipv4Pkt := makeIPv4Packet([4]byte{10, 89, 0, 2}, [4]byte{1, 1, 1, 1}, 17, []byte("hello-v4"))
	ipv6Pkt := makeIPv6Packet([]byte("hello-v6"))
	shortPkt := []byte{0x45, 0x00, 0x01}

	for _, pkt := range [][]byte{ipv6Pkt, shortPkt, ipv4Pkt} {
		if _, err := unix.Write(peerFd, pkt); err != nil {
			t.Fatalf("Write to peerFd failed: %v", err)
		}
	}

	select {
	case got := <-receivedCh:
		if !bytes.Equal(got, ipv4Pkt) {
			t.Fatalf("received IPv4 packet mismatch")
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("timed out waiting for inbound IPv4 packet")
	}

	// Outbound retrieval: enqueue IPv4 response packet and verify peer receives exact bytes.
	replyPkt := makeIPv4Packet([4]byte{1, 1, 1, 1}, [4]byte{10, 89, 0, 2}, 17, []byte("reply-v4"))
	outboundCh <- replyPkt

	readBuf := make([]byte, DefaultMTU)
	n, err := unix.Read(peerFd, readBuf)
	if err != nil {
		t.Fatalf("Read outbound packet from peerFd failed: %v", err)
	}
	if !bytes.Equal(readBuf[:n], replyPkt) {
		t.Fatalf("outbound IPv4 packet mismatch")
	}

	// Wait for writeLoop to finish post-write accounting and release the buffer
	// (defer release runs strictly after outbound counters are updated).
	select {
	case <-releasedCh:
	case <-time.After(2 * time.Second):
		t.Fatalf("timed out waiting for outbound buffer release")
	}

	// Stop before snapshotting to establish a happens-before barrier with worker exit.
	pump.Stop()

	snap := metrics.Snapshot()
	if snap.TunPacketsReceived != 3 || snap.Ipv4PacketsReceived != 1 || snap.Ipv6PacketsReceived != 1 {
		t.Fatalf("unexpected inbound counters: %+v", snap)
	}
	if snap.PacketsDropped != 2 {
		t.Fatalf("expected 2 drops (1 IPv6 + 1 truncated IPv4), got %d", snap.PacketsDropped)
	}
	if snap.PacketsWrittenToTun != 1 || pump.outboundCount.Load() != 1 || released.Load() != 1 {
		t.Fatalf("expected 1 outbound write and 1 release, got written=%d outbound=%d released=%d", snap.PacketsWrittenToTun, pump.outboundCount.Load(), released.Load())
	}
}

func TestTunPumpBoundedInboundQueueDropsExcess(t *testing.T) {
	tunFd, peerFd := makeDgramSocketPair(t)
	metrics := &MetricsCollector{}

	entered := make(chan struct{}, 1)
	release := make(chan struct{})

	pump, err := newTunPump(tunFd, tunPumpConfig{
		mtu:              DefaultMTU,
		inboundQueueSize: 2,
		metrics:          metrics,
		callbacks: tunPumpCallbacks{
			onInboundIPv4: func(_ []byte) {
				select {
				case entered <- struct{}{}:
				default:
				}
				<-release
			},
		},
	})
	if err != nil {
		t.Fatalf("newTunPump failed: %v", err)
	}
	if err := pump.Start(); err != nil {
		t.Fatalf("pump.Start failed: %v", err)
	}

	sample := makeIPv4Packet([4]byte{10, 89, 0, 2}, [4]byte{8, 8, 8, 8}, 17, []byte("q"))
	if _, err := unix.Write(peerFd, sample); err != nil {
		t.Fatalf("initial write failed: %v", err)
	}
	select {
	case <-entered:
	case <-time.After(2 * time.Second):
		t.Fatalf("injectLoop did not receive initial packet")
	}

	// Send 10 packets while injectLoop is blocked; queue capacity is 2 so excess MUST drop.
	for i := 0; i < 10; i++ {
		if _, err := unix.Write(peerFd, sample); err != nil {
			t.Fatalf("burst write %d failed: %v", i, err)
		}
	}

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if pump.queueDrops.Load() >= 8 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	close(release)
	pump.Stop()

	if pump.queueDrops.Load() < 8 {
		t.Fatalf("expected bounded queue drops >= 8, got %d", pump.queueDrops.Load())
	}
	if metrics.Snapshot().PacketsDropped < 8 {
		t.Fatalf("expected metrics.PacketsDropped >= 8, got %d", metrics.Snapshot().PacketsDropped)
	}
}

func TestTunPumpPanicContainmentAndRepeatedStartStop(t *testing.T) {
	tunFd, peerFd := makeDgramSocketPair(t)
	cb := &fakeCallback{}
	metrics := &MetricsCollector{}

	pump, err := newTunPump(tunFd, tunPumpConfig{
		mtu:              DefaultMTU,
		inboundQueueSize: 4,
		metrics:          metrics,
		callback:         cb,
		callbacks: tunPumpCallbacks{
			onInboundIPv4: func(_ []byte) {
				panic("inbound-boom")
			},
			onWakeClose: func() {
				panic("wake-boom")
			},
		},
	})
	if err != nil {
		t.Fatalf("newTunPump failed: %v", err)
	}
	if err := pump.Start(); err != nil {
		t.Fatalf("pump.Start failed: %v", err)
	}
	if _, err := unix.Write(peerFd, makeIPv4Packet([4]byte{10, 89, 0, 2}, [4]byte{1, 1, 1, 1}, 6, []byte("p"))); err != nil {
		t.Fatalf("write failed: %v", err)
	}

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if metrics.Snapshot().EngineErrors > 0 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	pump.Stop()
	pump.Stop() // idempotent

	if metrics.Snapshot().EngineErrors < 1 {
		t.Fatalf("expected recovered panic recorded in EngineErrors")
	}

	// Verify repeated Start/Stop cycles succeed cleanly without leaking the caller FD.
	for i := 0; i < 5; i++ {
		p, err := newTunPump(tunFd, tunPumpConfig{
			mtu:              DefaultMTU,
			inboundQueueSize: 4,
			metrics:          &MetricsCollector{},
		})
		if err != nil {
			t.Fatalf("cycle %d newTunPump failed: %v", i, err)
		}
		if err := p.Start(); err != nil {
			t.Fatalf("cycle %d Start failed: %v", i, err)
		}
		p.Stop()
		if p.dupClosedCount.Load() != 1 {
			t.Fatalf("cycle %d expected dupFd closed once", i)
		}
	}
}

func TestTunPumpOutboundBufferReleasedOnceOnEmptyAndError(t *testing.T) {
	tunFd, peerFd := makeDgramSocketPair(t)
	metrics := &MetricsCollector{}

	type outboundItem struct {
		data    []byte
		release func()
	}
	outboundCh := make(chan outboundItem, 4)

	var emptyReleased, errReleased, nilDataReleased atomic.Int32
	emptyDone := make(chan struct{}, 1)
	errDone := make(chan struct{}, 1)

	pump, err := newTunPump(tunFd, tunPumpConfig{
		mtu:              DefaultMTU,
		inboundQueueSize: 4,
		metrics:          metrics,
		callbacks: tunPumpCallbacks{
			readOutbound: func(ctx context.Context) ([]byte, func()) {
				select {
				case <-ctx.Done():
					return nil, func() { nilDataReleased.Add(1) }
				case item := <-outboundCh:
					return item.data, item.release
				}
			},
		},
	})
	if err != nil {
		t.Fatalf("newTunPump failed: %v", err)
	}
	if err := pump.Start(); err != nil {
		t.Fatalf("pump.Start failed: %v", err)
	}
	defer pump.Stop()

	// 1. Non-nil empty slice: released exactly once, never written or counted.
	outboundCh <- outboundItem{
		data: []byte{},
		release: func() {
			emptyReleased.Add(1)
			emptyDone <- struct{}{}
		},
	}
	select {
	case <-emptyDone:
	case <-time.After(2 * time.Second):
		t.Fatalf("timed out waiting for empty-slice buffer release")
	}

	// 2. Write error on closed peer socket: released exactly once, never counted.
	_ = unix.Close(peerFd)
	outboundCh <- outboundItem{
		data: makeIPv4Packet([4]byte{1, 1, 1, 1}, [4]byte{10, 89, 0, 2}, 17, []byte("err-v4")),
		release: func() {
			errReleased.Add(1)
			errDone <- struct{}{}
		},
	}
	select {
	case <-errDone:
	case <-time.After(2 * time.Second):
		t.Fatalf("timed out waiting for error-path buffer release")
	}

	pump.Stop()

	snap := metrics.Snapshot()
	if snap.PacketsWrittenToTun != 0 || pump.outboundCount.Load() != 0 {
		t.Fatalf("expected 0 written packets on empty/error paths, got written=%d outbound=%d", snap.PacketsWrittenToTun, pump.outboundCount.Load())
	}
	if emptyReleased.Load() != 1 || errReleased.Load() != 1 {
		t.Fatalf("expected each buffer released exactly once, got empty=%d err=%d", emptyReleased.Load(), errReleased.Load())
	}
	if nilDataReleased.Load() > 1 {
		t.Fatalf("expected nil-data shutdown release <= 1, got %d", nilDataReleased.Load())
	}
}

func fillSocketSendBuffer(t *testing.T, tunFd, peerFd int) {
	t.Helper()
	_ = unix.SetsockoptInt(tunFd, unix.SOL_SOCKET, unix.SO_SNDBUF, 4096)
	_ = unix.SetsockoptInt(peerFd, unix.SOL_SOCKET, unix.SO_RCVBUF, 4096)
	filler := makeIPv4Packet([4]byte{10, 89, 0, 1}, [4]byte{10, 89, 0, 2}, 17, make([]byte, 1200))
	for i := 0; i < 4096; i++ {
		err := unix.Send(tunFd, filler, unix.MSG_DONTWAIT)
		if err != nil {
			if errors.Is(err, unix.EAGAIN) || errors.Is(err, unix.EWOULDBLOCK) {
				return
			}
			t.Fatalf("unexpected error while filling socket buffer on iter %d: %v", i, err)
		}
	}
	t.Fatalf("failed to fill socket send buffer within 4096 datagrams")
}

// Test A (Phase B3.1.1): Blocked outbound write + concurrent Stop.
// Uses MSG_DONTWAIT strictly per-syscall to fill the socketpair without ever mutating
// the shared O_NONBLOCK flag, ensuring writeFullWithWake blocks on unix.Poll(POLLOUT).
func TestTunPumpBlockedOutboundWriteAndConcurrentStop(t *testing.T) {
	goroutinesBefore := runtime.NumGoroutine()

	for cycle := 0; cycle < 5; cycle++ {
		tunFd, peerFd := makeDgramSocketPair(t)
		origFlagsBefore, err := unix.FcntlInt(uintptr(tunFd), unix.F_GETFL, 0)
		if err != nil {
			t.Fatalf("cycle %d F_GETFL before failed: %v", cycle, err)
		}

		fillSocketSendBuffer(t, tunFd, peerFd)

		origFlagsAfterFill, err := unix.FcntlInt(uintptr(tunFd), unix.F_GETFL, 0)
		if err != nil {
			t.Fatalf("cycle %d F_GETFL after fill failed: %v", cycle, err)
		}
		if origFlagsAfterFill != origFlagsBefore {
			t.Fatalf("cycle %d filler mutated O_NONBLOCK: before=0x%x after=0x%x", cycle, origFlagsBefore, origFlagsAfterFill)
		}

		metrics := &MetricsCollector{}
		blockedPkt := makeIPv4Packet([4]byte{1, 1, 1, 1}, [4]byte{10, 89, 0, 2}, 17, make([]byte, 1200))

		dispatched := make(chan struct{})
		var dispatchOnce sync.Once
		var sentOnce atomic.Bool
		var released atomic.Int32

		pump, err := newTunPump(tunFd, tunPumpConfig{
			mtu:              DefaultMTU,
			inboundQueueSize: 4,
			metrics:          metrics,
			callbacks: tunPumpCallbacks{
				readOutbound: func(ctx context.Context) ([]byte, func()) {
					if sentOnce.CompareAndSwap(false, true) {
						dispatchOnce.Do(func() { close(dispatched) })
						return blockedPkt, func() { released.Add(1) }
					}
					<-ctx.Done()
					return nil, nil
				},
			},
		})
		if err != nil {
			t.Fatalf("cycle %d newTunPump failed: %v", cycle, err)
		}
		if err := pump.Start(); err != nil {
			t.Fatalf("cycle %d pump.Start failed: %v", cycle, err)
		}

		// Wait deterministically until writeLoop has accepted blockedPkt.
		select {
		case <-dispatched:
		case <-time.After(2 * time.Second):
			pump.Stop()
			t.Fatalf("cycle %d timed out waiting for outbound packet dispatch", cycle)
		}

		stopDone := make(chan struct{})
		go func() {
			defer close(stopDone)
			pump.Stop()
		}()

		select {
		case <-stopDone:
		case <-time.After(2 * time.Second):
			t.Fatalf("cycle %d Stop() deadlocked while outbound write was blocked", cycle)
		}

		if released.Load() != 1 {
			t.Fatalf("cycle %d expected blocked packet released strictly once, got %d", cycle, released.Load())
		}
		snap := metrics.Snapshot()
		if snap.PacketsWrittenToTun != 0 || pump.outboundCount.Load() != 0 {
			t.Fatalf("cycle %d blocked packet must not count as written: written=%d outbound=%d", cycle, snap.PacketsWrittenToTun, pump.outboundCount.Load())
		}
		if pump.activeWorkers.Load() != 0 {
			t.Fatalf("cycle %d expected 0 active workers after Stop, got %d", cycle, pump.activeWorkers.Load())
		}
		if pump.dupClosedCount.Load() != 1 {
			t.Fatalf("cycle %d expected dupFd closed once, got %d", cycle, pump.dupClosedCount.Load())
		}
		origFlagsAfterStop, err := unix.FcntlInt(uintptr(tunFd), unix.F_GETFL, 0)
		if err != nil {
			t.Fatalf("cycle %d original tunFd closed or invalid after Stop: %v", cycle, err)
		}
		if origFlagsAfterStop != origFlagsBefore {
			t.Fatalf("cycle %d Stop mutated shared O_NONBLOCK: before=0x%x after=0x%x", cycle, origFlagsBefore, origFlagsAfterStop)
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
