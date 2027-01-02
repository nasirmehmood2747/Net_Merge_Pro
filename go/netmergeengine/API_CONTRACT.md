# Frozen Gomobile Java API Contract — `go/netmergeengine` (Phase A1.4, Contract v1.0.0)

> **API Contract Version:** `1.0.0` (FROZEN — unchanged across Phase A1.4, B3.1.1, and B3.2)
> **Module `PhaseVersion`:** `phase-a1.4-foundation-1.0.0`
> **Implementation Status:** Phase B3.2 (`//go:build gvisor && unix`) implements IPv4-only TCP, UDP, and DNS-over-UDP forwarding on top of the Phase B3.1.1 hardened TUN pump. Default non-tagged builds (`//go:build !gvisor`) keep the Phase A1.4 stub (`ForwardingImplemented=false`). IPv6, ICMP, DoT, DoH, single-flow bonding, Kotlin production wiring, and physical-device verification of B3.2 remain **NOT implemented/pending**.
> **Change Control:** Any incompatible change to a required Java class, public method signature, JSON schema field, error code, or allowlisted skip fails `scripts/validate_java_api.sh` in CI and requires an explicit contract version bump across `API_CONTRACT.md`, `contracts.go`, and `scripts/validate_java_api.sh`.

---

## 1. Required Java Classes (`netmergeengine.*`)

The validator enforces the **exact** set of 14 generated Java files:

`Netmergeengine`, `EngineConfig`, `FlowDecision`, `HostCallback`, `Engine`, `MetricsCollector`, `SessionRegistry`, `PolicyStore`, `PacketStack`, `EngineInfo`, `MetricsSnapshot`, `ActiveConnectionInfo`, `NetworkDescriptor`, `NetworkPolicy`.

*(Go `int` and `int64` both map to Java/Kotlin `long`; Go `error` maps to Java `throws Exception`.)*

---

## 2. Frozen Public Method Signatures

### `Netmergeengine` (package-level singleton entry points)
| Method | Parameters | Return | Throws |
| --- | --- | --- | --- |
| `start` | `EngineConfig config, HostCallback cb` | `void` | `Exception` |
| `stop` | *(none)* | `void` | — |
| `isRunning` | *(none)* | `boolean` | — |
| `setNetworks` | `String networksJson` | `void` | `Exception` |
| `setNetworkPolicy` | `String policyJson` | `void` | `Exception` |
| `getConfiguredNetworks` | *(none)* | `String` | — |
| `getNetworkPolicy` | *(none)* | `String` | — |
| `defaultNetworkPolicyJSON` | *(none)* | `String` | — |
| `defaultEngineConfig` | `long tunFd` | `EngineConfig` | — |
| `closeNetworkSessions` | `String networkId` | `long` | — |
| `closeSessionById` | `String sessionId` | `boolean` | — |
| `getMetrics` | *(none)* | `String` | — |
| `getActiveConnections` | *(none)* | `String` | — |
| `getEngineInfo` | *(none)* | `String` | — |

### `HostCallback` (Kotlin implements; Go invokes in Phase B+)
| Method | Parameters | Return | Responsibility |
| --- | --- | --- | --- |
| `allocateFlow` | `boolean isTcp, boolean isDns, String srcIp, long srcPort, String dstIp, long dstPort` | `FlowDecision` | Evaluate traffic rules, per-app routing, health, and scheduler once per new flow. **Fail-closed** if `allow == false` or `networkId` empty or exception thrown. |
| `reallocateExcluding` | `boolean isTcp, boolean isDns, String dstIp, long dstPort, String excludedNetIdsCsv` | `FlowDecision` | Select one alternate healthy network after `ErrCodeNoNetwork` (e.g., stale `ENONET`). |
| `protectAndBind` | `long fd, String networkId, boolean isTcp` | `long` | Strictly before `connect()`/`send()`: `vpnService.protect(fd)` → `ParcelFileDescriptor.fromFd(fd)` → `network.bindSocket(pfd.fileDescriptor)` → close `pfd` wrapper only. Return `ErrCodeOk (0)`, `ErrCodeProtectFailed`, `ErrCodeBindFailed`, or `ErrCodeNoNetwork`. |
| `onFlowEstablished` | `String sessionId, String networkId` | `void` | Metadata-only lifecycle notification. |
| `onFlowClosed` | `String sessionId, String networkId, String result, String reason, long bytesSent, long bytesRecv` | `void` | Metadata-only closure notification with real byte counts. |
| `onFlowFailed` | `String networkId, String stage, String reason` | `void` | Metadata-only failure notification. |
| `onDnsEvent` | `String networkId, String eventType` | `void` | Metadata-only DNS counter hook (never queried domain names). |
| `onLog` | `String level, String message` | `void` | Metadata-only structured log (`"D"`, `"I"`, `"W"`, `"E"`). Never packet payloads, URLs, DNS names, or credentials. |

