//go:build unix

package netmergeengine

import (
	"context"
	"encoding/binary"
	"errors"
	"net"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func buildDnsMessage(txID uint16, isResponse bool, qname []byte) []byte {
	msg := make([]byte, dnsHeaderSize+len(qname))
	binary.BigEndian.PutUint16(msg[0:2], txID)
	if isResponse {
		msg[2] = 0x81
		msg[3] = 0x80
	} else {
		msg[2] = 0x01
		msg[3] = 0x00
	}
	binary.BigEndian.PutUint16(msg[4:6], 1) // QDCOUNT=1
	copy(msg[dnsHeaderSize:], qname)
	return msg
}

type mockForwardCallback struct {
	mu             sync.Mutex
	allocateFn     func(isTcp, isDns bool, srcIp string, srcPort int, dstIp string, dstPort int) (*FlowDecision, error)
	reallocateFn   func(isTcp, isDns bool, dstIp string, dstPort int, excludedCsv string) (*FlowDecision, error)
	protectBindFn  func(fd int, networkId string, isTcp bool) int
	established    []string
	closed         []flowClosedEvent
	failed         []flowFailedEvent
	dnsEvents      []dnsEventRecord
	logs           []string
	bindCallCount  atomic.Int32
	allocCallCount atomic.Int32
	reallocCalls   atomic.Int32
}

type flowClosedEvent struct {
	sessionId string
	networkId string
	result    string
	reason    string
	sent      int64
	recv      int64
}

type flowFailedEvent struct {
	networkId string
	stage     string
	reason    string
}

type dnsEventRecord struct {
	networkId string
	eventType string
}

func (m *mockForwardCallback) AllocateFlow(isTcp bool, isDns bool, srcIp string, srcPort int, dstIp string, dstPort int) (*FlowDecision, error) {
	m.allocCallCount.Add(1)
	if m.allocateFn != nil {
		return m.allocateFn(isTcp, isDns, srcIp, srcPort, dstIp, dstPort)
	}
	return &FlowDecision{Allow: true, NetworkId: "net-wifi"}, nil
}

func (m *mockForwardCallback) ReallocateExcluding(isTcp bool, isDns bool, dstIp string, dstPort int, excludedCsv string) (*FlowDecision, error) {
	m.reallocCalls.Add(1)
	if m.reallocateFn != nil {
		return m.reallocateFn(isTcp, isDns, dstIp, dstPort, excludedCsv)
	}
	return &FlowDecision{Allow: false, Reason: "no-alternate"}, nil
}

func (m *mockForwardCallback) ProtectAndBind(fd int, networkId string, isTcp bool) int {
	m.bindCallCount.Add(1)
	if m.protectBindFn != nil {
		return m.protectBindFn(fd, networkId, isTcp)
	}
	return ErrCodeOk
}

func (m *mockForwardCallback) OnFlowEstablished(sessionId, networkId string) {
	m.mu.Lock()
	m.established = append(m.established, sessionId+"@"+networkId)
	m.mu.Unlock()
}

func (m *mockForwardCallback) OnFlowClosed(sessionId, networkId, result, reason string, bytesSent, bytesRecv int64) {
	m.mu.Lock()
	m.closed = append(m.closed, flowClosedEvent{sessionId, networkId, result, reason, bytesSent, bytesRecv})
	m.mu.Unlock()
}

func (m *mockForwardCallback) OnFlowFailed(networkId, stage, reason string) {
	m.mu.Lock()
	m.failed = append(m.failed, flowFailedEvent{networkId, stage, reason})
	m.mu.Unlock()
}

func (m *mockForwardCallback) OnDnsEvent(networkId, eventType string) {
	m.mu.Lock()
	m.dnsEvents = append(m.dnsEvents, dnsEventRecord{networkId, eventType})
	m.mu.Unlock()
}

func (m *mockForwardCallback) OnLog(level, message string) {
	m.mu.Lock()
	m.logs = append(m.logs, level+":"+message)
	m.mu.Unlock()
}

func TestDnsHeaderParsingAndTargetResolution(t *testing.T) {
	if _, _, ok := parseDnsMessageHeader([]byte{0x01, 0x02}); ok {
		t.Fatalf("truncated DNS packet must be rejected")
	}
	if _, _, ok := parseDnsMessageHeader(make([]byte, maxDnsPacketSize+1)); ok {
		t.Fatalf("oversized DNS packet must be rejected")
	}

	q := buildDnsMessage(0x1234, false, []byte{1, 'a', 0, 0, 1, 0, 1})
	txID, isResp, ok := parseDnsMessageHeader(q)
	if !ok || isResp || txID != 0x1234 {
		t.Fatalf("unexpected query parse: txID=0x%x isResp=%v ok=%v", txID, isResp, ok)
	}

	r := buildDnsMessage(0x5678, true, []byte{1, 'a', 0, 0, 1, 0, 1})
	txID, isResp, ok = parseDnsMessageHeader(r)
	if !ok || !isResp || txID != 0x5678 {
		t.Fatalf("unexpected response parse: txID=0x%x isResp=%v ok=%v", txID, isResp, ok)
	}

	policy := newPolicyStore()
	if err := policy.SetNetworks(`[{"networkId":"net-wifi","networkType":"WIFI","isAvailable":true,"isVpn":false,"ipv4DnsServers":["192.0.2.53"]}]`); err != nil {
		t.Fatalf("SetNetworks failed: %v", err)
	}

	// 1. Explicit EffectiveDstIp wins.
	got := resolveDnsTargetIp(FlowDecision{NetworkId: "net-wifi", EffectiveDstIp: "198.51.100.53"}, policy, "203.0.113.53")
	if got != "198.51.100.53" {
		t.Fatalf("expected EffectiveDstIp priority, got %s", got)
	}
	// 2. PolicyStore IPv4 DNS server used when EffectiveDstIp is empty.
	got = resolveDnsTargetIp(FlowDecision{NetworkId: "net-wifi"}, policy, "203.0.113.53")
	if got != "192.0.2.53" {
		t.Fatalf("expected PolicyStore DNS server, got %s", got)
	}
	// 3. Fallback destination IP when network has no configured DNS servers.
	got = resolveDnsTargetIp(FlowDecision{NetworkId: "net-other"}, policy, "203.0.113.53")
	if got != "203.0.113.53" {
		t.Fatalf("expected fallback destination IP, got %s", got)
	}
	// 4. Fail-closed for IPv6/invalid targets.
	got = resolveDnsTargetIp(FlowDecision{NetworkId: "net-other", EffectiveDstIp: "2001:db8::53"}, policy, "::1")
	if got != "" {
		t.Fatalf("expected empty target for IPv6-only inputs, got %s", got)
	}
}

func TestDnsTrackerConcurrencySaturationExpiryAndMismatch(t *testing.T) {
	tracker := newDnsTracker(2)
	now := time.Now()

	if !tracker.Register(0x1001, now, 500*time.Millisecond) {
		t.Fatalf("first Register should succeed")
	}
	if !tracker.Register(0x1002, now, 100*time.Millisecond) {
		t.Fatalf("second Register should succeed")
	}
	if tracker.Register(0x1003, now, 500*time.Millisecond) {
		t.Fatalf("third Register must fail when bounded maxPending=2 is full")
	}

	// Wrong TxID must not match.
	if _, matched := tracker.MatchResponse(buildDnsMessage(0x9999, true, nil), now); matched {
		t.Fatalf("wrong TxID response must be rejected")
	}
	// Query packet (QR=0) must not match pending entry.
	if _, matched := tracker.MatchResponse(buildDnsMessage(0x1001, false, nil), now); matched {
		t.Fatalf("QR=0 packet must not match as DNS response")
	}
	// Valid match succeeds once, duplicate fails.
	if txID, matched := tracker.MatchResponse(buildDnsMessage(0x1001, true, nil), now); !matched || txID != 0x1001 {
		t.Fatalf("expected valid match for 0x1001")
	}
	if _, matched := tracker.MatchResponse(buildDnsMessage(0x1001, true, nil), now); matched {
		t.Fatalf("duplicate DNS response must be rejected")
	}

	// Expiry removes overdue entry.
	if exp := tracker.Expire(now.Add(200 * time.Millisecond)); exp != 1 {
		t.Fatalf("expected 1 expired query, got %d", exp)
	}
	if tracker.PendingCount() != 0 {
		t.Fatalf("expected 0 pending queries after expiry, got %d", tracker.PendingCount())
	}

	// Remove cleans up send-failure slot immediately.
	if !tracker.Register(0x2001, now, time.Second) {
		t.Fatalf("register after expiry should succeed")
	}
	tracker.Remove(0x2001)
	if tracker.PendingCount() != 0 {
		t.Fatalf("expected Remove to free pending slot")
	}

	tracker.Close()
	if tracker.Register(0x3001, now, time.Second) {
		t.Fatalf("Register after Close must return false")
	}
}

func TestDialBoundSocketProtectBindFailureAndReallocate(t *testing.T) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen failed: %v", err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			_ = c.Close()
		}
	}()
	_, portStr, _ := net.SplitHostPort(ln.Addr().String())
	port, _ := strconv.Atoi(portStr)

	policy := newPolicyStore()
	_ = policy.SetNetworks(`[
		{"networkId":"net-wifi","networkType":"WIFI","isAvailable":true,"isVpn":false},
		{"networkId":"net-cell","networkType":"MOBILE","isAvailable":true,"isVpn":false},
		{"networkId":"net-vpn","networkType":"WIFI","isAvailable":false,"isVpn":false}
	]`)

	// 1. Protect failure must abort without retry and increment protectFailures.
	t.Run("protect-failed", func(t *testing.T) {
		metrics := &MetricsCollector{}
		cb := &mockForwardCallback{
			protectBindFn: func(int, string, bool) int { return ErrCodeProtectFailed },
		}
		_, _, err := dialBoundSocket(context.Background(), true, false, "10.89.0.2", 40000, "127.0.0.1", port, 0, cb, metrics, policy, time.Second)
		if !errors.Is(err, errProtectFailed) {
			t.Fatalf("expected errProtectFailed, got %v", err)
		}
		if metrics.Snapshot().ProtectFailures != 1 || cb.reallocCalls.Load() != 0 {
			t.Fatalf("expected 1 protect failure and 0 realloc retries, got %+v realloc=%d", metrics.Snapshot(), cb.reallocCalls.Load())
		}
	})

	// 2. Bind failure must abort without retry and increment bindFailures.
	t.Run("bind-failed", func(t *testing.T) {
		metrics := &MetricsCollector{}
		cb := &mockForwardCallback{
			protectBindFn: func(int, string, bool) int { return ErrCodeBindFailed },
		}
		_, _, err := dialBoundSocket(context.Background(), true, false, "10.89.0.2", 40001, "127.0.0.1", port, 0, cb, metrics, policy, time.Second)
		if !errors.Is(err, errBindFailed) {
			t.Fatalf("expected errBindFailed, got %v", err)
		}
		if metrics.Snapshot().BindFailures != 1 || cb.reallocCalls.Load() != 0 {
			t.Fatalf("expected 1 bind failure and 0 realloc retries")
		}
	})

	// 3. ErrCodeNoNetwork triggers exactly one ReallocateExcluding retry and succeeds on alternate.
	t.Run("enonet-realloc-once", func(t *testing.T) {
		metrics := &MetricsCollector{}
		var tried []string
		cb := &mockForwardCallback{
			allocateFn: func(bool, bool, string, int, string, int) (*FlowDecision, error) {
				return &FlowDecision{Allow: true, NetworkId: "net-wifi"}, nil
			},
			reallocateFn: func(_ bool, _ bool, _ string, _ int, excludedCsv string) (*FlowDecision, error) {
				if excludedCsv != "net-wifi" {
					t.Fatalf("expected excludedCsv=net-wifi, got %q", excludedCsv)
				}
				return &FlowDecision{Allow: true, NetworkId: "net-cell"}, nil
			},
			protectBindFn: func(fd int, netId string, isTcp bool) int {
				if fd < 0 || !isTcp {
					t.Fatalf("unexpected fd=%d isTcp=%v", fd, isTcp)
				}
				tried = append(tried, netId)
				if netId == "net-wifi" {
					return ErrCodeNoNetwork
				}
				return ErrCodeOk
			},
		}
		conn, alloc, err := dialBoundSocket(context.Background(), true, false, "10.89.0.2", 40002, "127.0.0.1", port, 0, cb, metrics, policy, time.Second)
		if err != nil {
			t.Fatalf("expected realloc dial success, got %v", err)
		}
		_ = conn.Close()
		if alloc.decision.NetworkId != "net-cell" || strings.Join(tried, ",") != "net-wifi,net-cell" {
			t.Fatalf("unexpected realloc sequence: net=%s tried=%v", alloc.decision.NetworkId, tried)
		}
		if cb.reallocCalls.Load() != 1 || metrics.Snapshot().BindFailures != 1 {
			t.Fatalf("expected 1 realloc call and 1 bind failure, got realloc=%d bindFail=%d", cb.reallocCalls.Load(), metrics.Snapshot().BindFailures)
		}
	})

	// 4. Unavailable network from PolicyStore is rejected before opening a socket.
	t.Run("unavailable-network-rejected", func(t *testing.T) {
		metrics := &MetricsCollector{}
		cb := &mockForwardCallback{
			allocateFn: func(bool, bool, string, int, string, int) (*FlowDecision, error) {
				return &FlowDecision{Allow: true, NetworkId: "net-vpn"}, nil
			},
		}
		_, _, err := dialBoundSocket(context.Background(), true, false, "10.89.0.2", 40003, "127.0.0.1", port, 0, cb, metrics, policy, time.Second)
		if !errors.Is(err, errInvalidNetwork) {
			t.Fatalf("expected errInvalidNetwork, got %v", err)
		}
		if cb.bindCallCount.Load() != 0 {
			t.Fatalf("ProtectAndBind must not be called for unavailable network")
		}
	})

	// 5. Non-IPv4 destination rejected cleanly.
	t.Run("ipv6-rejected", func(t *testing.T) {
		metrics := &MetricsCollector{}
		cb := &mockForwardCallback{}
		_, _, err := dialBoundSocket(context.Background(), true, false, "::1", 40004, "::1", port, 0, cb, metrics, policy, time.Second)
		if !errors.Is(err, errInvalidFlowIP) {
			t.Fatalf("expected errInvalidFlowIP, got %v", err)
		}
	})

	// 6. Callback panic is isolated and never crashes Go.
	t.Run("callback-panic-isolated", func(t *testing.T) {
		metrics := &MetricsCollector{}
		cb := &mockForwardCallback{
			allocateFn: func(bool, bool, string, int, string, int) (*FlowDecision, error) {
				panic("kotlin-boom")
			},
		}
		_, _, err := dialBoundSocket(context.Background(), true, false, "10.89.0.2", 40005, "127.0.0.1", port, 0, cb, metrics, policy, time.Second)
		if !errors.Is(err, errFlowDenied) {
			t.Fatalf("expected errFlowDenied on callback panic, got %v", err)
		}
	})
}
