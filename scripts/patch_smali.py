#!/usr/bin/env python3
"""Patch Gboard 18.6.5.1002251336 smali for the configurable ASR feature."""
import re
import sys
from pathlib import Path

ROOT = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("gboard/work/smali_patched")
HELPER = "Lcom/google/android/inputmethod/latin/asr/AsrPatch;"

def read(rel):
    p = ROOT / rel
    if not p.exists():
        raise SystemExit(f"missing smali file: {p}")
    return p.read_text(encoding="utf-8")

def write(rel, text):
    p = ROOT / rel
    p.write_text(text, encoding="utf-8", newline="\n")

def once(text, old, new, what):
    if new in text:
        return text
    if text.count(old) != 1:
        raise SystemExit(f"patch anchor count for {what}: {text.count(old)}")
    return text.replace(old, new, 1)

# 1) pbk is GoogleInputMethodService, the real implementation behind LatinIME.
pbk_rel = "classes1/pbk.smali"
pbk = read(pbk_rel)

# attach(this) as first statement in onCreate()
m = re.search(r"(\.method public final onCreate\(\)V\s+\.registers \d+\s*\n)", pbk)
if not m:
    raise SystemExit("onCreate header not found")
if "AsrPatch;->attach" not in pbk:
    ins = (
        "    invoke-static {p0}, " + HELPER + "->attach(Landroid/content/Context;)V\n\n"
    )
    pbk = pbk[:m.end()] + ins + pbk[m.end():]

# detach() as first statement in onDestroy()
m = re.search(r"(\.method public final onDestroy\(\)V\s+\.registers \d+\s*\n)", pbk)
if not m:
    raise SystemExit("onDestroy header not found")
if "AsrPatch;->detach" not in pbk:
    ins = "    invoke-static {}, " + HELPER + "->detach()V\n\n"
    pbk = pbk[:m.end()] + ins + pbk[m.end():]

# cancel held recording when the IME window hides
m = re.search(r"(\.method public final onWindowHidden\(\)V\s+\.registers \d+\s*\n)", pbk)
if not m:
    raise SystemExit("onWindowHidden header not found")
if "AsrPatch;->onWindowHidden" not in pbk:
    ins = "    invoke-static {}, " + HELPER + "->onWindowHidden()V\n\n"
    pbk = pbk[:m.end()] + ins + pbk[m.end():]

# catch up missed screenshots when the IME window opens or starts an input session
m = re.search(r"(\.method public final onWindowShown\(\)V\s+\.registers \d+\s*\n)", pbk)
if not m:
    raise SystemExit("onWindowShown header not found")
if "AsrPatch;->onWindowShown" not in pbk[m.start():m.start() + 300]:
    ins = "    invoke-static {}, " + HELPER + "->onWindowShown()V\n\n"
    pbk = pbk[:m.end()] + ins + pbk[m.end():]

m = re.search(r"(\.method public final onStartInputView\(Landroid/view/inputmethod/EditorInfo;Z\)V\s+\.registers \d+\s*\n)", pbk)
if not m:
    raise SystemExit("onStartInputView header not found")
if "AsrPatch;->onWindowShown" not in pbk[m.start():m.start() + 300]:
    ins = "    invoke-static {}, " + HELPER + "->onWindowShown()V\n\n"
    pbk = pbk[:m.end()] + ins + pbk[m.end():]
write(pbk_rel, pbk)

