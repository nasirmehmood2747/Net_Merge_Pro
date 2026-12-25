#!/usr/bin/env bash
set -euo pipefail

# Generates an authoritative dependency, build-tag linkage, and license inventory
# for go/netmergeengine (Phase A1.4).
#
# Usage:
#   ./scripts/generate_dependency_report.sh [--out-dir ci-diagnostics] [--aar-dir dist]

OUT_DIR="ci-diagnostics"
AAR_DIR=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --out-dir)
      OUT_DIR="$2"
      shift 2
      ;;
    --aar-dir)
      AAR_DIR="$2"
      shift 2
      ;;
    -h|--help)
      echo "Usage: $0 [--out-dir <dir>] [--aar-dir <dir>]"
      exit 0
      ;;
    *)
      echo "ERROR: Unknown argument '$1'." >&2
      exit 2
      ;;
  esac
done

mkdir -p "${OUT_DIR}"

echo "=== 1. Direct and transitive modules (go list -m all / -json) ==="
go list -m all > "${OUT_DIR}/go-modules.txt"
go list -m -json all > "${OUT_DIR}/go-modules.json"

echo "=== 2. Package dependency graph: default Android build vs -tags gvisor ==="
go list -deps . | sort -u > "${OUT_DIR}/deps-default.txt"
go list -tags gvisor -deps . | sort -u > "${OUT_DIR}/deps-gvisor.txt"
go list -tags tools -deps . | sort -u > "${OUT_DIR}/deps-tools.txt"

python3 - "${OUT_DIR}" "${AAR_DIR}" <<'PY'
import json, os, shutil, subprocess, sys, tempfile, zipfile

out_dir = sys.argv[1]
aar_dir = sys.argv[2]

def read_lines(path):
    if not os.path.isfile(path):
        return []
    with open(path, "r", encoding="utf-8") as f:
        return [l.strip() for l in f if l.strip()]

def parse_json_stream(path):
    objs = []
    if not os.path.isfile(path):
        return objs
    with open(path, "r", encoding="utf-8") as f:
        data = f.read()
    dec = json.JSONDecoder()
    idx = 0
    n = len(data)
    while idx < n:
        while idx < n and data[idx].isspace():
            idx += 1
        if idx >= n:
            break
        obj, idx = dec.raw_decode(data, idx)
        objs.append(obj)
    return objs

modules = parse_json_stream(os.path.join(out_dir, "go-modules.json"))
default_deps = read_lines(os.path.join(out_dir, "deps-default.txt"))
gvisor_deps = read_lines(os.path.join(out_dir, "deps-gvisor.txt"))
tools_deps = read_lines(os.path.join(out_dir, "deps-tools.txt"))

default_gvisor = [d for d in default_deps if d.startswith("gvisor.dev/gvisor")]
gvisor_tag_gvisor = [d for d in gvisor_deps if d.startswith("gvisor.dev/gvisor")]
default_mobile = [d for d in default_deps if d.startswith("golang.org/x/mobile")]
tools_mobile = [d for d in tools_deps if d.startswith("golang.org/x/mobile")]

def detect_license(mod_dir):
    if not mod_dir or not os.path.isdir(mod_dir):
        return "UNKNOWN (no local Dir)"
    for name in sorted(os.listdir(mod_dir)):
        low = name.lower()
        if low.startswith("license") or low.startswith("copying") or low.startswith("notice"):
            p = os.path.join(mod_dir, name)
            if os.path.isfile(p):
                try:
                    head = open(p, "r", encoding="utf-8", errors="ignore").read(4096)
                except OSError:
                    continue
                if "Apache License" in head and "Version 2.0" in head:
                    return f"Apache-2.0 ({name})"
                if "Redistribution and use in source and binary forms" in head:
                    return f"BSD-style ({name})"
                if "Permission is hereby granted, free of charge" in head:
                    return f"MIT ({name})"
                if "Mozilla Public License" in head:
                    return f"MPL ({name})"
                if "ISC License" in head:
                    return f"ISC ({name})"
                return f"REVIEW ({name})"
    return "UNKNOWN (no LICENSE file found)"

lines = []
lines.append("# NetMergePro Go Engine — Dependency & License Report (Phase A1.4)")
lines.append("")
lines.append("## Summary")
lines.append(f"- Total modules in graph (`go list -m all`): {len(modules)}")
lines.append(f"- `gvisor.dev/gvisor` packages in DEFAULT Android build (`go list -deps .`): {len(default_gvisor)}")
lines.append(f"- `gvisor.dev/gvisor` packages under `-tags gvisor`: {len(gvisor_tag_gvisor)}")
lines.append(f"- `golang.org/x/mobile` packages in DEFAULT Android build: {len(default_mobile)}")
lines.append(f"- `golang.org/x/mobile` packages under `-tags tools`: {len(tools_mobile)}")
lines.append("")
lines.append("## Module Inventory (Direct + Transitive)")
lines.append("| Module | Version | Indirect | License | Default Build Linked? |")
lines.append("| --- | --- | --- | --- | --- |")

for m in modules:
    path = m.get("Path", "")
    if m.get("Main"):
        continue
    ver = m.get("Version", "")
    indirect = "yes" if m.get("Indirect") else "no (direct)"
    lic = detect_license(m.get("Dir", ""))
    in_default = any(d == path or d.startswith(path + "/") for d in default_deps)
    linked_label = "YES (default)" if in_default else "NO (build/tag-only)"
    lines.append(f"| `{path}` | `{ver}` | {indirect} | {lic} | {linked_label} |")

if aar_dir and os.path.isdir(aar_dir):
    lines.append("")
    lines.append("## Compiled Native Library Binary Check (`libgojni.so`)")
    go_bin = shutil.which("go")
    for fname in sorted(os.listdir(aar_dir)):
        if not fname.endswith(".aar"):
            continue
        aar_path = os.path.join(aar_dir, fname)
        tmp = tempfile.mkdtemp(prefix="nmp_dep_so_")
        try:
            with zipfile.ZipFile(aar_path, "r") as zf:
                so_entries = [n for n in zf.namelist() if n.startswith("jni/") and n.endswith(".so")]
                for entry in sorted(so_entries):
                    extracted = zf.extract(entry, tmp)
                    lines.append(f"### `{fname}` -> `{entry}`")
                    if go_bin:
                        res = subprocess.run([go_bin, "version", "-m", extracted], capture_output=True, text=True)
                        if res.returncode == 0 and res.stdout.strip():
                            has_gvisor = "gvisor.dev/gvisor" in res.stdout
                            lines.append(f"- `go version -m` contains `gvisor.dev/gvisor`: **{has_gvisor}**")
                            for bline in res.stdout.splitlines():
                                if bline.strip().startswith(("path", "mod", "dep", "build")):
                                    lines.append(f"  - `{bline.strip()}`")
                        else:
                            lines.append(f"- `go version -m` unavailable: {res.stderr.strip() or 'no buildinfo'}")
                    # Raw byte check for gVisor module path
                    raw = open(extracted, "rb").read()
                    lines.append(f"- Raw binary contains `gvisor.dev/gvisor`: **{b'gvisor.dev/gvisor' in raw}**")
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

report_path = os.path.join(out_dir, "dependency-report.txt")
with open(report_path, "w", encoding="utf-8") as f:
    f.write("\n".join(lines) + "\n")
print("\n".join(lines))
PY

echo "Dependency report written to ${OUT_DIR}/dependency-report.txt"
