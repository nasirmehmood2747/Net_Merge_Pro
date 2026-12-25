# Dependencies & Toolchain Manifest — `go/netmergeengine` (Phase A1.1)

All dependencies are legitimate open-source projects. **No source code or binaries from `org.netmerge.android` are copied or referenced.**

## 1. Go Module Dependencies (`go.mod`)

| Module | Pinned Version | Commit SHA | License | Source | Usage Status in Phase A1.3 |
| --- | --- | --- | --- | --- | --- |
| `golang.org/x/mobile` | `v0.0.0-20260209203831-923679eb55af` | `923679eb55af436ea90c5ce1fb55abc7f7cdb0d7` | BSD-3-Clause | `go.googlesource.com/mobile` (`github.com/golang/mobile`) | Retained via `tools.go` (`//go:build tools`) so `cmd/gobind` resolves `golang.org/x/mobile/bind` and `bind/java` support files; excluded from runtime binaries. |
| `gvisor.dev/gvisor` | `v0.0.0-20250503011706-39ed1f5ac29c` | `39ed1f5ac29cb9a2d99d41502de53b8f0e2d19b6` | Apache-2.0 | `github.com/google/gvisor` | **Declared only (blank imports in `gvisor_deps.go` behind `//go:build gvisor`).** No gVisor APIs are called at runtime yet. |

- Verified directly against `proxy.golang.org` and GitHub:
  - `gvisor.dev/gvisor@v0.0.0-20250503011706-39ed1f5ac29c` declares `go 1.23.1` (compatible with Go `1.24.3`).
  - All 8 blank-imported packages (`adapters/gonet`, `link/fdbased`, `network/ipv4`, `network/ipv6`, `stack`, `transport/tcp`, `transport/udp`, `waiter`) exist at commit `39ed1f5ac29cb9a2d99d41502de53b8f0e2d19b6`.
  - `golang.org/x/mobile/bind` and `bind/java` exist at commit `923679eb55af436ea90c5ce1fb55abc7f7cdb0d7` (`go 1.24.0`).
- **`go.sum` status:** Not yet committed locally because `go` is not installed in this container. CI uploads generated `go.sum` in both the `if: always()` diagnostics artifact and the `if: success()` verified artifact bundle.

## 2. Build Toolchain (Pinned for CI & External Builds)

| Tool / Action | Pinned Version / Commit SHA | Verified Compatibility | Status in Container |
| --- | --- | --- | --- |
| Go | `1.24.3` (`go 1.24` in `go.mod`; verified available on `go.dev/dl`) | Compatible with `gvisor` (`go 1.23.1`) and pinned `x/mobile` (`go 1.24.0`) | **Not installed** |
| `gomobile` / `gobind` (`golang.org/x/mobile`) | `v0.0.0-20260209203831-923679eb55af` / **`923679eb55af436ea90c5ce1fb55abc7f7cdb0d7`** | Latest Go 1.24-compatible commit (`go 1.24.0`; `x/tools v0.42.0`, `x/sys v0.41.0`, `x/mod v0.33.0`, `x/sync v0.19.0` all `go 1.24.0`). Later commits require Go `1.25.0+` / `1.26.0`. | **Not installed** |
| Android NDK | `r28c` (`28.2.13676358`, verified in `dl.google.com/android/repository/repository2-3.xml`) | Enables 16 KB ELF page-size alignment by default for `arm64-v8a` and `x86_64` | **Not installed** |
| Android API level | `29` | Matches `app/build.gradle.kts` (`minSdk = 29`) | SDK `36.0.0` / `37.0.0` build-tools present |
| `actions/checkout` | `11bd71901bbe5b1630ceea73d27597364c9af683` (`v4.2.2`) | Verified via `api.github.com` | CI only |
| `actions/setup-go` | `0aaccfd150d50ccaeb58ebd88d36e91967a5f35b` (`v5.4.0`) | Verified via `api.github.com` | CI only |
| `android-actions/setup-android` | `9fc6c4e9069bf8d3d10b2204b1fb8f6ef7065407` (`v3.2.2`) | Verified via `api.github.com` | CI only |
| `actions/upload-artifact` | `ea165f8d65b6e75b540449e92b4886f43607fa02` (`v4.6.2`) | Verified via `api.github.com` | CI only |

## 3. Target ABIs & 16 KB ELF Page-Size Policy

| ABI | `gomobile` Target | Separate CI Artifact | 16 KB Alignment | Phase A1.1 Status |
| --- | --- | --- | --- | --- |
| `arm64-v8a` | `android/arm64` | `netmergeengine-arm64-v8a.aar` | Required (`>= 16384` / `0x4000`, power of two) | Prepared & scripted; **not compiled/verified locally** |
| `x86_64` | `android/amd64` | `netmergeengine-x86_64.aar` | Required (`>= 16384` / `0x4000`, power of two) | Prepared & scripted; **not compiled/verified locally** |

`scripts/build_android_arm64.sh` sets both `CGO_LDFLAGS="-Wl,-z,max-page-size=16384"` and `-ldflags="-extldflags=-Wl,-z,max-page-size=16384"`. Linker flags alone are **not** treated as proof: `scripts/verify_elf_16k.sh --expect-abi <abi>` extracts every `jni/*/*.so`, verifies ELF64 class and CPU machine type, and checks every `LOAD` program header alignment.

## 4. Key Pipeline Findings Fixed in Phase A1.1

1. **`golang.org/x/mobile@latest` broke Go 1.24.3:** As of `2026-12-10`, `@latest` (`8278c22f72ca`) requires `go 1.26.0`. Pinned to `923679eb55af436ea90c5ce1fb55abc7f7cdb0d7` (`go 1.24.0`).
2. **`gomobile init -ndk` removed:** In `golang.org/x/mobile@923679eb55af`, `gomobile init` has no `-ndk` flag AND unconditionally installs `gobind@latest` (which would overwrite the pinned Go 1.24-compatible `gobind`). `gomobile bind` only requires `gobind` in `PATH` and `ANDROID_NDK_HOME` in the environment.
3. **Evaluated & Deferred Dependency — `github.com/xjasonlyu/tun2socks/v2` (MIT):** Intentionally NOT added to `go.mod`.
4. **IPv6:** `EngineConfig.EnableIpv6` is accepted in the standalone module, but IPv6 remains disabled in the existing Android runtime.
