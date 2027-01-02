package netmergeengine

import (
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"sync"
)

// Sentinel errors for configuration, network catalog, and policy validation.
var (
	ErrNilConfig          = errors.New("EngineConfig must not be nil")
	ErrNoIpFamilyEnabled  = errors.New("at least one of EnableIpv4 or EnableIpv6 must be true")
	ErrInvalidSchedMode   = errors.New("invalid network selection/scheduling mode")
	ErrInvalidLogLevel    = errors.New("invalid log level: must be MINIMAL, STANDARD, or VERBOSE")
	ErrInvalidNetworkJson = errors.New("invalid networks JSON")
	ErrInvalidPolicyJson  = errors.New("invalid network policy JSON")
	ErrVpnNetworkRejected = errors.New("VPN network cannot be registered as an upstream candidate")
	ErrFlowPinningReq     = errors.New("pinFlowsToNetwork must be true without a remote bonding relay")
)

var validSchedulingModes = map[string]bool{
	"PRIORITY":       true,
	"WEIGHTED":       true,
	"BALANCED":       true,
	"WIFI_FIRST":     true,
	"CELLULAR_FIRST": true,
}

var validNetworkTypes = map[string]bool{
	"WIFI":     true,
	"MOBILE":   true,
	"ETHERNET": true,
}

var validLogLevels = map[string]bool{
	"MINIMAL":  true,
	"STANDARD": true,
	"VERBOSE":  true,
}

// NetworkDescriptor describes one non-VPN physical Android upstream network supplied by Kotlin.
type NetworkDescriptor struct {
	NetworkId      string   `json:"networkId"`
	NetworkType    string   `json:"networkType"`
	InterfaceName  string   `json:"interfaceName,omitempty"`
	IsValidated    bool     `json:"isValidated"`
	IsAvailable    bool     `json:"isAvailable"`
	IsVpn          bool     `json:"isVpn"`
	IsDefault      bool     `json:"isDefault"`
	Ipv4DnsServers []string `json:"ipv4DnsServers,omitempty"`
	Ipv6DnsServers []string `json:"ipv6DnsServers,omitempty"`
	Weight         int      `json:"weight"`
	Priority       int      `json:"priority"`
}

// NetworkPolicy describes connection-level multi-network scheduling configuration.
// Single-flow bonding is intentionally unsupported without a remote relay endpoint,
// so PinFlowsToNetwork must remain true.
type NetworkPolicy struct {
	SchedulingMode    string         `json:"schedulingMode"`
	EnabledTypes      []string       `json:"enabledTypes"`
	Weights           map[string]int `json:"weights,omitempty"`
	Priorities        map[string]int `json:"priorities,omitempty"`
	PinFlowsToNetwork bool           `json:"pinFlowsToNetwork"`
}

// DefaultNetworkPolicy returns a conservative policy matching NetMergePro's Kotlin defaults.
// Internal Go helper (skipped by gobind because it returns a value struct with slice/map fields).
// Android/Java callers should use DefaultNetworkPolicyJSON().
func DefaultNetworkPolicy() NetworkPolicy {
	return NetworkPolicy{
		SchedulingMode:    "BALANCED",
		EnabledTypes:      []string{"WIFI", "MOBILE", "ETHERNET"},
		Weights:           map[string]int{"WIFI": 50, "MOBILE": 50, "ETHERNET": 50},
		Priorities:        map[string]int{"ETHERNET": 1, "WIFI": 2, "MOBILE": 3},
		PinFlowsToNetwork: true,
	}
}

// DefaultNetworkPolicyJSON returns the canonical default scheduling policy as JSON.
// Exposed to Android/Java via gomobile because DefaultNetworkPolicy() returns a value struct.
func DefaultNetworkPolicyJSON() string {
	data, err := json.Marshal(DefaultNetworkPolicy())
	if err != nil {
		return "{}"
	}
	return string(data)
}

