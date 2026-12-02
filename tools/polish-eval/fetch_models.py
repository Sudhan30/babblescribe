"""Download the pinned models listed in models.tsv into models/ and verify size and SHA-256.

uv run python fetch_models.py [name ...]
"""

from __future__ import annotations

import hashlib
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def main(names: list[str]) -> int:
    rows = [line.split("\t") for line in (HERE / "models.tsv").read_text().splitlines() if line.strip()]
    status = 0
    for name, repo, commit, filename, size, digest in rows:
        if names and name not in names:
            continue
        dest = HERE / "models" / filename
        dest.parent.mkdir(exist_ok=True)
        if not dest.exists() or dest.stat().st_size != int(size):
            url = f"https://huggingface.co/{repo}/resolve/{commit}/{filename}"
            subprocess.run(["curl", "-fL", "--retry", "3", "-o", str(dest), url], check=True)
        ok = dest.stat().st_size == int(size) and sha256_file(dest) == digest
        print(f"{name}: {'verified' if ok else 'MISMATCH'}")
        status |= 0 if ok else 1
    return status


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
