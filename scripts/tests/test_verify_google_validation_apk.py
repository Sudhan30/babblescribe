"""The owner APK verifier must use signed identity fields, never labels or certificate subject text."""
from pathlib import Path
import os
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import verify_google_validation_apk as checker

class OwnerApkIdentity(unittest.TestCase):
    def check(self, certificate=None, badging=None):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / 'build-tools/37.0.0/lib').mkdir(parents=True)
            apk = root / 'test.apk'
            with zipfile.ZipFile(apk, 'w') as z:
                z.writestr('lib/arm64-v8a/fixture.so', b'fixture')
                z.writestr('classes.dex', b'GoogleBackupBenchmark com/google/android/gms/auth/api/identity')
            with patch.dict(os.environ, {'ANDROID_HOME': str(root)}), patch.object(checker.subprocess, 'check_output', side_effect=[
                certificate or 'V2 Signer: certificate SHA-256 digest: ' + checker.CERTIFICATE,
                badging or "package: name='dev.sudharsana.babblescribe' versionName='0.25.6-owner-validation'\nminSdkVersion:'30'\n",
            ]):
                return checker.verify(apk)

    def test_expected_signer_and_package_are_accepted(self):
        self.assertFalse(self.check()['debuggable'])

    def test_correct_digest_in_certificate_subject_cannot_hide_the_wrong_signer(self):
        subject = 'V2 Signer: certificate DN: CN=' + checker.CERTIFICATE
        wrong = '\nV2 Signer: certificate SHA-256 digest: ' + 'a' * 64
        with self.assertRaisesRegex(ValueError, 'certificate'):
            self.check(certificate=subject + wrong)

    def test_another_signer_cannot_be_added_alongside_the_expected_one(self):
        certificate = 'Signer #1 certificate SHA-256 digest: ' + checker.CERTIFICATE
        certificate += '\nSigner #2 certificate SHA-256 digest: ' + 'b' * 64
        with self.assertRaisesRegex(ValueError, 'certificate'):
            self.check(certificate=certificate)

    def test_a_label_cannot_hide_the_wrong_package(self):
        badging = "package: name='wrong.package' versionName='0.25.6'\napplication-label:'name='dev.sudharsana.babblescribe' versionName='0.25.6-owner-validation''\nminSdkVersion:'30'\n"
        with self.assertRaisesRegex(ValueError, 'validation APK'):
            self.check(badging=badging)

    def test_debuggable_validation_artifact_is_refused(self):
        badging = "package: name='dev.sudharsana.babblescribe' versionName='0.25.6-owner-validation'\nminSdkVersion:'30'\napplication-debuggable\n"
        with self.assertRaisesRegex(ValueError, 'nondebuggable'):
            self.check(badging=badging)

if __name__ == '__main__':
    unittest.main()
