#!/usr/bin/env python3
"""Run local relay checks and send a bounded bundle to the restricted Oracle receiver."""
import hashlib
import io
import json
import os
import re
import subprocess
import sys
import tarfile
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
KEY = Path.home() / ".ssh/blender-mcp-deploy"
KNOWN_HOSTS = Path.home() / ".ssh/known_hosts_blender_mcp"
HOST = "jsaur.duckdns.org"
HOST_FINGERPRINT = "SHA256:Zwl/LvlqzZ1BR+Yue9Ol7hLj9c6MFvNHqsJ4k4KLNUg"
PYTHON = Path("/home/kimsihoo/project/blender-mcp-tools/relay-venv/bin/python")


def run(args, **kwargs):
    subprocess.run(args, cwd=ROOT, check=True, **kwargs)


def main():
    dry_run = sys.argv[1:] == ["--check"]
    remote_check = sys.argv[1:] == ["--check-remote"]
    if sys.argv[1:] and not (dry_run or remote_check):
        raise RuntimeError("supported options: --check, --check-remote")
    python = str(PYTHON if PYTHON.exists() else Path(sys.executable))
    run([python, "-m", "py_compile", "relay/server.py", "relay/capture.py", "relay/spatial.py"])
    test_env = dict(os.environ)
    test_env["PYTHONPATH"] = os.pathsep.join(filter(None, [str(ROOT / "relay"), test_env.get("PYTHONPATH", "")]))
    run([python, "-m", "unittest", "relay.test_local", "relay.test_capture", "relay.test_multidevice", "relay.test_chunk_transfer", "relay.test_spatial", "relay.test_deploy_receiver"], env=test_env)

    gradle = (ROOT / "app/build.gradle.kts").read_text()
    match = re.search(r'versionName\s*=\s*"([A-Za-z0-9][A-Za-z0-9._-]{0,40})"', gradle)
    if not match:
        raise RuntimeError("app versionName not found")
    version = match.group(1)
    names = ("server.py", "capture.py", "spatial.py")
    files = {name: (ROOT / "relay" / name).read_bytes() for name in names}
    manifest = {"version": version, "files": {name: hashlib.sha256(data).hexdigest() for name, data in files.items()}}
    if remote_check:
        manifest["mode"] = "validate"
    bundle = io.BytesIO()
    with tarfile.open(fileobj=bundle, mode="w:gz") as archive:
        for name, data in files.items():
            info = tarfile.TarInfo(name)
            info.size = len(data)
            info.mode = 0o600
            archive.addfile(info, io.BytesIO(data))
        raw = json.dumps(manifest, sort_keys=True, separators=(",", ":")).encode()
        info = tarfile.TarInfo("manifest.json")
        info.size = len(raw)
        info.mode = 0o600
        archive.addfile(info, io.BytesIO(raw))

    if dry_run:
        print(json.dumps({"ok": True, "mode": "check_only", "version": version, "files": manifest["files"]}, sort_keys=True))
        return

    if not KEY.is_file() or KEY.stat().st_mode & 0o077:
        raise RuntimeError("restricted deploy key missing or permissions are too broad")
    scan = subprocess.run(["ssh-keyscan", "-T", "5", "-t", "ed25519", HOST], capture_output=True, text=True, check=True)
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8") as keyfile:
        keyfile.write(scan.stdout)
        keyfile.flush()
        fingerprint = subprocess.check_output(["ssh-keygen", "-lf", keyfile.name], text=True).split()[1]
    if fingerprint != HOST_FINGERPRINT:
        raise RuntimeError("Oracle SSH host key fingerprint changed")
    KNOWN_HOSTS.write_text(scan.stdout)
    KNOWN_HOSTS.chmod(0o600)

    ssh = ["ssh", "-T", "-i", str(KEY), "-o", "IdentitiesOnly=yes", "-o", "BatchMode=yes",
           "-o", "StrictHostKeyChecking=yes", "-o", "GlobalKnownHostsFile=/dev/null",
           "-o", f"UserKnownHostsFile={KNOWN_HOSTS}", "-o", "HostKeyAlgorithms=ssh-ed25519",
           "-o", "ClearAllForwardings=yes", "-o", "ConnectTimeout=10", f"opc@{HOST}"]
    result = subprocess.run(ssh, input=bundle.getvalue(), capture_output=True, timeout=90)
    if result.stdout:
        sys.stdout.write(result.stdout.decode("utf-8", errors="replace"))
    if result.returncode:
        if result.stderr:
            sys.stderr.write(result.stderr.decode("utf-8", errors="replace"))
        raise RuntimeError(f"Oracle deployment failed (ssh exit {result.returncode})")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"deploy stopped: {error}", file=sys.stderr)
        raise SystemExit(1)
