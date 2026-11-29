"""Professional command-line interface for Malora.

Turns shellcode into verified Linux ELF executables and Android APK containers.

Usage::

    malora <shellcode> [options]      build directly from the command line
    malora build <shellcode> [options] explicit build subcommand
    malora repl                        interactive workbench
    malora doctor                      check the toolchain
    malora cp                          serve the web control panel
    malora config                      show/edit configuration
    malora --version                   print version and exit
"""

from __future__ import annotations

import argparse
import shutil
import select
import sys
import termios
import tty
from typing import List, Optional

try:
    from rich.argparse import RichHelpFormatter  # type: ignore[attr-defined]
    from rich.console import Console
    from rich.panel import Panel
    from rich.table import Table

    _RICH = True
except Exception:  # pragma: no cover - rich optional
    RichHelpFormatter = argparse.HelpFormatter  # type: ignore[assignment]

    class Console:  # minimal stand-in
        def print(self, *args, **kwargs):
            print(*args)

        def status(self, *args, **kwargs):
            class _Ctx:
                def __enter__(self):
                    return self

                def __exit__(self, *a):
                    return False

            return _Ctx()

    Panel = None  # type: ignore[assignment]
    Table = None  # type: ignore[assignment]
    _RICH = False

from malora import controlpanel, ui
from malora._version import __version__
from malora.build import build_elf
from malora.repl.commands import COMMANDS, dispatch
from malora.wsclient import WebSocketError, run_cmd, run_shell
from malora.constants import (
    DEFAULT_BADCHARS,
    DEFAULT_BASE,
    DEFAULT_OUTPUT,
    DEFAULT_RUN_TIMEOUT,
    SUPPORTED_ARCHES,
    host_arch,
)
from malora.errors import MaloraError
from malora.parsing import (
    FORMATS,
    auto_detect_format,
    parse_badchars,
    parse_shellcode,
    validate_base,
)
from malora.runner import check_runnable, run_binary
from malora.session import Session, build_payload, report_apk, report_build

APP_NAME = "malora"

# ---------------------------------------------------------------------------
# Console
# ---------------------------------------------------------------------------

console = Console()


def _build_console(no_color: bool, force_color: bool) -> Console:
    if force_color:
        return Console(force_terminal=True, color_system="standard")
    if no_color:
        return Console(no_color=True)
    return Console()


# ---------------------------------------------------------------------------
# Argument parsing
# ---------------------------------------------------------------------------

_BUILD_EPILOG = """examples:
  malora 90909090                                   hex shellcode to ELF
  malora -f c '\\x31\\xc0\\x31\\xdb'                 C-style escapes
  malora -f base64 AAAA                             force base64 decoding
  malora --file sc.bin --badchars 00,0a,0d          raw binary file, flag bad bytes
  malora 90909090 --apk -o app                      package as an APK (aarch64)
  malora --doctor                                   check the toolchain
"""


def _add_build_args(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "shellcode",
        nargs="?",
        help="shellcode text (hex, base64, or \\xNN); '-' or omit to read stdin",
    )
    parser.add_argument(
        "-o", "--output", default=DEFAULT_OUTPUT, help="output ELF or APK name"
    )
    parser.add_argument(
        "-f",
        "--format",
        choices=list(FORMATS) + ["auto"],
        default="auto",
        help="input format (default: auto-detect; raw for --file)",
    )
    parser.add_argument("--file", help="read shellcode bytes from a file")
    parser.add_argument(
        "--apk",
        action="store_true",
        help="package as an Android APK container",
    )
    parser.add_argument(
        "--no-installable",
        action="store_true",
        help="with --apk, emit a legacy non-installable placeholder APK",
    )
    parser.add_argument(
        "--arch",
        choices=list(SUPPORTED_ARCHES),
        help="target architecture (default: host; aarch64 for APK)",
    )
    parser.add_argument(
        "--base", default=DEFAULT_BASE, help=f"link base address (default: {DEFAULT_BASE})"
    )
    parser.add_argument(
        "--badchars", help='bad bytes to flag, e.g. "00,0a,0d" (default: 00)'
    )
    parser.add_argument(
        "--no-exit-stub",
        action="store_true",
        help="do not append an exit syscall after the shellcode",
    )
    parser.add_argument("--strip", action="store_true", help="strip symbols from the ELF")
    parser.add_argument(
        "--keep", action="store_true", help="save the generated assembly as OUTPUT.S"
    )
    parser.add_argument("--run", action="store_true", help="run the ELF after building")


