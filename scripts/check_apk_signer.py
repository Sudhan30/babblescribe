#!/usr/bin/env python3
"""Refuse an APK that the pinned release key did not sign.

Usage: check_apk_signer.py <apk> [--apksigner PATH]

Runs `apksigner verify --print-certs <apk>`, reads every "certificate SHA-256 digest" line and exits 0 only when
there is at least one and each equals build_site.APP_CERT_SHA256 (the public release certificate fingerprint).
Colons and letter case are ignored. A line that names a digest but does not parse as plain hex fails the check, so a
future apksigner that annotates a signer line cannot hide a second signer. Exit 1, with a plain message, when apksigner
is missing or fails, prints no digest, or prints a different one. Every message names the apksigner that ran. An APK signed with the wrong key cannot update any existing install, so
scripts/build-release.sh runs this before it writes SHA256SUMS. It never reads a keystore or a password.
Without --apksigner it looks on PATH, then at the newest $ANDROID_HOME/build-tools/*/apksigner, as scripts/verify-bundle.sh does.
"""
import argparse
import importlib.util
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
DIGEST_MARK = "certificate SHA-256 digest"
DIGEST_LINE = re.compile(r"certificate SHA-256 digest:\s*([0-9A-Fa-f:]+)\s*$", re.MULTILINE)


def pinned_fingerprint():
    """Read APP_CERT_SHA256 from build_site.py by path, so build_site.py needs no change and no sys.path entry."""
    spec = importlib.util.spec_from_file_location("build_site", HERE / "build_site.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module.APP_CERT_SHA256


def normalise(digest):
    return digest.replace(":", "").strip().lower()


def find_apksigner():
    found = shutil.which("apksigner")
    if found:
        return found
    sdk = os.environ.get("ANDROID_HOME")
    if not sdk:
        return None
    candidates = list(Path(sdk).glob("build-tools/*/apksigner"))

    def version_key(path):
        return [int(part) if part.isdigit() else 0 for part in re.split(r"[.\-]", path.parent.name)]

    candidates.sort(key=version_key)
    return str(candidates[-1]) if candidates else None


def check(apk, apksigner):
    """Return None when the APK is signed only by the pinned key, otherwise a plain message."""
    pinned = normalise(pinned_fingerprint())
    if not Path(apk).is_file():
        return f"APK not found: {apk}"
    if not apksigner:
        return "apksigner not found. Put it on PATH, set ANDROID_HOME or pass --apksigner."
    try:
        result = subprocess.run([apksigner, "verify", "--print-certs", apk], capture_output=True, text=True)
    except OSError as error:
        return f"could not run apksigner {apksigner}: {error.strerror or error}"
    if result.returncode != 0:
        return f"apksigner verify failed (exit {result.returncode}) for {apk} (apksigner: {apksigner})"
    named = [line for line in result.stdout.splitlines() if DIGEST_MARK in line]
    digests = [normalise(d) for d in DIGEST_LINE.findall(result.stdout)]
    if not digests:
        return f"apksigner printed no certificate SHA-256 digest for {apk} (apksigner: {apksigner})"
    if len(named) != len(digests):
        return (f"apksigner printed {len(named)} certificate SHA-256 digest lines for {apk} but only {len(digests)} "
                f"are plain hex, so a signer could not be checked (apksigner: {apksigner})")
    for digest in digests:
        if digest != pinned:
            return (f"{apk} is not signed by the pinned release certificate: found {digest}, expected {pinned} "
                    f"(apksigner: {apksigner}). No checksum file was written.")
    return None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("apk")
    parser.add_argument("--apksigner", help="path to apksigner (default: PATH, then $ANDROID_HOME/build-tools)")
    args = parser.parse_args(argv)
    apksigner = args.apksigner or find_apksigner()
    problem = check(args.apk, apksigner)
    if problem:
        print(problem, file=sys.stderr)
        return 1
    print(f"signer ok: {args.apk} is signed by the pinned release certificate (apksigner: {apksigner})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
