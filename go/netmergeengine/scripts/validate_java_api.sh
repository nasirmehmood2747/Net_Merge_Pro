#!/usr/bin/env bash
set -euo pipefail

# Frozen Gomobile Java API Contract Validator — go/netmergeengine (Phase A1.4, Contract v1.0.0).
#
# Checks:
#   1. Exact expected set of Java binding classes exist under <gobind-java-dir>/netmergeengine.
#   2. Every frozen Android-facing public method matches exact return type, name, and parameter types
#      (parameter names and `throws` clauses are ignored to remain resilient to gobind formatting).
#   3. Every `// skipped (constructor|function|method|field|variable|const) ...` comment
#      in the generated Java files matches the explicit internal-only allowlist.
#   4. Compiles all generated Java sources against Android API android.jar
#      with `-source 1.8 -target 1.8` (mandatory when --require-javac is passed).
#
# Incompatible changes to any class, signature, or skipped symbol fail CI immediately
# and require an explicit contract version bump in API_CONTRACT.md, contracts.go, and this script.
#
# Usage:
#   ./scripts/validate_java_api.sh [--require-javac] [--android-api 29] <gobind-java-dir>

CONTRACT_VERSION="1.0.0"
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

python3 - "$JAVA_DIR" "$CONTRACT_VERSION" <<'PY'
import os, re, sys

java_dir = sys.argv[1]
contract_version = sys.argv[2]
pkg_dir = os.path.join(java_dir, "netmergeengine")
if not os.path.isdir(pkg_dir):
    print(f"ERROR: Missing generated package directory: {pkg_dir}", file=sys.stderr)
    sys.exit(1)

print(f"=== Validating Frozen Gomobile Java API Contract v{contract_version} ===")

REQUIRED_CLASSES = {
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
}

# Frozen public method signatures:
# class_file -> list of (return_type, method_name, [param_type_1, param_type_2, ...])
# Note: Go `int` and `int64` both map to Java `long` under gobind.
FROZEN_SIGNATURES = {
    "Netmergeengine.java": [
        ("void", "start", ["EngineConfig", "HostCallback"]),
        ("void", "stop", []),
        ("boolean", "isRunning", []),
        ("void", "setNetworks", ["String"]),
        ("void", "setNetworkPolicy", ["String"]),
        ("String", "getConfiguredNetworks", []),
        ("String", "getNetworkPolicy", []),
        ("String", "defaultNetworkPolicyJSON", []),
        ("EngineConfig", "defaultEngineConfig", ["long"]),
        ("long", "closeNetworkSessions", ["String"]),
        ("boolean", "closeSessionById", ["String"]),
        ("String", "getMetrics", []),
        ("String", "getActiveConnections", []),
        ("String", "getEngineInfo", []),
    ],
    "HostCallback.java": [
        ("FlowDecision", "allocateFlow", ["boolean", "boolean", "String", "long", "String", "long"]),
        ("FlowDecision", "reallocateExcluding", ["boolean", "boolean", "String", "long", "String"]),
        ("long", "protectAndBind", ["long", "String", "boolean"]),
        ("void", "onFlowEstablished", ["String", "String"]),
        ("void", "onFlowClosed", ["String", "String", "String", "String", "long", "long"]),
        ("void", "onFlowFailed", ["String", "String", "String"]),
        ("void", "onDnsEvent", ["String", "String"]),
        ("void", "onLog", ["String", "String"]),
    ],
    "Engine.java": [
        ("void", "start", ["EngineConfig", "HostCallback"]),
        ("void", "stop", []),
        ("boolean", "isRunning", []),
        ("void", "setNetworks", ["String"]),
        ("void", "setNetworkPolicy", ["String"]),
        ("String", "getConfiguredNetworks", []),
        ("String", "getNetworkPolicy", []),
        ("long", "closeNetworkSessions", ["String"]),
        ("boolean", "closeSessionById", ["String"]),
        ("String", "getMetrics", []),
        ("String", "getActiveConnections", []),
    ],
    "SessionRegistry.java": [
        ("long", "tcpCount", []),
        ("long", "udpCount", []),
        ("String", "snapshotJSON", []),
        ("boolean", "closeById", ["String"]),
        ("long", "closeByNetwork", ["String"]),
        ("long", "closeAll", []),
        ("void", "unregister", ["String"]),
    ],
    "MetricsCollector.java": [
        ("void", "reset", ["boolean"]),
        ("void", "setRunning", ["boolean"]),
        ("void", "setActiveCounts", ["long", "long"]),
        ("void", "recordProtectFailure", []),
        ("void", "recordBindFailure", []),
        ("void", "recordEngineError", ["String"]),
        ("void", "setLastError", ["String"]),
        ("String", "snapshotJSON", []),
    ],
    "PolicyStore.java": [
        ("void", "setNetworks", ["String"]),
        ("void", "setPolicy", ["String"]),
        ("String", "networksJSON", []),
        ("String", "policyJSON", []),
        ("void", "clear", []),
    ],
    "PacketStack.java": [
        ("void", "start", []),
        ("void", "stop", []),
        ("long", "closeNetworkSessions", ["String"]),
        ("boolean", "closeSessionById", ["String"]),
        ("boolean", "isForwardingImplemented", []),
    ],
    "EngineConfig.java": [
        ("void", "validate", []),
    ],
}