def _add_remote_args(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("url", help="WebSocket URL, e.g. ws://PHONE_IP:8080/shell")
    parser.add_argument(
        "--token",
        help="auth token sent as the first frame (required unless saved in config)",
    )


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog=APP_NAME,
        description=(
            "Turn shellcode into verified Linux ELF executables and Android APK containers."
        ),
        formatter_class=RichHelpFormatter,
        epilog=_BUILD_EPILOG,
    )
    parser.add_argument(
        "--config", help="path to configuration file (default: ~/.config/malora/config.toml)"
    )
    parser.add_argument(
        "-v", "--verbose", action="store_true", help="log compiler commands"
    )
    parser.add_argument("--no-color", action="store_true", help="disable colored output")
    parser.add_argument(
        "--color", action="store_true", help="force colored output"
    )
    parser.add_argument(
        "--version", action="version", version=f"%(prog)s {__version__}"
    )

    sub = parser.add_subparsers(dest="command", help="command to run")

    build_cmd = sub.add_parser(
        "build", help="build shellcode into an ELF or APK", formatter_class=RichHelpFormatter
    )
    _add_build_args(build_cmd)

    sub.add_parser(
        "doctor", help="check the toolchain and exit", formatter_class=RichHelpFormatter
    )
    sub.add_parser(
        "cp", help="serve the read-only web control panel", formatter_class=RichHelpFormatter
    )
    ws_cmd = sub.add_parser(
        "ws",
        help="open an interactive shell over WebSocket",
        formatter_class=RichHelpFormatter,
        description="Open an interactive terminal session over WebSocket (matches android/web/index.html).",
    )
    _add_remote_args(ws_cmd)
    ws_cmd.add_argument(
        "--rows", type=int, default=24, help="terminal rows reported to the server (default: 24)"
    )
    ws_cmd.add_argument(
        "--cols", type=int, default=80, help="terminal columns reported to the server (default: 80)"
    )
    ws_cmd.add_argument(
        "--cmd",
        metavar="COMMAND",
        help="run a single command on the remote shell server via HTTP instead of opening an interactive shell",
    )
    sub.add_parser(
        "config", help="show or edit configuration", formatter_class=RichHelpFormatter
    )

    return parser


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------


def _load_shellcode(args: argparse.Namespace) -> bytes:
    """Read shellcode from --file, the positional argument, or stdin."""
    if args.file:
        with open(args.file, "rb") as fh:
            raw = fh.read()
        fmt = args.format if args.format != "auto" else "raw"
        if fmt == "raw":
            return raw
        return parse_shellcode(raw.decode("latin-1"), fmt)

    text = args.shellcode if args.shellcode not in (None, "-") else sys.stdin.read()
    fmt = args.format if args.format != "auto" else auto_detect_format(text)
    return parse_shellcode(text, fmt)


def _make_session(args: argparse.Namespace) -> Session:
    badchars: List[int] = (
        parse_badchars(args.badchars) if args.badchars is not None else list(DEFAULT_BADCHARS)
    )
    arch = args.arch or ("aarch64" if args.apk else host_arch())
    return Session(
        arch=arch,
        fmt=None if args.format == "auto" else args.format,
        output=args.output,
        base=args.base,
        exit_stub=not args.no_exit_stub,
        strip=args.strip,
        apk=args.apk,
        installable=not args.no_installable,
        keep_asm=args.keep,
        badchars=badchars,
    )


