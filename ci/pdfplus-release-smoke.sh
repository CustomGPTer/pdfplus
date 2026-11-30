#!/usr/bin/env bash
set -euo pipefail
sdk_tools="$ANDROID_HOME/build-tools/36.0.0"
# Only the disposable emulator debug key is available to this job.
"$sdk_tools/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --key-pass pass:android --out "$RUNNER_TEMP/pdfplus-smoke.apk" candidate/app-release-unsigned.apk
adb install -r "$RUNNER_TEMP/pdfplus-smoke.apk"
adb shell am force-stop uk.jj.pdfplus
adb shell am start -W -n uk.jj.pdfplus/.MainActivity
sleep 7
adb shell uiautomator dump /sdcard/pdfplus-release-ui.xml
adb pull /sdcard/pdfplus-release-ui.xml "$RUNNER_TEMP/pdfplus-release-ui.xml"
python3 -c "import os,xml.etree.ElementTree as E; assert any(n.get('text')=='Open PDF' for n in E.parse(os.environ['RUNNER_TEMP']+'/pdfplus-release-ui.xml').iter('node'))"
adb exec-out screencap -p > pdfplus-release-home.png
