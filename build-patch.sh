#!/usr/bin/env bash
set -euo pipefail

# Build patched AIXiaokaGUI.apk (zero-extra-process AI Brain + unlocked custom wakeup word).
#
# Usage:
#   bash build-patch.sh <base_AIXiaokaGUI.apk> <platform.pk8> <platform.x509.pem> [out.apk]
#
# Optional env:
#   ANDROID_SDK_ROOT  (auto-detects ../toolchain/sdk if unset)
#   JAVA_HOME         (auto-detects ../toolchain/jdk-17.0.20.1+1/Contents/Home if unset)

if [ $# -lt 3 ]; then
  echo "Usage: $0 <base_AIXiaokaGUI.apk> <platform.pk8> <platform.x509.pem> [out.apk]" >&2
  exit 1
fi

BASE_APK="$1"
KEY="$2"
CERT="$3"
OUT_APK="${4:-dist/AIXiaokaGUI_ai_v1.apk}"
STRIP_32BIT="0"
TARGET="auto"
for arg in "${@:5}"; do
  case "$arg" in
    --strip-32bit-for-avd) STRIP_32BIT="1" ;;
    --target=e03|--e03) TARGET="e03" ;;
    --target=820a|--820a) TARGET="820a" ;;
  esac
done

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
WORKSPACE_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

if [ -z "${ANDROID_SDK_ROOT:-}" ] && [ -d "$WORKSPACE_ROOT/toolchain/sdk" ]; then
  export ANDROID_SDK_ROOT="$WORKSPACE_ROOT/toolchain/sdk"
fi
if [ -z "${JAVA_HOME:-}" ] && [ -d "$WORKSPACE_ROOT/toolchain/jdk-17.0.20.1+1/Contents/Home" ]; then
  export JAVA_HOME="$WORKSPACE_ROOT/toolchain/jdk-17.0.20.1+1/Contents/Home"
  export PATH="$JAVA_HOME/bin:$PATH"
fi

find_build_tool() {
  local name="$1"
  if command -v "$name" >/dev/null 2>&1; then
    command -v "$name"
    return
  fi
  if [ -n "${ANDROID_SDK_ROOT:-}" ]; then
    local found
    found="$(ls -d "$ANDROID_SDK_ROOT"/build-tools/*/"$name" 2>/dev/null | sort -V | tail -n 1 || true)"
    if [ -n "$found" ]; then
      echo "$found"
      return
    fi
  fi
  echo "ERROR: $name not found on PATH or ANDROID_SDK_ROOT/build-tools" >&2
  exit 1
}

ANDROID_JAR="$(ls -d "${ANDROID_SDK_ROOT:-/nonexistent}"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1 || true)"
if [ -z "$ANDROID_JAR" ]; then
  echo "ERROR: android.jar not found under ANDROID_SDK_ROOT/platforms" >&2
  exit 1
fi

APKTOOL="$(command -v apktool)"
JAVAC="$(command -v javac)"
D8="$(find_build_tool d8)"
ZIPALIGN="$(find_build_tool zipalign)"
APKSIGNER="$(find_build_tool apksigner)"

mkdir -p "$(dirname "$OUT_APK")"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

