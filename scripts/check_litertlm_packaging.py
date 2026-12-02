#!/usr/bin/env python3
"""Check where the LiteRT LM native libraries are in an APK.

On phone polishing is wired (design onphone-polishing, PR 5b), so every release APK must carry the libraries of the LiteRT LM AAR, and only for
arm64-v8a (the app's one ABI: an x86_64 or armeabi-v7a copy would add 25 MB for nothing). The spike build is checked for the libraries too.
The library names come from the Gradle task `printLitertlmNativeLibs` (read from the resolved AAR), on stdin with --libs-from-stdin, or from --libs.
An empty list fails: the check must not pass because the AAR could not be read.

Usage:
  ./gradlew :app:printLitertlmNativeLibs -q --console=plain | check_litertlm_packaging.py --libs-from-stdin --release APK [APK ...] [--spike APK ...]
  check_litertlm_packaging.py --libs liblitertlm_jni.so --release APK [APK ...]
"""
import argparse
import sys
import zipfile

DEFAULT_LIBS = ("liblitertlm_jni.so",)
RELEASE_ABI = "arm64-v8a"


def parse_libs(text):
    """Names from the `LITERTLM_NATIVE_LIB <name>` lines of the Gradle task; every other line is ignored."""
    libs = []
    for line in text.splitlines():
        parts = line.split()
        if len(parts) == 2 and parts[0] == "LITERTLM_NATIVE_LIB":
            libs.append(parts[1])
    return libs


def entries(apk, libs):
    with zipfile.ZipFile(apk) as z:
        return sorted(n for n in z.namelist() if n.startswith("lib/") and n.rsplit("/", 1)[-1] in libs)


def problems(releases, spikes, libs):
    found = []
    if not libs:
        return ["no LiteRT LM native library names given: the list from the AAR is empty or the Gradle task failed"]
    for apk in releases:
        held = entries(apk, libs)
        for lib in sorted(libs):
            if f"lib/{RELEASE_ABI}/{lib}" not in held:
                found.append(f"release APK {apk} is missing lib/{RELEASE_ABI}/{lib}: on phone polishing cannot load")
        for name in held:
            if not name.startswith(f"lib/{RELEASE_ABI}/"):
                found.append(f"release APK {apk} holds {name}: only {RELEASE_ABI} ships")
    for apk in spikes:
        if not entries(apk, libs):
            found.append(f"spike APK {apk} holds no LiteRT LM native library: the measurement cannot run")
    return found


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--release", nargs="+", default=[], help="release APKs: the libraries for arm64-v8a, nothing for another ABI")
    parser.add_argument("--spike", nargs="*", default=[], help="spike APKs that must hold them")
    parser.add_argument("--libs", nargs="+", default=None, help="native library file names (default: liblitertlm_jni.so)")
    parser.add_argument("--libs-from-stdin", action="store_true", help="read LITERTLM_NATIVE_LIB lines from stdin (the Gradle task output)")
    args = parser.parse_args(argv)
    if not args.release and not args.spike:
        parser.error("give at least one APK")
    libs = parse_libs(sys.stdin.read()) if args.libs_from_stdin else list(args.libs or DEFAULT_LIBS)
    found = problems(args.release, args.spike, set(libs))
    for message in found:
        print(message, file=sys.stderr)
    if found:
        return 1
    print(f"LiteRT LM native libraries ({', '.join(sorted(libs))}): in the release APKs for {RELEASE_ABI} only" + (", and in the spike APK." if args.spike else "."))
    return 0


if __name__ == "__main__":
    sys.exit(main())
