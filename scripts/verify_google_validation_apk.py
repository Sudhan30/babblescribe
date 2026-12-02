"""Checks the signed owner validation APK without installing it or reading account data."""
from pathlib import Path
import hashlib
import os
import re
import subprocess
import sys
import zipfile

CERTIFICATE = "69f9a85e0077e008b0c8fe420fbbf650cb7c3f289fc1d3584ba0d6a9eeebaf05"

def verify(apk: Path) -> dict:
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"])
    versions = sorted((sdk / "build-tools").iterdir(), key=lambda p: tuple(int(n) for n in re.findall(r"\d+", p.name)))
    build_tools = versions[-1]
    java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if os.environ.get("JAVA_HOME") else "java"
    cert = subprocess.check_output([java, "-jar", str(build_tools / "lib/apksigner.jar"), "verify", "--verbose", "--print-certs", str(apk)], text=True)
    fingerprints = {value.lower().replace(":", "") for value in re.findall(r"^(?:Signer #\d+|V\d+ Signer(?: #\d+)?):? certificate SHA-256 digest:\s*([0-9a-fA-F:]+)\s*$", cert, re.MULTILINE)}
    if fingerprints != {CERTIFICATE}:
        raise ValueError("Owner validation certificate does not match the installed app")
    badging = subprocess.check_output([str(build_tools / "aapt2"), "dump", "badging", str(apk)], text=True)
    package_record = next((line for line in badging.splitlines() if line.startswith("package: ")), "")
    fields = dict(re.findall(r"(\w+)='([^']*)'", package_record))
    if fields.get("name") != "dev.sudharsana.babblescribe" or not fields.get("versionName", "").endswith("-owner-validation"):
        raise ValueError("Not a BabbleScribe owner validation APK")
    if "application-debuggable" in badging or "minSdkVersion:'30'" not in badging:
        raise ValueError("Owner validation must be nondebuggable and retain Android 11 support")
    with zipfile.ZipFile(apk) as archive:
        if archive.testzip() is not None:
            raise ValueError("APK ZIP is corrupt")
        architectures = {n.split('/')[1] for n in archive.namelist() if n.startswith('lib/') and n.endswith('.so')}
        if architectures != {"arm64-v8a"}:
            raise ValueError("Unexpected native architecture")
        dex = b"".join(archive.read(n) for n in archive.namelist() if n.endswith('.dex'))
        for required in (b"GoogleBackupBenchmark", b"com/google/android/gms/auth/api/identity"):
            if required not in dex:
                raise ValueError("Owner validation backup support is missing")
    return {"apk": apk.name, "sha256": hashlib.sha256(apk.read_bytes()).hexdigest(), "bytes": apk.stat().st_size, "certificate_verified": True, "debuggable": False}

if __name__ == "__main__":
    import json
    if len(sys.argv) != 2:
        raise SystemExit("usage: verify_google_validation_apk.py APK")
    print(json.dumps(verify(Path(sys.argv[1])), indent=2))