def _build_and_report(data: bytes, args: argparse.Namespace, console: Console) -> int:
    if not data:
        if _RICH:
            console.print("[red]error:[/red] shellcode is empty")
        else:
            print("error: shellcode is empty")
        return 1

    session = _make_session(args)

    size = f"{len(data)} byte" if len(data) == 1 else f"{len(data)} bytes"
    ui.info(f"Shellcode {size} ({session.fmt or 'auto'}) for {session.arch}")

    if _RICH:
        with console.status("[bold green]Assembling and verifying[/bold green]", spinner="dots"):
            path = build_payload(session, data)
    else:
        print("Assembling and verifying...")
        path = build_payload(session, data)

    if _RICH:
        table = Table(title="Build result", show_header=False, box=None)
        table.add_column("Field", style="cyan", no_wrap=True)
        table.add_column("Value", style="white")
        table.add_row("Output", path)
        table.add_row("Architecture", session.arch)
        table.add_row("Size", size)
        table.add_row("APK", "yes" if session.apk else "no")
        console.print(table)
    else:
        print("Build result:")
        print(f"  Output:      {path}")
        print(f"  Architecture: {session.arch}")
        print(f"  Size:        {size}")
        print(f"  APK:         {'yes' if session.apk else 'no'}")

    if args.run:
        if session.apk:
            if _RICH:
                console.print("[yellow]warn:[/yellow] APK packages cannot be run on this host")
            else:
                print("warn: APK packages cannot be run on this host")
        else:
            check_runnable(path)
            ui.action(f"Run {path}", "accent")
            ui.result([f"exited with status {run_binary(path)}"])
    return 0


# ---------------------------------------------------------------------------
# Subcommand runners
# ---------------------------------------------------------------------------


def _cmd_build(args: argparse.Namespace, console: Console) -> int:
    data = _load_shellcode(args)
    return _build_and_report(data, args, console)


def _cmd_doctor(args: argparse.Namespace, console: Console) -> int:
    from malora import toolchain

    ui.action("Toolchain", "accent")
    ui.checklist(toolchain.doctor_checks())
    return 0


def _cmd_cp(args: argparse.Namespace, console: Console) -> int:
    session = _make_session(args)
    url = controlpanel.serve(session)
    ui.action("Control panel", "accent")
    ui.result([f"URL: {url}", "Open it in your browser (read-only status)."])
    if _RICH:
        console.print("[dim]Press Ctrl-C to stop.[/dim]")
    else:
        print("Press Ctrl-C to stop.")
    try:
        import signal

        signal.pause()
    except KeyboardInterrupt:
        pass
    finally:
        controlpanel.stop_panel()
    return 0


def _cmd_config(args: argparse.Namespace, console: Console) -> int:
    from pathlib import Path

    from platformdirs import user_config_dir

    config_dir = Path(user_config_dir(APP_NAME))
    config_path = Path(args.config) if args.config else config_dir / "config.toml"

    if _RICH:
        table = Table(title="Configuration", show_header=False, box=None)
        table.add_column("Key", style="cyan", no_wrap=True)
        table.add_column("Value", style="white")
        table.add_row("Config file", str(config_path))
        table.add_row("Exists", "yes" if config_path.exists() else "no")
        table.add_row("Version", __version__)
        console.print(table)
    else:
        print("Configuration:")
        print(f"  Config file: {config_path}")
        print(f"  Exists: {'yes' if config_path.exists() else 'no'}")
        print(f"  Version: {__version__}")
    if not config_path.exists():
        if _RICH:
            console.print(f"[dim]Create {config_path} to customize defaults.[/dim]")
        else:
            print(f"Create {config_path} to customize defaults.")
    return 0


