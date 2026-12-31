#!/usr/bin/env python3
"""Build a Gboard APK from the ORIGINAL resources while replacing manifest + DEX (+ optional native libs).

Usage: build_hybrid.py ORIGINAL_BASE.apk PATCHED_APK_FOR_MANIFEST DEX_DIR HELPER_DEX OUT_UNSIGNED.apk [NATIVE_LIBS_DIR]
"""
import sys
import zipfile
from pathlib import Path

orig, patched, dex_dir, helper_dex, out = [Path(x) for x in sys.argv[1:6]]
native_libs_dir = Path(sys.argv[6]) if len(sys.argv) >= 7 and sys.argv[6] else None
dex_dir = Path(dex_dir)
helper_dex = Path(helper_dex)

extra_libs = {}
if native_libs_dir and native_libs_dir.is_dir():
    for so in sorted(native_libs_dir.rglob("*.so")):
        rel = so.relative_to(native_libs_dir).as_posix()
        extra_libs[f"lib/{rel}"] = so

with zipfile.ZipFile(patched, "r") as zp:
    patched_manifest = zp.read("AndroidManifest.xml")

removed_sig = []
replaced = []
added = []
with zipfile.ZipFile(orig, "r") as zin, zipfile.ZipFile(out, "w") as zout:
    for info in zin.infolist():
        name = info.filename
        if name.startswith("classes") and name.endswith(".dex"):
            continue
        if name.startswith("META-INF/") and name.upper().endswith((".SF", ".RSA", ".DSA", ".EC", ".MF")):
            removed_sig.append(name)
            continue
        if name in extra_libs:
            continue
        data = zin.read(name)
        if name == "AndroidManifest.xml":
            data = patched_manifest
            replaced.append(name)
        # Preserve ZipInfo metadata (compression, timestamps, alignment-relevant fields).
        zi = zipfile.ZipInfo(name, date_time=info.date_time)
        zi.compress_type = info.compress_type
        zi.external_attr = info.external_attr
        zi.internal_attr = info.internal_attr
        zi.flag_bits = info.flag_bits
        zi.create_system = info.create_system
        zout.writestr(zi, data)
    for name in ("classes.dex", "classes2.dex", "classes3.dex", "classes4.dex"):
        p = dex_dir / name
        if not p.exists():
            raise SystemExit(f"missing {p}")
        zi = zipfile.ZipInfo(name, date_time=(2026, 12, 17, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.external_attr = 0o100644 << 16
        zout.writestr(zi, p.read_bytes())
        added.append(name)
    if not helper_dex.exists():
        raise SystemExit(f"missing {helper_dex}")
    zi = zipfile.ZipInfo("classes5.dex", date_time=(2026, 12, 17, 0, 0, 0))
    zi.compress_type = zipfile.ZIP_DEFLATED
    zi.external_attr = 0o100644 << 16
    zout.writestr(zi, helper_dex.read_bytes())
    added.append("classes5.dex")
    for entry_name, so_path in extra_libs.items():
        zi = zipfile.ZipInfo(entry_name, date_time=(2026, 12, 29, 0, 0, 0))
        # Must be uncompressed for android:extractNativeLibs="false"
        zi.compress_type = zipfile.ZIP_STORED
        zi.external_attr = 0o100644 << 16
        zout.writestr(zi, so_path.read_bytes())
        added.append(entry_name)

print("replaced:", replaced)
print("removed old signatures:", len(removed_sig))
print("added:", added)
print("wrote", out, out.stat().st_size)
