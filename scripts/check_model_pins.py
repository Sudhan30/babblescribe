#!/usr/bin/env python3
"""Check every pinned model file against Hugging Face. Run by hand before a release (it needs the network), never in CI:

    python3 -I scripts/check_model_pins.py

It reads each ModelFile(name, url, sha256, bytes) and the commit constants from ModelDownloader.kt and SpeakerPack.kt, asks the Hugging Face tree API
for that commit, and compares size and SHA-256. A file stored in LFS is judged by its LFS oid. A file that is not in LFS (tokens, licences) is
downloaded and hashed. One line per file; exit status 1 on any mismatch or any file that could not be checked. Standard library only.
"""
import hashlib, json, re, sys, urllib.error, urllib.parse, urllib.request
from pathlib import Path

SRC = Path(__file__).resolve().parent.parent / "app/src/main/kotlin/dev/sudharsana/babbleflow"
SOURCES = [SRC / "ModelDownloader.kt", SRC / "SpeakerPack.kt"]
HEADERS = {"User-Agent": "model-pin-check"}
CONST = re.compile(r'const val (\w+)\s*=\s*"([^"]*)"')
ENTRY = re.compile(r'ModelFile\(\s*("[^"]*"|\w+)\s*,\s*"([^"]*)"\s*,\s*"([0-9a-f]{64})"\s*,\s*([0-9_]+)L\s*\)')


def resolve(text, consts, depth=0):
    """Replace $NAME and ${NAME} with the string constants, repeatedly."""
    if depth > 8:
        raise ValueError(f"constant loop in {text!r}")
    out = re.sub(r"\$\{(\w+)\}|\$(\w+)", lambda m: consts[m.group(1) or m.group(2)], text)
    return out if out == text else resolve(out, consts, depth + 1)


def entries():
    for path in SOURCES:
        text = path.read_text(encoding="utf-8")
        consts = dict(CONST.findall(text))
        for m in ENTRY.finditer(text):
            name_expr, url, sha, size = m.groups()
            name = name_expr.strip('"') if name_expr.startswith('"') else consts[name_expr]
            yield path.name, name, resolve(url, consts), sha, int(size.replace("_", ""))


def get(url):
    return urllib.request.urlopen(urllib.request.Request(url, headers=HEADERS), timeout=60)


trees = {}


def tree(repo, commit):
    if (repo, commit) not in trees:
        with get(f"https://huggingface.co/api/models/{repo}/tree/{commit}") as r:
            trees[(repo, commit)] = {t["path"]: t for t in json.load(r) if t["type"] == "file"}
    return trees[(repo, commit)]


def sha256_of(url):
    h = hashlib.sha256()
    with get(url) as r:
        for chunk in iter(lambda: r.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def check(name, url, sha, size):
    m = re.fullmatch(r"https://huggingface\.co/([^/]+/[^/]+)/resolve/([0-9a-f]{40})/(.+)", url)
    if not m:
        return "FAIL not a Hugging Face URL at a 40 hex commit"
    repo, commit, path = m.groups()
    if urllib.parse.unquote(path) != name:
        return f"FAIL url ends in {path}, pin says {name}"
    entry = tree(repo, commit).get(name)
    if entry is None:
        return "FAIL file not in that commit"
    if entry["size"] != size:
        return f"FAIL size {entry['size']} on Hugging Face, pin says {size}"
    if "lfs" in entry:
        if entry["lfs"]["oid"] != sha:
            return f"FAIL lfs oid {entry['lfs']['oid']}, pin says {sha}"
        return "ok  lfs oid and size match"
    actual = sha256_of(url)
    return "ok  size matches, downloaded and hashed" if actual == sha else f"FAIL downloaded sha256 {actual}, pin says {sha}"


def main():
    rows = list(entries())
    if not rows:
        print("FAIL found no ModelFile entries; the source layout changed and this script needs updating")
        return 1
    bad = 0
    for src, name, url, sha, size in rows:
        try:
            result = check(name, url, sha, size)
        except (urllib.error.URLError, OSError, ValueError, KeyError) as e:
            result = f"FAIL could not check: {e}"
        bad += result.startswith("FAIL")
        repo_commit = re.sub(r"^https://huggingface\.co/|/[^/]+$", "", url).replace("/resolve/", "@")
        print(f"{result[:4].strip():4} {src:18} {repo_commit[:90]:90} {name}  {result[4:].strip()}")
    print(f"{len(rows)} files checked, {bad} failed")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
