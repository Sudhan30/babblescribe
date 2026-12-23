#!/usr/bin/env python3
"""Read-only release APK inspection. This is evidence, not a malware or MASVS certification.

Uses the installed Android SDK, Java and readelf. Never uploads the APK or prints
matched credential values.

A release needs the signing certificate: --pinned-certificate (the public release fingerprint in build_site.py)
or --certificate FINGERPRINT. --no-signature runs every other check, for the unsigned APKs that CI builds, and
says in its output that the certificate was not checked. One of the three must be given.
"""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parent.parent
A = '{http://schemas.android.com/apk/res/android}'
CERTIFICATE_NOT_CHECKED = 'NOT CHECKED (--no-signature): this run is not a release check'


def shape(node):
    """An element with every attribute and child, so an exact comparison sees any addition."""
    return (node.tag, tuple(sorted(node.attrib.items())), tuple(shape(child) for child in node))


# The only package visibility the app asks for: which browsers offer the browser panel (ADR 0013). It names no app.
BROWSER_PANEL_QUERY = ('intent', (), (('action', ((A + 'name', 'android.support.customtabs.action.CustomTabsService'),), ()),))
# Every child of <queries> in the merged manifest, per flavor. No library adds one to either flavor today.
EXPECTED_QUERIES = {'oss': (BROWSER_PANEL_QUERY,), 'play': (BROWSER_PANEL_QUERY,)}


def queries_pinned(manifest, flavor):
    blocks = manifest.findall('queries')
    return all(not block.attrib for block in blocks) and tuple(
        shape(child) for block in blocks for child in block) == EXPECTED_QUERIES[flavor]


def sibling(name):
    """Another script of this folder, loaded by path: python3 -I keeps the folder off sys.path."""
    spec = importlib.util.spec_from_file_location(name, Path(__file__).resolve().parent / (name + '.py'))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


# The manifest rules this check shares with scripts/check_play_manifest.py.
rules = sibling('check_play_manifest')
run = rules.run_tool
# Where native code may be. Anything that starts with the ELF magic, whatever its name, must match.
NATIVE_LIBRARY_PATH = r'lib/arm64-v8a/[^/]+\.so'


def pinned_certificate():
    """The public release certificate fingerprint, read the way scripts/check_apk_signer.py reads it."""
    return sibling('check_apk_signer').pinned_fingerprint()


def zip_aligned(build, apk):
    """zipalign says nothing on success without -v, so ask for the verbose form and require its success line."""
    try:
        done = subprocess.run([str(build / 'zipalign'), '-c', '-v', '-P', '16', '4', str(apk)], capture_output=True,
                              text=True, errors='replace')
    except OSError as error:
        raise SystemExit(f'could not run zipalign: {error.strerror or error}')
    return done.returncode == 0 and 'Verification successful' in (done.stdout or '')


def dex_classes(data):
    def u32(offset):
        return struct.unpack_from('<I', data, offset)[0]
    strings = []
    for index in range(u32(56)):
        offset = u32(u32(60) + 4 * index)
        while data[offset] & 128:
            offset += 1
        offset += 1
        strings.append(data[offset:data.index(0, offset)])
    types = [strings[u32(u32(68) + 4 * i)] for i in range(u32(64))]
    return [types[u32(u32(100) + 32 * i)] for i in range(u32(96))]


def sdk_root():
    """The Android SDK: ANDROID_HOME, then ANDROID_SDK_ROOT, then sdk.dir in local.properties (what Gradle itself reads)."""
    for name in ('ANDROID_HOME', 'ANDROID_SDK_ROOT'):
        if os.environ.get(name):
            return Path(os.environ[name])
    props = ROOT / 'local.properties'
    if props.is_file():
        match = re.search(r'^sdk\.dir=(.+)$', props.read_text(), re.M)
        if match:
            return Path(match.group(1).strip())
    raise SystemExit('Set ANDROID_HOME (or ANDROID_SDK_ROOT, or sdk.dir in local.properties)')