# 2) SoftKeyboardView.dispatchTouchEvent(): run our Space long-press detector first.
skv_rel = "classes1/com/google/android/libraries/inputmethod/widgets/SoftKeyboardView.smali"
skv = read(skv_rel)
sig = ".method public final dispatchTouchEvent(Landroid/view/MotionEvent;)Z\n"
if "AsrPatch;->onKeyboardTouch" not in skv:
    start = skv.find(sig)
    if start < 0:
        raise SystemExit("dispatchTouchEvent not found")
    reg = re.search(r"    \.registers (\d+)\n", skv[start:])
    if not reg:
        raise SystemExit("dispatchTouchEvent .registers not found")
    end = skv.find(".end method", start)
    body = skv[start:end]
    # Original method uses v0-v3 and p0/p1. Make room for one new local v4.
    if reg.group(1) != "6":
        raise SystemExit("unexpected dispatchTouchEvent registers: " + reg.group(1))
    if re.search(r"(?<![A-Za-z0-9_])v[45](?![A-Za-z0-9_])", body):
        raise SystemExit("dispatchTouchEvent unexpectedly uses v4/v5")
    new_header = sig + "    .registers 7\n\n"
    hook = (
        "    invoke-static {p0, p1}, " + HELPER
        + "->onKeyboardTouch(Landroid/view/View;Landroid/view/MotionEvent;)Z\n"
        "    move-result v4\n"
        "    if-eqz v4, :cond_yg_asr_original\n"
        "    const/4 v4, 0x1\n"
        "    return v4\n\n"
        ":cond_yg_asr_original\n"
    )
    # Drop the original header (.method line + .registers line), keep the body.
    rest = skv[start + len(sig):]
    rest = re.sub(r"    \.registers 6\n", "", rest, count=1)
    skv = skv[:start] + new_header + hook + rest
write(skv_rel, skv)

# 3) Disable Gboard's stock voice handlers at their public event entry points.
#    Both methods implement sas.g(oak) and are only responsible for voice launch events.
for rel in ("classes1/ikf.smali", "classes1/klb.smali"):
    text = read(rel)
    pat = re.compile(r"\.method public final g\(Loak;\)Z\s+\.registers (\d+).*?\.end method", re.S)
    m = pat.search(text)
    if not m:
        raise SystemExit(f"sas.g(oak) not found in {rel}")
    regs = m.group(1)
    repl = (
        ".method public final g(Loak;)Z\n"
        f"    .registers {regs}\n\n"
        "    const/4 v0, 0x0\n\n"
        "    return v0\n"
        ".end method"
    )
    text = text[:m.start()] + repl + text[m.end():]
    write(rel, text)

# 3b) 只屏蔽“长按空格弹键盘选择器”这个参数，保留 🌐 语言键的单击与长按。
#     poz.m(oak) 中：
#       -0x2726 SHOW_SYSTEM_IME_PICKER：
#          参数 "floating_globe" → 长按 🌐 打开系统输入法选择器（保留）
#          参数 "globe"/"access_point" → 长按 🌐 打开 Gboard LanguagePicker（保留）
#          参数 "space"          → 长按空格弹 Gboard LanguagePicker（直接消费并返回 true）
#       -0x271b SWITCH_TO_NEXT_LANGUAGE（🌐 单击）
#       -0x27d5 SWITCH_TO_NEXT_LANGUAGE_ALLOWING_OTHER_IMES（🌐 切换含其他输入法）
#     原代码在 :cond_67 处判断 "space".equals(p1) 仅用于上报 space_long_press_ime_picker 埋点，
#     之后无条件落入 :cond_84 弹出 LanguagePicker；因此必须改为命中 "space" 时直接跳 :cond_b3
#     返回 true，非 "space" 则跳 :cond_84 照常打开 LanguagePicker。
poz_rel = "classes1/poz.smali"
poz = read(poz_rel)
poz_method = re.search(r"\.method public final m\(Loak;\)Z\s+\.registers \d+.*?\.end method", poz, re.S)
if not poz_method:
    raise SystemExit("poz.m(oak) not found")
poz_body = poz_method.group(0)
gap = r"(?:\s*\.line \d+\s*|\s+)*"
space_pat = re.compile(
    r'(const-string v0, "space"' + gap
    + r'invoke-static \{v0, p1\}, Lj\$/util/Objects;->equals\(Ljava/lang/Object;Ljava/lang/Object;\)Z' + gap
    + r'move-result p1' + gap + r')'
    + r'if-eqz p1, :cond_84',
    re.S,
)
matches = list(space_pat.finditer(poz_body))
if len(matches) != 1:
    raise SystemExit(f"poz.m space branch count unexpected: {len(matches)}")
