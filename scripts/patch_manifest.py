#!/usr/bin/env python3
"""Patch decoded AndroidManifest.xml for the ASR settings Activity and LAN HTTP."""
import sys
from pathlib import Path

manifest = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("gboard/work/apktool_base/AndroidManifest.xml")
text = manifest.read_text(encoding="utf-8")

# Local/self-hosted ASR endpoints commonly use plain HTTP (LAN or adb reverse).
if 'android:usesCleartextTraffic="false"' in text:
    text = text.replace('android:usesCleartextTraffic="false"', 'android:usesCleartextTraffic="true"', 1)
elif 'android:usesCleartextTraffic="true"' not in text:
    raise SystemExit("usesCleartextTraffic attribute anchor missing")

# 修改版应用对外显示名为 ggboard。
if 'android:label="@string/ime_name"' in text:
    text = text.replace('android:label="@string/ime_name"', 'android:label="ggboard"', 1)
elif 'android:label="ggboard"' not in text:
    raise SystemExit("application label anchor missing")

# Gboard 设置 Activity（含工具栏视觉标题）原本单独引用 @string/...0x7f140c92（"Gboard 设置"）；
# 改为字面量 ggboard 设置，避免仍显示 Gboard。
old_settings_label = 'android:label="@string/APKTOOL_RENAMED_0x7f140c92" android:name="com.google.android.apps.inputmethod.latin.preference.SettingsActivity"'
new_settings_label = 'android:label="ggboard 设置" android:name="com.google.android.apps.inputmethod.latin.preference.SettingsActivity"'
if old_settings_label in text:
    text = text.replace(old_settings_label, new_settings_label, 1)
elif new_settings_label not in text:
    raise SystemExit("SettingsActivity label anchor missing")

import re

# ASR 设置页只从 Gboard 设置里的“ASR 语音识别”或长按空格的引导进入，
# 不再单独占用一个桌面图标；对外唯一应用入口/名称是 ggboard。
activity = '''        <activity android:configChanges="keyboardHidden|orientation|screenSize" android:exported="false" android:label="ggboard 设置" android:name="com.google.android.inputmethod.latin.asr.AsrSettingsActivity" android:theme="@android:style/Theme.Material.Light.NoActionBar" />
'''
needle = "        <meta-data android:name=\"com.android.vending.splits.required\""
existing = re.compile(
    r'[ \t]*<activity\b[^>]*android:name="com\.google\.android\.inputmethod\.latin\.asr\.AsrSettingsActivity"[^>]*(?:/>|>.*?</activity>)[ \t]*\r?\n?',
    re.S,
)
text = existing.sub('', text)
idx = text.find(needle)
if idx < 0:
    idx = text.rfind("    </application>")
if idx < 0:
    raise SystemExit("application close tag not found")
text = text[:idx] + activity + text[idx:]

manifest.write_text(text, encoding="utf-8", newline="\n")
print("manifest patched:", manifest)
