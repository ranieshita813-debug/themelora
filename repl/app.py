"""Input loop for the interactive workbench, styled after the Claude Code prompt.

Features:
- Bottom input bar with white background (borderless, full width)
- Tool suggestions when typing '/' — displayed above the input
- Up/Down arrow navigation through suggestions, Enter to select
- Tab completion for / commands
"""

from __future__ import annotations

import os
import shutil
import sys
import tty
import termios
import select
from typing import Dict, List, Optional, TextIO, Tuple

from malora import ui
from malora.errors import MaloraError
from malora.repl.commands import ExitRepl, build_text, dispatch, COMMANDS
from malora.session import Session


def _enable_line_editing() -> None:
    try:
        import readline  # noqa: F401  (imported for its side effect)
    except ImportError:
        pass


def _status_line(session: Session) -> str:
    parts = ["? /help for commands", session.arch]
    if session.apk:
        parts.append("APK mode")
    parts.append(f"output {session.output}")
    return " · ".join(parts)


def _get_command_suggestions(text: str) -> List[str]:
    """Get tool suggestions for text starting with /."""
    if not text.startswith("/"):
        return []
    prefix = text[1:]  # Remove the /
    suggestions = []
    for name in sorted(COMMANDS.keys()):
        if name.startswith(prefix):
            suggestions.append(name)
    return suggestions


def _get_terminal_size() -> Tuple[int, int]:
    """Return (columns, rows) of the terminal."""
    try:
        size = shutil.get_terminal_size((80, 24))
        return size.columns, size.lines
    except Exception:
        return 80, 24


def _draw_input_bar(
    stream: TextIO,
    current_text: str = "",
    suggestions: Optional[List[str]] = None,
    selected_idx: int = -1,
) -> None:
    """Draw the bottom input bar with white background and optional suggestions."""
    cols, rows = _get_terminal_size()

    # Move cursor to bottom area (3 lines from bottom for suggestions + input)
    bar_row = rows - 1

    # Clear the bottom 3 lines
    for r in range(bar_row - 2, bar_row + 1):
        stream.write(f"\033[{r};1H\033[K")

    # Draw suggestions if any
    if suggestions:
        for idx, suggestion in enumerate(suggestions[:3]):  # Show max 3 suggestions
            line = bar_row - 2 + idx
            prefix = "  " if idx != selected_idx else "▶ "
            if idx == selected_idx:
                # Highlight selected suggestion
                stream.write(
                    f"\033[{line};1H\033[107m\033[30m"
                    f"{prefix}{suggestion}"
                    f"{' ' * max(0, cols - len(prefix) - len(suggestion))}"
                    f"\033[0m"
                )
            else:
                stream.write(
                    f"\033[{line};1H\033[107m\033[30m"
                    f"{prefix}{suggestion}"
                    f"{' ' * max(0, cols - len(prefix) - len(suggestion))}"
                    f"\033[0m"
                )

    # Draw the input bar with white background (90% transparent = bright white bg)
    stream.write(f"\033[{bar_row};1H\033[107m\033[30m{' ' * cols}\033[0m")

    # Draw the prompt on the white background
    prompt_text = f"> {current_text}"
    stream.write(f"\033[{bar_row};1H\033[107m\033[30m{prompt_text}")

    # Position cursor after the prompt text
    prompt_len = len("> ") + len(current_text)
    stream.write(f"\033[{bar_row};{prompt_len + 1}H\033[107m\033[30m")
    stream.flush()


def _read_line_with_suggestions(
    session: Session,
) -> Optional[str]:
    """Read a line with real-time tool suggestions when typing /."""
    import readline

    # Set up completer for / commands
    def completer(text: str, state: int) -> Optional[str]:
        suggestions = _get_command_suggestions(text)
        if state < len(suggestions):
            return suggestions[state]
        return None

    readline.set_completer(completer)
    readline.set_completer_delims(" \t\n")
    readline.parse_and_bind("tab: complete")
    readline.parse_and_bind("set show-all-if-ambiguous on")

    old_settings = None
    is_tty = sys.stdin.isatty()

    if is_tty:
        old_settings = termios.tcgetattr(sys.stdin)
        tty.setcbreak(sys.stdin.fileno())

    current_text = ""
    suggestions: List[str] = []
    selected_idx = -1

    try:
        while True:
            # Draw suggestions and input bar
            if current_text.startswith("/"):
                suggestions = _get_command_suggestions(current_text)
            else:
                suggestions = []
                selected_idx = -1

            _draw_input_bar(sys.stdout, current_text, suggestions, selected_idx)

            # Read one character
            if is_tty:
                r, _, _ = select.select([sys.stdin], [], [], 0.1)
                if r:
                    ch = sys.stdin.read(1)
                else:
                    continue
            else:
                ch = sys.stdin.read(1)
                if not ch:
                    break

            # Handle special keys
            if ord(ch) == 3:  # Ctrl-C
                raise KeyboardInterrupt
            if ord(ch) == 4:  # Ctrl-D
                raise EOFError
            if ord(ch) == 13 or ord(ch) == 10:  # Enter
                stream_write = sys.stdout
                stream_write.write("\r\n")
                stream_write.flush()
                return current_text.strip() if current_text.strip() else None
            if ord(ch) == 8 or ord(ch) == 127:  # Backspace
                if current_text:
                    current_text = current_text[:-1]
                    selected_idx = -1
                continue
            if ord(ch) == 9:  # Tab
                # Cycle through suggestions
                if suggestions:
                    selected_idx = (selected_idx + 1) % len(suggestions)
                    current_text = "/" + suggestions[selected_idx]
                continue
            if ord(ch) == 27:  # Escape sequence (arrow keys)
                # Read the next two characters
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
                    elif ch3 == "C":  # Right arrow
                        pass
                    elif ch3 == "D":  # Left arrow
                        pass
                continue
            else:
                # Regular character
                current_text += ch
                selected_idx = -1

    finally:
        if old_settings is not None:
            termios.tcsetattr(sys.stdin, termios.TCSADRAIN, old_settings)

    return None


def _show_footer(session: Session, stream) -> None:
    ui.footer(
        [
            ("arch", session.arch),
            ("fmt", session.fmt or "auto"),
            ("apk", "on" if session.apk else "off"),
            ("output", session.output),
        ],
        stream=stream,
    )


def run_repl() -> None:
    """Run the interactive loop until the user exits."""
    _enable_line_editing()
    session = Session()
    if sys.stdout.isatty():
        print("\033[2J\033[H", end="")
    ui.header()
    print()
    ui.hint("Type shellcode to build it, or /help for commands. Ctrl-D to exit.")
    print()

    while True:
        ui.rule()
        ui.hint(_status_line(session))
        _show_footer(session, sys.stdout)
        print()

        try:
            line = _read_line_with_suggestions(session)
        except ExitRepl:
            ui.info("Goodbye")
            return
        except EOFError:
            print()
            ui.info("Goodbye")
            return
        except KeyboardInterrupt:
            ui.warn("Interrupted")
            print()
            continue

        if line is None or not line:
            continue

        try:
            if line.startswith("/"):
                parts = line.split(maxsplit=1)
                arg = parts[1].strip() if len(parts) > 1 else ""
                dispatch(session, parts[0].lower(), arg)
            else:
                build_text(session, line)
        except ExitRepl:
            ui.info("Goodbye")
            return
        except MaloraError as exc:
            ui.error(str(exc))
        except KeyboardInterrupt:
            ui.warn("Interrupted")
        except Exception as exc:  # keep the session alive on unexpected failures
            ui.error(f"unexpected error: {type(exc).__name__}: {exc}")
        print()
