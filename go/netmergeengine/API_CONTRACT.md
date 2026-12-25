# Gomobile Java API Contract — `go/netmergeengine` (Phase A1.3.2)

> **Status:** Phase A1.3.2 foundation only. Real gVisor packet forwarding, TCP/UDP forwarding, DNS handling, multi-network routing, and single-flow bonding are **NOT implemented yet**.
> No AAR has been wired into `app/libs/`, and the existing Kotlin VPN engine remains untouched.

## 1. Resolution of the 4 Reported Skipped APIs

| Go Symbol | Exact Go Signature | Root Cause (`gobind`) | Android Needed? | Java-Accessible API | Internal Go Impact |
| --- | --- | --- | --- | --- | --- |
| `SessionRegistry.Register` | `func (r *SessionRegistry) Register(info ActiveConnectionInfo, closeFn func())` | Both params unsupported: `ActiveConnectionInfo` passed by value (not `*ActiveConnectionInfo`) and `closeFn func()` is a Go function type. | **No** (internal-only) | Teardown methods: `closeById`, `closeByNetwork`, `closeAll`, `unregister`, `Netmergeengine.closeNetworkSessions`, `closeSessionById`. | Unchanged (Go registers sessions and socket-close closures internally in Phase B). |
| `SessionRegistry.Snapshot` | `func (r *SessionRegistry) Snapshot() []ActiveConnectionInfo` | Returns a slice of structs (`[]ActiveConnectionInfo`); `gobind` only supports `[]byte`. | **Yes** (read active flows) | Already exposed as JSON via `SessionRegistry.snapshotJSON()` and `Netmergeengine.getActiveConnections()`. | Unchanged (`Snapshot()` retained for Go tests/callers). |
| `DefaultNetworkPolicy` | `func DefaultNetworkPolicy() NetworkPolicy` | Returns `NetworkPolicy` by value (and struct contains `[]string` / `map[string]int` fields). | **Yes** (canonical defaults) | **Added in Phase A1.3.2:** `Netmergeengine.defaultNetworkPolicyJSON()` returning JSON string. | Unchanged (`DefaultNetworkPolicy()` retained for Go callers). |
| `NewEngine` | `func NewEngine(factory PacketStackFactory) *Engine` | Parameter `factory` is Go function type `PacketStackFactory`. | **No** (internal-only) | Package-level singleton `Netmergeengine.*` (`start`, `stop`, `isRunning`, etc.). | Unchanged (dependency-injection seam for Go tests and Phase B). |

## 2. Complete Exported API Audit

### A. Exposed to Java / Kotlin (Required Contract)
Validated automatically by `scripts/validate_java_api.sh` on every CI run:

- **`Netmergeengine` (package-level singleton)**
  - `start(EngineConfig, HostCallback)` (throws on error)
  - `stop()`
  - `isRunning() boolean`
  - `setNetworks(String)` (throws on error)
  - `setNetworkPolicy(String)` (throws on error)
  - `getConfiguredNetworks() String`
  - `getNetworkPolicy() String`
  - `defaultNetworkPolicyJSON() String` *(added in Phase A1.3.2)*
  - `defaultEngineConfig(long) EngineConfig`
  - `closeNetworkSessions(String) long`
  - `closeSessionById(String) boolean`
  - `getMetrics() String`
  - `getActiveConnections() String`
  - `getEngineInfo() String`
- **`HostCallback` (Kotlin implements, Go invokes)**
  - `allocateFlow(boolean, boolean, String, long, String, long) FlowDecision` (throws)
  - `reallocateExcluding(boolean, boolean, String, long, String) FlowDecision` (throws)
  - `protectAndBind(long, String, boolean) long`
  - `onFlowEstablished(String, String)`
  - `onFlowClosed(String, String, String, String, long, long)`
  - `onFlowFailed(String, String, String)`
  - `onDnsEvent(String, String)`
  - `onLog(String, String)`
- **`Engine`**: `start`, `stop`, `isRunning`, `setNetworks`, `setNetworkPolicy`, `getConfiguredNetworks`, `getNetworkPolicy`, `closeNetworkSessions`, `closeSessionById`, `getMetrics`, `getActiveConnections`
- **`SessionRegistry`**: `tcpCount() long`, `udpCount() long`, `snapshotJSON() String`, `closeById(String) boolean`, `closeByNetwork(String) long`, `closeAll() long`, `unregister(String)`
- **`MetricsCollector`**: `reset(boolean)`, `setRunning(boolean)`, `setActiveCounts(long, long)`, `recordProtectFailure()`, `recordBindFailure()`, `recordEngineError(String)`, `setLastError(String)`, `snapshotJSON() String`
- **`PolicyStore`**: `setNetworks(String)`, `setPolicy(String)`, `networksJSON() String`, `policyJSON() String`, `clear()`
- **`PacketStack`**: `start()`, `stop()`, `closeNetworkSessions(String) long`, `closeSessionById(String) boolean`, `isForwardingImplemented() boolean`
- **`EngineConfig`**: all 6 primitive fields + `validate()`
- **Primitive-only DTO structs** (0 skipped fields): `FlowDecision`, `EngineInfo`, `MetricsSnapshot`, `ActiveConnectionInfo`
- **Exported constants**: `ErrCodeOk`..`ErrCodeInternal`, `MinMTU`, `DefaultMTU`, `MaxMTU`, `PhaseVersion`

*(Note: Go `int` maps to Java/Kotlin `long` under `gobind`.)*

### B. Intentionally Internal-Only (Allowlisted in `validate_java_api.sh`)
| Kind | Symbol | Reason / Java Alternative |
| --- | --- | --- |
| `constructor` / `function` | `Engine.NewEngine` / `NewEngine` | Go `PacketStackFactory` func seam; Android uses `Netmergeengine.*`. |
| `function` | `DefaultNetworkPolicy` | Returns Go value struct; Android uses `Netmergeengine.defaultNetworkPolicyJSON()`. |
| `method` | `SessionRegistry.Register` | Internal Go callback registration (`ActiveConnectionInfo` value + `func()`). |
| `method` | `SessionRegistry.Snapshot` | Returns `[]ActiveConnectionInfo`; Android uses `snapshotJSON()` / `getActiveConnections()`. |
| `method` | `MetricsCollector.Snapshot` | Returns `MetricsSnapshot` value struct; Android uses `snapshotJSON()` / `getMetrics()`. |
| `field` | `NetworkDescriptor.Ipv4DnsServers`, `Ipv6DnsServers` | `[]string` slice; complete data exchanged as JSON via `setNetworks()` / `getConfiguredNetworks()`. |
| `field` | `NetworkPolicy.EnabledTypes`, `Weights`, `Priorities` | Slice/map fields; complete data exchanged as JSON via `setNetworkPolicy()` / `getNetworkPolicy()` / `defaultNetworkPolicyJSON()`. |

### C. Not Implemented Yet (Phase B+)
- Live TUN file descriptor `syscall.Dup()` + `gvisor.dev/gvisor` `fdbased` endpoint.
- Real TCP/UDP forwarding and DNS query rewriting via `HostCallback.AllocateFlow` / `ProtectAndBind`.
- Multi-network upstream binding and stale `ENONET` reallocation at runtime.
- Single-flow packet-level bonding (requires remote relay; `pinFlowsToNetwork=false` rejected).
