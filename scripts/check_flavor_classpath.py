#!/usr/bin/env python3
"""Fail when a flavor's release runtime classpath holds a module it must not (ADR-003 section 9, ADR-008 section 3).

Both flavors carry exactly one Google AI Edge artifact, LiteRT LM (design onphone-polishing, section "What the oss build now contains"):
com.google.ai.edge.litertlm:litertlm-android. It must be present, and no other com.google.ai.edge or com.google.mediapipe module may appear.
oss: no Google Play services, Firebase, ML Kit, Transport, Play Core, UMP or Google libraries modules.
play: Google Play services only from the allowlist below (plus In-App Review: play:review and play:core-common), and never Firebase or Transport.
Both the release and the debug runtime classpaths are checked.

Input is the output of `./gradlew :app:printFlavorClasspaths -q`, from --input FILE or stdin. Lines look like
`FLAVOR_MODULE play com.google.android.gms:play-services-auth:21.6.0`; every other line is ignored.

Usage:
  ./gradlew :app:printFlavorClasspaths -q --console=plain | check_flavor_classpath.py
  check_flavor_classpath.py --input classpaths.txt
"""
import argparse
import sys
from pathlib import Path

OSS_FORBIDDEN_GROUPS = (
    "com.google.android.gms",
    "com.google.firebase",
    "com.google.mlkit",
    "com.google.android.datatransport",
    "com.google.android.play",
    "com.google.android.ump",
    "com.google.android.libraries",
)

# play-services-auth (Identity AuthorizationClient) and what its pom pulls in. AuthorizationClient uses none of
# auth-base (legacy Auth API only), auth-api-phone (no references) or fido (One Tap only). They stay allowed because
# excluding them saves only bytes while R8 is off.
# The on phone polishing runtime: Apache 2.0, no permission or component, no network code (checked per version). The oss purity rule above is
# unchanged; this is the one named exception, and it is an allowlist so a second Google AI module cannot arrive unnoticed.
AI_EDGE_PREFIXES = ("com.google.ai.edge", "com.google.mediapipe")
AI_EDGE_ALLOWED = frozenset({("com.google.ai.edge.litertlm", "litertlm-android")})

PLAY_GMS_ALLOWED = frozenset({
    "play-services-auth",
    "play-services-auth-api-phone",
    "play-services-auth-base",
    "play-services-base",
    "play-services-basement",
    "play-services-fido",
    "play-services-tasks",
})
# Google Play In-App Review: only the review module and its core-common dependency. Any other com.google.android.play module (Play Core app update,
# asset delivery, integrity) fails as outside the allowlist.
PLAY_REVIEW_ALLOWED = frozenset({"review", "core-common"})
PLAY_FORBIDDEN_GROUPS = (
    "com.google.firebase",
    "com.google.android.datatransport",
)
# Anything under com.google.android.gms that is not allowed above (measurement, ads, ...) fails as outside the allowlist.
EXPECTED = (("com.google.android.gms", "play-services-auth"), ("org.bouncycastle", "bcprov-jdk18on"), ("com.nulab-inc", "zxcvbn"),
            ("com.google.android.play", "review"))
# Present in both flavors on both classpaths: the browser panel (Custom Tabs, Apache 2.0, not a Google Play services module; ADR 0013).
EXPECTED_BOTH = (("androidx.browser", "browser"),)
VARIANTS = ("release", "debug")


def in_group(group, prefix):
    return group == prefix or group.startswith(prefix + ".")


def parse(lines):
    """Return {flavor: [(group, name, version)]} from the FLAVOR_MODULE lines."""
    flavors = {}
    for line in lines:
        parts = line.split()
        if len(parts) != 3 or parts[0] != "FLAVOR_MODULE":
            continue
        coords = parts[2].split(":")
        if len(coords) != 3:
            continue
        flavors.setdefault(parts[1], []).append(tuple(coords))
    return flavors


def problems(flavors):
    found = []
    for flavor in ("oss", "play"):
        for variant in VARIANTS:
            key = flavor + ("" if variant == "release" else "-" + variant)
            label = f"{flavor} {variant} classpath"
            modules = flavors.get(key, [])
            if not modules:
                found.append(f"no modules read for {label}: the classpath dump is empty or the task failed")
                continue
            present_ai = {(group, name) for group, name, _ in modules if any(in_group(group, prefix) for prefix in AI_EDGE_PREFIXES)}
            for group, name in sorted(present_ai - AI_EDGE_ALLOWED):
                found.append(f"{label} contains Google AI module outside the allowlist: {group}:{name}")
            for group, name in sorted(AI_EDGE_ALLOWED - present_ai):
                found.append(f"{label} is missing expected {group}:{name}")
            for group, name, version in modules:
                coords = f"{group}:{name}:{version}"
                if flavor == "oss":
                    if any(in_group(group, prefix) for prefix in OSS_FORBIDDEN_GROUPS):
                        found.append(f"{label} contains {coords}")
                elif any(in_group(group, prefix) for prefix in PLAY_FORBIDDEN_GROUPS):
                    found.append(f"{label} contains forbidden module {coords}")
                elif in_group(group, "com.google.android.play"):
                    if group != "com.google.android.play" or name not in PLAY_REVIEW_ALLOWED:
                        found.append(f"{label} contains Google Play module outside the allowlist: {coords}")
                elif in_group(group, "com.google.android.gms"):
                    if group != "com.google.android.gms" or name not in PLAY_GMS_ALLOWED:
                        found.append(f"{label} contains Google module outside the allowlist: {coords}")
            present_all = {(group, name) for group, name, _ in modules}
            for group, name in EXPECTED_BOTH:
                if (group, name) not in present_all:
                    found.append(f"{label} is missing expected {group}:{name}")
            if flavor == "play":
                # The checker must not pass because the play dependencies went missing.
                present = {(group, name) for group, name, _ in modules}
                for group, name in EXPECTED:
                    if (group, name) not in present:
                        found.append(f"{label} is missing expected {group}:{name}")
    return found


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--input", type=Path, default=None, help="classpath dump; default stdin")
    args = parser.parse_args(argv)
    text = args.input.read_text() if args.input else sys.stdin.read()
    found = problems(parse(text.splitlines()))
    if found:
        print("flavor classpath check failed:", file=sys.stderr)
        for message in found:
            print(f"  {message}", file=sys.stderr)
        return 1
    print("flavor classpaths are within the oss purity rule and the play Google allowlist.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
