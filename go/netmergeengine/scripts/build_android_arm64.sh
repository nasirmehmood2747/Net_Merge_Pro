#!/usr/bin/env bash
set -euo pipefail

# Reproducible Android AAR build script for NetMergePro's standalone Go engine (Phase A1.4).
# Does NOT copy output into app/libs/ automatically so unverified artifacts never enter runtime builds.
#
# IMPORTANT: Do NOT run `gomobile init` when using a pinned golang.org/x/mobile commit!
# In golang.org/x/mobile@923679eb55af436ea90c5ce1fb55abc7f7cdb0d7:
#   - `gomobile init` has NO `-ndk` flag.
#   - `gomobile init` unconditionally runs `go install golang.org/x/mobile/cmd/gobind@latest`,
#     which overwrites a pinned Go 1.24-compatible gobind with a newer version requiring Go 1.26+.
#   - `gomobile bind` only requires `gobind` in PATH and ANDROID_NDK_HOME set in the environment.
#
# Environment overrides:
#   TARGETS        (default: android/arm64)          e.g. android/arm64 or android/amd64
#   ANDROID_API    (default: 29)                     matches app minSdk = 29
#   OUT_DIR        (default: dist)
#   AAR_NAME       (default: netmergeengine-arm64-v8a.aar)
#   NDK_VERSION    (default: 28.2.13676358)          Android NDK r28c (16 KB page-size default)
#   GO_TAGS        (default: gvisor)                 build tags passed to go vet/test/gomobile bind
#   SKIP_GO_CHECKS (default: 0)                      set to 1 in CI when checks already ran separately

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODULE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
TARGETS="${TARGETS:-android/arm64}"
ANDROID_API="${ANDROID_API:-29}"
OUT_DIR="${OUT_DIR:-${MODULE_DIR}/dist}"
AAR_NAME="${AAR_NAME:-netmergeengine-arm64-v8a.aar}"
NDK_VERSION="${NDK_VERSION:-28.2.13676358}"
GO_TAGS="${GO_TAGS:-gvisor}"
SKIP_GO_CHECKS="${SKIP_GO_CHECKS:-0}"

require_cmd() {
  if ! command -v "$1" >/dev/null 2>&1; then
    echo "ERROR: Required tool '$1' is not installed or not in PATH." >&2
    exit 1
  fi
}

require_cmd go
require_cmd gomobile
require_cmd gobind
require_cmd javac
require_cmd jar

if [[ -z "${ANDROID_HOME:-}" && -n "${ANDROID_SDK_ROOT:-}" ]]; then
  export ANDROID_HOME="${ANDROID_SDK_ROOT}"
fi
if [[ -z "${ANDROID_HOME:-}" ]]; then
  echo "ERROR: ANDROID_HOME or ANDROID_SDK_ROOT must be set." >&2
  exit 1
fi
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  CANDIDATE_NDK="${ANDROID_HOME}/ndk/${NDK_VERSION}"
  if [[ -d "${CANDIDATE_NDK}" ]]; then
    export ANDROID_NDK_HOME="${CANDIDATE_NDK}"
  else
    echo "ERROR: ANDROID_NDK_HOME is unset and ${CANDIDATE_NDK} was not found." >&2
    exit 1
  fi
fi

for required_ndk_file in "source.properties" "meta/platforms.json" "meta/abis.json"; do
  if [[ ! -f "${ANDROID_NDK_HOME}/${required_ndk_file}" ]]; then
    echo "ERROR: ANDROID_NDK_HOME (${ANDROID_NDK_HOME}) is missing required metadata file '${required_ndk_file}'." >&2
    exit 1
  fi
done

EXPECT_ABI_ARGS=()
IFS=',' read -ra TARGET_LIST <<< "${TARGETS}"
for t in "${TARGET_LIST[@]}"; do
  case "$t" in
    android/arm64) EXPECT_ABI_ARGS+=(--expect-abi arm64-v8a) ;;
    android/amd64) EXPECT_ABI_ARGS+=(--expect-abi x86_64) ;;
    android/arm)   EXPECT_ABI_ARGS+=(--expect-abi armeabi-v7a) ;;
    android/386)   EXPECT_ABI_ARGS+=(--expect-abi x86) ;;
    *)
      echo "ERROR: Unsupported or unexpected TARGET '${t}'." >&2
      exit 1
      ;;
  esac
