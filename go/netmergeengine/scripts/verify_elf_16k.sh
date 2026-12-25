#!/usr/bin/env bash
set -euo pipefail

# Verifies 16 KB (0x4000 / 16384-byte) ELF LOAD segment alignment required by
# Android 15+ / Google Play for 64-bit native libraries (arm64-v8a, x86_64).
# Optionally asserts expected ABI directories and ELF machine types inside an .aar.
#
# Usage:
#   ./scripts/verify_elf_16k.sh [--expect-abi arm64-v8a] [--expect-abi x86_64] <file.aar | file.so | directory>

MIN_ALIGN=16384
EXPECTED_ABIS=()
TARGET=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --expect-abi)
      if [[ $# -lt 2 ]]; then
        echo "ERROR: --expect-abi requires an ABI name (e.g. arm64-v8a or x86_64)." >&2
        exit 2
      fi
      EXPECTED_ABIS+=("$2")
      shift 2
      ;;
    -h|--help)
      echo "Usage: $0 [--expect-abi <abi> ...] <file.aar | file.so | directory>"
      exit 0
      ;;
    -*)
      echo "ERROR: Unknown option '$1'." >&2
      exit 2
      ;;
    *)
      if [[ -n "$TARGET" ]]; then
        echo "ERROR: Unexpected extra argument '$1'." >&2
        exit 2
      fi
      TARGET="$1"
      shift
      ;;
  esac
done

if [[ -z "$TARGET" ]]; then
  echo "Usage: $0 [--expect-abi <abi> ...] <file.aar | file.so | directory>" >&2
  exit 2
fi

find_readelf() {
  if command -v llvm-readelf >/dev/null 2>&1; then
    command -v llvm-readelf
    return 0
  fi
  if [[ -n "${ANDROID_NDK_HOME:-}" ]]; then
    local candidate
    candidate="$(find "${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt" -maxdepth 4 -name llvm-readelf 2>/dev/null | head -n 1 || true)"
    if [[ -n "$candidate" && -x "$candidate" ]]; then
      echo "$candidate"
      return 0
    fi
  fi
  if command -v readelf >/dev/null 2>&1; then
    command -v readelf
    return 0
  fi
  echo "ERROR: Neither llvm-readelf nor readelf found. Set ANDROID_NDK_HOME or install LLVM/binutils." >&2
  exit 1
}

expected_machine_regex_for_abi() {
  case "$1" in
    arm64-v8a) echo "AArch64" ;;
    x86_64)    echo "(Advanced Micro Devices X86-64|x86-64|AMD x86-64)" ;;
    *)         echo "" ;;
  esac
}

READELF="$(find_readelf)"
TMP_DIR=""
cleanup() {
  if [[ -n "$TMP_DIR" && -d "$TMP_DIR" ]]; then
    rm -rf "$TMP_DIR"
  fi
}
trap cleanup EXIT

SO_FILES=()
if [[ -f "$TARGET" && "$TARGET" == *.aar ]]; then
  command -v unzip >/dev/null 2>&1 || { echo "ERROR: unzip is required to inspect .aar files" >&2; exit 1; }
  TMP_DIR="$(mktemp -d)"
  if ! unzip -q "$TARGET" 'jni/*/*.so' -d "$TMP_DIR"; then
    echo "ERROR: Failed to extract jni/*/*.so from $TARGET" >&2
    exit 1
  fi
  while IFS= read -r -d '' f; do
    SO_FILES+=("$f")
  done < <(find "$TMP_DIR" -name '*.so' -print0 | sort -z)
elif [[ -f "$TARGET" ]]; then
  SO_FILES+=("$TARGET")
elif [[ -d "$TARGET" ]]; then
  while IFS= read -r -d '' f; do
    SO_FILES+=("$f")
  done < <(find "$TARGET" -name '*.so' -print0 | sort -z)
else
  echo "ERROR: Target not found: $TARGET" >&2
  exit 1
fi

