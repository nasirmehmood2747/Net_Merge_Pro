# NetMergePro Native Engine — `go/netmergeengine` (Phase B3.2 — API Contract v1.0.0 Frozen)

> **Phase Separation & Honest Status:**
> - **Phase A1.4 (Foundation, legacy AARs in `app/libs/`):** Frozen Java API Contract `1.0.0`, built **without** `-tags gvisor`. The Kotlin engine (`VpnForwardingEngine`) remains the active production engine in `com.nextgenfix.netmergepro`, and release builds keep `GO_ENGINE_ENABLED=false`.
> - **Phase B3.1.1 (TUN Lifecycle Hardening — CI passed per user report):** `tun_pump.go` + `stack_gvisor.go` with single `unix.Dup()`, no shared `O_NONBLOCK` mutation, single `ep.Close()` via `sync.Once`, outbound drain-before-close, `InjectInbound` shutdown guard, and deterministic stress tests.
> - **Phase B3.2 (IPv4 TCP/UDP/DNS Forwarding — source implemented, CI & physical-device verification pending):** `dns_udp.go`, `dialer.go`, `forwarder_tcp.go`, `forwarder_udp.go` wired into `stack_gvisor.go` (`//go:build gvisor && unix`). Supports IPv4-only TCP forwarding (with half-close), UDP forwarding (with idle expiry), DNS-over-UDP (strict TxID matching, timeout/retry limits, zero fabricated responses), and `HostCallback.ProtectAndBind` protect-before-bind with single `ErrCodeNoNetwork` reallocation.
> - **Not Implemented:** IPv6, ICMP forwarding, DoT, DoH, single-flow bonding, and live Kotlin production routing cutover.
> - **Verification Separation:** Local container has no Go/NDK toolchain; loopback unit/race tests, CI AAR builds, and physical-device validation remain **distinct** milestones. Do **not** replace `app/libs/` AARs until B3.2 CI and review succeed.

See [`API_CONTRACT.md`](API_CONTRACT.md), [`DEPENDENCIES.md`](DEPENDENCIES.md), and [`REPRODUCIBILITY.md`](REPRODUCIBILITY.md).

## 1. Networking Architecture Decision: Direct gVisor Netstack vs. `tun2socks/v2`

| Criterion | Direct `gvisor.dev/gvisor` Netstack (Chosen) | `github.com/xjasonlyu/tun2socks/v2` |
| --- | --- | --- |
| Primary design | Reusable L3/L4 user-space TCP/IP stack (`pkg/tcpip/stack`, `link/fdbased`, `adapters/gonet`) | TUN-to-proxy adapter (SOCKS5, HTTP, Shadowsocks, SSH) |
| Direct multi-network routing | Natural fit: each new flow asks Kotlin `AllocateFlow()`, then dials directly with `ProtectAndBind(fd, networkId, isTcp)` | Requires bypassing or replacing proxy URI abstractions to dial per Android `Network` |
| IPv4 / IPv6 / TCP / UDP | RFC-compliant netstack (window scaling, SACK, congestion control, IPv4+IPv6, fragmentation) | Uses gVisor underneath with extra proxy layers |
| Footprint & licensing | Minimal **Apache-2.0** dependency (`gvisor.dev/gvisor`) | Larger transitive graph (MIT + Apache-2.0) |
| Clean-room guarantee | 100% original design; zero code or binaries from `org.netmerge.android` | Clean-room possible, higher indirection |

### Connection-Level Load Balancing vs. Single-Flow Bonding
- **Supported target (Phase B+):** **Connection-level distribution** across Wi-Fi, Cellular, and Ethernet. Each new TCP 5-tuple or UDP session is pinned to one healthy physical `Network` for its entire lifetime.
- **NOT supported without a remote relay:** **Single-flow aggregation / packet-level bonding.** Each physical Android interface has a separate IP address and NAT path. Remote servers reject packets for one TCP flow arriving from different source IPs. `NetworkPolicy.PinFlowsToNetwork` therefore rejects `false`.

## 2. Package Structure & Honest Phase A1.4 API

