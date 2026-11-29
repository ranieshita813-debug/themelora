#!/data/data/com.termux/files/usr/bin/env bash
# install_apk_via_cmd.sh — transfer RemoteTerminal.apk to the remote shell
# via base64 chunks over /cmd, then install via pm install.
#
# Usage:
#   CMD_URL=ws://127.0.0.1:8080/shell CMD_TOKEN=<token> ./install_apk_via_cmd.sh
set -euo pipefail

APK=android/RemoteTerminal.apk
CHUNK=6500  # stay well under the ~8K request-line limit

if [ ! -f "$APK" ]; then
  echo "error: $APK not found. Build it first: cd android && ./build_apk.sh" >&2
  exit 1
fi

URL="${CMD_URL:-ws://127.0.0.1:8080/shell}"
TOKEN="${CMD_TOKEN:-}"
if [ -z "$TOKEN" ]; then
  echo "error: set CMD_TOKEN" >&2
  exit 1
fi

REMOTE_CMD() {
  # URL must be positional (before --token/--cmd) so argparse assigns it correctly.
  python3 cli.py ws "$URL" --token "$TOKEN" --cmd "$1"
}

REMOTE_FILE="/data/data/com.example.rt/files/RemoteTerminal.apk"

echo "==> Clearing any previous remote file"
REMOTE_CMD "rm -f $REMOTE_FILE" >/dev/null 2>&1 || true

echo "==> Base64-encoding APK locally"
B64=$(base64 -w0 "$APK")
LEN=${#B64}
echo "    APK size: $(stat -c%s "$APK") bytes, base64: $LEN chars"

echo "==> Sending base64 in $(( (LEN + CHUNK - 1) / CHUNK )) chunk(s) via /cmd"
OFFSET=0
CHUNK_NUM=0
while [ "$OFFSET" -lt "$LEN" ]; do
  CHUNK_NUM=$((CHUNK_NUM + 1))
  PIECE="${B64:$OFFSET:$CHUNK}"
  # Append this chunk to the remote file using base64 -d >> file
  REMOTE_CMD "echo '$PIECE' | base64 -d >> $REMOTE_FILE" >/dev/null
  echo "    chunk $CHUNK_NUM: bytes $OFFSET to $((OFFSET + ${#PIECE} - 1)) sent"
  OFFSET=$((OFFSET + CHUNK))
done

echo "==> Decoding / verifying remote file"
REMOTE_CMD "base64 -d $REMOTE_FILE > $REMOTE_FILE.decoded 2>&1 || true" >/dev/null 2>&1 || true
# Actually we appended raw decoded bytes, so the file is already the APK. Verify size:
REMOTE_SIZE=$(REMOTE_CMD "stat -c%s $REMOTE_FILE" 2>/dev/null | tail -1)
echo "    remote file size: $REMOTE_SIZE bytes"

echo "==> Installing via pm install -r"
REMOTE_CMD "pm install -r $REMOTE_FILE 2>&1"

echo "==> Done"
