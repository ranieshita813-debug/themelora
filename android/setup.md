# RemoteTerminal — install & setup (Termux-like remote commands)

This directory contains the Android piece of themelora/malora: `RemoteTerminal.apk`,
which runs on the phone and exposes:

- WebSocket shell:  `ws://<PHONE_IP>:8080/shell` (PTY-backed, interactive)
- Run one command:  `http://<PHONE_IP>:8080/cmd?token=<TOKEN>&cmd=<CMD>`
- File list:        `http://<PHONE_IP>:8080/files?token=<TOKEN>`

## One-shot setup (Termux)

```bash
cd android
./setup.sh
```

What it does:

1. `pkg install`s the required tools (openjdk-21, android-tools/adb, python,
   python-pip, zip, git, clang, make, unzip)
2. Builds `RemoteTerminal.apk` via `./build_apk.sh` (no Gradle; needs `ANDROID_HOME`
   with `platforms;android-33` and `build-tools`)
3. `adb install -r`s the APK onto the connected phone/emulator
4. Asks you to open RemoteTerminal and press **Start** on the phone
5. Asks for the phone's IP + token (shown in the app UI)
6. Tests `/cmd` connectivity by running `whoami && id` on the phone
7. Creates a `cmd` wrapper at the repo root for Termux-like remote commands

## After setup — run remote commands like Termux

Keep RemoteTerminal **Started** on the phone, then from Termux:

```bash
# Interactive WebSocket shell (PTY, full-screen apps work)
python3 cli.py ws ws://<PHONE_IP>:8080/shell --token <TOKEN>

# Single remote command
python3 cli.py ws --cmd ws://<PHONE_IP>:8080/shell --token <TOKEN> --cmd 'whoami'

# Via the cmd wrapper (Termux-like)
source cmd
cmd whoami
cmd ls -la /sdcard
CMD_TOKEN=<token> cmd uptime
```

REPL equivalents:
```
/cmd ws://<PHONE_IP>:8080/shell --token <TOKEN> whoami
/ws ws://<PHONE_IP>:8080/shell --token <TOKEN>
```

## Prerequisites

- `ANDROID_HOME` pointing at an Android SDK with `platforms;android-33` and
  `build-tools;34.0.0` (or let `setup.sh` find `$HOME/android-sdk`).
- A phone/emulator reachable via `adb` (USB debugging enabled).
- The phone and the host on the same network (the app binds to `0.0.0.0:8080`).

## Security

Plain HTTP/WS are unencrypted. Use only on trusted networks or over Tailscale.
Rotate the token from the app UI if needed (press **New token**, then **Stop** and
**Start** to apply it).

## Files

- `build_apk.sh` — APK builder (SDK command-line tools only)
- `setup.sh` — package install + APK build/install + configuration
- `setup.md` — this file
- `RemoteTerminal.apk` — built output
- `debug.keystore` — debug signing key (do not publish)