def _cmd_ws(args: argparse.Namespace, console: Console) -> int:
    token = args.token
    if not token:
        console.print(
            "[red]error:[/red] --token is required to authenticate to the WebSocket shell"
        )
        return 1
    if args.cmd:
        ui.action("Remote command", "accent")
        ui.result([f"URL: {args.url}", f"Command: {args.cmd}"])
        try:
            code, output = run_cmd(args.url, token=token, cmd=args.cmd)
        except WebSocketError as exc:
            ui.error(str(exc))
            return 1
        if output:
            ui.result(output.splitlines())
        ui.info(f"exit code: {code}")
        return 0

    ui.action("WebSocket shell", "accent")
    ui.result([f"URL: {args.url}", "Ctrl-D to exit."])
    try:
        run_shell(args.url, token=token, rows=args.rows, cols=args.cols)
    except WebSocketError as exc:
        ui.error(str(exc))
        return 1
    ui.info("session ended")
    return 0


# ---------------------------------------------------------------------------
# Interactive interface (run `malora` with no arguments)
# ---------------------------------------------------------------------------


def _clear_screen() -> None:
    sys.stdout.write("\033[2J\033[H")
    sys.stdout.flush()


def _draw_header(stream) -> None:
    """Draw the header with app name and version."""
    stream.write("\033[1;1H")
    stream.write("\033[48;2;17;17;17m")  # background #111111
    stream.write("\033[38;2;200;200;200m")  # light gray text
    stream.write(f"\033[1m{APP_NAME} v{__version__}\033[0m")
    stream.write("\n")
    stream.write("\033[38;2;153;153;153m")  # muted
    stream.write("Turn shellcode into verified Linux ELF executables and Android APK containers.\n")
    stream.write("\033[0m")
    stream.flush()


def _draw_input_bar(stream, current_text: str = "", suggestions: Optional[List[str]] = None, selected_idx: int = -1) -> None:
    """Draw full-width borderless input bar with #11111 background."""
    cols, rows = shutil.get_terminal_size((80, 24))
    bar_row = rows - 1

    # Clear bottom 3 lines for suggestions + input
    for r in range(bar_row - 2, bar_row + 1):
        stream.write(f"\033[{r};1H\033[48;2;17;17;17m\033[38;2;236;236;236m{' ' * cols}\033[0m")

    # Draw suggestions (up to 3 lines above input)
    if suggestions:
        for idx, suggestion in enumerate(suggestions[:3]):
            line = bar_row - 2 + idx
            prefix = "▶ " if idx == selected_idx else "  "
            if idx == selected_idx:
                stream.write(f"\033[{line};1H\033[48;2;17;17;17m\033[38;2;200;200;200m\033[1m{prefix}{suggestion}\033[0m")
                # fill rest with bg
                remaining = cols - len(prefix) - len(suggestion)
                if remaining > 0:
                    stream.write(" " * remaining)
            else:
                stream.write(f"\033[{line};1H\033[48;2;17;17;17m\033[38;2;153;153;153m{prefix}{suggestion}\033[0m")
                remaining = cols - len(prefix) - len(suggestion)
                if remaining > 0:
                    stream.write(" " * remaining)

    # Draw input bar with white text on #11111 background
    stream.write(f"\033[{bar_row};1H\033[48;2;17;17;17m\033[38;2;236;236;236m{' ' * cols}\033[0m")
    prompt_text = f"> {current_text}"
    stream.write(f"\033[{bar_row};1H\033[48;2;17;17;17m\033[38;2;236;236;236m{prompt_text}")
    stream.flush()
    # Position cursor after prompt
    sys.stdout.write(f"\033[{bar_row};{len(prompt_text) + 1}H")
    sys.stdout.flush()


def _get_command_suggestions(text: str) -> List[str]:
    """Get tool suggestions for text starting with /."""
    if not text.startswith("/"):
        return []
    prefix = text[1:]
    suggestions = []
    for name in sorted(COMMANDS.keys()):
        if name.startswith(prefix):
            suggestions.append(name)
    return suggestions