done

echo "=== Toolchain ==="
go version
echo "gomobile: $(command -v gomobile)"
echo "gobind:   $(command -v gobind)"
echo "ANDROID_HOME=${ANDROID_HOME}"
echo "ANDROID_NDK_HOME=${ANDROID_NDK_HOME}"
grep -E 'Pkg\.Revision' "${ANDROID_NDK_HOME}/source.properties" || true
echo "TARGETS=${TARGETS}"
echo "ANDROID_API=${ANDROID_API}"
echo "AAR_NAME=${AAR_NAME}"

mkdir -p "${OUT_DIR}"
cd "${MODULE_DIR}"

if [[ "${SKIP_GO_CHECKS}" != "1" ]]; then
  echo "=== Running Go dependency verification, vet, and race-enabled unit tests ==="
  go mod verify
  go vet ./...
  go vet -tags "${GO_TAGS}" ./...
  go test -race -v ./...
  go test -race -tags "${GO_TAGS}" -v ./...

  echo "=== Verifying gVisor stack core build (-tags ${GO_TAGS}) ==="
  go build -tags "${GO_TAGS}" ./...
fi

echo "=== Building Android AAR via gomobile bind (${TARGETS}, tags=${GO_TAGS}) ==="
# Pass 16 KB page-size linker flag through both CGO_LDFLAGS and Go's -extldflags.
# Actual compliance is NEVER assumed from flags — verify_elf_16k.sh inspects the output .so files.
export CGO_ENABLED=1
export CGO_LDFLAGS="-Wl,-z,max-page-size=16384"

gomobile bind -v \
  -tags "${GO_TAGS}" \
  -androidapi "${ANDROID_API}" \
  -target="${TARGETS}" \
  -trimpath \
  -ldflags="-extldflags=-Wl,-z,max-page-size=16384" \
  -o "${OUT_DIR}/${AAR_NAME}" \
  .

if [[ ! -s "${OUT_DIR}/${AAR_NAME}" ]]; then
  echo "ERROR: Expected AAR '${OUT_DIR}/${AAR_NAME}' was not created or is empty." >&2
  exit 1
fi

echo "=== Verifying 16 KB ELF LOAD alignment and ABI layout (${TARGETS}) ==="
"${SCRIPT_DIR}/verify_elf_16k.sh" "${EXPECT_ABI_ARGS[@]}" "${OUT_DIR}/${AAR_NAME}"

echo "=== Recording AAR size and SHA-256 checksum ==="
AAR_BYTES="$(stat -c%s "${OUT_DIR}/${AAR_NAME}" 2>/dev/null || wc -c < "${OUT_DIR}/${AAR_NAME}" | tr -d ' ')"
echo "Artifact size: ${AAR_NAME} = ${AAR_BYTES} bytes"
NEW_SUM="$(cd "${OUT_DIR}" && sha256sum "${AAR_NAME}")"
if [[ -f "${OUT_DIR}/SHA256SUMS.txt" ]]; then
  grep -vE "[[:space:]]${AAR_NAME}\$" "${OUT_DIR}/SHA256SUMS.txt" > "${OUT_DIR}/SHA256SUMS.txt.tmp" || true
  mv "${OUT_DIR}/SHA256SUMS.txt.tmp" "${OUT_DIR}/SHA256SUMS.txt"
fi
echo "${NEW_SUM}" >> "${OUT_DIR}/SHA256SUMS.txt"
cat "${OUT_DIR}/SHA256SUMS.txt"

echo "Build complete: ${OUT_DIR}/${AAR_NAME}"
echo "NOTE: Phase B3.1 artifact (tags=${GO_TAGS}) is NOT copied into app/libs/ until CI & review approve."
