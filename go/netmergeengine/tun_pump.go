//go:build unix

package netmergeengine

import (
	"context"
	"errors"
	"fmt"
	"io"
	"sync"
	"sync/atomic"

	"golang.org/x/sys/unix"
)

const (
	defaultPacketQueueSize = 256
	tunReadHeadroom        = 64
	ipv4MinHeaderSize      = 20
)

var (
	errTunPumpStopped = errors.New("tun pump is already stopped")
	errTunPumpRunning = errors.New("tun pump is already running")
)

type tunPumpCallbacks struct {
	// onInboundIPv4 is invoked from injectLoop for each validated IPv4 packet dequeued
	// from the bounded inbound queue. Implementations must not retain the slice after return.
	onInboundIPv4 func(pkt []byte)

	// readOutbound blocks until either an outbound IPv4 packet is available or ctx is canceled.
	// Returning (nil, nil) signals EOF/shutdown. If a non-nil release func is returned, it is
	// invoked exactly once after the packet bytes are written or discarded.
	readOutbound func(ctx context.Context) (pkt []byte, release func())

	// onWakeClose is invoked during Stop() after canceling ctx and closing the wakeup pipe
	// so any blocking readOutbound implementation unblocks immediately.
	onWakeClose func()

	// Optional hook invoked once right before closing the duplicated FD (test observability).
	onDupClosed func()
}

type tunPumpConfig struct {
	mtu              int
	inboundQueueSize int
	callbacks        tunPumpCallbacks
	metrics          *MetricsCollector
	callback         HostCallback
}

// tunPump manages a duplicated copy of an Android/POSIX TUN file descriptor without mutating
// open-file-description flags (such as O_NONBLOCK) shared with the caller's original FD.
//
// Shutdown order guarantees zero FD-reuse races and zero goroutine leaks:
//  1. Cancel context and close wakeWriteFd (interrupts unix.Poll in both readLoop and writeLoop).
//  2. Invoke onWakeClose (closes channel.Endpoint so readOutbound returns immediately).
//  3. Wait for readLoop, injectLoop, and writeLoop via sync.WaitGroup.
//  4. Drain any remaining bounded queue entries.
//  5. Close dupFd and wakeReadFd exactly once via sync.Once.
type tunPump struct {
	dupFd       int
	wakeReadFd  int
	wakeWriteFd int
	mtu         int
	maxReadSize int
	inboundCh   chan []byte
	cb          tunPumpCallbacks
	metrics     *MetricsCollector
	hostCb      HostCallback

	ctx    context.Context
	cancel context.CancelFunc

	mu       sync.Mutex
	started  bool
	stopped  bool
	stopOnce sync.Once
	wg       sync.WaitGroup

	closeWakeWriteOnce sync.Once
	closeFdsOnce       sync.Once

	dupClosedCount atomic.Int32
	activeWorkers  atomic.Int32
	queueDrops     atomic.Int64
	ipv6Drops      atomic.Int64
	invalidDrops   atomic.Int64
	inboundCount   atomic.Int64
	outboundCount  atomic.Int64
}