// Validate checks EngineConfig bounds and enum values without modifying global state.
func (c *EngineConfig) Validate() error {
	if c == nil {
		return ErrNilConfig
	}
	if c.TunFd < 0 {
		return ErrInvalidTunFd
	}
	if c.Mtu < MinMTU || c.Mtu > MaxMTU {
		return ErrInvalidMtu
	}
	if !c.EnableIpv4 && !c.EnableIpv6 {
		return ErrNoIpFamilyEnabled
	}
	mode := strings.ToUpper(strings.TrimSpace(c.NetworkSelectionMode))
	if mode == "" || !validSchedulingModes[mode] {
		return fmt.Errorf("%w: %q", ErrInvalidSchedMode, c.NetworkSelectionMode)
	}
	level := strings.ToUpper(strings.TrimSpace(c.LogLevel))
	if level == "" || !validLogLevels[level] {
		return fmt.Errorf("%w: %q", ErrInvalidLogLevel, c.LogLevel)
	}
	return nil
}

// PolicyStore holds validated, immutable snapshots of Kotlin-provided networks and policy.
// Storing these snapshots does NOT enable packet forwarding or single-flow bonding.
type PolicyStore struct {
	mu       sync.RWMutex
	networks []NetworkDescriptor
	policy   NetworkPolicy
}

func newPolicyStore() *PolicyStore {
	return &PolicyStore{
		networks: []NetworkDescriptor{},
		policy:   DefaultNetworkPolicy(),
	}
}

// SetNetworks parses, validates, and stores the list of physical non-VPN upstream networks.
func (s *PolicyStore) SetNetworks(networksJson string) error {
	trimmed := strings.TrimSpace(networksJson)
	if trimmed == "" {
		return fmt.Errorf("%w: empty payload", ErrInvalidNetworkJson)
	}
	var parsed []NetworkDescriptor
	if err := json.Unmarshal([]byte(trimmed), &parsed); err != nil {
		return fmt.Errorf("%w: %v", ErrInvalidNetworkJson, err)
	}
	if parsed == nil {
		return fmt.Errorf("%w: null payload (use [] to clear)", ErrInvalidNetworkJson)
	}

	seen := make(map[string]bool, len(parsed))
	normalized := make([]NetworkDescriptor, 0, len(parsed))
	for i, n := range parsed {
		id := strings.TrimSpace(n.NetworkId)
		if id == "" {
			return fmt.Errorf("%w: entry[%d] has empty networkId", ErrInvalidNetworkJson, i)
		}
		if seen[id] {
			return fmt.Errorf("%w: duplicate networkId %q", ErrInvalidNetworkJson, id)
		}
		netType := strings.ToUpper(strings.TrimSpace(n.NetworkType))
		if !validNetworkTypes[netType] {
			return fmt.Errorf("%w: entry[%d] has invalid networkType %q", ErrInvalidNetworkJson, i, n.NetworkType)
		}
		if n.IsVpn {
			return fmt.Errorf("%w: networkId=%q", ErrVpnNetworkRejected, id)
		}
		if n.Weight < 0 {
			return fmt.Errorf("%w: entry[%d] weight must be >= 0", ErrInvalidNetworkJson, i)
		}
		if n.Priority < 0 {
			return fmt.Errorf("%w: entry[%d] priority must be >= 0", ErrInvalidNetworkJson, i)
		}
		n.NetworkId = id
		n.NetworkType = netType
		seen[id] = true
		normalized = append(normalized, n)
	}

	s.mu.Lock()
	s.networks = normalized
	s.mu.Unlock()
	return nil
}

