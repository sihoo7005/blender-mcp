#!/usr/bin/env python3
"""Restricted SSH receiver: accepts only a validated relay source bundle."""
import hashlib
import io
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import urlopen

ROOT = Path("/home/opc/blender-mcp-relay")
MAX_BUNDLE = 2 * 1024 * 1024
MAX_FILE = {"server.py": 1024 * 1024, "capture.py": 256 * 1024, "spatial.py": 256 * 1024}


class CandidateValidationError(RuntimeError):
    pass
MCP_DISCOVERY = '''
import asyncio,json
import httpx2
from mcp import ClientSession
from mcp.client.streamable_http import streamable_http_client
token=next(x.split("=",1)[1].strip().strip("\\\"") for x in open("/etc/blender-mcp-relay.env") if x.startswith("BLENDER_MCP_CLIENT_TOKEN="))
async def main():
 async with httpx2.AsyncClient(headers={"X-Blender-Relay-Auth":token}) as client:
  async with streamable_http_client("http://127.0.0.1:18777/mcp",http_client=client) as (r,w):
   async with ClientSession(r,w) as session:
    await session.initialize()
    print(json.dumps(sorted(t.name for t in (await session.list_tools()).tools)))
asyncio.run(main())
'''


def digest(data):
    return hashlib.sha256(data).hexdigest()


def read_bundle():
    raw = sys.stdin.buffer.read(MAX_BUNDLE + 1)
    if not raw or len(raw) > MAX_BUNDLE:
        raise ValueError("bundle_size")
    with tarfile.open(fileobj=io.BytesIO(raw), mode="r:gz") as archive:
        members = archive.getmembers()
        if len(members) != len(MAX_FILE) + 1 or {m.name for m in members} != {"manifest.json", *MAX_FILE}:
            raise ValueError("bundle_files")
        files = {}
        for member in members:
            if not member.isfile() or member.size > (16384 if member.name == "manifest.json" else MAX_FILE[member.name]):
                raise ValueError("bundle_member")
            stream = archive.extractfile(member)
            if stream is None:
                raise ValueError("bundle_member")
            files[member.name] = stream.read(member.size + 1)
            if len(files[member.name]) != member.size:
                raise ValueError("bundle_member_size")
    manifest = json.loads(files.pop("manifest.json"))
    if set(manifest) not in ({"version", "files"}, {"version", "files", "mode"}) or not isinstance(manifest["version"], str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,40}", manifest["version"]):
        raise ValueError("bundle_manifest")
    mode = manifest.get("mode", "deploy")
    if mode not in ("deploy", "validate"):
        raise ValueError("bundle_manifest")
    if manifest["files"] != {name: digest(data) for name, data in files.items()}:
        raise ValueError("bundle_hash")
    return manifest["version"], files, mode


def check_candidate(files):
    with tempfile.TemporaryDirectory(prefix="blender-relay-candidate-") as tmp:
        root = Path(tmp)
        for name, data in files.items():
            (root / name).write_bytes(data)
        compile_code = "import pathlib; [compile(p.read_text(),str(p),'exec') for p in map(pathlib.Path,__import__('sys').argv[1:])]"
        try:
            subprocess.run(["/usr/bin/python3.12", "-S", "-c", compile_code, *(str(root / n) for n in files)], check=True, capture_output=True, timeout=10)
        except subprocess.CalledProcessError as error:
            raise CandidateValidationError("candidate_python_compile_failed") from error
        state = root / "state"
        state.mkdir(mode=0o700)
        import_code = "import importlib.util,sys;sys.path[:0]=[sys.argv[1],sys.argv[2]];s=importlib.util.spec_from_file_location('candidate_server',sys.argv[1]+'/server.py');m=importlib.util.module_from_spec(s);s.loader.exec_module(m);assert hasattr(m,'app')"
        env = dict(os.environ, BLENDER_MCP_CLIENT_TOKEN="x" * 64, BLENDER_MCP_STATE_DIR=str(state))
        try:
            subprocess.run(["/home/opc/subtitle-mcp-venv/bin/python", "-c", import_code, tmp, str(ROOT)], env=env, check=True, capture_output=True, timeout=20)
        except subprocess.CalledProcessError as error:
            detail = (error.stderr or b"").decode("utf-8", errors="replace").strip().splitlines()
            kind = detail[-1].split(":", 1)[0] if detail else "ImportError"
            raise CandidateValidationError("candidate_module_import_failed:" + re.sub(r"[^A-Za-z0-9_]+", "", kind)[:40]) from None


def atomic_write(path, data, mode):
    fd, temp = tempfile.mkstemp(prefix=".relay-deploy-", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temp, mode)
        os.replace(temp, path)
    finally:
        if os.path.exists(temp):
            os.unlink(temp)


def existing_files(root, files):
    old, modes = {}, {}
    for name in files:
        path = root / name
        if path.is_symlink() or (path.exists() and not path.is_file()):
            raise RuntimeError("unsafe_target_file")
        old[name] = path.read_bytes() if path.exists() else None
        modes[name] = (path.stat().st_mode & 0o777) if path.exists() else 0o600
    return old, modes


def all_targets_match(old, files):
    return all(old[name] is not None and digest(old[name]) == digest(data) for name, data in files.items())