| File | Responsibility |
| --- | --- |
| `go.mod` | Go `1.24` module pinning `golang.org/x/mobile v0.0.0-20260209203831-923679eb55af` and `gvisor.dev/gvisor v0.0.0-20250503011706-39ed1f5ac29c` |
| `tools.go` | `//go:build tools` anchor retaining `golang.org/x/mobile/bind` and `bind/java` across `go mod tidy` for `cmd/gobind` (excluded from runtime binaries) |
| `contracts.go` | `gobind`-compatible `EngineConfig`, `FlowDecision`, `HostCallback`, error codes, `EngineInfo`, `MetricsSnapshot`, `ActiveConnectionInfo` (Go `int` maps to Java/Kotlin `long`) |
| `policy.go` | `EngineConfig.Validate()`, `NetworkDescriptor`, `NetworkPolicy`, `DefaultNetworkPolicyJSON()`, and thread-safe `PolicyStore` (rejects `null` JSON, VPN networks, and `pinFlowsToNetwork=false`; marshals under `RLock`) |
| `metrics.go` | Zero-initialized atomic `MetricsCollector` and deadlock-safe `SessionRegistry` (panic-isolated `safeClose`, `TCPCount()`/`UDPCount()`, unexported atomic `counts()`) |
| `engine.go` | Thread-safe `Engine` lifecycle with `generation` guard preventing `Start()` resurrection after concurrent `Stop()`, `activeStack` cleanup on panic, panic isolation on `CloseNetworkSessions`/`CloseSessionById`, and honest `ErrForwardingNotEnabled` |
| `gvisor_deps.go` | `//go:build gvisor` blank compile-only import anchor for CI verification (not linked into default AARs) |
| `engine_test.go` | Unit & race tests covering validation, JSON `null` rejection, concurrent `Start`/`Stop` cancellation, repeated cycles, panic isolation in session/stack close, and honest unimplemented state |
| `scripts/build_android_arm64.sh` | Reproducible `gomobile bind -trimpath` script producing separate per-ABI AARs and deduplicated `SHA256SUMS.txt` |
| `scripts/verify_elf_16k.sh` | Standalone ELF64 machine + `LOAD` segment 16 KB alignment checker with `--expect-abi` |
| `scripts/validate_java_api.sh` | Frozen Contract `1.0.0` validator (exact 14-class set, exact return/param types, allowlisted skips, `javac` Android API 29 compilation) |
| `scripts/generate_dependency_report.sh` | CI dependency, license, build-tag linkage, and `libgojni.so` binary check generator |
| `API_CONTRACT.md` | Frozen API Contract v1.0.0 (classes, exact signatures, JSON schemas, callbacks, error codes, lifecycle/FD guarantees) |
| `DEPENDENCIES.md` | Pinned versions, commit SHAs, licenses, binary linkage, and ABI matrix |
| `REPRODUCIBILITY.md` | Clean-checkout build steps, strict `go.sum` policy, and unavoidable AAR nondeterminism notes |

## 3. Future Android / JNI Integration Design (Not Implemented in Phase A1.4)

### 3.1 Go-to-Kotlin Callback Interface (`HostCallback`)
All types cross `gomobile/gobind` as primitives (`int`, `int64`, `bool`, `string`, `error`, `*FlowDecision`):
- `AllocateFlow(isTcp, isDns, srcIp, srcPort, dstIp, dstPort)` — Kotlin runs `ConnectionUidResolver`, `TrafficRuleEngine`, `NetworkScheduler`, `NetworkHealthMonitor`, and `resolveDnsTargetForBinding()`. Returns `FlowDecision`. **Fail-closed:** if `Allow == false`, `NetworkId == ""`, or an error occurs, Go drops/RSTs the flow without dialing.
- `ReallocateExcluding(isTcp, isDns, dstIp, dstPort, excludedNetIdsCsv)` — single alternate healthy network lookup after stale `ENONET`.
- `ProtectAndBind(fd, networkId, isTcp)` — executes `VpnService.protect()` then `Network.bindSocket()` and returns `ErrCodeOk (0)`, `ErrCodeProtectFailed`, `ErrCodeBindFailed`, or `ErrCodeNoNetwork`.
- `OnFlowEstablished`, `OnFlowClosed`, `OnFlowFailed`, `OnDnsEvent`, `OnLog` — metadata-only telemetry (never payloads, URLs, DNS query names, or credentials).

