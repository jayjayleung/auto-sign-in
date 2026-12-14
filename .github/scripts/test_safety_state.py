import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from cryptography.exceptions import InvalidTag

from safety_state import restore, save


class SafetyStateTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        base = Path(directory.name)
        self.archive = base / "signin-safety.bin"
        self.source = base / "state"
        self.destination = base / "restored"
        self.account = "watcha/0123456789ab/"
        key = patch.dict(os.environ, SIGNIN_STATE_KEY=os.urandom(32).hex())
        key.start()
        self.addCleanup(key.stop)

    def test_only_safety_markers_survive_round_trip(self):
        allowed = [self.account + "watcha-" + name + ".json"
                   for name in ("review-ledger", "warning", "restriction")]
        allowed += ["siemens-" + name + "-0123456789ab.txt" for name in
                    ("ran", "signed", "challenge", "coin-notices", "story-reviews", "story-streak")]
        excluded = [self.account + "watcha-session.json", self.account + "trials/shot.png",
                    self.account + "watcha-browser/Cookies", "siemens-session-0123456789ab.txt",
                    "logs/today.log", ".env", "history/today.json"]
        for name in allowed + excluded:
            path = self.source / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("test-data:" + name)
        save(self.source, self.archive)
        self.assertNotIn(b"test-data", self.archive.read_bytes())
        restore(self.destination, self.archive)
        for name in allowed:
            self.assertEqual("test-data:" + name, (self.destination / name).read_text())
        for name in excluded:
            self.assertFalse((self.destination / name).exists())

    def test_tampering_or_wrong_key_never_restores(self):
        save(self.source, self.archive)
        with patch.dict(os.environ, SIGNIN_STATE_KEY=os.urandom(32).hex()):
            with self.assertRaises(InvalidTag):
                restore(self.destination, self.archive)
        data = self.archive.read_bytes()
        self.archive.write_bytes(data[:-1] + bytes([data[-1] ^ 1]))
        with self.assertRaises(InvalidTag):
            restore(self.destination, self.archive)
        self.assertFalse(self.destination.exists())

    def test_missing_key_never_uses_login_secrets(self):
        with patch.dict(os.environ, SIGNIN_STATE_KEY="", AI_API_KEY="test", WATCHA_PASSWORD="test"):
            with self.assertRaises(ValueError):
                save(self.source, self.archive)
        self.assertFalse(self.archive.exists())

    def test_refuses_symlink_in_allowlist(self):
        self.source.mkdir()
        (self.source / "siemens-ran-0123456789ab.txt").symlink_to(self.archive)
        with self.assertRaises(ValueError):
            save(self.source, self.archive)
