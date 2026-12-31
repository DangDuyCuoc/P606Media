#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEPS_DIR="${HOME}/.p606media-deps"
BUILD_DIR="${HOME}/.p606media-build"
OUT_DIR="${PROJECT_DIR}/releases"

VERSION_NAME=$(grep -oE 'android:versionName="[^"]+"' "${PROJECT_DIR}/app/AndroidManifest.xml" | head -n1 | cut -d'"' -f2)
APK_NAME="P6-06-Media-v${VERSION_NAME:-1.4}.apk"

# Locate android.jar (supports Laptop ANDROID_HOME/ANDROID_SDK_ROOT and Android com.agy)
ANDROID_JAR="${ANDROID_JAR:-}"
if [ -z "$ANDROID_JAR" ] || [ ! -f "$ANDROID_JAR" ]; then
  for candidate in \
    "${HOME}/.gemini/config/AIAgent/android.jar" \
    "/storage/emulated/0/Documents/ChanTamFleet/apkbuild/android.jar" \
    "${ANDROID_HOME:-/nonexistent}/platforms/android-34/android.jar" \
    "${ANDROID_HOME:-/nonexistent}/platforms/android-33/android.jar" \
    "${ANDROID_SDK_ROOT:-/nonexistent}/platforms/android-34/android.jar" \
    "${ANDROID_SDK_ROOT:-/nonexistent}/platforms/android-33/android.jar"; do
    if [ -f "$candidate" ]; then
      ANDROID_JAR="$candidate"
      break
    fi
  done
fi

if [ -z "$ANDROID_JAR" ] || [ ! -f "$ANDROID_JAR" ]; then
  echo "ERROR: android.jar not found. Set ANDROID_JAR or ANDROID_HOME before running build-apk.sh." >&2
  exit 1
fi

echo "=== [1/8] Ensuring clean upstream dependencies ==="
python3 "${PROJECT_DIR}/scripts/fetch_deps.py"

echo "=== [2/8] Preparing build workspace & extracting AARs ==="
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR"/{aars/libvlc,aars/docfile,aars/core,res_compiled,res_gen/values,gen,classes,dex,assets,lib,apk_stage} "$OUT_DIR"

unzip -q -o "${DEPS_DIR}/raw/libvlc-all-3.6.0.aar" -d "$BUILD_DIR/aars/libvlc"
unzip -q -o "${DEPS_DIR}/raw/documentfile-1.0.1.aar" -d "$BUILD_DIR/aars/docfile"
unzip -q -o "${DEPS_DIR}/raw/core-1.9.0.aar" -d "$BUILD_DIR/aars/core"

# Resolve default TMDB key at build time into ephemeral build dir (never committed to source)
python3 - "$DEPS_DIR/tmdb_key.txt" "$BUILD_DIR/res_gen/values/tmdb_key.xml" << 'PYEOF'
import os, re, sys, urllib.request
cache_file, out_xml = sys.argv[1], sys.argv[2]
key = os.environ.get("P606_TMDB_KEY", "").strip()
if not key and os.path.isfile(cache_file):
    key = open(cache_file).read().strip()
if not key:
    try:
        txt = urllib.request.urlopen(
            "https://raw.githubusercontent.com/nova-video-player/aos-MediaLib/v6.6/res/values/donottranslate.xml",
            timeout=10,
        ).read().decode()
        m = re.search(r'tmdb_api_key">([0-9a-f]{32})<', txt)
        if m:
            key = m.group(1)
            with open(cache_file, "w") as f:
                f.write(key)
    except Exception:
        pass
with open(out_xml, "w") as f:
    f.write(f'<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <string name="default_tmdb_key">{key}</string>\n</resources>\n')
print("TMDB build-time resource ready:", "configured" if key else "empty")
PYEOF

echo "=== [3/8] Generating P6-06 Media icon & TV banner ==="
python3 "${PROJECT_DIR}/scripts/gen_icons.py" "${PROJECT_DIR}/app/res/drawable-nodpi"

echo "=== [4/8] Compiling & linking resources (aapt2) ==="
if [ -d "$BUILD_DIR/aars/libvlc/assets" ]; then
  cp -r "$BUILD_DIR/aars/libvlc/assets/"* "$BUILD_DIR/assets/"
fi

aapt2 compile --dir "$BUILD_DIR/aars/libvlc/res" -o "$BUILD_DIR/res_compiled/libvlc_res.zip"
aapt2 compile --dir "${PROJECT_DIR}/app/res" -o "$BUILD_DIR/res_compiled/app_res.zip"
aapt2 compile --dir "$BUILD_DIR/res_gen" -o "$BUILD_DIR/res_compiled/gen_res.zip"

