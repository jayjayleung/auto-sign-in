"""Persist only the check-in safety records on ephemeral Actions runners."""
import json
import os
from pathlib import Path
import re
import sys

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

ALLOWED = re.compile(
    r"watcha/[a-f0-9]{12}/watcha-(?:restriction|warning|review-ledger)\.json"
    r"|siemens-(?:ran|signed|challenge|coin-notices|story-reviews|story-streak)-[a-f0-9]{12}\.txt"
)
VERSION = b"auto-sign-in/safety/v1"


def cipher():
    secret = os.environ.get("SIGNIN_STATE_KEY", "")
    if not re.fullmatch(r"[0-9a-fA-F]{64}", secret):
        raise ValueError("SIGNIN_STATE_KEY must be 32 random bytes in hex")
    return AESGCM(bytes.fromhex(secret))


def save(root, archive):
    records = {}
    for pattern in ("watcha/*/watcha-*.json", "siemens-*.txt"):
        for path in root.glob(pattern):
            name = path.relative_to(root).as_posix()
            if ALLOWED.fullmatch(name):
                if path.is_symlink() or not path.resolve().is_relative_to(root.resolve()):
                    raise ValueError("invalid state path")
                records[name] = path.read_text(encoding="utf-8")
    nonce = os.urandom(12)
    payload = cipher().encrypt(nonce, json.dumps(records).encode(), VERSION)
    temp = archive.with_suffix(".tmp")
    temp.write_bytes(nonce + payload)
    temp.replace(archive)


def restore(root, archive):
    data = archive.read_bytes()
    raw = cipher().decrypt(data[:12], data[12:], VERSION)
    records = json.loads(raw)
    for name, text in records.items():
        if not ALLOWED.fullmatch(name) or not isinstance(text, str):
            raise ValueError("invalid safety archive")
    for name, text in records.items():
        target = root / name
        target.parent.mkdir(parents=True, exist_ok=True)
        temp = target.with_suffix(".tmp")
        temp.write_text(text, encoding="utf-8")
        temp.replace(target)


if __name__ == "__main__":
    os.umask(0o077)
    directory = Path(os.environ["RUNNER_TEMP"]) / "signin-runtime" / "auto-sign-in"
    backup = Path(os.environ["RUNNER_TEMP"]) / "signin-safety.bin"
    {"save": save, "restore": restore}[sys.argv[1]](directory, backup)
