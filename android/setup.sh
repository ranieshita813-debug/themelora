#!/data/data/com.termux/files/usr/bin/env bash
# android/setup.sh — install required packages, build/install RemoteTerminal.apk,
# and configure everything so you can run remote commands over the phone like Termux.
#
# End-to-end flow:
#   1. pkg install the build/runtime tools (openjdk-21, android-tools, python, zip, git, clang...)
#   2. Build RemoteTerminal.apk via android/build_apk.sh (needs ANDROID_HOME)
#   3. adb install -r the APK onto the connected phone/emulator
#   4. Prompt you to open RemoteTerminal and press Start (server listens on :8080)
#   5. Discover the phone's local IP and server token from the app UI
#   6. Test /cmd connectivity (`cmd whoami`) and the WebSocket shell (`malora ws ...`)
#   7. Install a `cmd` wrapper so you can run `cmd <command>` like Termux
#
# Usage:
#   cd android && ./setup.sh            # full install + configure
#   ANDROID_HOME=/opt/android-sdk ./setup.sh
#
# This script is idempotent: re-running it skips steps that are already done.

set -uo pipefail

# ---------------------------------------------------------------------------
# Configuration
# ---------------------------------------------------------------------------
APP_NAME="RemoteTerminal"
APK="$APP_NAME.apk"
PORT=8080
REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ANDROID_DIR="$(cd "$(dirname "$0")" && pwd)"

# Required Termux packages for building and running everything.
PACKAGES=(
  openjdk-21
  android-tools   # adb
  python
  python-pip
  zip
  git
  clang
  make
  unzip
)

ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"

# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------
log()   { printf '\033[1;32m==>\033[0m %s\n' "$*"; }
warn()  { printf '\033[1;33mwarn:\033[0m %s\n' "$*" >&2; }
err()   { printf '\033[1;31merror:\033[0m %s\n' "$*" >&2; }

have() { command -v "$1" >/dev/null 2>&1; }

pkg_installed() {
  # dpkg-query returns 0 if the package is installed (status "install ok installed").
  dpkg-query -W -f='${Status}\n' "$1" 2>/dev/null | grep -q '^install ok installed'
}

ensure_packages() {
  log "Checking required packages"
  local missing=()
  for p in "${PACKAGES[@]}"; do
    if ! pkg_installed "$p"; then
      missing+=("$p")
    fi
  done

  if [ "${#missing[@]}" -gt 0 ]; then
    log "Installing missing packages: ${missing[*]}"
    pkg update -y >/dev/null 2>&1 || true
    pkg install -y "${missing[@]}"
  else
    log "All required packages already installed."
  fi

  # Re-check after install.
  for p in "${PACKAGES[@]}"; do
    if ! pkg_installed "$p"; then
      err "package $p is still missing after install; install it manually: pkg install $p"
      return 1
    fi
  done
  return 0
}

