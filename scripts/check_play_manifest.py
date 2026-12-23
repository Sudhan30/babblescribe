#!/usr/bin/env python3
"""Fail when the merged release manifest asks for more than play/manifest-allowlist.json.

Compares permissions, foreground service types per service, exported components,
meta-data names, and the accessibility service config (event types, flags, capabilities) against
the allowlist. Any addition fails and is listed. Any <queries> entry the allowlist does not name fails (ADR-007, ADR-008). The one allowed entry is the browser panel service (ADR 0013).
The oss flavor also fails on any com.google.android.gms entry, whatever the allowlist says. Removals pass, so later PRs can
shrink the allowlist after they shrink the manifest.

For the play flavor it also fails when the manifest or its network security config permits cleartext
traffic (the Play build is HTTPS only, ADR-007).

Usage:
  check_play_manifest.py [--flavor play|oss] [--manifest PATH] [--allowlist PATH] [--xml-dir PATH]
  check_play_manifest.py --print    # print the current facts as allowlist JSON

The default manifest is the merged release manifest of --flavor (default play), made by
./gradlew :app:processPlayReleaseMainManifest -PallowUnsignedRelease
"""
import argparse
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID = "{http://schemas.android.com/apk/res/android}"
DEFAULT_ALLOWLIST = ROOT / "play/manifest-allowlist.json"
DEFAULT_XML_DIR = ROOT / "app/src/main/res/xml"
FLAVORS = ("play", "oss")
PERMISSION_TAGS = ("uses-permission", "uses-permission-sdk-23")
# Credential formats. scripts/audit_apk.py searches the APK for them; a tool's error message has them blanked before it is shown.
CREDENTIAL_PATTERNS = {
    "private_key": rb"-----BEGIN (?:RSA |EC |OPENSSH |ENCRYPTED )?PRIVATE KEY-----",
    "google_api_key": rb"AIza[0-9A-Za-z_-]{35}",
    "provider_secret": rb"sk-(?:proj-|ant-)?[A-Za-z0-9_-]{24,}",
    "aws_access_key": rb"AKIA[A-Z0-9]{16}",
}


def is_off(value, default="false"):
    """Whether a boolean security attribute is off. `default` is what Android uses for our target SDK when it is absent.
    Only the literal "false" is off: a resource reference or any other text may mean true on a phone."""
    return (default if value is None else value) == "false"


def run_tool(args, env=None):
    """Output of an SDK tool. Exits with the tool's own message when it cannot run or fails, and when it succeeds but prints
    nothing: every tool used here prints something, so silence means the check behind it looked at nothing."""
    args = [str(a) for a in args]
    tool = Path(args[0]).name
    try:
        done = subprocess.run(args, capture_output=True, text=True, errors="replace", env=env)
    except OSError as error:
        raise SystemExit(f"could not run {tool}: {error.strerror or error}")
    if done.returncode != 0:
        message = (done.stderr.strip() or done.stdout.strip())
        for pattern in CREDENTIAL_PATTERNS.values():
            message = re.sub(pattern.decode(), "[removed]", message)
        raise SystemExit(f"{tool} failed (exit {done.returncode}): {message[-2000:]}")
    if not done.stdout.strip():
        raise SystemExit(f"{tool} succeeded but printed nothing")
    return done.stdout


def single_xml_file(resources, name):
    """(resource id, file path) of xml/<name> in `aapt2 dump resources` output, or None unless it has exactly one entry, for
    the default configuration. A second variant (res/xml-v31/...) would be what some phones read instead of the checked one."""
    blocks = re.findall(r"^\s*resource (0x[0-9a-f]+) xml/" + re.escape(name) + r"[ \t]*\n((?:[ \t]*\(.*(?:\n|$))*)",
                        resources, re.M)
    if len(blocks) != 1:
        return None
    entries = blocks[0][1].strip().splitlines()
    match = re.fullmatch(r"\(\) \(file\) (\S+) type=XML", entries[0].strip()) if len(entries) == 1 else None
    return (blocks[0][0], match.group(1)) if match else None


def default_manifest(flavor):
    return ROOT / (f"app/build/intermediates/merged_manifest/{flavor}Release/"
                   f"process{flavor.capitalize()}ReleaseMainManifest/AndroidManifest.xml")