def alignment_checks(apk, sdk):
    """The 16 KB page size checks only: the zip is aligned for it and every native library has LOAD segments aligned to it.
    Needs zipalign from the SDK build-tools and readelf. Works on an unsigned APK, reads only, and uses no network."""
    build = sorted((sdk / 'build-tools').iterdir())[-1]
    zip_ok = zip_aligned(build, apk)
    libraries = {}
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory(prefix='babblescribe-apk-align-') as scratch:
        for name in archive.namelist():
            if name.startswith('lib/') and name.endswith('.so'):
                file = Path(scratch) / name.replace('/', '_')
                file.write_bytes(archive.read(name))
                program = run(['readelf', '-lW', file])
                loads = [int(line.split()[-1], 16) for line in program.splitlines() if line.strip().startswith('LOAD')]
                libraries[name] = bool(loads) and min(loads) >= 16384
    # An APK with no native libraries at all is a packaging failure here: Sherpa and LiteRT LM ship them.
    return {'zip_alignment_16k': zip_ok, 'native_libraries_present': bool(libraries),
            'native_load_alignment_16k': bool(libraries) and all(libraries.values())}, [n for n, ok in libraries.items() if not ok]


def file_provider_paths_narrow(paths):
    """Only the two cache folders the app shares from, each once, and nothing wider. `paths` is the compiled file_paths element."""
    return paths is not None and all(node.tag == 'cache-path' for node in paths) and sorted(
        node.get('path') or '' for node in paths) == ['recap-pictures/', 'voice-exports/']


