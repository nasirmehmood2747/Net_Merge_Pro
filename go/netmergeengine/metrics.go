package netmergeengine

import (
	"encoding/json"
	"sort"
	"sync"
	"sync/atomic"
)

// MetricsCollector holds honest, zero-initialized counters incremented only by real engine events.
// In Phase A (no live packet forwarding), all traffic counters remain strictly zero.
type MetricsCollector struct {
	isRunning            atomic.Bool
	forwardingEnabled    atomic.Bool
	tunPacketsReceived   atomic.Int64
	ipv4PacketsReceived  atomic.Int64
	ipv6PacketsReceived  atomic.Int64
	tcpPacketsReceived   atomic.Int64
	udpPacketsReceived   atomic.Int64
	upstreamEstablished  atomic.Int64
	upstreamResponses    atomic.Int64
	packetsWrittenToTun  atomic.Int64
	packetsDropped       atomic.Int64
	activeTcp            atomic.Int64
	activeUdp            atomic.Int64
	dnsQueriesSent       atomic.Int64
	dnsResponsesReceived atomic.Int64
	dnsTimeouts          atomic.Int64
	dnsReceiveErrors     atomic.Int64
	bytesReceived        atomic.Int64
	bytesTransmitted     atomic.Int64
	protectFailures      atomic.Int64
	bindFailures         atomic.Int64
	engineErrors         atomic.Int64

	lastErrMu sync.RWMutex
	lastError string
}

// Reset zeroes every counter prior to a fresh engine start.
func (m *MetricsCollector) Reset(forwardingImplemented bool) {
	m.isRunning.Store(false)
	m.forwardingEnabled.Store(forwardingImplemented)
	m.tunPacketsReceived.Store(0)
	m.ipv4PacketsReceived.Store(0)
	m.ipv6PacketsReceived.Store(0)
	m.tcpPacketsReceived.Store(0)
	m.udpPacketsReceived.Store(0)
	m.upstreamEstablished.Store(0)
	m.upstreamResponses.Store(0)
	m.packetsWrittenToTun.Store(0)
	m.packetsDropped.Store(0)
	m.activeTcp.Store(0)
	m.activeUdp.Store(0)
	m.dnsQueriesSent.Store(0)
	m.dnsResponsesReceived.Store(0)
	m.dnsTimeouts.Store(0)
	m.dnsReceiveErrors.Store(0)
	m.bytesReceived.Store(0)
	m.bytesTransmitted.Store(0)
	m.protectFailures.Store(0)
	m.bindFailures.Store(0)
	m.engineErrors.Store(0)
	m.SetLastError("")
}

func (m *MetricsCollector) SetRunning(running bool) {
	m.isRunning.Store(running)
}

func (m *MetricsCollector) SetActiveCounts(tcpCount, udpCount int) {
	m.activeTcp.Store(int64(tcpCount))
	m.activeUdp.Store(int64(udpCount))
}

func (m *MetricsCollector) RecordProtectFailure() {
	m.protectFailures.Add(1)
}

func (m *MetricsCollector) RecordBindFailure() {
	m.bindFailures.Add(1)
}

func (m *MetricsCollector) RecordEngineError(msg string) {
	m.engineErrors.Add(1)
	m.SetLastError(msg)
}

func (m *MetricsCollector) SetLastError(msg string) {
	m.lastErrMu.Lock()
	m.lastError = msg
	m.lastErrMu.Unlock()
}

// Snapshot returns an immutable point-in-time view of all counters.
func (m *MetricsCollector) Snapshot() MetricsSnapshot {
	m.lastErrMu.RLock()
	lastErr := m.lastError
	m.lastErrMu.RUnlock()

	return MetricsSnapshot{
		IsRunning:                      m.isRunning.Load(),
		ForwardingImplemented:          m.forwardingEnabled.Load(),
		TunPacketsReceived:             m.tunPacketsReceived.Load(),
		Ipv4PacketsReceived:            m.ipv4PacketsReceived.Load(),
		Ipv6PacketsReceived:            m.ipv6PacketsReceived.Load(),
		TcpPacketsReceived:             m.tcpPacketsReceived.Load(),
		UdpPacketsReceived:             m.udpPacketsReceived.Load(),
		UpstreamConnectionsEstablished: m.upstreamEstablished.Load(),
		UpstreamResponsesReceived:      m.upstreamResponses.Load(),
		PacketsWrittenToTun:            m.packetsWrittenToTun.Load(),
		PacketsDropped:                 m.packetsDropped.Load(),
		ActiveTcpConnections:           int(m.activeTcp.Load()),
		ActiveUdpSessions:              int(m.activeUdp.Load()),
		DnsQueriesSent:                 m.dnsQueriesSent.Load(),
		DnsResponsesReceived:           m.dnsResponsesReceived.Load(),
		DnsTimeouts:                    m.dnsTimeouts.Load(),
		DnsReceiveErrors:               m.dnsReceiveErrors.Load(),
		BytesReceived:                  m.bytesReceived.Load(),
		BytesTransmitted:               m.bytesTransmitted.Load(),
		ProtectFailures:                m.protectFailures.Load(),
		BindFailures:                   m.bindFailures.Load(),
		EngineErrors:                   m.engineErrors.Load(),
		LastError:                      lastErr,
	}
}

