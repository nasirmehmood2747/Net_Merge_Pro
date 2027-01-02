# Dependencies, Licensing & Toolchain Manifest — `go/netmergeengine` (Phase B3.2)

All dependencies are legitimate open-source projects. **No source code or binaries from `org.netmerge.android` are copied or referenced.**

## 1. Direct Go Module Dependencies (`go.mod`)

| Module | Pinned Version | Commit SHA | License | Source | Linked into Android `libgojni.so`? |
| --- | --- | --- | --- | --- | --- |
| `golang.org/x/mobile` | `v0.0.0-20260209203831-923679eb55af` | `923679eb55af436ea90c5ce1fb55abc7f7cdb0d7` | BSD-3-Clause | `go.googlesource.com/mobile` (`github.com/golang/mobile`) | **Build/bind-time tool only** (`tools.go` uses `//go:build tools`). `cmd/gobind` generates and bundles `Seq.java` / `seq_android.{c,go,h}` JNI bridge glue into the AAR. |
| `golang.org/x/sys` | `v0.41.0` | *(tagged release)* | BSD-3-Clause | `go.googlesource.com/sys` | **YES** — used by `tun_pump.go` for `unix.Dup`, `unix.Pipe2`, `unix.Poll`, and `unix.CloseOnExec`. |
| `gvisor.dev/gvisor` | `v0.0.0-20250503011706-39ed1f5ac29c` | `39ed1f5ac29cb9a2d99d41502de53b8f0e2d19b6` | Apache-2.0 | `github.com/google/gvisor` | **YES in Phase B3.1.1 / B3.2 (`GO_TAGS=gvisor`) AARs.** Legacy **Phase A1.4** AARs in `app/libs/` were built **without** `-tags gvisor` and excluded gVisor; B3.1.1 and B3.2 CI builds pass `-tags gvisor` and link gVisor (`stack`, `channel`, `ipv4`, `tcp`, `udp`, `gonet`, `waiter`) directly into `libgojni.so`. |

- **Evaluated & Deferred:** `github.com/xjasonlyu/tun2socks/v2` (MIT) is intentionally **not** added to `go.mod`.
- **No `@latest` in executable code:** Every dependency and tool install uses a pinned version or 40-char commit SHA.

## 2. Transitive Dependencies & License Verification

Because `go` is not installed in this cloud editing container, the complete transitive module list (`go list -m all` / `go list -m -json all`), package link-graph comparison (`default` vs `-tags gvisor` vs `-tags tools`), license scan, and raw binary check on `libgojni.so` are **generated authoritatively during every CI run** by:

```bash
./scripts/generate_dependency_report.sh --out-dir ci-diagnostics --aar-dir dist
```

Outputs uploaded in CI artifacts:
- `ci-diagnostics/dependency-report.txt` (summary table: direct + transitive module, version, indirect flag, detected license, build-tag linkage status, and `libgojni.so` check)
- `ci-diagnostics/go-modules.txt` and `ci-diagnostics/go-modules.json`
- `ci-diagnostics/deps-default.txt`, `ci-diagnostics/deps-gvisor.txt`, `ci-diagnostics/deps-tools.txt`

*(Note: `go/netmergeengine/go.sum` is committed in the repository, so CI enforces non-mutating `go mod verify` and `go mod tidy -diff`.)*

## 3. Pinned Build Toolchain & CI Actions

| Tool / Action | Pinned Version / Commit SHA | Notes |
| --- | --- | --- |
| Go | `1.24.3` (`go 1.24` in `go.mod`) | Compatible with `gvisor` (`go 1.23.1`) and pinned `x/mobile` (`go 1.24.0`). |
| `gomobile` / `gobind` | `923679eb55af436ea90c5ce1fb55abc7f7cdb0d7` | Latest Go 1.24-compatible commit; later commits require Go `1.25+` / `1.26+`. Installed via `go install ...@<sha>` without `gomobile init`. |
| Android NDK | `r28c` (`28.2.13676358`) | 16 KB ELF page-size alignment default for `arm64-v8a` and `x86_64`. |
| Android API level | `29` | Matches `app/build.gradle.kts` (`minSdk = 29`). |
| `actions/checkout` | `11bd71901bbe5b1630ceea73d27597364c9af683` (`v4.2.2`) | Pinned 40-char SHA. |
| `actions/setup-go` | `0aaccfd150d50ccaeb58ebd88d36e91967a5f35b` (`v5.4.0`) | Pinned 40-char SHA, `cache: false` for clean builds. |
| `android-actions/setup-android` | `9fc6c4e9069bf8d3d10b2204b1fb8f6ef7065407` (`v3.2.2`) | Pinned 40-char SHA. |
| `actions/upload-artifact` | `ea165f8d65b6e75b540449e92b4886f43607fa02` (`v4.6.2`) | Pinned 40-char SHA. |

## 4. Target ABIs & 16 KB ELF Alignment Policy

| ABI | `gomobile` Target | Separate CI Artifact | Alignment Requirement |
| --- | --- | --- | --- |
| `arm64-v8a` | `android/arm64` | `netmergeengine-arm64-v8a.aar` | ELF64 `AArch64`, every `LOAD` segment `>= 16384` (`0x4000`), power of two |
| `x86_64` | `android/amd64` | `netmergeengine-x86_64.aar` | ELF64 `x86-64`, every `LOAD` segment `>= 16384` (`0x4000`), power of two |