echo "==> [1/6] Compiling pure-Java AI addon to classes5.dex..."
mkdir -p "$WORK/classes" "$WORK/dex"
"$JAVAC" --release 8 -encoding UTF-8 -cp "$ANDROID_JAR" \
  -d "$WORK/classes" \
  "$SCRIPT_DIR"/addon/src/com/cardesk/xiaoka/ai/*.java

"$D8" --min-api 22 --lib "$ANDROID_JAR" --output "$WORK/dex" \
  $(find "$WORK/classes" -name "*.class")
ls -lh "$WORK/dex/classes.dex"

echo "==> [2/6] Decoding base APK (keep raw resources intact)..."
"$APKTOOL" d -f -r "$BASE_APK" -o "$WORK/dec" >/dev/null

if [ "$TARGET" = "auto" ]; then
  if [ -f "$WORK/dec/smali/com/ecarx/xiaoka/EasServiceManager\$3.smali" ]; then
    TARGET="e03"
  else
    TARGET="820a"
  fi
fi
echo "    Target platform: $TARGET"

echo "==> [3/6] Applying minimal smali hooks & bumping versionCode..."
if [ "$TARGET" = "e03" ]; then
  python3 "$SCRIPT_DIR/patches/apply_hooks_e03.py" "$WORK/dec"
  OLD_VER_CODE=66
  ADDON_DEX_NAME="classes2.dex"
else
  if [ "$STRIP_32BIT" = "1" ]; then
    echo "    (AVD arm64-only mode: stripping lib/armeabi-v7a + VrService no-native guard)"
    python3 "$SCRIPT_DIR/patches/apply_hooks.py" "$WORK/dec" --avd-no-native
    rm -rf "$WORK/dec/lib/armeabi-v7a"
  else
    python3 "$SCRIPT_DIR/patches/apply_hooks.py" "$WORK/dec"
  fi
  OLD_VER_CODE=986
  ADDON_DEX_NAME="classes5.dex"
fi

# Bump binary AXML versionCode (986/66 -> 20990101) without touching resources.arsc,
# so real head units can install via plain `adb install -r` (no `-d` needed).
NEW_VER_CODE="${VERSION_CODE:-20990101}"
python3 - "$WORK/dec/AndroidManifest.xml" "$OLD_VER_CODE" "$NEW_VER_CODE" <<'PY'
import struct, sys
p, old_code, new_code = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
data = bytearray(open(p, "rb").read())
pat = struct.pack("<II", 0x10000008, old_code)
count = data.count(pat)
assert count == 1, f"Expected 1 versionCode={old_code} entry in binary AndroidManifest.xml, found {count}"
idx = data.find(pat)
data[idx:idx+8] = struct.pack("<II", 0x10000008, new_code)
open(p, "wb").write(data)
print(f"  [OK] Bumped binary AndroidManifest.xml versionCode: {old_code} -> {new_code}")
PY

echo "==> [4/6] Rebuilding APK with apktool..."
"$APKTOOL" b "$WORK/dec" -o "$WORK/rebuilt.apk" >/dev/null

echo "==> [5/6] Injecting $ADDON_DEX_NAME & lossless DEFLATE-9 size optimization..."
python3 - "$WORK/rebuilt.apk" "$WORK/dex/classes.dex" "$WORK/opt.apk" "$ADDON_DEX_NAME" <<'PY'
import sys, zipfile
src_apk, dex_path, dst_apk, dex_name = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
# Keep resources.arsc and already-compressed media stored; DEFLATE-9 compress .so & .dex (extractNativeLibs=true).
STORE_EXTS = (".arsc", ".png", ".jpg", ".jpeg", ".webp", ".ogg", ".mp3", ".wav", ".aac", ".mp4")
with zipfile.ZipFile(src_apk, "r") as zin, zipfile.ZipFile(dst_apk, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zout:
    for info in zin.infolist():
        data = zin.read(info.filename)
        low = info.filename.lower()
        comp = zipfile.ZIP_STORED if low.endswith(STORE_EXTS) else zipfile.ZIP_DEFLATED
        zinfo = zipfile.ZipInfo(info.filename, date_time=info.date_time)
        zinfo.compress_type = comp
        zout.writestr(zinfo, data, compress_type=comp, compresslevel=9 if comp == zipfile.ZIP_DEFLATED else None)
    zout.write(dex_path, dex_name, compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)
PY

echo "==> [6/6] Zipaligning & signing with platform key..."
"$ZIPALIGN" -f 4 "$WORK/opt.apk" "$WORK/aligned.apk"
"$APKSIGNER" sign --key "$KEY" --cert "$CERT" --out "$OUT_APK" "$WORK/aligned.apk"
"$APKSIGNER" verify "$OUT_APK"

echo "DONE: $OUT_APK ($(du -h "$OUT_APK" | awk '{print $1}'))"
