#!/usr/bin/env python3
"""Validate local build outputs and write a release manifest. No remote actions."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent
TOOLS = ROOT.parent / "blender-mcp-tools"
APK = ROOT / "app/build/outputs/apk/debug/app-debug.apk"
CERT = "e4e8657c00d7a479b315b36a13c2b9998af18faee1d371d2b5bf2b1e0cdb7e57"
RELAY = ("server.py", "capture.py", "state.py", "chunk_transfer.py", "admin.py", "requirements.txt", "spatial.py")

def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def run(args, env=None):
    return subprocess.check_output(args, cwd=ROOT, env=env, text=True)

def require(condition, message):
    if not condition:
        raise RuntimeError(message)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check-only", action="store_true", help="validate existing Android build; do not write manifest")
    args = parser.parse_args()
    config = (ROOT / "app/build.gradle.kts").read_text()
    version = re.search(r'versionName\s*=\s*"([0-9]+\.[0-9]+\.[0-9]+(?:-dev)?)"', config).group(1)
    code = int(re.search(r'versionCode\s*=\s*(\d+)', config).group(1))
    env = dict(os.environ, JAVA_HOME=str(TOOLS / "jdk"))
    env["PATH"] = str(TOOLS / "jdk/bin") + ":" + env["PATH"]
    sdk = TOOLS / "sdk/build-tools/34.0.0"
    require(APK.is_file(), "APK missing; build first")
    badging = run([str(sdk / "aapt"), "dump", "badging", str(APK)], env)
    require("name='com.sihoo.blendermcp'" in badging and f"versionCode='{code}'" in badging and f"versionName='{version}'" in badging, "APK version mismatch")
    signed = run([str(sdk / "apksigner"), "verify", "--print-certs", str(APK)], env)
    require(f"certificate SHA-256 digest: {CERT}" in signed, "Unexpected APK signing certificate")
    sources = [p for p in (ROOT / "app/src").rglob("*") if p.is_file() and not p.name.startswith(".") and ".pre-" not in p.name and ".mcp-backup-" not in p.name]
    sources += [ROOT / "app/build.gradle.kts", ROOT / "build.gradle.kts", ROOT / "settings.gradle.kts"]
    sources = [p for p in sources if p.is_file()]
    newest = max(p.stat().st_mtime for p in sources)
    require(APK.stat().st_mtime >= newest, "APK older than app sources; rebuild required")
    reports = sorted((ROOT / "app/build/test-results/testDebugUnitTest").glob("TEST-*.xml"))
    require(reports and all(p.stat().st_mtime >= newest for p in reports), "Missing or stale Android test reports; rerun tests")
    suites = [ET.parse(p).getroot() for p in reports]
    stats = {k: sum(int(s.get(k, "0")) for s in suites) for k in ("tests", "failures", "errors", "skipped")}
    require(stats["tests"] > 0 and stats["failures"] == stats["errors"] == stats["skipped"] == 0, "Android test gate failed")
    relay_before = {name: sha(ROOT / "relay" / name) for name in RELAY}
    subprocess.run([str(TOOLS / "relay-venv/bin/python"), "-m", "unittest", "discover", "-s", "relay", "-p", "test*.py"], cwd=ROOT, check=True)
    require(relay_before == {name: sha(ROOT / "relay" / name) for name in RELAY}, "Relay sources changed during tests")
    manifest = {"version": version, "version_code": code, "android_tests": stats, "relay_test_exit": 0,
                "apk": {"path": str(APK), "size": APK.stat().st_size, "sha256": sha(APK), "certificate_sha256": CERT},
                "relay_sha256": relay_before, "deployment": "not performed"}
    data = json.dumps(manifest, indent=2) + "\n"
    if not args.check_only:
        out = ROOT / ".release-manifests" / f"blender-mcp-v{version.removesuffix('-dev')}-manifest.json"
        out.parent.mkdir(mode=0o700, exist_ok=True)
        with tempfile.NamedTemporaryFile(mode="w", dir=out.parent, delete=False) as f:
            temp = Path(f.name)
            f.write(data)
        try:
            os.replace(temp, out)
        finally:
            temp.unlink(missing_ok=True)
        print("Manifest:", out)
    print(data, end="")

if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, OSError, subprocess.CalledProcessError, ValueError, AttributeError, ET.ParseError) as exc:
        sys.exit(f"Release check failed: {exc}")