### 3.2 File Descriptor Ownership & Cleanup
1. Kotlin retains ownership of the `ParcelFileDescriptor` from `VpnService.Builder.establish()`.
2. In Phase B, Go **must** call `dupFd, err := syscall.Dup(config.TunFd)` immediately on `Start()` and pass only `dupFd` to `fdbased.New(...)`.
3. Result: **single-owner cleanup** — Go closes `dupFd` in `Stop()`; Kotlin closes `ParcelFileDescriptor` during service teardown without double-closing.

### 3.3 `VpnService.protect()` & `Network.bindSocket()` Requirements
For every outbound TCP/UDP socket created in Go (`net.Dialer.Control` / `net.ListenConfig.Control`):
1. Go invokes `HostCallback.ProtectAndBind(fd, decision.NetworkId, isTcp)`.
2. Kotlin calls `vpnService.protect(fd)`. If `false`, increments `protectFailures` and returns `ErrCodeProtectFailed` (Go closes socket immediately).
3. Kotlin checks `NetworkManager` / `ConnectivityManager.getNetworkCapabilities(network)` — refusing missing or `TRANSPORT_VPN` handles and returning `ErrCodeNoNetwork`.
4. Kotlin wraps `fd` with **`ParcelFileDescriptor.fromFd(fd)`** (calls `dup()`, zero hidden APIs on API 29+), calls `network.bindSocket(pfd.fileDescriptor)`, and closes `pfd` in a `finally` block so Go keeps its original `fd`.

### 3.4 Network Disappearance & Stale Binding Recovery
- On Android `onLost()` or `UNHEALTHY` transitions, Kotlin calls `CloseNetworkSessions(networkId)` to tear down pinned flows immediately and updates `SetNetworks(...)` for diagnostics/state.
- If `ProtectAndBind()` returns `ErrCodeNoNetwork` (e.g., Linux `ENONET` on a newly lost handle), Go invokes `ReallocateExcluding()` once, opens a fresh socket, and re-runs `ProtectAndBind()`. Never retry unboundedly and never dial unbound sockets.

### 3.5 Thread Safety, Cancellation & Lifecycle Handling
- **No locks across JNI upcalls:** Go never holds `Engine.mu`, `SessionRegistry.mu`, or `PolicyStore.mu` while invoking `HostCallback.*`.
- **No re-entrant shutdown:** Kotlin callbacks must never call `Stop()` or `CloseNetworkSessions()` synchronously.
- **Panic isolation:** Exported boundaries (`Start`, `Stop`) use `defer recover()` so Go panics never abort the JVM process.
- **Idempotent teardown:** `Stop()` may be called repeatedly from any thread; Phase B shutdown order is `goEngine.Stop()` → `parcelFd.close()` → foreground notification removal.

## 4. Build & CI Commands

```bash
# Install pinned gomobile and gobind (do NOT run `gomobile init`)
go install golang.org/x/mobile/cmd/gomobile@923679eb55af436ea90c5ce1fb55abc7f7cdb0d7
go install golang.org/x/mobile/cmd/gobind@923679eb55af436ea90c5ce1fb55abc7f7cdb0d7

# Separate ARM64 (arm64-v8a) AAR
cd go/netmergeengine
go mod tidy && go mod verify
TARGETS=android/arm64 AAR_NAME=netmergeengine-arm64-v8a.aar ./scripts/build_android_arm64.sh

# Separate x86_64 AAR
TARGETS=android/amd64 AAR_NAME=netmergeengine-x86_64.aar SKIP_GO_CHECKS=1 ./scripts/build_android_arm64.sh

# Standalone 16 KB ELF + ABI verification
./scripts/verify_elf_16k.sh --expect-abi arm64-v8a dist/netmergeengine-arm64-v8a.aar
./scripts/verify_elf_16k.sh --expect-abi x86_64 dist/netmergeengine-x86_64.aar
```

GitHub Actions workflow: `.github/workflows/build-go-engine.yml` (runs `go mod tidy`, `go mod verify`, `go vet`, `go test -race`, `go build -tags gvisor`, builds **separate** ARM64 and `x86_64` AARs, verifies ELF64 machine + 16 KB `LOAD` alignment for each ABI, logs exact sizes and SHA-256 checksums, and uploads artifacts strictly on `success()`).
