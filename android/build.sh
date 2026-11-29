#!/data/data/com.termux/files/usr/bin/env bash
# Build RemoteTerminal.apk without Gradle, using Android SDK command-line tools.
# Needs: JDK 17+, Android SDK with build-tools and platforms;android-34,
#        aarch64-linux-android-clang (termux ndk) for the PTY native lib, and zip.
set -euo pipefail

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Set ANDROID_HOME or ANDROID_SDK_ROOT to your Android SDK folder}}"

ROOT="$(cd "$(dirname "$0")" && pwd)"
OUT="$ROOT/build"
BT="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -n 1)"
PLATFORM=""
for p in android-34 android-33; do
  if [ -f "$SDK/platforms/$p/android.jar" ]; then
    PLATFORM="$SDK/platforms/$p/android.jar"
    break
  fi
done
[ -n "$PLATFORM" ] || { echo "Missing android.jar in platforms. Run: sdkmanager 'platforms;android-34'"; exit 1; }
AAPT2="${BT}aapt2"
D8="${BT}d8"
ZIPALIGN="${BT}zipalign"
APKSIGNER="${BT}apksigner"

[ -f "$PLATFORM" ] || { echo "Missing $PLATFORM. Run: sdkmanager 'platforms;android-34'"; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/native/lib/arm64-v8a"

echo "==> 1/5 Linking manifest"
"$AAPT2" link -o "$OUT/app.apk" \
  --manifest "$ROOT/AndroidManifest.xml" \
  -I "$PLATFORM" \
  --min-sdk-version 26 --target-sdk-version 34

echo "==> 2/5 Compiling Java"
mapfile -t SOURCES < <(find "$ROOT/src" -name '*.java')
javac -Xlint:-options -source 8 -target 8 -cp "$PLATFORM" -d "$OUT/classes" "${SOURCES[@]}"

echo "==> 3/5 Building native PTY library (arm64-v8a)"
JDK_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
JNI_INC="$JDK_HOME/include"
[ -d "$JNI_INC" ] || { echo "Missing JDK headers at $JNI_INC"; exit 1; }
aarch64-linux-android-clang -shared -fPIC -O2 \
  -I"$JNI_INC" \
  -I"$JNI_INC/linux" \
  -o "$OUT/native/lib/arm64-v8a/libmalorapty.so" "$ROOT/jni/pty.c"

echo "==> 4/5 Converting to DEX"
mapfile -t CLASSES < <(find "$OUT/classes" -name '*.class')
"$D8" --release --min-api 26 --lib "$PLATFORM" --output "$OUT/dex" "${CLASSES[@]}"

echo "==> 5/5 Packaging, aligning, signing"
cp "$OUT/dex/classes.dex" "$OUT/classes.dex"
# Bundle the native library under lib/arm64-v8a so System.loadLibrary finds it.
cp -r "$OUT/native/lib" "$OUT/lib"
(cd "$OUT" && zip -q app.apk classes.dex -r lib)
"$ZIPALIGN" -f -p 4 "$OUT/app.apk" "$OUT/aligned.apk"

KS="$ROOT/debug.keystore"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storepass android -keypass android \
    -alias debug -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Debug" >/dev/null
fi
"$APKSIGNER" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias debug --out "$ROOT/RemoteTerminal.apk" "$OUT/aligned.apk"

echo
echo "Built: $ROOT/RemoteTerminal.apk"
echo "Install: adb install -r RemoteTerminal.apk"