aapt2 link \
  -I "$ANDROID_JAR" \
  --manifest "${PROJECT_DIR}/app/AndroidManifest.xml" \
  -A "$BUILD_DIR/assets" \
  --java "$BUILD_DIR/gen" \
  --extra-packages org.videolan:org.videolan.libvlc \
  --auto-add-overlay \
  -o "$BUILD_DIR/base.apk" \
  "$BUILD_DIR/res_compiled/libvlc_res.zip" \
  "$BUILD_DIR/res_compiled/app_res.zip" \
  "$BUILD_DIR/res_compiled/gen_res.zip"

echo "=== [5/8] Compiling clean Java sources (vn.p606.media.*) ==="
DEP_JARS=(
  "$BUILD_DIR/aars/libvlc/classes.jar"
  "$BUILD_DIR/aars/docfile/classes.jar"
  "$BUILD_DIR/aars/core/classes.jar"
  "${DEPS_DIR}/raw/smbj-0.13.0.jar"
  "${DEPS_DIR}/raw/asn-one-0.6.0.jar"
  "${DEPS_DIR}/raw/mbassador-1.3.0.jar"
  "${DEPS_DIR}/raw/bcprov-jdk18on-1.77.jar"
  "${DEPS_DIR}/raw/slf4j-api-1.7.36.jar"
  "${DEPS_DIR}/raw/slf4j-nop-1.7.36.jar"
  "${DEPS_DIR}/raw/annotation-1.7.1.jar"
)

CLASSPATH="$ANDROID_JAR"
for j in "${DEP_JARS[@]}"; do
  CLASSPATH="${CLASSPATH}:${j}"
done

JAVA_FILES=$(find "${PROJECT_DIR}/app/src/main/java" "$BUILD_DIR/gen" -name "*.java")
javac --release 11 -encoding UTF-8 -classpath "$CLASSPATH" -d "$BUILD_DIR/classes" $JAVA_FILES

echo "=== [6/8] Converting classes & libraries to DEX (d8) ==="
CLASS_FILES=$(find "$BUILD_DIR/classes" -name "*.class")
d8 --min-api 21 --lib "$ANDROID_JAR" --output "$BUILD_DIR/dex" $CLASS_FILES "${DEP_JARS[@]}"

echo "=== [7/8] Packaging APK with arm64-v8a & armeabi-v7a LibVLC native libs ==="
cp "$BUILD_DIR/base.apk" "$BUILD_DIR/unsigned.apk"

python3 - "$BUILD_DIR" << 'PYEOF'
import os, sys, zipfile

build_dir = sys.argv[1]
apk_path = os.path.join(build_dir, "unsigned.apk")
dex_dir = os.path.join(build_dir, "dex")
jni_dir = os.path.join(build_dir, "aars", "libvlc", "jni")

with zipfile.ZipFile(apk_path, "a") as zf:
    for fn in sorted(os.listdir(dex_dir)):
        if fn.endswith(".dex"):
            zf.write(os.path.join(dex_dir, fn), fn, compress_type=zipfile.ZIP_DEFLATED)
    for abi in ("arm64-v8a", "armeabi-v7a"):
        abi_dir = os.path.join(jni_dir, abi)
        if not os.path.isdir(abi_dir):
            continue
        for so in sorted(os.listdir(abi_dir)):
            if so.endswith(".so"):
                zf.write(os.path.join(abi_dir, so), f"lib/{abi}/{so}", compress_type=zipfile.ZIP_DEFLATED)
PYEOF

echo "=== [8/8] Signing release APK ==="
MEDIA_KS="${P606_KEYSTORE:-${HOME}/.p606-media.jks}"
MEDIA_PASS="${P606_KEYSTORE_PASS:-p606media}"

if [ ! -f "$MEDIA_KS" ] && [ -f "/storage/emulated/0/Backup/Keystore/P6-06-Media.jks" ]; then
  MEDIA_KS="/storage/emulated/0/Backup/Keystore/P6-06-Media.jks"
fi

if [ ! -f "$MEDIA_KS" ]; then
  keytool -genkeypair -v -keystore "$MEDIA_KS" -alias p606media \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$MEDIA_PASS" -keypass "$MEDIA_PASS" \
    -dname "CN=P606 Media, OU=Media, O=P606, L=RachGia, C=VN"
fi

FINAL_APK="${OUT_DIR}/${APK_NAME}"
apksigner sign --ks "$MEDIA_KS" --ks-pass "pass:${MEDIA_PASS}" --out "$FINAL_APK" "$BUILD_DIR/unsigned.apk"
apksigner verify "$FINAL_APK"

if [ -d "/storage/emulated/0/Download" ]; then
  cp "$FINAL_APK" "/storage/emulated/0/Download/${APK_NAME}"
fi

ls -lh "$FINAL_APK"
echo "=== BUILD SUCCESSFUL: ${FINAL_APK} ==="
