import hashlib
import io
import json
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from relay import deploy_receiver


def make_bundle(names=None, wrong_hash=False, mode=None):
    files = {"server.py": b"print('server')", "capture.py": b"print('capture')", "spatial.py": b"ACTIONS=()"}
    manifest = {"version": "0.13.6-dev", "files": {name: hashlib.sha256(data).hexdigest() for name, data in files.items()}}
    if mode:
        manifest["mode"] = mode
    if wrong_hash:
        manifest["files"]["server.py"] = "0" * 64
    bundle = io.BytesIO()
    with tarfile.open(fileobj=bundle, mode="w:gz") as archive:
        for name, data in files.items():
            info = tarfile.TarInfo(name)
            info.size = len(data)
            archive.addfile(info, io.BytesIO(data))
        if names:
            for name in names:
                info = tarfile.TarInfo(name)
                info.size = 1
                archive.addfile(info, io.BytesIO(b"x"))
        raw = json.dumps(manifest).encode()
        info = tarfile.TarInfo("manifest.json")
        info.size = len(raw)
        archive.addfile(info, io.BytesIO(raw))
    return bundle.getvalue(), files


class DeployReceiverTest(unittest.TestCase):
    def read_bundle(self, raw):
        fake_stdin = type("Input", (), {"buffer": io.BytesIO(raw)})()
        with patch("sys.stdin", fake_stdin):
            return deploy_receiver.read_bundle()

    def test_valid_bundle(self):
        raw, files = make_bundle()
        version, actual, mode = self.read_bundle(raw)
        self.assertEqual(version, "0.13.6-dev")
        self.assertEqual(actual, files)
        self.assertEqual(mode, "deploy")

    def test_remote_validation_mode_does_not_default_to_deploy(self):
        raw, files = make_bundle(mode="validate")
        version, actual, mode = self.read_bundle(raw)
        self.assertEqual(version, "0.13.6-dev")
        self.assertEqual(actual, files)
        self.assertEqual(mode, "validate")

    def test_hash_mismatch_rejected(self):
        raw, _ = make_bundle(wrong_hash=True)
        with self.assertRaisesRegex(ValueError, "bundle_hash"):
            self.read_bundle(raw)

    def test_extra_path_rejected(self):
        raw, _ = make_bundle(names=["../outside"])
        with self.assertRaisesRegex(ValueError, "bundle_files"):
            self.read_bundle(raw)

    def test_discovery_probe_is_valid_python(self):
        compile(deploy_receiver.MCP_DISCOVERY, "mcp-discovery", "exec")

    def test_new_target_is_installed_state_with_safe_default_mode(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "server.py").write_text("old")
            old, modes = deploy_receiver.existing_files(root, {"server.py": b"new", "spatial.py": b"module"})
            self.assertEqual(old, {"server.py": b"old", "spatial.py": None})
            self.assertEqual(modes["spatial.py"], 0o600)

    def test_unchanged_detection_requires_every_target(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "server.py").write_bytes(b"same")
            old, _ = deploy_receiver.existing_files(root, {"server.py": b"same", "spatial.py": b"new"})
            self.assertFalse(deploy_receiver.all_targets_match(old, {"server.py": b"same", "spatial.py": b"new"}))

    def test_rollback_removes_new_file_and_restores_existing(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "server.py").write_bytes(b"old")
            files = {"server.py": b"new", "spatial.py": b"module"}
            old, modes = deploy_receiver.existing_files(root, files)
            (root / "server.py").write_bytes(files["server.py"])
            (root / "spatial.py").write_bytes(files["spatial.py"])
            deploy_receiver.restore_files(root, files, old, modes)
            self.assertEqual((root / "server.py").read_bytes(), b"old")
            self.assertFalse((root / "spatial.py").exists())

    def test_symlink_target_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "spatial.py").symlink_to(root / "outside")
            with self.assertRaisesRegex(RuntimeError, "unsafe_target_file"):
                deploy_receiver.existing_files(root, {"spatial.py": b"module"})


if __name__ == "__main__":
    unittest.main()
