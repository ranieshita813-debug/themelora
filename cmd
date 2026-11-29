#!/data/data/com.termux/files/usr/bin/env bash
# cmd — run a command on the RemoteTerminal phone like Termux.
#
# Usage:
#   source cmd                  # then:   cmd whoami      (defines a shell function)
#   ./cmd whoami                # standalone (single shot)
#   ./cmd ls -la /sdcard
#
# Environment:
#   CMD_URL     WebSocket URL of the phone shell (default: ws://PHONE_IP:8080/shell)
#   CMD_TOKEN   auth token from the RemoteTerminal app (shown in the app UI)
#
# Example:
#   export CMD_URL=ws://192.168.1.45:8080/shell
#   export CMD_TOKEN=<token from app>
#   source cmd
#   cmd whoami
#   cmd ls -la /sdcard
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CLI="$HERE/cli.py"

CMD_URL="${CMD_URL:-ws://PHONE_IP:8080/shell}"
CMD_TOKEN="${CMD_TOKEN:-}"

usage() {
  cat <<EOF
Usage: source cmd   # then:   cmd <command> [args...]
       ./cmd <command> [args...]

Env:  CMD_URL   WebSocket URL of the phone (default: ws://PHONE_IP:8080/shell)
      CMD_TOKEN auth token from the RemoteTerminal app

Example:
  export CMD_URL=ws://192.168.1.45:8080/shell
  export CMD_TOKEN=<token>
  source cmd
  cmd whoami
  cmd ls -la /sdcard
EOF
}

if [ "${1:-}" = "--help" ] || [ "${1:-}" = "-h" ]; then
  usage
  if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; else exit 0; fi
fi

# ---------------------------------------------------------------------------
# When sourced: define a `cmd` shell function so it behaves like a builtin.
# When executed: run the remote command directly.
# ---------------------------------------------------------------------------
run_remote() {
  if [ -z "$CMD_TOKEN" ]; then
    echo "error: set CMD_TOKEN (from the RemoteTerminal app) before using cmd" >&2
    return 1
  fi
  if [ $# -eq 0 ]; then
    echo "error: no command given. Usage: cmd <command> [args...]" >&2
    return 1
  fi
  COMMAND="$(printf '%s ' "$@" | sed 's/ $//')"
  python3 "$CLI" ws --cmd "$CMD_URL" --token "$CMD_TOKEN" --cmd "$COMMAND"
}

if [ "${BASH_SOURCE[0]}" != "$0" ]; then
  # Sourced: expose `cmd` as a function in the current shell.
  cmd() { run_remote "$@"; }
else
  # Executed directly: run once and exit.
  run_remote "$@"
fi
