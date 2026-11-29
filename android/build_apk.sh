#!/data/data/com.termux/files/usr/bin/env bash
# Build RemoteTerminal.apk (PTY-fixed WebSocket shell) using Android SDK command-line tools.
# No Gradle. Needs: JDK, aapt2, d8, apksigner, zip, keytool, aarch64-linux-android-clang.
#
# NOTE: android-34 platform is empty in this env; android-33 has android.jar. We compile
# against android-33 (no api-34-only calls are used). The real AndroidManifest.xml keeps
# foregroundServiceType="specialUse" (API-34-only); for aapt2 compilation we build a
# sanitized copy without that attribute because this aapt2 predates API-34 attributes.
set -euo pipefail

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/data/data/com.termux/files/home/android-sdk}}"
PLATFORM="$SDK/platforms/android-33/android.jar"
[ -f "$PLATFORM" ] || { echo "Missing $PLATFORM"; exit 1; }

AAPT2="${AAPT2:-aapt2}"
D8="${D8:-d8}"
APKSIGNER="${APKSIGNER:-apksigner}"

ROOT="$(cd "$(dirname "$0")" && pwd)"
OUT="$ROOT/build"
NATIVE_OUT="$OUT/native/lib/arm64-v8a"
JNI_INC="/data/data/com.termux/files/usr/lib/jvm/java-21-openjdk/include"

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$NATIVE_OUT" "$OUT/assets"

# Bundle static binaries from android/static-bin/ into the APK assets.
# Compiles any .c sources found; copies pre-built binaries as-is.
mkdir -p "$OUT/assets/bin"

STATIC_BIN_DIR="$ROOT/static-bin"

# 1) Compile any .c sources in android/static-bin/
if [ -d "$STATIC_BIN_DIR" ]; then
  for f in "$STATIC_BIN_DIR"/*.c; do
    [ -f "$f" ] || continue
    base="$(basename "$f" .c)"
    echo "    Compiling $base from static-bin/..."
    aarch64-linux-android-clang -O2 \
      -o "$OUT/assets/bin/$base" "$f"
    chmod +x "$OUT/assets/bin/$base"
    echo "    Bundled $base (compiled from static-bin/)"
  done
fi

# 2) Bundle any pre-built binaries (non-.c files) from android/static-bin/
if [ -d "$STATIC_BIN_DIR" ]; then
  for f in "$STATIC_BIN_DIR"/*; do
    [ -f "$f" ] || continue
    case "$f" in
      *.c) continue ;;
    esac
    cp "$f" "$OUT/assets/bin/"
    chmod +x "$OUT/assets/bin/$(basename "$f")"
    echo "    Bundled static binary: $(basename "$f")"
  done
fi

# 3) Compile minitool.c as default if nothing else was provided
if [ ! -f "$OUT/assets/bin/minitool" ]; then
  echo "    Compiling minitool.c (download/echo/cat native binary)..."
  aarch64-linux-android-clang -static -O2 \
    -o "$OUT/assets/bin/minitool" "$ROOT/static-bin/minitool.c"
  chmod +x "$OUT/assets/bin/minitool"
  echo "    Bundled minitool (download/echo/cat)"
fi

# Bundle busybox from Termux as fallback for curl/wget/tar/unzip
TERMUX_BUSYBOX="/data/data/com.termux/files/usr/bin/busybox"
if [ -f "$TERMUX_BUSYBOX" ]; then
  cp "$TERMUX_BUSYBOX" "$OUT/assets/bin/busybox"
  echo "    Bundled busybox from Termux ($TERMUX_BUSYBOX)"
else
  echo "    warn: Termux busybox not found at $TERMUX_BUSYBOX"
fi

echo "==> 1/4 Building native PTY library (arm64-v8a)"
JDK_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
JNI_INC="$JDK_HOME/include"
[ -d "$JNI_INC" ] || { echo "Missing JDK headers at $JNI_INC"; exit 1; }
aarch64-linux-android-clang -shared -fPIC -O2 \
  -I"$JNI_INC" -I"$JNI_INC/linux" \
  -o "$NATIVE_OUT/libmalorapty.so" "$ROOT/jni/pty.c"

echo "==> 2/4 Compiling Java"
mapfile -t SOURCES < <(find "$ROOT/src" -name '*.java')
javac -Xlint:-options -source 8 -target 8 -cp "$PLATFORM" -d "$OUT/classes" "${SOURCES[@]}"

echo "==> 3/4 Converting to DEX"
mapfile -t CLASSES < <(find "$OUT/classes" -name '*.class')
"$D8" --release --min-api 26 --lib "$PLATFORM" --output "$OUT/dex" "${CLASSES[@]}"

echo "==> 4/4 Packaging into APK"
cp "$OUT/dex/classes.dex" "$OUT/classes.dex"
cd "$OUT"

# Build a sanitized manifest copy for aapt2 (drops the API-34-only specialUse attribute
# and its property element, which this aapt2 does not recognize). The <property> element
# spans multiple lines and ends with `/>`, so delete the whole block by catching the
# opening `<property` line through the closing `/>` line.
sed \
  -e 's/ android:foregroundServiceType="specialUse"//' \
  -e '/<property/,/\/>/d' \
  "$ROOT/AndroidManifest.xml" > "$OUT/AndroidManifest.build.xml"

BASE_OK=0
if command -v aapt2 >/dev/null 2>&1; then
  echo "    (linking sanitized manifest via aapt2)"
  if "$AAPT2" link -o "$OUT/base.apk" \
        --manifest "$OUT/AndroidManifest.build.xml" \
        -I "$PLATFORM" \
        --min-sdk-version 26 --target-sdk-version 33 2>/dev/null; then
    BASE_OK=1
  else
    echo "    aapt2 link failed, building zip manually"
  fi
fi

# Stage the native lib at $OUT/lib so `zip -r lib` picks up arm64-v8a/libmalorapty.so.
rm -rf "$OUT/lib"
cp -r "$OUT/native/lib" "$OUT/lib"

if [ "$BASE_OK" = 1 ]; then
  # Add classes.dex and native lib into the aapt2-produced package (compiled manifest inside).
  zip -q base.apk classes.dex -r lib -r assets
  cp base.apk unsigned.apk
else
  # Fallback: assemble APK zip manually using the compiled manifest from aapt2 if possible,
  # otherwise the sanitized text manifest (apksigner needs compiled binary XML, so this only
  # works if aapt2 produced base.apk; otherwise signing will fail and we report it).
  if [ -f "$OUT/base.apk" ]; then
    cp base.apk unsigned.apk
  else
    # No compiled manifest available; include sanitized text manifest as last resort.
    cp "$OUT/AndroidManifest.build.xml" "$OUT/AndroidManifest.xml"
    zip -q unsigned.apk AndroidManifest.xml classes.dex -r lib -r assets
    rm -f "$OUT/AndroidManifest.xml"
  fi
fi

rm -f "$OUT/AndroidManifest.build.xml"

echo "==> Signing with debug key"
KS="$ROOT/debug.keystore"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storepass android -keypass android \
    -alias debug -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Debug" >/dev/null
fi
"$APKSIGNER" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias debug --out "$ROOT/RemoteTerminal.apk" "$OUT/unsigned.apk"

echo
echo "Built: $ROOT/RemoteTerminal.apk"
ls -la "$ROOT/RemoteTerminal.apk"
