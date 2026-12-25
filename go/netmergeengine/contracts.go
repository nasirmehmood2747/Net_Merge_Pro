package netmergeengine

// Engine error codes returned across the gomobile/JNI boundary.
// Using primitive int constants keeps the binding ABI strictly gobind-compatible.
const (
	ErrCodeOk             = 0
	ErrCodeProtectFailed  = 1
	ErrCodeBindFailed     = 2
	ErrCodeNoNetwork      = 3
	ErrCodeInvalidFd      = 4
	ErrCodeInvalidMtu     = 5
	ErrCodeAlreadyRunning = 6
	ErrCodeNotImplemented = 7
	ErrCodePanic          = 8
	ErrCodeInternal       = 9
)

// Validation constants for Android VPN TUN configuration.
const (
	MinMTU     = 576
	DefaultMTU = 1500
	MaxMTU     = 9000

	// ApiContractVersion identifies the frozen public Android/Java API contract.
	// Changing any exported Java class, method signature, or JSON field requires bumping this version.
	// (Unexported constant note: kept in docs/validator rather than adding a new Java constant.)

	// PhaseVersion identifies the current native module contract revision.
	PhaseVersion = "phase-a1.4-foundation-1.0.0"
)

// EngineConfig carries validated startup parameters across the gomobile/JNI boundary.
// All fields use gobind-supported primitive types (note: Go int maps to Java/Kotlin long).
// Note: EnableIpv6 is accepted for future Phase B/D gVisor configuration; the existing Android
// runtime remains strictly IPv4-only until full IPv6 routing/DNS parity is implemented.
type EngineConfig struct {
	TunFd                int
	Mtu                  int
	EnableIpv4           bool
	EnableIpv6           bool
	NetworkSelectionMode string
	LogLevel             string
}

// DefaultEngineConfig returns conservative defaults matching NetMergePro's current IPv4 VPN setup.
func DefaultEngineConfig(tunFd int) *EngineConfig {
	return &EngineConfig{
		TunFd:                tunFd,
		Mtu:                  DefaultMTU,
		EnableIpv4:           true,
		EnableIpv6:           false,
		NetworkSelectionMode: "BALANCED",
		LogLevel:             "STANDARD",
	}
}

// FlowDecision is returned by Kotlin's HostCallback for each newly opened TCP or UDP flow.
// All fields use gobind-supported primitive types.
//
// Fail-closed invariant: if Allow is false or NetworkId is empty, the Go engine MUST drop/reset
// the flow immediately and MUST NOT open an unprotected socket.
type FlowDecision struct {
	Allow          bool
	SessionId      string
	NetworkId      string
	EffectiveDstIp string
	UploadBps      int64
	DownloadBps    int64
	Reason         string
}

// HostCallback is implemented in Kotlin (inside the future Phase B GoForwardingEngine adapter)
// and passed to Start().
//
// Locking invariant:
// Implementations MUST NOT call Stop() or CloseNetworkSessions() synchronously inside a callback.
// Go MUST NOT hold internal stack/registry locks across calls into HostCallback.
//
// Privacy invariant:
// OnLog MUST receive only protocol metadata, counters, and error tags — never packet payloads,
// URLs, queried DNS domain names, or user credentials.
type HostCallback interface {
	// AllocateFlow evaluates traffic rules, per-app routing, health, and scheduling in Kotlin
	// once per new flow and returns the pinned upstream NetworkId and optional DNS rewrite IP.
	AllocateFlow(isTcp bool, isDns bool, srcIp string, srcPort int, dstIp string, dstPort int) (*FlowDecision, error)

	// ReallocateExcluding selects one alternate healthy network when ProtectAndBind returns
	// ErrCodeNoNetwork (for example Linux ENONET on a stale Android Network handle).
	// excludedNetIdsCsv is a comma-separated list of network IDs already tried for this flow.
	ReallocateExcluding(isTcp bool, isDns bool, dstIp string, dstPort int, excludedNetIdsCsv string) (*FlowDecision, error)

	// ProtectAndBind runs strictly before connect()/send():
	//   1. Calls VpnService.protect(fd)
	//   2. Wraps fd with ParcelFileDescriptor.fromFd(fd) (dup, no hidden API)
	//   3. Calls Network.bindSocket(pfd.fileDescriptor)
	//   4. Closes the duped ParcelFileDescriptor wrapper without closing Go's original fd
	// Returns ErrCodeOk (0), ErrCodeProtectFailed, ErrCodeBindFailed, or ErrCodeNoNetwork.
	ProtectAndBind(fd int, networkId string, isTcp bool) int

	// Lifecycle and honest telemetry hooks consumed by NetMergePro's Kotlin trackers.
	OnFlowEstablished(sessionId string, networkId string)
	OnFlowClosed(sessionId string, networkId string, result string, reason string, bytesSent int64, bytesRecv int64)
	OnFlowFailed(networkId string, stage string, reason string)
	OnDnsEvent(networkId string, eventType string)

	// OnLog forwards structured metadata logs to Android Logcat / VpnLog.
	// level is one of "D", "I", "W", "E".
	OnLog(level string, message string)
}