### Supporting Classes
- **`Engine`**: `start(EngineConfig, HostCallback) -> void` (throws), `stop() -> void`, `isRunning() -> boolean`, `setNetworks(String) -> void` (throws), `setNetworkPolicy(String) -> void` (throws), `getConfiguredNetworks() -> String`, `getNetworkPolicy() -> String`, `closeNetworkSessions(String) -> long`, `closeSessionById(String) -> boolean`, `getMetrics() -> String`, `getActiveConnections() -> String`.
- **`SessionRegistry`**: `tcpCount() -> long`, `udpCount() -> long`, `snapshotJSON() -> String`, `closeById(String) -> boolean`, `closeByNetwork(String) -> long`, `closeAll() -> long`, `unregister(String) -> void`.
- **`MetricsCollector`**: `reset(boolean) -> void`, `setRunning(boolean) -> void`, `setActiveCounts(long, long) -> void`, `recordProtectFailure() -> void`, `recordBindFailure() -> void`, `recordEngineError(String) -> void`, `setLastError(String) -> void`, `snapshotJSON() -> String`.
- **`PolicyStore`**: `setNetworks(String) -> void` (throws), `setPolicy(String) -> void` (throws), `networksJSON() -> String`, `policyJSON() -> String`, `clear() -> void`.
- **`PacketStack`**: `start() -> void` (throws), `stop() -> void` (throws), `closeNetworkSessions(String) -> long`, `closeSessionById(String) -> boolean`, `isForwardingImplemented() -> boolean`.
- **`EngineConfig`**: `validate() -> void` (throws); primitive getters/setters for `tunFd` (`long`), `mtu` (`long`, 576–9000), `enableIpv4` (`boolean`), `enableIpv6` (`boolean`), `networkSelectionMode` (`String`), `logLevel` (`String`).
- **Primitive-only DTOs**: `FlowDecision`, `EngineInfo`, `MetricsSnapshot`, `ActiveConnectionInfo`.

---

## 3. JSON Schemas

### `NetworkDescriptor[]` (`setNetworks` / `getConfiguredNetworks`)
- Payload MUST be a JSON array (`[]` clears; JSON `null` and empty strings are rejected).
- Fields:
  - `networkId`: required non-empty unique string (trimmed)
  - `networkType`: required enum `"WIFI" | "MOBILE" | "ETHERNET"` (case-insensitive, stored uppercase)
  - `interfaceName`: optional string
  - `isValidated`: boolean
  - `isAvailable`: boolean
  - `isVpn`: boolean (**MUST be `false`**; `true` rejected with `ErrVpnNetworkRejected`)
  - `isDefault`: boolean
  - `ipv4DnsServers`: optional `string[]`
  - `ipv6DnsServers`: optional `string[]`
  - `weight`: integer `>= 0`
  - `priority`: integer `>= 0`

### `NetworkPolicy` (`setNetworkPolicy` / `getNetworkPolicy` / `defaultNetworkPolicyJSON`)
- `schedulingMode`: required enum `"PRIORITY" | "WEIGHTED" | "BALANCED" | "WIFI_FIRST" | "CELLULAR_FIRST"`
- `enabledTypes`: array of `"WIFI" | "MOBILE" | "ETHERNET"`
- `weights`: optional map of network type → integer `> 0`
- `priorities`: optional map of network type → integer `> 0`
- `pinFlowsToNetwork`: boolean (**MUST be `true`**; `false` rejected with `ErrFlowPinningReq` because single-flow bonding requires a remote relay)

### Read-only Snapshot Schemas
- **`EngineInfo`** (`getEngineInfo`): `version`, `phase`, `stackBackend`, `forwardingImplemented`, `supportsIpv6`, `defaultMtu`, `requires16KbAlignment`, `applicationIdTarget`.
- **`MetricsSnapshot`** (`getMetrics`): `isRunning`, `forwardingImplemented`, `tunPacketsReceived`, `ipv4PacketsReceived`, `ipv6PacketsReceived`, `tcpPacketsReceived`, `udpPacketsReceived`, `upstreamConnectionsEstablished`, `upstreamResponsesReceived`, `packetsWrittenToTun`, `packetsDropped`, `activeTcpConnections`, `activeUdpSessions`, `dnsQueriesSent`, `dnsResponsesReceived`, `dnsTimeouts`, `dnsReceiveErrors`, `bytesReceived`, `bytesTransmitted`, `protectFailures`, `bindFailures`, `engineErrors`, `lastError`.
- **`ActiveConnectionInfo[]`** (`getActiveConnections`): `sessionId`, `protocol`, `isDns`, `localEndpoint`, `remoteEndpoint`, `destinationIp`, `destinationPort`, `networkId`, `state`, `bytesSent`, `bytesReceived`, `startedAtEpochMs`.

