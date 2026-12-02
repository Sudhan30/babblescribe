#!/usr/bin/env python3
"""Read-only release APK inspection. This is evidence, not a malware or MASVS certification.

Uses the installed Android SDK, Java and readelf. Never uploads the APK or prints
matched credential values. Supply the expected public signing certificate fingerprint.
"""
import argparse
import hashlib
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


def run(args, env=None):
    return subprocess.run([str(a) for a in args], check=True, capture_output=True,
                          text=True, env=env).stdout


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
    zip_ok = subprocess.run([str(build / 'zipalign'), '-c', '-P', '16', '4', str(apk)], capture_output=True).returncode == 0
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


def inspect(apk, flavor, certificate, sdk, jdk):
    env = dict(os.environ, JAVA_HOME=str(jdk), PATH=str(jdk / 'bin') + os.pathsep + os.environ.get('PATH', ''))
    build = sorted((sdk / 'build-tools').iterdir())[-1]
    analyzer = sdk / 'cmdline-tools/latest/bin/apkanalyzer'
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
        'not_debuggable': app.get(A + 'debuggable', 'false') == 'false',
        'not_test_only': app.get(A + 'testOnly', 'false') == 'false',
        'platform_backup_disabled': app.get(A + 'allowBackup') == 'false',
        'no_package_queries': manifest.find('queries') is None,
    })
    allowlist = json.loads((ROOT / 'play/manifest-allowlist.json').read_text())
    permissions = sorted(p.get(A + 'name') for p in manifest.findall('uses-permission'))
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
        public = child.get(A + 'exported') == 'true'
        permission = child.get(A + 'permission', app.get(A + 'permission'))
        components.append({'kind': child.tag, 'name': name, 'exported': public, 'permission': permission})
        if public:
            exported.append(child.tag + ':' + name)
    checks['exported_components_within_allowlist'] = set(exported) <= set(allowlist['exported_components'])
    expected_permissions = {
        'dev.sudharsana.babbleflow.VoiceKeyboardService': 'android.permission.BIND_INPUT_METHOD',
        'androidx.work.impl.background.systemjob.SystemJobService': 'android.permission.BIND_JOB_SERVICE',
        'androidx.work.impl.diagnostics.DiagnosticsReceiver': 'android.permission.DUMP',
        'androidx.profileinstaller.ProfileInstallReceiver': 'android.permission.DUMP',
        'com.google.android.gms.auth.api.signin.RevocationBoundService': 'com.google.android.gms.auth.api.signin.permission.REVOCATION_NOTIFICATION',
    }
    checks['exported_service_receiver_permissions_pinned'] = all(
        c['permission'] == expected_permissions.get(c['name']) and c['name'] in expected_permissions
        for c in components if c['exported'] and c['kind'] in ('service', 'receiver'))
    checks['file_provider_private'] = all(not c['exported'] for c in components if c['kind'] == 'provider')
    checks['no_debug_certificate'] = 'Android Debug' not in signing
    alignment = subprocess.run([str(build / 'zipalign'), '-c', '-P', '16', '4', str(apk)], capture_output=True)
    checks['zip_alignment_16k'] = alignment.returncode == 0
    patterns = {
        'private_key': rb'-----BEGIN (?:RSA |EC |OPENSSH |ENCRYPTED )?PRIVATE KEY-----',
        'google_api_key': rb'AIza[0-9A-Za-z_-]{35}',
        'provider_secret': rb'sk-(?:proj-|ant-)?[A-Za-z0-9_-]{24,}',
        'aws_access_key': rb'AKIA[A-Z0-9]{16}',
    }
    secrets = []
    native = []
    classes = []
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory(prefix='babblescribe-apk-audit-') as scratch:
        names = archive.namelist()
        checks['unique_zip_paths'] = len(names) == len(set(names))
        checks['safe_zip_paths'] = all(not n.startswith('/') and '..' not in Path(n).parts for n in names)
        checks['zip_integrity'] = archive.testzip() is None
        checks['no_embedded_private_key_containers'] = not any(n.lower().endswith(('.p12', '.pfx', '.jks', '.keystore', '.key')) for n in names)
        for entry in archive.infolist():
            name = entry.filename
            data = archive.read(name)
            if name.endswith('.dex'):
                classes.extend(dex_classes(data))
            if name.endswith(('.dex', '.xml', '.json', '.txt', '.properties', '.pem', '.key', '.p12', '.jks')):
                for label, pattern in patterns.items():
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
    checks['no_credential_pattern_matches'] = not secrets
    checks['arm64_only'] = {n['file'].split('/')[1] for n in native} == {'arm64-v8a'}
    checks['native_nx_relro_now'] = all(n['non_executable_stack'] and n['relro'] and n['immediate_binding'] for n in native)
    checks['native_load_alignment_16k'] = all(n['load_alignment_16k'] for n in native)
    checks['oss_no_google_services_classes'] = flavor != 'oss' or not any(c.startswith(b'Lcom/google/android/gms/') for c in classes)
    checks['no_unit_test_framework_code'] = not any(c.startswith((b'Lorg/robolectric/', b'Lorg/junit/', b'Lokhttp3/mockwebserver/', b'Landroidx/compose/ui/test/')) for c in classes)
    resources = run([build / 'aapt2', 'dump', 'resources', apk])
    def compiled_xml(name, manifest_reference):
        match = re.search(r'resource (0x[0-9a-f]+) xml/' + re.escape(name) + r'\s+.*?\(file\) (\S+) type=XML', resources, re.S)
        if not match:
            return None
        if manifest_reference != '@ref/' + match.group(1):
            return None
        return ET.fromstring(run([analyzer, 'resources', 'xml', '--file', match.group(2), apk], env))

    def excluded(element):
        domains = {'root', 'file', 'database', 'sharedpref', 'external'}
        return element is not None and not element.findall('include') and domains <= {
            node.get('domain') for node in element.findall('exclude') if node.get('path', '.') in ('', '.')}

    backup = compiled_xml('backup_rules', app.get(A + 'fullBackupContent'))
    extraction = compiled_xml('data_extraction_rules', app.get(A + 'dataExtractionRules'))
    checks['compiled_backup_excludes_app_domains'] = excluded(backup)
    checks['compiled_cloud_and_device_transfer_exclude_app_domains'] = extraction is not None and all(
        excluded(extraction.find(kind)) for kind in ('cloud-backup', 'device-transfer'))
    provider_references = [meta.get(A + 'resource') for provider in app.findall('provider')
                           for meta in provider.findall('meta-data')
                           if meta.get(A + 'name') == 'android.support.FILE_PROVIDER_PATHS']
    paths = compiled_xml('file_paths', provider_references[0]) if len(provider_references) == 1 else None
    checks['compiled_file_provider_paths_narrow'] = paths is not None and len(paths) == 1 and all(
        node.tag == 'cache-path' and node.get('path') == 'voice-exports/' for node in paths)
    policy = compiled_xml('network_security_config', app.get(A + 'networkSecurityConfig'))
    checks['network_policy_present'] = policy is not None
    cleartext = None
    if policy is not None:
        cleartext = any(node.get('cleartextTrafficPermitted') == 'true' for node in policy.iter())
        checks['play_blocks_cleartext'] = flavor != 'play' or (not cleartext and app.get(A + 'usesCleartextTraffic', 'false') == 'false')
        checks['no_custom_trust_anchor_override'] = not any(node.tag in ('trust-anchors', 'debug-overrides') for node in policy.iter())
    return {
        'apk': str(apk), 'sha256': hashlib.sha256(apk.read_bytes()).hexdigest(), 'bytes': apk.stat().st_size,
        'flavor': flavor, 'version_name': manifest.get(A + 'versionName'), 'version_code': manifest.get(A + 'versionCode'),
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
    parser.add_argument('--certificate')
    parser.add_argument('--output', type=Path)
    parser.add_argument('--alignment-only', action='store_true',
                        help='Only check 16 KB alignment (zip and native libraries). Works on an unsigned APK; needs no certificate or output file.')
    args = parser.parse_args()
    if args.alignment_only:
        checks, misaligned = alignment_checks(args.apk.resolve(), sdk_root())
        print(json.dumps({'apk': str(args.apk), 'checks': checks, 'misaligned_libraries': misaligned}, indent=2))
        raise SystemExit(0 if all(checks.values()) else 1)
    if not args.certificate or not args.output:
        parser.error('--certificate and --output are required unless --alignment-only is given')
    sdk = sdk_root()
    jdk = Path(os.environ['JAVA_HOME'])
    report = inspect(args.apk.resolve(), args.flavor, args.certificate, sdk, jdk)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + '\n')
    failed = [name for name, passed in report['checks'].items() if not passed]
    print(json.dumps({'version': report['version_name'], 'sha256': report['sha256'], 'checks': report['checks'], 'report': str(args.output)}, indent=2))
    raise SystemExit(1 if failed else 0)


if __name__ == '__main__':
    main()