def flavor_xml_dirs(flavor, xml_dir):
    """res/xml source dirs of the release variant, highest priority first, the order AGP merges them:
    variant (playRelease), build type (release), flavor (play), main."""
    return [ROOT / f"app/src/{flavor}Release/res/xml", ROOT / "app/src/release/res/xml",
            ROOT / f"app/src/{flavor}/res/xml", Path(xml_dir)]


def find_aapt2():
    import glob
    import os
    import shutil
    found = shutil.which("aapt2")
    if found:
        return found
    for home in (os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT")):
        if home:
            candidates = sorted(glob.glob(f"{home}/build-tools/*/aapt2"))
            if candidates:
                return candidates[-1]
    return None


def compiled_off(line):
    """An aapt2 xmltree attribute line that says false, as a compiled boolean or as the literal string."""
    return re.search(r'=(false|"false" \(Raw: "false"\))\s*$', line) is not None


def apk_cleartext_problems(apk):
    """Read the BUILT apk with aapt2: its manifest and the network security config it really ships."""
    aapt2 = find_aapt2()
    if aapt2 is None:
        return ["aapt2 not found (set ANDROID_HOME)"]

    def dump(*args):
        return run_tool([aapt2, "dump", *args, apk])

    problems = []
    manifest = dump("xmltree", "--file", "AndroidManifest.xml")
    if not all(compiled_off(line) for line in manifest.splitlines() if "usesCleartextTraffic" in line):
        problems.append("apk manifest sets usesCleartextTraffic to something other than false")
    if "networkSecurityConfig" not in manifest:
        problems.append("apk manifest names no networkSecurityConfig")
        return problems
    found = single_xml_file(dump("resources"), "network_security_config")
    if found is None:
        problems.append("apk must hold exactly one network_security_config file, for the default configuration")
        return problems
    config = dump("xmltree", "--file", found[1])
    if "cleartextTrafficPermitted" not in config:
        problems.append("apk network security config never sets cleartextTrafficPermitted")
    if not all(compiled_off(line) for line in config.splitlines() if "cleartextTrafficPermitted" in line):
        problems.append("apk network security config permits cleartext traffic")
    return problems
COMPONENT_TAGS = ("activity", "activity-alias", "service", "receiver", "provider")
ACCESSIBILITY_META = "android.accessibilityservice"
# Accessibility attributes that are neither lists nor capability switches.
ACCESSIBILITY_LISTS = {"accessibilityEventTypes", "accessibilityFlags"}
ACCESSIBILITY_IGNORED = {"description", "summary", "settingsActivity", "notificationTimeout", "packageNames",
                         "accessibilityFeedbackType"}


def attr(node, name):
    return node.get(ANDROID + name)


# android:foregroundServiceType bit values (ServiceInfo.FOREGROUND_SERVICE_TYPE_*).
FOREGROUND_SERVICE_BITS = {
    "dataSync": 0x1, "mediaPlayback": 0x2, "phoneCall": 0x4, "location": 0x8, "connectedDevice": 0x10,
    "mediaProjection": 0x20, "camera": 0x40, "microphone": 0x80, "health": 0x100, "remoteMessaging": 0x200,
    "systemExempted": 0x400, "shortService": 0x800, "fileManagement": 0x1000, "mediaProcessing": 0x2000,
    "specialUse": 0x40000000,
}


def foreground_service_types(value):
    """Names of the foreground service types. `bundletool dump manifest` prints the compiled number (0x00000081)
    where the source manifest has names (microphone|dataSync), so accept both. An unknown bit stays visible."""
    if value and value.lower().startswith("0x"):
        number = int(value, 16)
        names = {name for name, bit in FOREGROUND_SERVICE_BITS.items() if number & bit}
        unknown = number & ~sum(FOREGROUND_SERVICE_BITS.values())
        return names | ({f"0x{unknown:x}"} if unknown else set())
    return split_flags(value)


def split_flags(value):
    return {part for part in (value or "").split("|") if part}


def is_exported(node):
    """Only a literal "false" is private: a resource reference or anything else may resolve to true on a phone."""
    exported = attr(node, "exported")
    if exported is not None:
        return not is_off(exported)
    return node.find("intent-filter") is not None


def requested_permissions(root):
    return {attr(node, "name") for tag in PERMISSION_TAGS for node in root.findall(tag)}


def accessibility_facts(manifest_root, xml_dir):
    """Resolve the config of every accessibility service named in the manifest. `xml_dir` is one folder, or several in the
    order Gradle gives them priority, so a flavor or build type copy of the config is the one read."""
    xml_dirs = [Path(d) for d in (xml_dir if isinstance(xml_dir, list) else [xml_dir])]
    facts = {}
    for service in manifest_root.iter("service"):
        for meta in service.findall("meta-data"):
            if attr(meta, "name") != ACCESSIBILITY_META:
                continue
            resource = attr(meta, "resource") or ""
            file_name = resource.removeprefix("@xml/") + ".xml"
            config = next((d / file_name for d in xml_dirs if (d / file_name).is_file()), None)
            if config is None:
                raise SystemExit(f"accessibility config {resource} not found in {', '.join(map(str, xml_dirs))}")
            node = ET.parse(config).getroot()
            capabilities = set()
            for key, value in node.attrib.items():
                short = key.removeprefix(ANDROID)
                if short not in ACCESSIBILITY_LISTS | ACCESSIBILITY_IGNORED and not is_off(value):
                    capabilities.add(short)
            facts[attr(service, "name")] = {
                "event_types": sorted(split_flags(attr(node, "accessibilityEventTypes"))),
                "flags": sorted(split_flags(attr(node, "accessibilityFlags"))),
                "capabilities": sorted(capabilities),
            }
    return facts


def query_entries(root):
    """One string per child of every <queries> element, such as `intent[action=...]` or `package[name=...]`, so each entry is checked by name."""
    entries = set()
    for queries in root.findall("queries"):
        for child in queries:
            if child.tag == "intent":
                parts = sorted(f"{grandchild.tag}={attr(grandchild, 'name') or grandchild.attrib}" for grandchild in child)
                entries.add("intent[" + ",".join(parts) + "]")
            else:
                entries.add(f"{child.tag}[name={attr(child, 'name')}]")
    return sorted(entries)


def collect(manifest_path, xml_dir):
    root = ET.parse(manifest_path).getroot()
    permissions = requested_permissions(root)
    services, exported, exported_permissions = {}, set(), {}
    for node in root.find("application"):
        if node.tag not in COMPONENT_TAGS:
            continue
        if node.tag == "service" and attr(node, "foregroundServiceType"):
            services[attr(node, "name")] = sorted(foreground_service_types(attr(node, "foregroundServiceType")))
        if is_exported(node):
            exported.add(f"{node.tag}:{attr(node, 'name')}")
            # Who may talk to an exported component: dropping its permission would open it to every app.
            exported_permissions[f"{node.tag}:{attr(node, 'name')}"] = attr(node, "permission") or ""
    return {
        "permissions": sorted(permissions),
        "foreground_service_types": dict(sorted(services.items())),
        "exported_components": sorted(exported),
        "exported_component_permissions": dict(sorted(exported_permissions.items())),
        "meta_data": sorted({attr(node, "name") for node in root.iter("meta-data")} - {None}),
        "queries": query_entries(root),
        "accessibility_services": dict(sorted(accessibility_facts(root, xml_dir).items())),
    }


def added(current, allowed):
    return sorted(set(current) - set(allowed))


def cleartext_problems(manifest_path, xml_dirs):
    """Return one message per way the manifest or its network security config would let plain HTTP through."""
    root = ET.parse(manifest_path).getroot()
    application = root.find("application")
    problems = []
    if not is_off(attr(application, "usesCleartextTraffic")):
        problems.append("application sets usesCleartextTraffic to something other than \"false\"")
    resource = attr(application, "networkSecurityConfig")
    if not resource:
        # Without a config, targetSdk 28+ blocks cleartext by default, but the play build pins it explicitly.
        problems.append("application names no networkSecurityConfig, so cleartext is not pinned off")
        return problems
    name = resource.removeprefix("@xml/") + ".xml"
    config = next((Path(d) / name for d in xml_dirs if (Path(d) / name).is_file()), None)
    if config is None:
        problems.append(f"network security config {resource} not found")
        return problems
    node = ET.parse(config).getroot()
    base = node.find("base-config")
    # Stricter than the platform default: the play build must say it, not rely on it.
    if base is None or base.get("cleartextTrafficPermitted") != "false":
        problems.append(f"{config.name}: base-config must set cleartextTrafficPermitted=\"false\"")
    for element in node.iter():
        if not is_off(element.get("cleartextTrafficPermitted")):
            problems.append(f"{config.name}: <{element.tag}> permits cleartext traffic")
    return problems


def oss_google_problems(manifest_path):
    """The oss flavor ships no Google Play services, so its merged manifest may not name one."""
    text = Path(manifest_path).read_text()
    return ["oss manifest names com.google.android.gms (Play services must stay out of the oss flavor)"
            ] if "com.google.android.gms" in text else []


def diff(current, allowed):
    """Return one message per addition. Empty means the manifest is within the allowlist."""
    problems = []
    for name in added(current["permissions"], allowed.get("permissions", [])):
        problems.append(f"new permission: {name}")
    for name in added(current["exported_components"], allowed.get("exported_components", [])):
        problems.append(f"new exported component: {name}")
    allowed_perms = allowed.get("exported_component_permissions", {})
    for name, permission in current["exported_component_permissions"].items():
        # A component the allowlist does not record yet is already reported as new above; one it records must keep the same guard.
        if name in allowed_perms and allowed_perms[name] != permission:
            problems.append(f"exported component permission changed: {name} ({allowed_perms[name] or 'none'} to {permission or 'none'})")
    for name in added(current["meta_data"], allowed.get("meta_data", [])):
        problems.append(f"new meta-data: {name}")
    for entry in added(current["queries"], allowed.get("queries", [])):
        problems.append(f"new <queries> entry: {entry} (package visibility needs a Play declaration and an ADR)")
    allowed_fgs = allowed.get("foreground_service_types", {})
    for service, types in current["foreground_service_types"].items():
        if service not in allowed_fgs:
            problems.append(f"new foreground service: {service} ({'|'.join(types)})")
            continue
        for kind in added(types, allowed_fgs[service]):
            problems.append(f"new foreground service type on {service}: {kind}")
    allowed_acc = allowed.get("accessibility_services", {})
    for service, facts in current["accessibility_services"].items():
        if service not in allowed_acc:
            problems.append(f"new accessibility service: {service}")
            continue
        for field, label in (("event_types", "event type"), ("flags", "flag"), ("capabilities", "capability")):
            for value in added(facts[field], allowed_acc[service].get(field, [])):
                problems.append(f"new accessibility {label} on {service}: {value}")
    return problems


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--flavor", choices=FLAVORS, default="play")
    parser.add_argument("--manifest", type=Path, default=None)
    parser.add_argument("--allowlist", type=Path, default=DEFAULT_ALLOWLIST)
    parser.add_argument("--xml-dir", type=Path, default=DEFAULT_XML_DIR)
    parser.add_argument("--apk", type=Path, default=None, help="also check this built APK with aapt2 (play only)")
    parser.add_argument("--print", action="store_true", dest="print_facts")
    args = parser.parse_args(argv)
    if args.manifest is None:
        args.manifest = default_manifest(args.flavor)
    if not args.manifest.is_file():
        print(f"manifest not found: {args.manifest}\nRun ./gradlew :app:process{args.flavor.capitalize()}ReleaseMainManifest "
              "-PallowUnsignedRelease first.", file=sys.stderr)
        return 2
    current = collect(args.manifest, flavor_xml_dirs(args.flavor, args.xml_dir))
    if args.print_facts:
        print(json.dumps(current, indent=2))
        return 0
    allowed = json.loads(args.allowlist.read_text())
    problems = diff(current, allowed)
    if args.flavor == "play":
        problems += cleartext_problems(args.manifest, flavor_xml_dirs(args.flavor, args.xml_dir))
    if args.flavor == "oss":
        problems += oss_google_problems(args.manifest)
    if args.apk is not None and args.flavor == "play":
        problems += apk_cleartext_problems(args.apk)
    if problems:
        print(f"{args.flavor} release manifest exceeds {args.allowlist.name} or the HTTPS only rule:", file=sys.stderr)
        for problem in problems:
            print(f"  {problem}", file=sys.stderr)
        print("Remove the addition, or update the allowlist in a PR that explains the Play declaration it needs.",
              file=sys.stderr)
        return 1
    print(f"{args.flavor} release manifest is within the allowlist.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
