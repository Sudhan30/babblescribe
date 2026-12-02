"""Times the password check in an already installed, signed owner validation APK. Never installs or changes app data."""
from pathlib import Path
import argparse
import os
import re
import subprocess
import tempfile
import sys
sys.path.insert(0, str(Path(__file__).resolve().parent))
from verify_google_validation_apk import verify

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--serial', required=True, help='Physical phone serial from adb devices')
parser.add_argument('--budget-ms', type=int, choices=(3000, 6000), default=3000, help='3000 on the owner phone; 6000 on the lower end phone')
args = parser.parse_args()
sdk = Path(os.environ.get('ANDROID_HOME') or os.environ['ANDROID_SDK_ROOT'])
adb = [str(sdk / 'platform-tools/adb'), '-s', args.serial]
def call(*parts):
    return subprocess.check_output(adb + list(parts), text=True, timeout=120).strip()
if call('shell', 'getprop', 'ro.kernel.qemu') == '1':
    raise SystemExit('This acceptance check needs a physical phone, not an emulator')
paths = call('shell', 'pm', 'path', 'dev.sudharsana.babblescribe').splitlines()
if len(paths) != 1 or not paths[0].startswith('package:/data/app/') or not paths[0].endswith('.apk'):
    raise SystemExit('Install the single owner validation APK first')
installed = paths[0].removeprefix('package:')
if not re.fullmatch(r'/data/app/[A-Za-z0-9_./=+~-]+\.apk', installed):
    raise SystemExit('Unexpected installed APK path')
with tempfile.TemporaryDirectory(prefix='babblescribe-validation-') as tmp:
    apk = Path(tmp) / 'installed.apk'
    call('pull', installed, str(apk))
    report = verify(apk)
    print('Verified the installed owner validation APK certificate, version and nondebuggable flag')
    # app_process derives from public fixture strings only. It does not open account, note, audio or key storage.
    result = call('shell', 'env', 'CLASSPATH=' + installed, 'app_process', '/system/bin', 'dev.sudharsana.babbleflow.GoogleBackupBenchmark')
    match = re.search(r'median=(\d+)', result)
    if not match:
        raise SystemExit('No timing result returned')
    median = int(match.group(1))
    print('A1 median:', median, 'ms; budget:', args.budget_ms, 'ms')
    if median > args.budget_ms:
        raise SystemExit('Timing budget exceeded. Do not turn backup on or create backup keys yet')
    print('Timing check passed on this phone. Record this result before turning on backup')
