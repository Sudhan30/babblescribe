.PHONY: build test release bundle
build:
	./scripts/build-apk.sh
test:
	./scripts/check-brand.sh
	python3 -I -m py_compile scripts/*.py
	./gradlew :app:testOssDebugUnitTest :app:testPlayDebugUnitTest :app:lintOssDebug :app:lintPlayDebug --console=plain
# The GitHub APK (oss). Needs RELEASE_TAG=vX.Y.Z (make passes it on to the script), BABBLESCRIBE_KEYSTORE and BABBLESCRIBE_KEYSTORE_PASSWORD.
release:
	./scripts/build-release.sh
# The signed Play bundle, verified. Same signing inputs as release, and the same RELEASE_TAG=vX.Y.Z (the tag of the GitHub release, which must exist and point at HEAD).
bundle:
	./scripts/build-release.sh --bundle