// newTunPump duplicates origFd exactly once, enables FD_CLOEXEC (per-FD, never mutating shared
// open-file-description flags), and creates a non-blocking CLOEXEC wakeup pipe.
func newTunPump(origFd int, cfg tunPumpConfig) (*tunPump, error) {
	if origFd < 0 {
		return nil, ErrInvalidTunFd
	}
	if cfg.mtu < MinMTU || cfg.mtu > MaxMTU {
		return nil, ErrInvalidMtu
	}
	qSize := cfg.inboundQueueSize
	if qSize <= 0 {
		qSize = defaultPacketQueueSize
	}

	dupFd, err := unix.Dup(origFd)
	if err != nil {
		return nil, fmt.Errorf("dup TUN fd %d failed: %w", origFd, err)
	}
	// FD_CLOEXEC is strictly per-descriptor; do NOT call SetNonblock on dupFd because
	// O_NONBLOCK is shared on the underlying open file description with Kotlin's original FD.
	unix.CloseOnExec(dupFd)

	var wakeFds [2]int
	if err := unix.Pipe2(wakeFds[:], unix.O_CLOEXEC|unix.O_NONBLOCK); err != nil {
		_ = unix.Close(dupFd)
		return nil, fmt.Errorf("create shutdown wakeup pipe failed: %w", err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	return &tunPump{
		dupFd:       dupFd,
		wakeReadFd:  wakeFds[0],
		wakeWriteFd: wakeFds[1],
		mtu:         cfg.mtu,
		maxReadSize: cfg.mtu + tunReadHeadroom,
		inboundCh:   make(chan []byte, qSize),
		cb:          cfg.callbacks,
		metrics:     cfg.metrics,
		hostCb:      cfg.callback,
		ctx:         ctx,
		cancel:      cancel,
	}, nil
}

func (p *tunPump) Start() error {
	p.mu.Lock()
	if p.stopped {
		p.mu.Unlock()
		return errTunPumpStopped
	}
	if p.started {
		p.mu.Unlock()
		return errTunPumpRunning
	}
	p.started = true
	p.activeWorkers.Add(3)
	p.wg.Add(3)
	p.mu.Unlock()

	go p.runReadLoop()
	go p.runInjectLoop()
	go p.runWriteLoop()
	return nil
}

// Stop is idempotent and safe to call concurrently, before Start(), or after Start().
// It never closes the caller's original FD.
func (p *tunPump) Stop() {
	p.stopOnce.Do(func() {
		p.mu.Lock()
		p.stopped = true
		wasStarted := p.started
		p.mu.Unlock()

		p.cancel()
		p.closeWakeWrite()
		if p.cb.onWakeClose != nil {
			safeRunHook(p.cb.onWakeClose)
		}
		if wasStarted {
			p.wg.Wait()
		}
		p.drainInboundQueue()
		p.closeOwnedFds()
	})
}

func (p *tunPump) closeWakeWrite() {
	p.closeWakeWriteOnce.Do(func() {
		_ = unix.Close(p.wakeWriteFd)
	})
}

func (p *tunPump) closeOwnedFds() {
	p.closeFdsOnce.Do(func() {
		_ = unix.Close(p.wakeReadFd)
		p.closeWakeWrite()
		_ = unix.Close(p.dupFd)
		p.dupClosedCount.Add(1)
		if p.cb.onDupClosed != nil {
			safeRunHook(p.cb.onDupClosed)
		}
	})
}

func (p *tunPump) drainInboundQueue() {
	for {
		select {
		case <-p.inboundCh:
		default:
			return
		}
	}
}

func (p *tunPump) isStopped() bool {
	return p.ctx.Err() != nil
}

func (p *tunPump) recoverWorker(name string) {
	if r := recover(); r != nil {
		msg := fmt.Sprintf("tunPump %s panic recovered: %v", name, r)
		if p.metrics != nil {
			p.metrics.RecordEngineError(msg)
		}
		safeLog(p.hostCb, "E", msg)
	}
}

func (p *tunPump) runReadLoop() {
	defer p.wg.Done()
	defer p.activeWorkers.Add(-1)
	defer p.recoverWorker("readLoop")

	buf := make([]byte, p.maxReadSize)
	pollFds := []unix.PollFd{
		{Fd: int32(p.dupFd), Events: unix.POLLIN},
		{Fd: int32(p.wakeReadFd), Events: unix.POLLIN},
	}

	for !p.isStopped() {
		pollFds[0].Revents = 0
		pollFds[1].Revents = 0

		_, err := unix.Poll(pollFds, -1)
		if err != nil {
			if errors.Is(err, unix.EINTR) {
				continue
			}
			if !p.isStopped() {
				p.recordError(fmt.Sprintf("tunPump poll read error: %v", err))
			}
			return
		}

		if pollFds[1].Revents != 0 || p.isStopped() {
			return
		}

		revents := pollFds[0].Revents
		if revents&unix.POLLIN == 0 {
			if revents&(unix.POLLHUP|unix.POLLERR|unix.POLLNVAL) != 0 {
				return
			}
			continue
		}

		n, readErr := unix.Read(p.dupFd, buf)
		if readErr != nil {
			if errors.Is(readErr, unix.EINTR) || errors.Is(readErr, unix.EAGAIN) || errors.Is(readErr, unix.EWOULDBLOCK) {
				continue
			}
			if !p.isStopped() {
				p.recordError(fmt.Sprintf("tunPump read error: %v", readErr))
			}
			return
		}
		if n == 0 {
			return
		}
		p.handleInboundPacket(buf[:n])
	}
}

func (p *tunPump) handleInboundPacket(raw []byte) {
	if p.metrics != nil {
		p.metrics.tunPacketsReceived.Add(1)
	}
	if len(raw) == 0 {
		p.invalidDrops.Add(1)
		if p.metrics != nil {
			p.metrics.packetsDropped.Add(1)
		}
		return
	}

	version := raw[0] >> 4
	switch version {
	case 4:
		if len(raw) < ipv4MinHeaderSize {
			p.invalidDrops.Add(1)
			if p.metrics != nil {
				p.metrics.packetsDropped.Add(1)
			}
			return
		}
		if p.metrics != nil {
			p.metrics.ipv4PacketsReceived.Add(1)
			switch raw[9] {
			case 6:
				p.metrics.tcpPacketsReceived.Add(1)
			case 17:
				p.metrics.udpPacketsReceived.Add(1)
			}
		}
		pktCopy := make([]byte, len(raw))
		copy(pktCopy, raw)
		select {
		case p.inboundCh <- pktCopy:
		default:
			// Bounded queue full: drop explicitly rather than growing memory unboundedly.
			p.queueDrops.Add(1)
			if p.metrics != nil {
				p.metrics.packetsDropped.Add(1)
			}
		}
	case 6:
		// Phase B3.1 is strictly IPv4-only; count and drop IPv6 packets honestly.
		p.ipv6Drops.Add(1)
		if p.metrics != nil {
			p.metrics.ipv6PacketsReceived.Add(1)
			p.metrics.packetsDropped.Add(1)
		}
	default:
		p.invalidDrops.Add(1)
		if p.metrics != nil {
			p.metrics.packetsDropped.Add(1)
		}
	}
}

func (p *tunPump) runInjectLoop() {
	defer p.wg.Done()
	defer p.activeWorkers.Add(-1)
	defer p.recoverWorker("injectLoop")

	for {
		select {
		case <-p.ctx.Done():
			return
		case pkt := <-p.inboundCh:
			if p.isStopped() {
				return
			}
			p.inboundCount.Add(1)
			if p.cb.onInboundIPv4 != nil {
				p.cb.onInboundIPv4(pkt)
			}
		}
	}
}

func (p *tunPump) runWriteLoop() {
	defer p.wg.Done()
	defer p.activeWorkers.Add(-1)
	defer p.recoverWorker("writeLoop")

	if p.cb.readOutbound == nil {
		<-p.ctx.Done()
		return
	}

	pollFds := []unix.PollFd{
		{Fd: int32(p.dupFd), Events: unix.POLLOUT},
		{Fd: int32(p.wakeReadFd), Events: unix.POLLIN},
	}

	for !p.isStopped() {
		data, release := p.cb.readOutbound(p.ctx)
		if data == nil {
			if release != nil {
				release()
			}
			return
		}
		err := p.writeOneOutbound(pollFds, data, release)
		if err != nil {
			if !p.isStopped() && !errors.Is(err, errTunPumpStopped) {
				p.recordError(fmt.Sprintf("tunPump write error: %v", err))
			}
			return
		}
	}
}

// writeOneOutbound writes one outbound packet, updates outbound counters on success,
// and guarantees release is called exactly once (on success, zero-length skip, error,
// shutdown, or panic) strictly after counters are updated.
func (p *tunPump) writeOneOutbound(pollFds []unix.PollFd, data []byte, release func()) error {
	if release != nil {
		defer release()
	}
	if len(data) == 0 {
		return nil
	}
	if err := p.writeFullWithWake(pollFds, data); err != nil {
		return err
	}
	p.outboundCount.Add(1)
	if p.metrics != nil {
		p.metrics.packetsWrittenToTun.Add(1)
	}
	return nil
}

func (p *tunPump) writeFullWithWake(pollFds []unix.PollFd, data []byte) error {
	remaining := data
	for len(remaining) > 0 {
		if p.isStopped() {
			return errTunPumpStopped
		}
		pollFds[0].Revents = 0
		pollFds[1].Revents = 0

		_, err := unix.Poll(pollFds, -1)
		if err != nil {
			if errors.Is(err, unix.EINTR) {
				continue
			}
			return err
		}
		if pollFds[1].Revents != 0 || p.isStopped() {
			return errTunPumpStopped
		}
		revents := pollFds[0].Revents
		if revents&(unix.POLLERR|unix.POLLHUP|unix.POLLNVAL) != 0 && revents&unix.POLLOUT == 0 {
			return io.ErrClosedPipe
		}
		if revents&unix.POLLOUT == 0 {
			continue
		}

		n, writeErr := unix.Write(p.dupFd, remaining)
		if writeErr != nil {
			if errors.Is(writeErr, unix.EINTR) || errors.Is(writeErr, unix.EAGAIN) || errors.Is(writeErr, unix.EWOULDBLOCK) {
				continue
			}
			return writeErr
		}
		if n == 0 {
			return io.ErrShortWrite
		}
		remaining = remaining[n:]
	}
	return nil
}

func (p *tunPump) recordError(msg string) {
	if p.metrics != nil {
		p.metrics.RecordEngineError(msg)
	}
	safeLog(p.hostCb, "E", msg)
}

func safeRunHook(fn func()) {
	defer func() {
		_ = recover()
	}()
	fn()
}