def restore_files(root, files, old, modes):
    for name in files:
        path = root / name
        if old[name] is None:
            if path.is_file() or path.is_symlink():
                path.unlink()
            elif path.exists():
                raise RuntimeError("unsafe_target_file")
        else:
            atomic_write(path, old[name], modes[name])


def restart():
    subprocess.run(["sudo", "-n", "systemctl", "restart", "blender-mcp-relay.service"], check=True, capture_output=True, timeout=20)
    for _ in range(20):
        result = subprocess.run(["systemctl", "is-active", "blender-mcp-relay.service"], capture_output=True, text=True)
        if result.returncode == 0 and result.stdout.strip() == "active":
            return
        time.sleep(0.5)
    raise RuntimeError("service_inactive")


def health():
    ready = False
    for _ in range(30):
        try:
            urlopen("http://127.0.0.1:18777/mcp", timeout=2)
            raise RuntimeError("unauthenticated_mcp_not_rejected")
        except HTTPError as error:
            if error.code == 401:
                ready = True
                break
            raise RuntimeError("unauthenticated_mcp_status") from None
        except URLError:
            time.sleep(0.5)
    if not ready:
        raise RuntimeError("service_not_ready")
    names = None
    for _ in range(5):
        try:
            proc = subprocess.run(["sudo", "-n", "/home/opc/subtitle-mcp-venv/bin/python", "-c", MCP_DISCOVERY], capture_output=True, text=True, timeout=20)
        except subprocess.TimeoutExpired:
            time.sleep(0.5)
            continue
        if proc.returncode == 0:
            try:
                names = json.loads(proc.stdout.strip().splitlines()[-1])
                if names and len(names) == len(set(names)):
                    break
            except (ValueError, IndexError, json.JSONDecodeError):
                pass
        time.sleep(0.5)
    if not names or len(names) != len(set(names)):
        raise RuntimeError("authenticated_mcp_discovery")
    db = sqlite3.connect(f"file:{ROOT / 'state/state.db'}?mode=ro", uri=True)
    devices = db.execute("SELECT count(*) FROM device").fetchone()[0]
    memory = next(int(line.split()[1]) for line in open("/proc/meminfo") if line.startswith("MemAvailable:"))
    props = subprocess.check_output(["systemctl", "show", "blender-mcp-relay.service", "-p", "MemoryCurrent", "-p", "MemoryMax", "--value"], text=True).splitlines()
    current, limit = int(props[0]), int(props[1])
    if current >= limit:
        raise RuntimeError("service_memory_limit")
    return names, devices, memory, current


def main():
    version, files, mode = read_bundle()
    if not ROOT.is_dir() or not os.access(ROOT, os.W_OK):
        raise RuntimeError("relay_directory_unavailable")
    memory_before = next(int(line.split()[1]) for line in open("/proc/meminfo") if line.startswith("MemAvailable:"))
    if memory_before < 128 * 1024:
        raise RuntimeError("insufficient_available_memory_kib")
    check_candidate(files)
    if mode == "validate":
        print(json.dumps({"ok": True, "mode": "candidate_validated", "version": version, "files": {name: digest(data) for name, data in files.items()}}))
        return
    old, modes = existing_files(ROOT, files)
    if all_targets_match(old, files):
        print(json.dumps({"ok": True, "unchanged": True, "version": version}))
        return
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    backup = ROOT / f"backup-auto-{version}-{stamp}"
    backup.mkdir(mode=0o700)
    try:
        for name, data in old.items():
            if data is not None:
                (backup / name).write_bytes(data)
                os.chmod(backup / name, 0o600)
        (backup / "manifest.json").write_text(json.dumps({name: digest(data) for name, data in old.items() if data is not None}, sort_keys=True))
        os.chmod(backup / "manifest.json", 0o600)
        for name, data in files.items():
            atomic_write(ROOT / name, data, modes[name])
        for name, data in files.items():
            if digest((ROOT / name).read_bytes()) != digest(data):
                raise RuntimeError("installed_hash_mismatch")
        restart()
        names, devices, memory, current = health()
        print(json.dumps({"ok": True, "version": version, "backup": str(backup), "files": {name: digest(data) for name, data in files.items()}, "tools": len(names), "devices": devices, "memory_available_kib": memory, "service_memory_bytes": current}))
    except Exception as error:
        restore_files(ROOT, files, old, modes)
        try:
            restart()
            try:
                health()
                rollback = "restored_and_healthy"
            except Exception:
                rollback = "files_restored_service_active_health_failed"
        except Exception:
            rollback = "files_restored_restart_failed"
        safe_errors = {"insufficient_available_memory_kib", "installed_hash_mismatch", "unauthenticated_mcp_not_rejected", "unauthenticated_mcp_status", "authenticated_mcp_discovery", "service_inactive", "service_memory_limit", "service_not_ready"}
        print(json.dumps({"ok": False, "error": str(error) if str(error) in safe_errors else "deploy_failed:" + type(error).__name__, "backup": str(backup), "rollback": rollback}))
        raise SystemExit(1)


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        known = {"bundle_size", "bundle_files", "bundle_member", "bundle_member_size", "bundle_manifest", "bundle_hash", "relay_directory_unavailable", "insufficient_available_memory_kib"}
        detail = str(error) if isinstance(error, CandidateValidationError) or str(error) in known else "deploy_failed:" + type(error).__name__
        print(json.dumps({"ok": False, "error": detail}))
        raise SystemExit(1)