def inspect(apk, flavor, certificate, sdk, jdk):
    """Every check on a built APK. With certificate None the signature is not looked at (--no-signature)."""
    env = dict(os.environ, JAVA_HOME=str(jdk), PATH=str(jdk / 'bin') + os.pathsep + os.environ.get('PATH', ''))
    build = sorted((sdk / 'build-tools').iterdir())[-1]
    analyzer = sdk / 'cmdline-tools/latest/bin/apkanalyzer'
    signing, actual, checks = '', None, {}
    if certificate is not None:
        signing = run([jdk / 'bin/java', '-jar', build / 'lib/apksigner.jar', 'verify',
                       '--verbose', '--print-certs', apk], env)
        fingerprints = set(re.findall(r'certificate SHA-256 digest: ([0-9a-f]{64})', signing))
        actual = next(iter(fingerprints)) if len(fingerprints) == 1 else None
        expected = certificate.replace(':', '').lower()
        checks = {'signature_verified': True, 'certificate_matches': fingerprints == {expected}}
    xml = run([analyzer, 'manifest', 'print', apk], env)
    manifest = ET.fromstring(xml)
    app = manifest.find('application')
    assert app is not None
    checks.update({
        'package_matches': manifest.get('package') == 'dev.sudharsana.babblescribe',
        'not_debuggable': rules.is_off(app.get(A + 'debuggable')),
        'not_test_only': rules.is_off(app.get(A + 'testOnly')),
        'platform_backup_disabled': rules.is_off(app.get(A + 'allowBackup'), default='true'),
        'queries_pinned': queries_pinned(manifest, flavor),
    })
    allowlist = json.loads((ROOT / 'play/manifest-allowlist.json').read_text())
    permissions = sorted(rules.requested_permissions(manifest))
    checks['permissions_within_allowlist'] = set(permissions) <= set(allowlist['permissions'])
    exported = []
    components = []
    package = manifest.get('package')
    for child in app:
        if child.tag not in ('activity', 'activity-alias', 'service', 'receiver', 'provider'):
            continue
        name = child.get(A + 'name', '')
        if name.startswith('.'):
            name = package + name
        public = rules.is_exported(child)
        permission = child.get(A + 'permission', app.get(A + 'permission'))
        components.append({'kind': child.tag, 'name': name, 'exported': public, 'permission': permission})
        if public:
            exported.append(child.tag + ':' + name)
    checks['exported_components_within_allowlist'] = set(exported) <= set(allowlist['exported_components'])
    # Each exported component keeps exactly the permission the allowlist records ("" for none); one it does not record fails.
    pinned = allowlist['exported_component_permissions']
    checks['exported_component_permissions_pinned'] = all(
        pinned.get(c['kind'] + ':' + c['name']) == (c['permission'] or '')
        for c in components if c['exported'])
    checks['file_provider_private'] = all(not c['exported'] for c in components if c['kind'] == 'provider')
    checks['uri_grants_only_on_file_provider'] = all(
        rules.is_off(provider.get(A + 'grantUriPermissions')) and provider.find('grant-uri-permission') is None
        for provider in app.findall('provider') if provider.get(A + 'name') != 'androidx.core.content.FileProvider')
    if certificate is not None:
        checks['no_debug_certificate'] = 'Android Debug' not in signing
    checks['zip_alignment_16k'] = zip_aligned(build, apk)
    secrets = []
    native = []
    classes = []
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory(prefix='babblescribe-apk-audit-') as scratch:
        names = archive.namelist()
        checks['unique_zip_paths'] = len(names) == len(set(names))
        checks['safe_zip_paths'] = all(not n.startswith('/') and '..' not in Path(n).parts for n in names)
        checks['zip_integrity'] = archive.testzip() is None
        stray_native_code = []
        checks['no_embedded_private_key_containers'] = not any(n.lower().endswith(('.p12', '.pfx', '.jks', '.keystore', '.key')) for n in names)
        for entry in archive.infolist():
            name = entry.filename
            data = archive.read(name)
            if data.startswith(b'\x7fELF') and not re.fullmatch(NATIVE_LIBRARY_PATH, name):
                stray_native_code.append(name)
            if name.endswith('.dex'):
                classes.extend(dex_classes(data))
            if name.endswith(('.dex', '.arsc', '.xml', '.json', '.txt', '.properties', '.pem', '.key', '.p12', '.jks')):
                for label, pattern in rules.CREDENTIAL_PATTERNS.items():
                    count = len(re.findall(pattern, data))
                    if count:
                        secrets.append({'file': name, 'pattern': label, 'matches': count})
            if name.startswith('lib/') and name.endswith('.so'):
                file = Path(scratch) / Path(name).name
                file.write_bytes(data)
                program = run(['readelf', '-lW', file])
                dynamic = run(['readelf', '-dW', file])
                symbols = run(['readelf', '-Ws', file])
                stack = next((line for line in program.splitlines() if 'GNU_STACK' in line), '')
                loads = [int(line.split()[-1], 16) for line in program.splitlines() if line.strip().startswith('LOAD')]
                native.append({
                    'file': name, 'sha256': hashlib.sha256(data).hexdigest(),
                    'non_executable_stack': bool(stack) and 'E' not in stack.split()[-2],
                    'relro': 'GNU_RELRO' in program,
                    'immediate_binding': 'BIND_NOW' in dynamic or bool(re.search(r'FLAGS[^\n]*NOW', dynamic)),
                    'load_alignment_16k': bool(loads) and min(loads) >= 16384,
                    'stack_canary_symbol': '__stack_chk_fail' in symbols,
                    'dependencies': re.findall(r'\(NEEDED\).*?\[([^]]+)\]', dynamic),
                })
    checks['native_code_only_in_arm64_libraries'] = not stray_native_code
    checks['no_credential_pattern_matches'] = not secrets
    checks['arm64_only'] = {n['file'].split('/')[1] for n in native} == {'arm64-v8a'}
    checks['native_nx_relro_now'] = all(n['non_executable_stack'] and n['relro'] and n['immediate_binding'] for n in native)
    checks['native_load_alignment_16k'] = all(n['load_alignment_16k'] for n in native)
    checks['oss_no_google_services_classes'] = flavor != 'oss' or not any(c.startswith(b'Lcom/google/android/gms/') for c in classes)
    checks['no_unit_test_framework_code'] = not any(c.startswith((b'Lorg/robolectric/', b'Lorg/junit/', b'Lokhttp3/mockwebserver/', b'Landroidx/compose/ui/test/')) for c in classes)
    resources = run([build / 'aapt2', 'dump', 'resources', apk])
    def compiled_xml(name, manifest_reference):
        found = rules.single_xml_file(resources, name)
        if found is None or manifest_reference != '@ref/' + found[0]:
            return None
        return ET.fromstring(run([analyzer, 'resources', 'xml', '--file', found[1], apk], env))

    def excluded(element):
        domains = {'root', 'file', 'database', 'sharedpref', 'external'}
        return element is not None and not element.findall('include') and domains <= {
            node.get('domain') for node in element.findall('exclude') if node.get('path', '.') in ('', '.')}

    backup = compiled_xml('backup_rules', app.get(A + 'fullBackupContent'))
    extraction = compiled_xml('data_extraction_rules', app.get(A + 'dataExtractionRules'))
    checks['compiled_backup_excludes_app_domains'] = excluded(backup)
    checks['compiled_cloud_and_device_transfer_exclude_app_domains'] = extraction is not None and all(
        excluded(extraction.find(kind)) for kind in ('cloud-backup', 'device-transfer'))
    accessibility = rules.single_xml_file(resources, 'accessibility_service_config')
    checks['compiled_accessibility_config_single'] = all(
        accessibility is not None and meta.get(A + 'resource') == '@ref/' + accessibility[0]
        for service in app.findall('service') for meta in service.findall('meta-data')
        if meta.get(A + 'name') == rules.ACCESSIBILITY_META)
    provider_references = [meta.get(A + 'resource') for provider in app.findall('provider')
                           for meta in provider.findall('meta-data')
                           if meta.get(A + 'name') == 'android.support.FILE_PROVIDER_PATHS']
    paths = compiled_xml('file_paths', provider_references[0]) if len(provider_references) == 1 else None
    checks['compiled_file_provider_paths_narrow'] = file_provider_paths_narrow(paths)
    policy = compiled_xml('network_security_config', app.get(A + 'networkSecurityConfig'))
    checks['network_policy_present'] = policy is not None
    cleartext = None
    if policy is not None:
        cleartext = not all(rules.is_off(node.get('cleartextTrafficPermitted')) for node in policy.iter())
        checks['play_blocks_cleartext'] = flavor != 'play' or (not cleartext and rules.is_off(app.get(A + 'usesCleartextTraffic')))
        checks['no_custom_trust_anchor_override'] = not any(node.tag in ('trust-anchors', 'debug-overrides') for node in policy.iter())
    return {
        'apk': str(apk), 'sha256': hashlib.sha256(apk.read_bytes()).hexdigest(), 'bytes': apk.stat().st_size,
        'flavor': flavor, 'version_name': manifest.get(A + 'versionName'), 'version_code': manifest.get(A + 'versionCode'),
        'certificate': 'checked' if certificate is not None else CERTIFICATE_NOT_CHECKED,
        'certificate_sha256': actual, 'checks': checks,
        'permissions': permissions, 'components': components, 'native_libraries': native,
        'defined_dex_classes': len(classes), 'credential_pattern_matches': secrets,
        'bounded_json_parser_class_present': b'Ldev/sudharsana/babbleflow/JsonGuard$DepthLimitedTokener;' in classes,
        'platform_cleartext_allowed': cleartext,
        'limits': [
            'Static inspection cannot certify absence of malware or vulnerabilities.',
            'OSS platform HTTP support is intentional; code must enforce explicit private-network consent.',
            'Native fuzzing, physical device behavior and live provider acceptance require separate evidence.',
            'No APK or matched credential value is uploaded or printed by this script.',
        ],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', type=Path, required=True)
    parser.add_argument('--flavor', choices=('oss', 'play'), default='oss')
    signature = parser.add_mutually_exclusive_group()
    signature.add_argument('--certificate', help='expected signing certificate SHA-256')
    signature.add_argument('--pinned-certificate', action='store_true', help='expect the public release certificate')
    signature.add_argument('--no-signature', action='store_true',
                           help='skip the certificate checks and say so. Never enough for a release.')
    parser.add_argument('--output', type=Path)
    parser.add_argument('--alignment-only', action='store_true',
                        help='Only check 16 KB alignment (zip and native libraries). Works on an unsigned APK; needs no certificate or output file.')
    args = parser.parse_args()
    if args.alignment_only and (args.certificate is not None or args.pinned_certificate):
        parser.error('--alignment-only checks no certificate: drop it, or run the full check without --alignment-only')
    if args.alignment_only:
        checks, misaligned = alignment_checks(args.apk.resolve(), sdk_root())
        print(json.dumps({'apk': str(args.apk), 'checks': checks, 'misaligned_libraries': misaligned}, indent=2))
        raise SystemExit(0 if all(checks.values()) else 1)
    if not (args.certificate or args.pinned_certificate or args.no_signature):
        parser.error('give --pinned-certificate, --certificate or --no-signature (or --alignment-only)')
    if not args.no_signature and not args.output:
        parser.error('--output is required for a release check')
    if not os.environ.get('JAVA_HOME'):
        parser.error('set JAVA_HOME')
    certificate = pinned_certificate() if args.pinned_certificate else args.certificate
    sdk = sdk_root()
    jdk = Path(os.environ['JAVA_HOME'])
    report = inspect(args.apk.resolve(), args.flavor, certificate, sdk, jdk)
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, indent=2) + '\n')
    failed = [name for name, passed in report['checks'].items() if not passed]
    print(json.dumps({'version': report['version_name'], 'sha256': report['sha256'], 'certificate': report['certificate'],
                      'checks': report['checks'], 'failed': failed, 'report': str(args.output) if args.output else None}, indent=2))
    raise SystemExit(1 if failed else 0)


if __name__ == '__main__':
    main()