// EngineInfo describes this native module honestly for diagnostics and compatibility checks.
type EngineInfo struct {
	Version                 string `json:"version"`
	Phase                   string `json:"phase"`
	StackBackend            string `json:"stackBackend"`
	ForwardingImplemented   bool   `json:"forwardingImplemented"`
	SupportsIpv6            bool   `json:"supportsIpv6"`
	DefaultMtu              int    `json:"defaultMtu"`
	Requires16KbAlignment   bool   `json:"requires16KbAlignment"`
	ApplicationIdTarget     string `json:"applicationIdTarget"`
}

// MetricsSnapshot mirrors the core counters of Kotlin's VpnEngineMetrics.
// All counters start at zero and increment strictly from real packet/socket events.
type MetricsSnapshot struct {
	IsRunning                      bool   `json:"isRunning"`
	ForwardingImplemented          bool   `json:"forwardingImplemented"`
	TunPacketsReceived             int64  `json:"tunPacketsReceived"`
	Ipv4PacketsReceived            int64  `json:"ipv4PacketsReceived"`
	Ipv6PacketsReceived            int64  `json:"ipv6PacketsReceived"`
	TcpPacketsReceived             int64  `json:"tcpPacketsReceived"`
	UdpPacketsReceived             int64  `json:"udpPacketsReceived"`
	UpstreamConnectionsEstablished int64  `json:"upstreamConnectionsEstablished"`
	UpstreamResponsesReceived      int64  `json:"upstreamResponsesReceived"`
	PacketsWrittenToTun            int64  `json:"packetsWrittenToTun"`
	PacketsDropped                 int64  `json:"packetsDropped"`
	ActiveTcpConnections           int    `json:"activeTcpConnections"`
	ActiveUdpSessions              int    `json:"activeUdpSessions"`
	DnsQueriesSent                 int64  `json:"dnsQueriesSent"`
	DnsResponsesReceived           int64  `json:"dnsResponsesReceived"`
	DnsTimeouts                    int64  `json:"dnsTimeouts"`
	DnsReceiveErrors               int64  `json:"dnsReceiveErrors"`
	BytesReceived                  int64  `json:"bytesReceived"`
	BytesTransmitted               int64  `json:"bytesTransmitted"`
	ProtectFailures                int64  `json:"protectFailures"`
	BindFailures                   int64  `json:"bindFailures"`
	EngineErrors                   int64  `json:"engineErrors"`
	LastError                      string `json:"lastError,omitempty"`
}

// ActiveConnectionInfo mirrors Kotlin's ActiveConnectionInfo schema for JSON snapshots.
type ActiveConnectionInfo struct {
	SessionId         string `json:"sessionId"`
	Protocol          string `json:"protocol"`
	IsDns             bool   `json:"isDns"`
	LocalEndpoint     string `json:"localEndpoint"`
	RemoteEndpoint    string `json:"remoteEndpoint"`
	DestinationIp     string `json:"destinationIp"`
	DestinationPort   int    `json:"destinationPort"`
	NetworkId         string `json:"networkId"`
	State             string `json:"state"`
	BytesSent         int64  `json:"bytesSent"`
	BytesReceived     int64  `json:"bytesReceived"`
	StartedAtEpochMs  int64  `json:"startedAtEpochMs"`
}