# Explicit allowlist of intentionally internal-only / JSON-wrapped Go symbols.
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

def strip_comments(src):
    return re.sub(r"//.*?$|/\*.*?\*/", "", src, flags=re.S | re.M)

def normalize_type(tok):
    # Strip annotations/final and collapse package prefixes (e.g. java.lang.String -> String)
    tok = re.sub(r"@\w+\s*", "", tok).strip()
    tok = re.sub(r"\bfinal\s+", "", tok).strip()
    tok = tok.split(".")[-1].strip()
    return tok

def extract_public_methods(src):
    clean = strip_comments(src)
    methods = {}
    pat = re.compile(
        r"\bpublic\s+(?:(?:static|final|abstract|native|synchronized)\s+)*"
        r"([\w.<>\[\]]+)\s+([A-Za-z_]\w*)\s*\(([^)]*)\)",
        re.M,
    )
    for m in pat.finditer(clean):
        ret_type = normalize_type(m.group(1))
        name = m.group(2)
        raw_params = m.group(3).strip()
        param_types = []
        if raw_params:
            for part in raw_params.split(","):
                tokens = [t for t in part.strip().split() if t and not t.startswith("@") and t != "final"]
                if tokens:
                    param_types.append(normalize_type(tokens[0]))
        methods.setdefault(name, []).append((ret_type, param_types))
    return methods

errors = []

print("=== 1. Checking exact Java binding class set ===")
actual_classes = {f for f in os.listdir(pkg_dir) if f.endswith(".java")}
for cls in sorted(REQUIRED_CLASSES):
    if cls in actual_classes:
        print(f"  OK: {cls}")
    else:
        print(f"  FAIL: missing {cls}", file=sys.stderr)
        errors.append(f"Missing class: {cls}")

extra_classes = sorted(actual_classes - REQUIRED_CLASSES)
for cls in extra_classes:
    print(f"  FAIL: unexpected extra class in frozen contract: {cls}", file=sys.stderr)
    errors.append(f"Unexpected extra class: {cls}")

print("=== 2. Checking frozen method signatures (return type + parameter types) ===")
for cls, specs in FROZEN_SIGNATURES.items():
    p = os.path.join(pkg_dir, cls)
    if not os.path.isfile(p):
        continue
    with open(p, "r", encoding="utf-8") as f:
        found = extract_public_methods(f.read())
    for ret_expected, name, params_expected in specs:
        candidates = found.get(name, [])
        expected_sig = f"{ret_expected} {name}({', '.join(params_expected)})"
        if (ret_expected, params_expected) in candidates:
            print(f"  OK: {cls}: {expected_sig}")
        elif candidates:
            actual_str = "; ".join(f"{r} {name}({', '.join(ps)})" for r, ps in candidates)
            msg = f"Signature mismatch in {cls}: expected `{expected_sig}`, found `{actual_str}`"
            print(f"  FAIL: {msg}", file=sys.stderr)
            errors.append(msg)
        else:
            msg = f"Missing frozen method in {cls}: `{expected_sig}`"
            print(f"  FAIL: {msg}", file=sys.stderr)
            errors.append(msg)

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
    print(f"Frozen API Contract v{contract_version} validation FAILED ({len(errors)} issue(s)).", file=sys.stderr)
    sys.exit(1)

print(f"Frozen API Contract v{contract_version} validation PASSED.")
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