---

## 4. Error Codes & Reporting

| Constant | Value | Meaning |
| --- | --- | --- |
| `ErrCodeOk` | `0` | Success |
| `ErrCodeProtectFailed` | `1` | `VpnService.protect(fd)` returned `false` |
| `ErrCodeBindFailed` | `2` | `Network.bindSocket()` failed |
| `ErrCodeNoNetwork` | `3` | Network missing, lost, VPN-typed, or returned `ENONET` |
| `ErrCodeInvalidFd` | `4` | Invalid `TunFd < 0` |
| `ErrCodeInvalidMtu` | `5` | MTU outside `576..9000` |
| `ErrCodeAlreadyRunning` | `6` | Engine already running or starting |
| `ErrCodeNotImplemented` | `7` | Phase A stub (forwarding disabled) |
| `ErrCodePanic` | `8` | Recovered Go panic |
| `ErrCodeInternal` | `9` | Internal engine error |

Validation/lifecycle errors returned as Go `error` surface as Java exceptions; recovered panics and errors also increment `engineErrors` and update `lastError` in `MetricsSnapshot`.

---

## 5. Lifecycle, Concurrency & FD Ownership Guarantees

1. **No Resurrection on Concurrent `Stop()`**: `Engine.generation` increments on every `Start()` and `Stop()`. If `Stop()` runs while `factory()` or `stack.Start()` is in flight, `Start()` tears down the newly built stack, keeps `running=false` and `callback=nil`, and returns an error.
2. **Idempotent Teardown**: `Stop()` is safe to call repeatedly from any thread and always clears `stack`, `callback`, `starting`, and `running` under `Engine.mu` before running teardown.
3. **Panic Isolation**: `Start()`, `Stop()`, `CloseNetworkSessions()`, `CloseSessionById()`, `safeStopStack()`, `safeLog()`, and every `SessionRegistry` `closeFn` invocation use `defer recover()` so Go panics never abort the JVM or block remaining session closures.
4. **Deadlock Prevention**: Go never holds `Engine.mu`, `SessionRegistry.mu`, or `PolicyStore.mu` across calls into `HostCallback.*` or session `closeFn`. Kotlin callbacks MUST NOT synchronously call `Stop()` or `CloseNetworkSessions()`.
5. **Policy Snapshot Safety**: `PolicyStore.NetworksJSON()` and `PolicyJSON()` marshal while holding `RLock` so reference fields (`[]string`, `map[string]int`) are immune to concurrent mutation.
6. **FD Ownership (Phase B+)**: Kotlin owns the `ParcelFileDescriptor` from `VpnService.Builder.establish()`. Phase B Go **must** call `syscall.Dup(config.TunFd)` immediately on `Start()` and close only the duplicate in `Stop()`. In Phase A1.4, `TunFd` is validated (`>= 0`) and never read, written, duped, or closed.

---

## 6. Intentionally Internal-Only Symbols (Allowlisted)

| Kind | Symbol | Reason / Java Alternative |
| --- | --- | --- |
| `constructor` / `function` | `Engine.NewEngine` / `NewEngine` | Go `PacketStackFactory` func seam; Android uses `Netmergeengine.*`. |
| `function` | `DefaultNetworkPolicy` | Returns Go value struct; Android uses `Netmergeengine.defaultNetworkPolicyJSON()`. |
| `method` | `SessionRegistry.Register` | Internal Go registration (`ActiveConnectionInfo` value + `func()`). |
| `method` | `SessionRegistry.Snapshot` | Returns `[]ActiveConnectionInfo`; Android uses `snapshotJSON()` / `getActiveConnections()`. |
| `method` | `MetricsCollector.Snapshot` | Returns value struct; Android uses `snapshotJSON()` / `getMetrics()`. |
| `field` | `NetworkDescriptor.Ipv4DnsServers`, `Ipv6DnsServers` | `[]string`; exchanged via JSON in `setNetworks` / `getConfiguredNetworks`. |
| `field` | `NetworkPolicy.EnabledTypes`, `Weights`, `Priorities` | Slice/map; exchanged via JSON in `setNetworkPolicy` / `getNetworkPolicy` / `defaultNetworkPolicyJSON`. |

## 7. Not Implemented Yet (Phase B+)
- Live TUN `syscall.Dup()` + `gvisor.dev/gvisor` `fdbased` endpoint.
- Active TCP/UDP forwarding, DNS query rewriting, multi-network upstream binding, and stale `ENONET` reallocation.
- Single-flow packet-level bonding (requires remote relay; permanently rejected while `pinFlowsToNetwork=false`).