ensure_android_home() {
  if [ -z "$ANDROID_HOME" ]; then
    if [ -d /data/data/com.termux/files/home/android-sdk ]; then
      ANDROID_HOME=/data/data/com.termux/files/home/android-sdk
    elif [ -d "$HOME/android-sdk" ]; then
      ANDROID_HOME="$HOME/android-sdk"
    fi
  fi
  export ANDROID_HOME

  if [ -z "$ANDROID_HOME" ] || [ ! -d "$ANDROID_HOME" ]; then
    err "ANDROID_HOME is not set and no SDK was found at \$HOME/android-sdk."
    err "  Set ANDROID_HOME to your Android SDK folder, or install the SDK tools, then re-run."
    return 1
  fi

  if [ ! -f "$ANDROID_HOME/platforms/android-33/android.jar" ]; then
    err "android-33 platform not found in $ANDROID_HOME."
    err "  Run: sdkmanager 'platforms;android-33' 'build-tools;34.0.0'"
    return 1
  fi

  if [ ! -x "$ANDROID_HOME/build-tools/"*/*/aapt2 ] && ! have aapt2; then
    err "aapt2 not found. Install Android SDK build-tools: sdkmanager 'build-tools;34.0.0'"
    return 1
  fi

  log "ANDROID_HOME=$ANDROID_HOME"
  return 0
}

build_apk() {
  log "Building RemoteTerminal.apk"
  if [ -x "$ANDROID_DIR/build_apk.sh" ]; then
    (cd "$ANDROID_DIR" && ./build_apk.sh)
  elif [ -x "$ANDROID_DIR/build.sh" ]; then
    (cd "$ANDROID_DIR" && ./build.sh)
  else
    err "No build script found in $ANDROID_DIR"
    return 1
  fi

  if [ ! -f "$ANDROID_DIR/$APK" ]; then
    err "Build did not produce $ANDROID_DIR/$APK"
    return 1
  fi
  log "APK built: $ANDROID_DIR/$APK"
  return 0
}

install_apk() {
  log "Installing $APK on the connected device"
  if ! have adb; then
    err "adb is not available; cannot install APK."
    return 1
  fi

  # Wait for a device to be reachable (adb may take a moment after boot).
  if ! adb wait-for-device >/dev/null 2>&1; then
    err "No Android device/emulator reachable via adb."
    err "  Start an emulator or connect a phone with USB debugging enabled, then run: adb devices"
    return 1
  fi

  local model
  model="$(adb shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
  log "Device: ${model:-unknown}"

  adb install -r -t "$ANDROID_DIR/$APK" >/dev/null 2>&1 || \
  adb install -r "$ANDROID_DIR/$APK" >/dev/null 2>&1 || {
    err "adb install failed. Try uninstalling first: adb uninstall com.example.rt"
    return 1
  }
  log "APK installed (package com.example.rt)."

  # Auto-launch the app so it starts listening on port $PORT.
  log "Launching RemoteTerminal app..."
  adb shell am start -n com.example.rt/com.example.rt.MainActivity >/dev/null 2>&1 || true
  log "App launched — press Start in the app UI if it does not begin automatically."
  return 0
}

wait_for_user_start() {
  cat <<EOF

────────────────────────────────────────────────────────────────────
NEXT STEP (do this on the phone):

1. Open the "RemoteTerminal" app from your launcher.
2. Press "Start" — the server begins listening on port $PORT
   (a persistent notification shows it's running).
3. Note the phone's local IP address shown in the app, e.g. 192.168.1.45.
4. Press "Show/Hide token" if you want to see the auth token.

Press Enter here once you've pressed Start in the app…
────────────────────────────────────────────────────────────────────
EOF
  read -r _
}

discover_connection() {
  log "Discovering phone IP and token"
  echo
  read -rp "Enter the phone's local IP (from the RemoteTerminal app): " PHONE_IP
  read -rp "Enter the server token (from the app, or leave blank to skip token): " SERVER_TOKEN

  if [ -z "$PHONE_IP" ]; then
    err "IP is required to test connectivity."
    return 1
  fi

  export PHONE_IP SERVER_TOKEN
  log "Target: ws://$PHONE_IP:$PORT/shell"
  return 0
}

test_connectivity() {
  log "Testing /cmd connectivity (run 'whoami' on the phone)"

  local url="ws://$PHONE_IP:$PORT/shell"
  local cmd_bin="$REPO_ROOT/cli.py"

  if [ ! -x "$cmd_bin" ] && [ ! -f "$cmd_bin" ]; then
    err "cli.py not found at $cmd_bin"
    return 1
  fi

  if [ -n "$SERVER_TOKEN" ]; then
    local out
    out="$(python3 "$cmd_bin" ws --cmd "$url" --token "$SERVER_TOKEN" --cmd 'whoami && id' 2>&1)" || true
    echo "$out"
    if echo "$out" | grep -qiE 'root|uid=|shell|context'; then
      log "/cmd works — remote command execution is reachable."
    else
      warn "/cmd returned something unexpected; check the token and that the server is Started."
    fi
  else
    warn "No token provided; skipping live /cmd test."
    log "Test manually: python3 $REPO_ROOT/cli.py ws --cmd $url --token <TOKEN> <command>"
  fi

  return 0
}

install_cmd_wrapper() {
  local wrapper_dir cmd_sh
  wrapper_dir="$(cd "$REPO_ROOT" && pwd)"
  cmd_sh="$wrapper_dir/cmd"

  # Rewrite the wrapper with this session's PHONE_IP / SERVER_TOKEN baked in as defaults,
  # while still allowing CMD_URL / CMD_TOKEN env overrides.
  cat > "$cmd_sh" <<WRAPPER
#!/data/data/com.termux/files/usr/bin/env bash
# cmd — run commands on the RemoteTerminal phone, just like Termux.
#
# Usage:
#   source cmd              # then:   cmd             (interactive shell, like Termux)
#                              cmd whoami            (single command)
#   ./cmd                   # standalone interactive shell
#   ./cmd whoami            # standalone single command
#   CMD_URL=ws://IP:8080/shell CMD_TOKEN=xxx ./cmd ls -la /sdcard
#
# Environment:
#   CMD_URL     WebSocket URL of the phone shell (default: ws://PHONE_IP:8080/shell)
#   CMD_TOKEN   auth token from the RemoteTerminal app (shown in the app UI)
set -euo pipefail

HERE="\$(cd "\$(dirname "\${BASH_SOURCE[0]}")" && pwd)"
CLI="\$HERE/cli.py"

CMD_URL="\${CMD_URL:-ws://${PHONE_IP:-PHONE_IP}:8080/shell}"
CMD_TOKEN="\${CMD_TOKEN:-${SERVER_TOKEN:-}}"

usage() {
  cat <<EOF
Usage: source cmd   # then:   cmd             (interactive shell)
                              cmd <command> [args...]  (single command)
       ./cmd                   # standalone interactive shell
       ./cmd <command> [args...]

Env:  CMD_URL   WebSocket URL of the phone (default: ws://PHONE_IP:8080/shell)
      CMD_TOKEN auth token from the RemoteTerminal app

Example:
  export CMD_URL=ws://192.168.1.45:8080/shell
  export CMD_TOKEN=<token>
  source cmd
  cmd
  cmd whoami
  cmd ls -la /sdcard
EOF
}

if [ "\${1:-}" = "--help" ] || [ "\${1:-}" = "-h" ]; then
  usage
  if [ "\${BASH_SOURCE[0]}" != "\$0" ]; then return 0; else exit 0; fi
fi

# ---------------------------------------------------------------------------
# run_cmd — run a single command on the phone via the /cmd HTTP route.
# ---------------------------------------------------------------------------
run_cmd() {
  if [ -z "\$CMD_TOKEN" ]; then
    echo "error: set CMD_TOKEN (from the RemoteTerminal app) before using cmd" >&2
    return 1
  fi
  if [ \$# -eq 0 ]; then
    echo "error: no command given. Usage: cmd <command> [args...]" >&2
    return 1
  fi
  COMMAND="\$(printf '%s ' "\$@" | sed 's/ \$//')"
  # URL must be positional (before --token/--cmd) so argparse assigns it correctly.
  python3 "\$CLI" ws "\$CMD_URL" --token "\$CMD_TOKEN" --cmd "\$COMMAND"
}

# ---------------------------------------------------------------------------
# run_shell — open an interactive WebSocket shell on the phone (like Termux).
# ---------------------------------------------------------------------------
run_shell() {
  if [ -z "\$CMD_TOKEN" ]; then
    echo "error: set CMD_TOKEN (from the RemoteTerminal app) before using cmd" >&2
    return 1
  fi
  echo "Opening interactive shell on \$CMD_URL  (Ctrl-D to exit)"
  python3 "\$CLI" ws "\$CMD_URL" --token "\$CMD_TOKEN"
}

if [ "\${BASH_SOURCE[0]}" != "\$0" ]; then
  # Sourced: expose \`cmd' as a shell function in the current shell.
  #   cmd          -> interactive shell (like opening Termux)
  #   cmd <cmd>    -> run a single command
  cmd() {
    if [ \$# -eq 0 ]; then
      run_shell
    else
      run_cmd "\$@"
    fi
  }
else
  # Executed directly: no args -> interactive shell, else single command.
  if [ \$# -eq 0 ]; then
    run_shell
  else
    run_cmd "\$@"
  fi
fi
WRAPPER
  chmod +x "$cmd_sh"
  log "Created $cmd_sh"
  log "Usage examples:"
  log "  source $cmd_sh && cmd            # interactive shell (like opening Termux)"
  log "  source $cmd_sh && cmd whoami     # single command"
  log "  CMD_TOKEN=<token> $cmd_sh ls -la /sdcard"
  return 0
}

write_env_hints() {
  cat >> "$REPO_ROOT/android/setup.md" <<'EOF'

## Quick reference after setup

The phone runs the RemoteTerminal server on port 8080:

- WebSocket shell:  `ws://<PHONE_IP>:8080/shell`
- Run one command:  `http://<PHONE_IP>:8080/cmd?token=<TOKEN>&cmd=<CMD>`
- File list:        `http://<PHONE_IP>:8080/files?token=<TOKEN>`

From this repo (Termux or any host with Python):

```bash
# Interactive shell
python3 cli.py ws ws://<PHONE_IP>:8080/shell --token <TOKEN>

# Single command
python3 cli.py ws --cmd ws://<PHONE_IP>:8080/shell --token <TOKEN> --cmd 'whoami'

# Via the cmd wrapper (after `source cmd`)
cmd whoami
cmd ls -la /sdcard
```

REPL equivalents:
```
/cmd ws://<PHONE_IP>:8080/shell --token <TOKEN> whoami
/ws ws://<PHONE_IP>:8080/shell --token <TOKEN>
```
EOF
}

# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------
main() {
  echo "RemoteTerminal setup — install packages, build/install APK, configure cmd"
  echo

  ensure_packages || return 1
  echo
  ensure_android_home || return 1
  echo
  build_apk || return 1
  echo
  install_apk || return 1
  echo
  wait_for_user_start
  echo
  discover_connection || return 1
  echo
  test_connectivity || true
  echo
  install_cmd_wrapper || return 1
  echo
  write_env_hints

  cat <<EOF

────────────────────────────────────────────────────────────────────
Setup complete!

Next:
  1. Keep the RemoteTerminal app Started on the phone.
  2. Run remote commands from Termux:

       source $REPO_ROOT/cmd
       cmd whoami
       cmd ls -la /sdcard

  3. Or open an interactive WebSocket shell:

       python3 $REPO_ROOT/cli.py ws ws://$PHONE_IP:$PORT/shell --token $SERVER_TOKEN

  4. To get curl/wget/tar/unzip/vi WITHOUT Termux, push a static busybox
     binary (aarch64 Android) to the phone and restart the app:

       # On a machine with internet, download busybox:
       curl -LO https://android.busybox.net/downloads/1.36.1/busybox-arm64

       # Push to the phone (requires adb USB):
       adb push busybox-arm64 /data/local/tmp/busybox-arm64
       adb shell run-as com.example.rt cp /data/local/tmp/busybox-arm64 \
           /data/data/com.example.rt/files/busybox
       adb shell chmod 755 /data/data/com.example.rt/files/busybox

       # Then restart RemoteTerminal (press Stop, then Start in the app)
       # and use:
       cmd busybox curl -LO https://example.com/file.zip
       cmd busybox wget https://example.com/file.zip

────────────────────────────────────────────────────────────────────
EOF
  return 0
}

main "$@"
