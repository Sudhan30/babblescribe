#!/bin/bash
set -u
# Usage: ADB_SERIAL=<adb serial> MODELS=<dir with the two .litertlm files> OUT=<result dir> tools/polish-eval/phone-reuse/run.sh
# Build first: ./gradlew :app:assembleOssSpike --max-workers=4. On a shared phone wrap the call in the shared flock.
: "${ADB_SERIAL:?set ADB_SERIAL}" "${MODELS:?set MODELS}" "${OUT:?set OUT}"
if [ -n "${ANDROID_HOME:-}" ]; then ADB="$ANDROID_HOME/platform-tools/adb -s $ADB_SERIAL"; else ADB="adb -s $ADB_SERIAL"; fi
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../../.." && pwd)
PKG=dev.sudharsana.babblescribe.spike
APK=$REPO/app/build/outputs/apk/oss/spike/app-oss-spike.apk
declare -A SHA=([gemma-4-E2B-it.litertlm]=181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c [gemma-4-E4B-it.litertlm]=0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0)
cleanup() {
  $ADB shell am force-stop $PKG
  $ADB uninstall $PKG
  $ADB shell svc power stayon usb
  echo "cleanup done $(date -u +%T)"
}
trap cleanup EXIT
echo "install $(date -u +%T)"
$ADB install -r $APK || exit 1
$ADB shell run-as $PKG mkdir -p files/models/polish files/polish-spike; mkdir -p "$OUT"
$ADB exec-in "run-as $PKG sh -c 'cat > files/polish-spike/passages.json'" < "$HERE/passages.json"
for m in gemma-4-E2B-it.litertlm gemma-4-E4B-it.litertlm; do
  echo "push $m $(date -u +%T)"
  $ADB exec-in "run-as $PKG sh -c 'cat > files/models/polish/$m'" < $MODELS/$m
  have=$($ADB shell run-as $PKG sha256sum files/models/polish/$m | awk '{print $1}')
  [ "$have" = "${SHA[$m]}" ] && echo "sha ok $m" || { echo "SHA MISMATCH $m $have"; exit 1; }
done
ensure_model() { # re-push when another session's install wiped the app data between runs
  local m=$1 have
  have=$($ADB shell run-as $PKG sha256sum files/models/polish/$m 2>/dev/null | awk '{print $1}')
  if [ "$have" != "${SHA[$m]}" ]; then
    echo "re-push $m $(date -u +%T)"
    $ADB shell run-as $PKG mkdir -p files/models/polish files/polish-spike
    $ADB exec-in "run-as $PKG sh -c 'cat > files/polish-spike/passages.json'" < "$HERE/passages.json"
    $ADB exec-in "run-as $PKG sh -c 'cat > files/models/polish/$m'" < $MODELS/$m
  fi
}
run() { # model backend style
  local m=$1 b=$2 st=$3 tag=${1%.litertlm}-$2-$3
  ensure_model $m
  echo "run $tag $(date -u +%T)"
  $ADB shell am force-stop $PKG; sleep 20
  $ADB shell am start-foreground-service -n $PKG/dev.sudharsana.babbleflow.LocalPolishReuseSpikeService --es backend $b --es model $m --es style $st >/dev/null
  local f=files/polish-spike/reuse-$b-${m%.litertlm}-$st.json
  for i in $(seq 1 360); do
    sleep 10
    if $ADB shell run-as $PKG test -s $f; then break; fi
  done
  $ADB exec-out run-as $PKG cat $f > $OUT/$tag.json
  echo "done $tag $(wc -c < $OUT/$tag.json) bytes $(date -u +%T)"
  sleep 45
}
run gemma-4-E2B-it.litertlm gpu light
run gemma-4-E2B-it.litertlm cpu light
run gemma-4-E4B-it.litertlm gpu light
run gemma-4-E4B-it.litertlm cpu light
run gemma-4-E4B-it.litertlm gpu polished
run gemma-4-E4B-it.litertlm cpu polished
echo ALL_DONE