// SetPolicy parses, validates, and stores the scheduling policy snapshot.
func (s *PolicyStore) SetPolicy(policyJson string) error {
	trimmed := strings.TrimSpace(policyJson)
	if trimmed == "" {
		return fmt.Errorf("%w: empty payload", ErrInvalidPolicyJson)
	}
	var parsed NetworkPolicy
	if err := json.Unmarshal([]byte(trimmed), &parsed); err != nil {
		return fmt.Errorf("%w: %v", ErrInvalidPolicyJson, err)
	}

	mode := strings.ToUpper(strings.TrimSpace(parsed.SchedulingMode))
	if !validSchedulingModes[mode] {
		return fmt.Errorf("%w: %q", ErrInvalidSchedMode, parsed.SchedulingMode)
	}
	if !parsed.PinFlowsToNetwork {
		return ErrFlowPinningReq
	}

	normalizedTypes := make([]string, 0, len(parsed.EnabledTypes))
	for _, t := range parsed.EnabledTypes {
		upper := strings.ToUpper(strings.TrimSpace(t))
		if !validNetworkTypes[upper] {
			return fmt.Errorf("%w: invalid enabledTypes entry %q", ErrInvalidPolicyJson, t)
		}
		normalizedTypes = append(normalizedTypes, upper)
	}

	normalizedWeights := make(map[string]int, len(parsed.Weights))
	for k, v := range parsed.Weights {
		upper := strings.ToUpper(strings.TrimSpace(k))
		if !validNetworkTypes[upper] || v <= 0 {
			return fmt.Errorf("%w: invalid weight %s=%d", ErrInvalidPolicyJson, k, v)
		}
		normalizedWeights[upper] = v
	}

	normalizedPriorities := make(map[string]int, len(parsed.Priorities))
	for k, v := range parsed.Priorities {
		upper := strings.ToUpper(strings.TrimSpace(k))
		if !validNetworkTypes[upper] || v <= 0 {
			return fmt.Errorf("%w: invalid priority %s=%d", ErrInvalidPolicyJson, k, v)
		}
		normalizedPriorities[upper] = v
	}

	parsed.SchedulingMode = mode
	parsed.EnabledTypes = normalizedTypes
	parsed.Weights = normalizedWeights
	parsed.Priorities = normalizedPriorities

	s.mu.Lock()
	s.policy = parsed
	s.mu.Unlock()
	return nil
}

// NetworksJSON returns the currently stored upstream candidate descriptors as JSON.
func (s *PolicyStore) NetworksJSON() string {
	s.mu.RLock()
	data, err := json.Marshal(s.networks)
	s.mu.RUnlock()
	if err != nil {
		return "[]"
	}
	return string(data)
}

// PolicyJSON returns the currently stored scheduling policy as JSON.
func (s *PolicyStore) PolicyJSON() string {
	s.mu.RLock()
	data, err := json.Marshal(s.policy)
	s.mu.RUnlock()
	if err != nil {
		return "{}"
	}
	return string(data)
}

// Clear resets stored networks back to empty and policy back to defaults.
func (s *PolicyStore) Clear() {
	s.mu.Lock()
	s.networks = []NetworkDescriptor{}
	s.policy = DefaultNetworkPolicy()
	s.mu.Unlock()
}

// lookupNetwork returns a copy of the descriptor for networkId if configured in PolicyStore.
// Unexported to preserve the frozen Java API contract v1.0.0.
func (s *PolicyStore) lookupNetwork(networkId string) (NetworkDescriptor, bool) {
	if s == nil || networkId == "" {
		return NetworkDescriptor{}, false
	}
	s.mu.RLock()
	defer s.mu.RUnlock()
	for _, n := range s.networks {
		if n.NetworkId == networkId {
			cp := n
			if len(n.Ipv4DnsServers) > 0 {
				cp.Ipv4DnsServers = append([]string(nil), n.Ipv4DnsServers...)
			}
			if len(n.Ipv6DnsServers) > 0 {
				cp.Ipv6DnsServers = append([]string(nil), n.Ipv6DnsServers...)
			}
			return cp, true
		}
	}
	return NetworkDescriptor{}, false
}

// ipv4DnsServersForNetwork returns a copy of configured IPv4 DNS server strings for networkId.
// Unexported to preserve the frozen Java API contract v1.0.0.
func (s *PolicyStore) ipv4DnsServersForNetwork(networkId string) []string {
	n, ok := s.lookupNetwork(networkId)
	if !ok || len(n.Ipv4DnsServers) == 0 {
		return nil
	}
	return n.Ipv4DnsServers
}