// SnapshotJSON encodes Snapshot to JSON for cross-boundary polling.
func (m *MetricsCollector) SnapshotJSON() string {
	data, err := json.Marshal(m.Snapshot())
	if err != nil {
		return `{"isRunning":false,"engineErrors":1,"lastError":"metrics marshal failed"}`
	}
	return string(data)
}

type trackedSession struct {
	info    ActiveConnectionInfo
	closeFn func()
}

// SessionRegistry manages active TCP/UDP sessions for targeted close and network-loss teardown.
// closeFn is always invoked outside the registry mutex to prevent lock-order deadlocks.
type SessionRegistry struct {
	mu       sync.RWMutex
	sessions map[string]trackedSession
}

func newSessionRegistry() *SessionRegistry {
	return &SessionRegistry{
		sessions: make(map[string]trackedSession),
	}
}

func (r *SessionRegistry) Register(info ActiveConnectionInfo, closeFn func()) {
	r.mu.Lock()
	r.sessions[info.SessionId] = trackedSession{info: info, closeFn: closeFn}
	r.mu.Unlock()
}

func (r *SessionRegistry) Unregister(sessionId string) {
	r.mu.Lock()
	delete(r.sessions, sessionId)
	r.mu.Unlock()
}

func safeClose(fn func()) {
	if fn == nil {
		return
	}
	defer func() {
		_ = recover()
	}()
	fn()
}

func (r *SessionRegistry) CloseById(sessionId string) bool {
	r.mu.Lock()
	entry, ok := r.sessions[sessionId]
	if ok {
		delete(r.sessions, sessionId)
	}
	r.mu.Unlock()
	if !ok {
		return false
	}
	safeClose(entry.closeFn)
	return true
}

func (r *SessionRegistry) CloseByNetwork(networkId string) int {
	var toClose []func()
	r.mu.Lock()
	for id, entry := range r.sessions {
		if entry.info.NetworkId == networkId {
			delete(r.sessions, id)
			if entry.closeFn != nil {
				toClose = append(toClose, entry.closeFn)
			}
		}
	}
	r.mu.Unlock()
	for _, fn := range toClose {
		safeClose(fn)
	}
	return len(toClose)
}

func (r *SessionRegistry) CloseAll() int {
	var toClose []func()
	r.mu.Lock()
	for id, entry := range r.sessions {
		delete(r.sessions, id)
		if entry.closeFn != nil {
			toClose = append(toClose, entry.closeFn)
		}
	}
	r.mu.Unlock()
	for _, fn := range toClose {
		safeClose(fn)
	}
	return len(toClose)
}

// TCPCount returns the number of active TCP and DNS/TCP sessions.
func (r *SessionRegistry) TCPCount() int {
	tcpCount, _ := r.counts()
	return tcpCount
}

// UDPCount returns the number of active UDP and DNS/UDP sessions.
func (r *SessionRegistry) UDPCount() int {
	_, udpCount := r.counts()
	return udpCount
}

// counts returns active TCP and UDP session counts atomically under a single read lock.
// Unexported because gobind forbids returning two non-error values.
func (r *SessionRegistry) counts() (tcpCount int, udpCount int) {
	r.mu.RLock()
	for _, entry := range r.sessions {
		if entry.info.Protocol == "TCP" || entry.info.Protocol == "DNS/TCP" {
			tcpCount++
		} else {
			udpCount++
		}
	}
	r.mu.RUnlock()
	return tcpCount, udpCount
}

func (r *SessionRegistry) Snapshot() []ActiveConnectionInfo {
	r.mu.RLock()
	out := make([]ActiveConnectionInfo, 0, len(r.sessions))
	for _, entry := range r.sessions {
		out = append(out, entry.info)
	}
	r.mu.RUnlock()
	sort.Slice(out, func(i, j int) bool {
		return out[i].StartedAtEpochMs > out[j].StartedAtEpochMs
	})
	return out
}

func (r *SessionRegistry) SnapshotJSON() string {
	data, err := json.Marshal(r.Snapshot())
	if err != nil {
		return "[]"
	}
	return string(data)
}
