#!/data/data/com.termux/files/usr/bin/env bash
# cmd — run commands on the RemoteTerminal phone, just like Termux.
#
# Usage:
#   source cmd              # then:   cmd             (interactive shell, like Termux)
#                              cmd whoami            (single command)
#   ./cmd                   # standalone interactive shell
#   ./cmd whoami            # standalone single command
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
#   cmd                      # <- interactive shell (like opening Termux)
#   cmd whoami
#   cmd ls -la /sdcard
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CLI="$HERE/cli.py"

CMD_URL="${CMD_URL:-ws://PHONE_IP:8080/shell}"
CMD_TOKEN="${CMD_TOKEN:-}"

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

if [ "${1:-}" = "--help" ] || [ "${1:-}" = "-h" ]; then
  usage
  if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; else exit 0; fi
fi

# ---------------------------------------------------------------------------
# run_cmd — run a single command on the phone via the /cmd HTTP route.
# ---------------------------------------------------------------------------
run_cmd() {
  if [ -z "$CMD_TOKEN" ]; then
    echo "error: set CMD_TOKEN (from the RemoteTerminal app) before using cmd" >&2
    return 1
  fi
  if [ $# -eq 0 ]; then
    echo "error: no command given. Usage: cmd <command> [args...]" >&2
    return 1
  fi
  COMMAND="$(printf '%s ' "$@" | sed 's/ $//')"
  # URL must be positional (before --token/--cmd) so argparse assigns it correctly.
  python3 "$CLI" ws "$CMD_URL" --token "$CMD_TOKEN" --cmd "$COMMAND"
}

# ---------------------------------------------------------------------------
# run_shell — open an interactive WebSocket shell on the phone (like Termux).
# ---------------------------------------------------------------------------
run_shell() {
  if [ -z "$CMD_TOKEN" ]; then
    echo "error: set CMD_TOKEN (from the RemoteTerminal app) before using cmd" >&2
    return 1
  fi
  echo "Opening interactive shell on $CMD_URL  (Ctrl-D to exit)"
  python3 "$CLI" ws "$CMD_URL" --token "$CMD_TOKEN"
}

if [ "${BASH_SOURCE[0]}" != "$0" ]; then
  # Sourced: expose `cmd` as a shell function in the current shell.
  #   cmd          -> interactive shell (like opening Termux)
  #   cmd <cmd>    -> run a single command
  cmd() {
    if [ $# -eq 0 ]; then
      run_shell
    else
      run_cmd "$@"
    fi
  }
else
  # Executed directly: no args -> interactive shell, else single command.
  if [ $# -eq 0 ]; then
    run_shell
  else
    run_cmd "$@"
  fi
fi