def _run_ws_interactive() -> int:
    """Prompt for IP + token and connect via WebSocket shell."""
    import tty
    import termios

    print("\n--- WebSocket Shell ---")
    print("Enter connection details:")
    ip = input("IP address: ").strip()
    if not ip:
        print("No IP given. Returning to interface.")
        return 0
    token = input("Token: ").strip()
    if not token:
        print("No token given. Returning to interface.")
        return 0
    url = f"ws://{ip}:8080/shell"
    print(f"Connecting to {url} ... (Ctrl-D to exit)")
    print()
    try:
        run_shell(url, token=token)
    except WebSocketError as exc:
        ui.error(str(exc))
        return 1
    print()
    print("Session ended. Press Enter to return to interface.")
    input()
    return 0


def _interactive_interface(console: Console) -> int:
    """Run the full-screen interactive interface."""
    import readline

    # Set up tab completion for / commands
    def completer(text: str, state: int) -> Optional[str]:
        suggestions = _get_command_suggestions(text)
        if state < len(suggestions):
            return suggestions[state]
        return None

    readline.set_completer(completer)
    readline.set_completer_delims(" \t\n")
    readline.parse_and_bind("tab: complete")
    readline.parse_and_bind("set show-all-if-ambiguous on")

    _clear_screen()
    _draw_header(sys.stdout)

    session = Session()
    current_text = ""
    suggestions: List[str] = []
    selected_idx = -1

    old_settings = None
    is_tty = sys.stdin.isatty()

    if is_tty:
        old_settings = termios.tcgetattr(sys.stdin)
        tty.setcbreak(sys.stdin.fileno())

    try:
        while True:
            if current_text.startswith("/"):
                suggestions = _get_command_suggestions(current_text)
            else:
                suggestions = []
                selected_idx = -1

            _draw_input_bar(sys.stdout, current_text, suggestions, selected_idx)

            # Read one character
            r, _, _ = select.select([sys.stdin], [], [], 0.1)
            if not r:
                continue
            ch = sys.stdin.read(1)
            if not ch:
                continue

            if ord(ch) == 3:  # Ctrl-C
                raise KeyboardInterrupt
            if ord(ch) == 4:  # Ctrl-D
                raise EOFError
            if ord(ch) == 13 or ord(ch) == 10:  # Enter
                sys.stdout.write("\r\n")
                sys.stdout.flush()
                if not current_text.strip():
                    continue
                cmd = current_text.strip()

                if cmd == "/help" or cmd == "/?":
                    print()
                    ui.action("Commands", "accent")
                    ui.table([
                        ("/help", "show this list"),
                        ("/ws", "open WebSocket shell"),
                        ("/doctor", "check the toolchain"),
                        ("/config", "show configuration"),
                        ("/exit", "quit"),
                        ("<shellcode>", "build shellcode to ELF"),
                    ])
                    print("Press Enter to continue...")
                    input()
                    _clear_screen()
                    _draw_header(sys.stdout)
                    current_text = ""
                    suggestions = []
                    selected_idx = -1
                    continue

                if cmd == "/ws" or cmd == "/websocket":
                    _run_ws_interactive()
                    _clear_screen()
                    _draw_header(sys.stdout)
                    current_text = ""
                    suggestions = []
                    selected_idx = -1
                    continue

                if cmd == "/exit" or cmd == "/quit" or cmd == "/q":
                    ui.info("Goodbye")
                    return 0

                if cmd == "/doctor":
                    _cmd_doctor(args_namespace(), console)
                    print("Press Enter to continue...")
                    input()
                    _clear_screen()
                    _draw_header(sys.stdout)
                    current_text = ""
                    suggestions = []
                    selected_idx = -1
                    continue

                if cmd == "/config":
                    _cmd_config(args_namespace(), console)
                    print("Press Enter to continue...")
                    input()
                    _clear_screen()
                    _draw_header(sys.stdout)
                    current_text = ""
                    suggestions = []
                    selected_idx = -1
                    continue

                if cmd.startswith("/"):
                    parts = cmd.split(maxsplit=1)
                    arg = parts[1].strip() if len(parts) > 1 else ""
                    try:
                        dispatch(session, parts[0].lower(), arg)
                    except MaloraError as exc:
                        ui.error(str(exc))
                    print("Press Enter to continue...")
                    input()
                    _clear_screen()
                    _draw_header(sys.stdout)
                    current_text = ""
                    suggestions = []
                    selected_idx = -1
                    continue

                # Treat as shellcode - try multiple formats
                try:
                    data = parse_shellcode(cmd, "hex")
                    session = Session()
                    build_payload(session, data)
                except MaloraError:
                    try:
                        data = parse_shellcode(cmd, "c")
                        session = Session()
                        build_payload(session, data)
                    except MaloraError:
                        try:
                            data = parse_shellcode(cmd, "base64")
                            session = Session()
                            build_payload(session, data)
                        except MaloraError as exc:
                            ui.error(str(exc))
                print("Press Enter to continue...")
                input()
                _clear_screen()
                _draw_header(sys.stdout)
                current_text = ""
                suggestions = []
                selected_idx = -1
                continue

            if ord(ch) == 8 or ord(ch) == 127:  # Backspace
                if current_text:
                    current_text = current_text[:-1]
                    selected_idx = -1
                continue
            if ord(ch) == 9:  # Tab
                if suggestions:
                    selected_idx = (selected_idx + 1) % len(suggestions)
                    current_text = "/" + suggestions[selected_idx]
                continue
            if ord(ch) == 27:  # Escape sequence (arrow keys)
                ch2 = sys.stdin.read(1) if is_tty else ""
                ch3 = sys.stdin.read(1) if is_tty else ""
                if ch2 == "[":
                    if ch3 == "A":  # Up arrow
                        if suggestions:
                            selected_idx = (selected_idx - 1) % len(suggestions)
                            if selected_idx >= 0:
                                current_text = "/" + suggestions[selected_idx]
                    elif ch3 == "B":  # Down arrow
                        if suggestions:
                            selected_idx = (selected_idx + 1) % len(suggestions)
                            current_text = "/" + suggestions[selected_idx]
                continue
            else:
                current_text += ch
                selected_idx = -1

    except EOFError:
        pass
    except KeyboardInterrupt:
        pass
    finally:
        if old_settings is not None:
            termios.tcsetattr(sys.stdin, termios.TCSADRAIN, old_settings)

    print()
    ui.info("Goodbye")
    return 0


def args_namespace() -> argparse.Namespace:
    """Create a minimal namespace for subcommand calls."""
    return argparse.Namespace(
        no_color=False,
        color=False,
        shellcode=None,
        file=None,
        format="auto",
        output="malora_out",
        apk=False,
        no_installable=False,
        arch=None,
        base=None,
        badchars=None,
        no_exit_stub=False,
        strip=False,
        keep=False,
        run=False,
        installable=True,
        exit_stub=True,
        rows=24,
        cols=80,
        cmd=None,
        url=None,
        token=None,
    )


# ---------------------------------------------------------------------------
# Entry point
# ---------------------------------------------------------------------------


def main(argv: Optional[List[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    console = _build_console(args.no_color, args.color)

    if args.command == "build":
        return _cmd_build(args, console)
    if args.command == "doctor":
        return _cmd_doctor(args, console)
    if args.command == "cp":
        return _cmd_cp(args, console)
    if args.command == "config":
        return _cmd_config(args, console)
    if args.command == "ws":
        return _cmd_ws(args, console)

    # No command — run interactive interface
    return _interactive_interface(console)


if __name__ == "__main__":
    sys.exit(main())
