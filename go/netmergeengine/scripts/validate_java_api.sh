#!/usr/bin/env bash
set -euo pipefail

# Automated gomobile Java API contract validator for go/netmergeengine (Phase A1.3.2).
#
# Checks:
#   1. All expected Java binding classes exist under <gobind-java-dir>.
#   2. Every required Android-facing public method exists in the generated Java API.
#   3. Every `// skipped (constructor|function|method|field|variable|const) ...` comment
#      in the generated Java files matches the explicit internal-only allowlist.
#      Any unexplained or newly skipped API fails the check immediately.
#   4. Optionally compiles all generated Java sources against Android API android.jar
#      with `-source 1.8 -target 1.8` (mandatory when --require-javac is passed).
#
# Usage:
#   ./scripts/validate_java_api.sh [--require-javac] [--android-api 29] <gobind-java-dir>

REQUIRE_JAVAC=0
ANDROID_API="${ANDROID_API:-29}"
JAVA_DIR=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --require-javac)
      REQUIRE_JAVAC=1
      shift
      ;;
    --android-api)
      if [[ $# -lt 2 ]]; then
        echo "ERROR: --android-api requires an API level (e.g. 29)." >&2
        exit 2
      fi
      ANDROID_API="$2"
      shift 2
      ;;
    -h|--help)
      echo "Usage: $0 [--require-javac] [--android-api <level>] <gobind-java-dir>"
      exit 0
      ;;
    -*)
      echo "ERROR: Unknown option '$1'." >&2
      exit 2
      ;;
    *)
      if [[ -n "$JAVA_DIR" ]]; then
        echo "ERROR: Unexpected extra argument '$1'." >&2
        exit 2
      fi
      JAVA_DIR="$1"
      shift
      ;;
  esac
done

if [[ -z "$JAVA_DIR" || ! -d "$JAVA_DIR" ]]; then
  echo "ERROR: Valid <gobind-java-dir> is required (got '${JAVA_DIR}')." >&2
  exit 2
fi

python3 - "$JAVA_DIR" <<'PY'
import os, re, sys

java_dir = sys.argv[1]
pkg_dir = os.path.join(java_dir, "netmergeengine")
if not os.path.isdir(pkg_dir):
    print(f"ERROR: Missing generated package directory: {pkg_dir}", file=sys.stderr)
    sys.exit(1)

REQUIRED_CLASSES = [
    "Netmergeengine.java",
    "EngineConfig.java",
    "FlowDecision.java",
    "HostCallback.java",
    "Engine.java",
    "MetricsCollector.java",
    "SessionRegistry.java",
    "PolicyStore.java",
    "PacketStack.java",
    "EngineInfo.java",
    "MetricsSnapshot.java",
    "ActiveConnectionInfo.java",
    "NetworkDescriptor.java",
    "NetworkPolicy.java",
]

REQUIRED_METHODS = {
    "Netmergeengine.java": [
        "start",
        "stop",
        "isRunning",
        "setNetworks",
        "setNetworkPolicy",
        "getConfiguredNetworks",
        "getNetworkPolicy",
        "defaultNetworkPolicyJSON",
        "defaultEngineConfig",
        "closeNetworkSessions",
        "closeSessionById",
        "getMetrics",
        "getActiveConnections",
        "getEngineInfo",
    ],
    "HostCallback.java": [
        "allocateFlow",
        "reallocateExcluding",
        "protectAndBind",
        "onFlowEstablished",
        "onFlowClosed",
        "onFlowFailed",
        "onDnsEvent",
        "onLog",
    ],
    "Engine.java": [
        "start",
        "stop",
        "isRunning",
        "setNetworks",
        "setNetworkPolicy",
        "getConfiguredNetworks",
        "getNetworkPolicy",
        "closeNetworkSessions",
        "closeSessionById",
        "getMetrics",
        "getActiveConnections",
    ],
    "SessionRegistry.java": [
        "tcpCount",
        "udpCount",
        "snapshotJSON",
        "closeById",
        "closeByNetwork",
        "closeAll",
        "unregister",
    ],
    "MetricsCollector.java": [
        "reset",
        "setRunning",
        "setActiveCounts",
        "recordProtectFailure",
        "recordBindFailure",
        "recordEngineError",
        "setLastError",
        "snapshotJSON",
    ],
    "PolicyStore.java": [
        "setNetworks",
        "setPolicy",
        "networksJSON",
        "policyJSON",
        "clear",
    ],
    "PacketStack.java": [
        "start",
        "stop",
        "closeNetworkSessions",
        "closeSessionById",
        "isForwardingImplemented",
    ],
    "EngineConfig.java": [
        "validate",
    ],
}

