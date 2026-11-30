#!/usr/bin/env bash
set -euo pipefail
sdk_tools="$ANDROID_HOME/build-tools/36.0.0"
# Create a disposable certificate solely for this emulator. The release key stays private.
keydir=$(mktemp -d)
trap 'rm -rf "$keydir"' EXIT
export PDFPLUS_TEST_KEY_PASSWORD=$(openssl rand -hex 24)
keytool -genkeypair -keystore "$keydir/test.p12" -storetype PKCS12 -alias smoke -keyalg RSA -keysize 2048 -validity 2 -dname 'CN=PDFPlus Emulator' -storepass:env PDFPLUS_TEST_KEY_PASSWORD
adb uninstall uk.jj.pdfplus >/dev/null 2>&1 || true
"$sdk_tools/apksigner" sign --ks "$keydir/test.p12" --ks-pass env:PDFPLUS_TEST_KEY_PASSWORD --key-pass env:PDFPLUS_TEST_KEY_PASSWORD --out "$RUNNER_TEMP/pdfplus-smoke.apk" candidate/app-release-unsigned.apk
adb install -r "$RUNNER_TEMP/pdfplus-smoke.apk"
adb shell am force-stop uk.jj.pdfplus
adb shell am start -W -n uk.jj.pdfplus/.MainActivity
sleep 7
adb shell uiautomator dump /sdcard/pdfplus-release-ui.xml
adb pull /sdcard/pdfplus-release-ui.xml "$RUNNER_TEMP/pdfplus-release-ui.xml"
python3 -c "import os,xml.etree.ElementTree as E; assert any(n.get('text')=='Open PDF' for n in E.parse(os.environ['RUNNER_TEMP']+'/pdfplus-release-ui.xml').iter('node'))"
adb exec-out screencap -p > pdfplus-release-home.png
