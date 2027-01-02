package netmergeengine

import (
	"encoding/binary"
	"net"
	"strings"
	"sync"
	"time"
)

const (
	dnsPort              = 53
	dnsHeaderSize        = 12
	defaultDnsTimeout    = 5 * time.Second
	defaultDnsMaxRetries = 1
	maxPendingDnsQueries = 64
	maxDnsPacketSize     = 4096
)

func isDnsPort(port int) bool {
	return port == dnsPort
}

func isValidIPv4(ipStr string) bool {
	trimmed := strings.TrimSpace(ipStr)
	if trimmed == "" {
		return false
	}
	ip := net.ParseIP(trimmed)
	return ip != nil && ip.To4() != nil
}

// parseDnsMessageHeader validates the fixed 12-byte DNS header without inspecting
// or logging queried domain names (preserving privacy invariants).
func parseDnsMessageHeader(pkt []byte) (txID uint16, isResponse bool, ok bool) {
	if len(pkt) < dnsHeaderSize || len(pkt) > maxDnsPacketSize {
		return 0, false, false
	}
	txID = binary.BigEndian.Uint16(pkt[0:2])
	isResponse = (pkt[2] & 0x80) != 0
	return txID, isResponse, true
}

// resolveDnsTargetIp selects the upstream IPv4 DNS target in priority order:
//  1. Explicit EffectiveDstIp returned by HostCallback.AllocateFlow / ReallocateExcluding.
//  2. First valid IPv4 DNS server registered for networkId in PolicyStore.
//  3. Original packet destination IP (if valid IPv4).
//
// Returns "" if no valid IPv4 DNS target exists (fail-closed; never fabricate responses).
func resolveDnsTargetIp(decision FlowDecision, policy *PolicyStore, fallbackDstIp string) string {
	if isValidIPv4(decision.EffectiveDstIp) {
		return strings.TrimSpace(decision.EffectiveDstIp)
	}
	if policy != nil {
		for _, srv := range policy.ipv4DnsServersForNetwork(decision.NetworkId) {
			if isValidIPv4(srv) {
				return strings.TrimSpace(srv)
			}
		}
	}
	if isValidIPv4(fallbackDstIp) {
		return strings.TrimSpace(fallbackDstIp)
	}
	return ""
}

type pendingDnsQuery struct {
	expiresAt time.Time
}

// dnsTracker tracks bounded concurrent outstanding DNS transaction IDs for a single
// UDP DNS session so responses with wrong, duplicate, or expired transaction IDs
// are rejected and never returned to the wrong client.
type dnsTracker struct {
	mu          sync.Mutex
	maxPending  int
	pending     map[uint16]pendingDnsQuery
	closed      bool
}

func newDnsTracker(maxPending int) *dnsTracker {
	if maxPending <= 0 {
		maxPending = maxPendingDnsQueries
	}
	return &dnsTracker{
		maxPending: maxPending,
		pending:    make(map[uint16]pendingDnsQuery),
	}
}

// Register records an outbound DNS query transaction ID.
// Returns false if the tracker is closed or saturated (caller must drop rather than grow unboundedly).
func (t *dnsTracker) Register(txID uint16, now time.Time, timeout time.Duration) bool {
	if timeout <= 0 {
		timeout = defaultDnsTimeout
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.closed {
		return false
	}
	if _, exists := t.pending[txID]; !exists && len(t.pending) >= t.maxPending {
		return false
	}
	t.pending[txID] = pendingDnsQuery{
		expiresAt: now.Add(timeout),
	}
	return true
}

// MatchResponse verifies pkt is a valid DNS response whose transaction ID is currently
// pending in this session, removing it atomically so duplicate responses are rejected.
func (t *dnsTracker) MatchResponse(pkt []byte, now time.Time) (txID uint16, matched bool) {
	txID, isResp, ok := parseDnsMessageHeader(pkt)
	if !ok || !isResp {
		return 0, false
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.closed {
		return txID, false
	}
	entry, exists := t.pending[txID]
	if !exists {
		return txID, false
	}
	delete(t.pending, txID)
	if !entry.expiresAt.After(now) {
		return txID, false
	}
	return txID, true
}

// Expire removes all pending queries whose deadline has elapsed and returns the expired count.
func (t *dnsTracker) Expire(now time.Time) int {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.closed || len(t.pending) == 0 {
		return 0
	}
	expired := 0
	for txID, entry := range t.pending {
		if !entry.expiresAt.After(now) {
			delete(t.pending, txID)
			expired++
		}
	}
	return expired
}

// EarliestExpiry returns the soonest expiration time among pending queries.
func (t *dnsTracker) EarliestExpiry() (time.Time, bool) {
	t.mu.Lock()
	defer t.mu.Unlock()
	var earliest time.Time
	found := false
	for _, entry := range t.pending {
		if !found || entry.expiresAt.Before(earliest) {
			earliest = entry.expiresAt
			found = true
		}
	}
	return earliest, found
}

// PendingCount returns the current number of outstanding queries.
func (t *dnsTracker) PendingCount() int {
	t.mu.Lock()
	defer t.mu.Unlock()
	return len(t.pending)
}

// Remove deletes a pending transaction ID (for example after an outbound send error).
func (t *dnsTracker) Remove(txID uint16) {
	t.mu.Lock()
	delete(t.pending, txID)
	t.mu.Unlock()
}

// Close clears all pending queries and blocks subsequent registrations.
func (t *dnsTracker) Close() {
	t.mu.Lock()
	t.closed = true
	clear(t.pending)
	t.mu.Unlock()
}