if [[ ${#SO_FILES[@]} -eq 0 ]]; then
  echo "ERROR: No .so files found in $TARGET" >&2
  exit 1
fi

FAILED=0

if [[ ${#EXPECTED_ABIS[@]} -gt 0 && -n "$TMP_DIR" ]]; then
  for abi in "${EXPECTED_ABIS[@]}"; do
    if ! find "${TMP_DIR}/jni/${abi}" -maxdepth 1 -name '*.so' -print -quit 2>/dev/null | grep -q .; then
      echo "ERROR: Expected ABI '${abi}' native library (jni/${abi}/*.so) was NOT found in ${TARGET}" >&2
      FAILED=1
    fi
  done
fi

echo "Using readelf: ${READELF}"
for so in "${SO_FILES[@]}"; do
  rel_path="$so"
  if [[ -n "$TMP_DIR" ]]; then
    rel_path="${so#"${TMP_DIR}/"}"
  fi
  so_size="$(stat -c%s "$so" 2>/dev/null || wc -c < "$so" | tr -d ' ')"
  echo "Checking ELF binary: ${rel_path} (${so_size} bytes)"

  header="$("$READELF" -h "$so" 2>/dev/null || true)"
  if [[ -z "$header" ]]; then
    echo "  FAIL: Unable to read ELF header of ${rel_path}" >&2
    FAILED=1
    continue
  fi
  if ! grep -qE 'Class:[[:space:]]+ELF64' <<< "$header"; then
    echo "  FAIL: ${rel_path} is not ELF64" >&2
    FAILED=1
  fi

  abi_name="$(basename "$(dirname "$rel_path")")"
  machine_re="$(expected_machine_regex_for_abi "$abi_name")"
  if [[ -n "$machine_re" ]]; then
    if ! grep -qE "Machine:[[:space:]]+${machine_re}" <<< "$header"; then
      machine_line="$(grep -E 'Machine:' <<< "$header" || echo 'unknown')"
      echo "  FAIL: Unexpected ELF machine for ABI '${abi_name}': ${machine_line}" >&2
      FAILED=1
    else
      echo "  OK:   ELF64 machine matches ABI '${abi_name}'"
    fi
  fi

  load_lines="$("$READELF" -lW "$so" 2>/dev/null | grep -E '^[[:space:]]*LOAD[[:space:]]' || true)"
  if [[ -z "$load_lines" ]]; then
    echo "  FAIL: No LOAD segments found in ${rel_path}" >&2
    FAILED=1
    continue
  fi

  seg_count=0
  min_seen=0
  while IFS= read -r line; do
    seg_count=$((seg_count + 1))
    raw_align="$(echo "$line" | awk '{print $NF}')"
    if [[ "$raw_align" == 0x* || "$raw_align" == 0X* ]]; then
      align_dec=$((raw_align))
    elif [[ "$raw_align" =~ ^2\*\*([0-9]+)$ ]]; then
      exp="${BASH_REMATCH[1]}"
      align_dec=$((1 << exp))
    else
      echo "  FAIL: Unable to parse LOAD alignment '${raw_align}' from: ${line}" >&2
      FAILED=1
      continue
    fi

    if (( align_dec <= 0 || (align_dec & (align_dec - 1)) != 0 )); then
      printf "  FAIL: LOAD[%d] alignment %s (%d bytes) is not a positive power of two\n" "$seg_count" "$raw_align" "$align_dec" >&2
      FAILED=1
      continue
    fi

    if (( min_seen == 0 || align_dec < min_seen )); then
      min_seen="$align_dec"
    fi

    if (( align_dec < MIN_ALIGN )); then
      printf "  FAIL: LOAD[%d] alignment %s (%d bytes) < %d bytes\n" "$seg_count" "$raw_align" "$align_dec" "$MIN_ALIGN" >&2
      FAILED=1
    else
      printf "  OK:   LOAD[%d] alignment %s (%d bytes)\n" "$seg_count" "$raw_align" "$align_dec"
    fi
  done <<< "$load_lines"
  echo "  Summary: ${rel_path} | segments=${seg_count} min_align=${min_seen} bytes"
done

if (( FAILED != 0 )); then
  echo "ELF 16 KB alignment verification FAILED for ${TARGET}." >&2
  exit 1
fi

echo "ELF 16 KB alignment verification PASSED for ${TARGET} (${#SO_FILES[@]} library file(s))."
