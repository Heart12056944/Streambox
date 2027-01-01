#!/bin/bash
python3 smoke/server.py > /tmp/server.txt 2>&1 &
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell settings put global window_animation_scale 0; adb shell settings put global transition_animation_scale 0
adb shell settings put secure immersive_mode_confirmations confirmed
adb shell settings put global hide_error_dialogs 1
adb shell input keyevent HOME; sleep 20; adb shell getprop ro.build.version.sdk
adb logcat -c
timeout 1200 adb shell am instrument -w -r -e class com.streambox.app.$1 com.streambox.app.test/androidx.test.runner.AndroidJUnitRunner > /tmp/inst.txt 2>&1
echo "=====RESULT"; grep -vE "INSTRUMENTATION_STATUS: (id|numtests|current|stream)=|^$" /tmp/inst.txt | tail -150
echo "=====CRASH"; adb logcat -d -b crash | tail -60
echo "=====OUT"; adb logcat -d -s System.out | tail -60; cat /tmp/server.txt | tail -5
pip install -q pillow > /dev/null 2>&1; mkdir -p /tmp/shots
for f in $(adb shell run-as com.streambox.app ls files/shots | tr -d '\r'); do adb exec-out run-as com.streambox.app cat files/shots/$f > /tmp/shots/$f; done
python3 - <<'PY'
import glob,base64,io,os
from PIL import Image
for f in sorted(glob.glob('/tmp/shots/*.png')):
    try: im=Image.open(f).convert('RGB')
    except Exception as e: print('bad',f,e); continue
    k=float(os.environ.get("SHOT","560"))/max(im.size); im=im.resize((int(im.width*k),int(im.height*k)),Image.LANCZOS); o=io.BytesIO(); im.save(o,'JPEG',quality=62)
    b=base64.b64encode(o.getvalue()).decode(); n=os.path.basename(f)
    for i in range(0,len(b),3000): print(f'IMG|{n}|{b[i:i+3000]}')
PY
grep -q "^OK (" /tmp/inst.txt
