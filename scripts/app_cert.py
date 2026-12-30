"""The public release signing certificate of the app.

APP_CERT_SHA256 is the SHA-256 fingerprint of the certificate that signs every release APK. It is a public value, also
written in docs/RELEASING.md, "Fingerprints". scripts/check_apk_signer.py and scripts/audit_apk.py check APKs against it.
"""

APP_CERT_SHA256 = "69:F9:A8:5E:00:77:E0:08:B0:C8:FE:42:0F:BB:F6:50:CB:7C:3F:28:9F:C1:D3:58:4B:A0:D6:A9:EE:EB:AF:05"