if ":cond_b3" not in poz_body or ":cond_84" not in poz_body:
    raise SystemExit("poz.m target labels (:cond_84 / :cond_b3) not found")
poz_new = space_pat.sub(r"\1if-nez p1, :cond_b3\n\n    goto :cond_84", poz_body, count=1)
poz = poz[:poz_method.start()] + poz_new + poz[poz_method.end():]
write(poz_rel, poz)

# 4) 在 Gboard 自带设置首页动态插入“ASR 语音识别”入口。
#    classes2.dex 已用满 65536 个 method_ids，不能再向 PreferenceHeaderFragment（classes2）
#    增加方法引用；因此把钩子放在 classes1.dex 的 SettingsActivity.onCreate()，
#    由 AsrSettingsInjector 通过 FragmentManager 找到 PreferenceHeaderFragment 后注入。
settings_rel = "classes1/com/google/android/apps/inputmethod/latin/preference/SettingsActivity.smali"
settings = read(settings_rel)
method_header = (
    ".method protected final onCreate(Landroid/os/Bundle;)V\n"
    "    .registers 7\n"
)
if "AsrSettingsInjector;->injectFromActivity" not in settings:
    if settings.count(method_header) != 1:
        raise SystemExit(f"SettingsActivity.onCreate header count unexpected: {settings.count(method_header)}")
    hook = (
        "    invoke-static {p0}, Lcom/google/android/inputmethod/latin/asr/AsrSettingsInjector;"
        "->injectFromActivity(Landroid/app/Activity;)V\n\n"
    )
    settings = settings.replace(method_header, method_header + hook, 1)
    write(settings_rel, settings)

# 4b) 从 ASR 设置页返回后，Gboard 会从 XML 重建偏好列表，之前动态插入的行会消失。
#     SettingsActivity 的父类 qpv 已把 onResume() 声明为 final，不能在其子类覆盖；
#     因此钩在 classes1 的 qpv.onResume()，注入器只对 SettingsActivity 生效。
qpv_rel = "classes1/qpv.smali"
qpv = read(qpv_rel)
resume_header = ".method protected final onResume()V\n    .registers 3\n"
if "AsrSettingsInjector;->injectFromActivity" not in qpv:
    if qpv.count(resume_header) != 1:
        raise SystemExit(f"qpv.onResume header count unexpected: {qpv.count(resume_header)}")
    hook = (
        "    invoke-static {p0}, Lcom/google/android/inputmethod/latin/asr/AsrSettingsInjector;"
        "->injectFromActivity(Landroid/app/Activity;)V\n\n"
    )
    qpv = qpv.replace(resume_header, resume_header + hook, 1)
    write(qpv_rel, qpv)

# 5) 建议栏剪贴板/截图卡片支持左滑、右滑或上滑划掉，立刻恢复顶部工具栏。
#    fmw.b(...) 在把 chip 列表 v4 传给 Lqrk;->e(List) 前，v1=Lfmw (AutoPasteSuggestionHelper), v4=List<View>。
fmw_rel = "classes1/fmw.smali"
fmw = read(fmw_rel)
fmw_anchor = "    invoke-virtual {v7, v4}, Lqrk;->e(Ljava/util/List;)V\n"
if "ClipboardEnhancer;->attachSwipeToDismiss" not in fmw:
    if fmw.count(fmw_anchor) != 1:
        raise SystemExit(f"fmw.b chip list anchor count unexpected: {fmw.count(fmw_anchor)}")
    fmw_hook = (
        "    invoke-static {v1, v4}, Lcom/google/android/inputmethod/latin/asr/ClipboardEnhancer;"
        "->attachSwipeToDismiss(Ljava/lang/Object;Ljava/util/List;)V\n\n"
    )
    fmw = fmw.replace(fmw_anchor, fmw_hook + fmw_anchor, 1)
    write(fmw_rel, fmw)

print("smali patched:", ROOT)