# Explicit allowlist of intentionally internal-only / JSON-wrapped Go symbols.
# Format: (kind, symbol_name) -> justification
ALLOWLISTED_SKIPS = {
    ("constructor", "Engine.NewEngine"): "internal Go factory seam taking PacketStackFactory func",
    ("function", "NewEngine"): "internal Go factory seam taking PacketStackFactory func",
    ("function", "DefaultNetworkPolicy"): "returns Go value struct; Java uses Netmergeengine.defaultNetworkPolicyJSON()",
    ("method", "SessionRegistry.Register"): "internal Go registration taking value struct + func() closeFn",
    ("method", "SessionRegistry.Snapshot"): "returns []ActiveConnectionInfo; Java uses snapshotJSON() / getActiveConnections()",
    ("method", "MetricsCollector.Snapshot"): "returns value struct; Java uses snapshotJSON() / getMetrics()",
    ("field", "NetworkDescriptor.Ipv4DnsServers"): "[]string slice; full JSON passed via setNetworks/getConfiguredNetworks",
    ("field", "NetworkDescriptor.Ipv6DnsServers"): "[]string slice; full JSON passed via setNetworks/getConfiguredNetworks",
    ("field", "NetworkPolicy.EnabledTypes"): "[]string slice; full JSON via setNetworkPolicy/getNetworkPolicy/defaultNetworkPolicyJSON",
    ("field", "NetworkPolicy.Weights"): "map[string]int; full JSON via setNetworkPolicy/getNetworkPolicy/defaultNetworkPolicyJSON",
    ("field", "NetworkPolicy.Priorities"): "map[string]int; full JSON via setNetworkPolicy/getNetworkPolicy/defaultNetworkPolicyJSON",
}

errors = []

print("=== 1. Checking required Java classes ===")
for cls in REQUIRED_CLASSES:
    p = os.path.join(pkg_dir, cls)
    if os.path.isfile(p):
        print(f"  OK: {cls}")
    else:
        print(f"  FAIL: missing {cls}", file=sys.stderr)
        errors.append(f"Missing class: {cls}")

print("=== 2. Checking required Android-facing Java methods ===")
for cls, methods in REQUIRED_METHODS.items():
    p = os.path.join(pkg_dir, cls)
    if not os.path.isfile(p):
        continue
    with open(p, "r", encoding="utf-8") as f:
        src = f.read()
    for m in methods:
        # Match public [static|final|abstract|native]* <return> <method>(
        pat = rf"^\s*public\s+(?:(?:static|final|abstract|native)\s+)*[\w.<>\[\]]+\s+{re.escape(m)}\s*\("
        if re.search(pat, src, re.M):
            print(f"  OK: {cls}.{m}()")
        else:
            print(f"  FAIL: missing public method {cls}.{m}()", file=sys.stderr)
            errors.append(f"Missing method: {cls}.{m}()")

print("=== 3. Auditing all `// skipped ...` warnings against allowlist ===")
skip_re = re.compile(r"//\s*skipped\s+(constructor|function|method|field|variable|const)\s+([A-Za-z0-9_.]+)")
seen_skips = {}
unexpected_skips = []

for root, _, files in sorted(os.walk(java_dir)):
    for fname in sorted(files):
        if not fname.endswith(".java"):
            continue
        fpath = os.path.join(root, fname)
        rel = os.path.relpath(fpath, java_dir)
        with open(fpath, "r", encoding="utf-8") as f:
            for lineno, line in enumerate(f, 1):
                match = skip_re.search(line)
                if not match:
                    continue
                kind, sym = match.group(1), match.group(2)
                key = (kind, sym)
                if key in ALLOWLISTED_SKIPS:
                    if key not in seen_skips:
                        seen_skips[key] = f"{rel}:{lineno}"
                        print(f"  ALLOWLISTED: {kind} {sym} ({rel}:{lineno}) — {ALLOWLISTED_SKIPS[key]}")
                else:
                    msg = f"Unexpected skipped {kind} {sym} at {rel}:{lineno}: {line.strip()}"
                    print(f"  FAIL: {msg}", file=sys.stderr)
                    unexpected_skips.append(msg)
                    errors.append(msg)

print(f"Allowlisted skips observed: {len(seen_skips)} | Unexpected skips: {len(unexpected_skips)}")

if errors:
    print(f"Java API contract validation FAILED ({len(errors)} issue(s)).", file=sys.stderr)
    sys.exit(1)

print("Java API contract validation PASSED.")
PY

echo "=== 4. Compiling generated Java bindings against Android API ${ANDROID_API} ==="
ANDROID_JAR=""
if [[ -n "${ANDROID_HOME:-}" && -f "${ANDROID_HOME}/platforms/android-${ANDROID_API}/android.jar" ]]; then
  ANDROID_JAR="${ANDROID_HOME}/platforms/android-${ANDROID_API}/android.jar"
fi

if ! command -v javac >/dev/null 2>&1 || [[ -z "$ANDROID_JAR" ]]; then
  if (( REQUIRE_JAVAC != 0 )); then
    echo "ERROR: --require-javac set, but javac or ANDROID_HOME/platforms/android-${ANDROID_API}/android.jar is missing." >&2
    exit 1
  fi
  echo "SKIP: javac or android.jar (API ${ANDROID_API}) not available in this environment."
  exit 0
fi

TMP_CLASSES="$(mktemp -d)"
trap 'rm -rf "${TMP_CLASSES}"' EXIT

JAVA_FILES=()
while IFS= read -r -d '' f; do
  JAVA_FILES+=("$f")
done < <(find "$JAVA_DIR" -name '*.java' -print0 | sort -z)

if [[ ${#JAVA_FILES[@]} -eq 0 ]]; then
  echo "ERROR: No .java files found under ${JAVA_DIR}." >&2
  exit 1
fi

echo "Compiling ${#JAVA_FILES[@]} Java file(s) with bootclasspath ${ANDROID_JAR} (-source 1.8 -target 1.8)..."
javac -source 1.8 -target 1.8 -bootclasspath "${ANDROID_JAR}" -d "${TMP_CLASSES}" "${JAVA_FILES[@]}"
echo "Generated Java bindings compiled cleanly against Android API ${ANDROID_API}."
