"""WebSocket shell client for Malora remote terminals.

Implements RFC 6455 WebSocket framing and the opening handshake using only
the Python standard library, so themelora keeps ``dependencies = []``.

The wire protocol mirrors ``android/web/index.html``::

    1. After the handshake, send ``{"type": "auth", "token": <token>}`` as the
       first frame (the shell server expects auth first).
    2. Send ``{"type": "resize", "rows": N, "cols": N}`` to report terminal size.
    3. Terminal keystrokes flow as binary frames; server output arrives as text
       or binary frames and is written straight to the terminal.
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import select
import signal
import socket
import ssl
import struct
import sys
import termios
import tty
import urllib.error
import urllib.parse
import urllib.request
from typing import Optional, Tuple

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B13"

OPCODE_CONTINUATION = 0x0
OPCODE_TEXT = 0x1
OPCODE_BINARY = 0x2
OPCODE_CLOSE = 0x8
OPCODE_PING = 0x9
OPCODE_PONG = 0xA


class WebSocketError(Exception):
    """A WebSocket protocol or connection failure."""


def parse_url(url: str) -> Tuple[str, int, str, bool]:
    """Split a ``ws(s)://`` URL into ``(host, port, path, secure)``."""
    if not url.lower().startswith(("ws://", "wss://")):
        raise WebSocketError("URL must start with ws:// or wss://")
    secure = url.startswith("wss://")
    rest = url.split("://", 1)[1]
    if "/" in rest:
        authority, path = rest.split("/", 1)
        path = "/" + path
    else:
        authority, path = rest, "/"
    if ":" in authority:
        host, port_s = authority.rsplit(":", 1)
        port = int(port_s)
    else:
        host, port = authority, 443 if secure else 80
    return host, port, path, secure


def accept_key(key: str) -> str:
    """Compute the ``Sec-WebSocket-Accept`` value for a client key."""
    digest = hashlib.sha1((key + WS_GUID).encode("ascii")).digest()
    return base64.b64encode(digest).decode("ascii")


class WebSocket:
    """A raw RFC 6455 WebSocket over a connected TCP socket."""

    def __init__(self, sock: socket.socket) -> None:
        self._sock = sock
        self._buf = bytearray()

    @property
    def sock(self) -> socket.socket:
        return self._sock

    def fileno(self) -> int:
        return self._sock.fileno()

    @classmethod
    def connect(
        cls,
        host: str,
        port: int,
        path: str,
        *,
        secure: bool = False,
        timeout: float = 10.0,
    ) -> "WebSocket":
        raw = socket.create_connection((host, port), timeout=timeout)
        sock: socket.socket = raw
        if secure:
            ctx = ssl.create_default_context()
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
            sock = ctx.wrap_socket(raw, server_hostname=host)
        sock.settimeout(timeout)

        key = base64.b64encode(os.urandom(16)).decode("ascii")
        request = (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host}:{port}\r\n"
            f"Upgrade: websocket\r\n"
            f"Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            f"Sec-WebSocket-Version: 13\r\n"
            f"\r\n"
        )
        sock.sendall(request.encode("ascii"))

        response = b""
        while b"\r\n\r\n" not in response:
            chunk = sock.recv(4096)
            if not chunk:
                raise WebSocketError("connection closed during handshake")
            response += chunk

        head, _ = response.split(b"\r\n\r\n", 1)
        status = head.split(b"\r\n", 1)[0].split(b" ", 2)
        if len(status) < 2 or status[1] != b"101":
            raise WebSocketError(
                f"expected 101 switching protocols, got: {head.split(b'\\r\\n')[0]!r}"
            )

        self = cls(sock)
        # Anything that arrived past the handshake boundary belongs to the first frame.
        self._buf.extend(response.split(b"\r\n\r\n", 1)[1])
        return self

    # -- framing ---------------------------------------------------------

    def send(self, payload: bytes, opcode: int = OPCODE_TEXT) -> None:
        """Send one data frame, masked as required from a client."""
        mask = os.urandom(4)
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        length = len(masked)
        header = bytearray()
        header.append(0x80 | opcode)  # FIN + opcode
        if length < 126:
            header.append(0x80 | length)
        elif length <= 0xFFFF:
            header.append(0x80 | 126)
            header.extend(struct.pack(">H", length))
        else:
            header.append(0x80 | 127)
            header.extend(struct.pack(">Q", length))
        header.extend(mask)
        self._sock.sendall(bytes(header) + masked)

    def send_text(self, text: str) -> None:
        self.send(text.encode("utf-8"), OPCODE_TEXT)

    def send_json(self, obj: object) -> None:
        self.send_text(json.dumps(obj))

    def send_binary(self, data: bytes) -> None:
        self.send(data, OPCODE_BINARY)

    def recv(self) -> Tuple[int, bytes]:
        """Return ``(opcode, payload)`` for the next complete data frame.

        Replies to ping frames automatically. Raises :class:`WebSocketError`
        if the connection drops mid-frame.
        """
        while True:
            self._ensure(2)
            b0 = self._buf[0]
            b1 = self._buf[1]
            opcode = b0 & 0x0F
            masked = bool(b1 & 0x80)
            length = b1 & 0x7F
            idx = 2
            if length == 126:
                self._ensure(4)
                length = struct.unpack(">H", self._buf[2:4])[0]
                idx = 4
            elif length == 127:
                self._ensure(10)
                length = struct.unpack(">Q", self._buf[2:10])[0]
                idx = 10
            if masked:
                self._ensure(idx + 4)
                mask = self._buf[idx : idx + 4]
                idx += 4
            else:
                mask = b"\x00\x00\x00\x00"
            self._ensure(idx + length)
            payload = bytes(self._buf[idx : idx + length])
            if masked:
                payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
            del self._buf[: idx + length]
            if opcode == OPCODE_PING:
                self.send(b"", OPCODE_PONG)
                continue
            if opcode == OPCODE_CLOSE:
                return opcode, payload
            return opcode, payload

    def _ensure(self, needed: int) -> None:
        while len(self._buf) < needed:
            chunk = self._sock.recv(65536)
            if not chunk:
                raise WebSocketError("connection closed while reading a frame")
            self._buf.extend(chunk)

    def close(self, code: int = 1000, reason: str = "") -> None:
        try:
            payload = struct.pack(">H", code) + reason.encode("utf-8")
            self.send(payload, OPCODE_CLOSE)
        except OSError:
            pass
        try:
            self._sock.close()
        except OSError:
            pass


def connect_url(url: str, *, timeout: float = 10.0) -> WebSocket:
    """Open a WebSocket to *url* and return the connected :class:`WebSocket`."""
    host, port, path, secure = parse_url(url)
    return WebSocket.connect(host, port, path, secure=secure, timeout=timeout)


def auth_frame(token: str) -> dict:
    """The first frame the remote shell server expects, matching index.html."""
    return {"type": "auth", "token": token}


def resize_frame(rows: int, cols: int) -> dict:
    return {"type": "resize", "rows": rows, "cols": cols}


def run_shell(
    url: str,
    *,
    token: str,
    rows: int = 24,
    cols: int = 80,
    timeout: float = 10.0,
) -> None:
    """Open an interactive shell over WebSocket to *url*.

    Mirrors the browser client in ``android/web/index.html``: authenticates
    with an ``auth`` frame as the first message, then relays keystrokes from
    the controlling terminal to the server and writes server output back to the
    terminal. Runs until the connection closes or the user presses Ctrl-D.

    Requires a terminal (stdin must be a TTY).
    """
    if not sys.stdin.isatty():
        raise WebSocketError("run_shell requires a terminal (stdin is not a TTY)")

    ws = connect_url(url, timeout=timeout)
    try:
        ws.send_json(auth_frame(token))
        ws.send_json(resize_frame(rows, cols))

        old = termios.tcgetattr(sys.stdin.fileno())
        try:
            tty.setraw(sys.stdin.fileno())
        except Exception:
            # Some environments (no tty control) fall back to cooked mode.
            pass

        write = sys.stdout.buffer.write
        flush = sys.stdout.buffer.flush
        std_in = sys.stdin.buffer

        def signal_handler(signum, frame):
            raise KeyboardInterrupt

        old_handlers = {
            sig: signal.signal(sig, signal_handler) for sig in (signal.SIGINT, signal.SIGTERM)
        }
        try:
            while True:
                readable, _, _ = select.select([ws.sock, std_in], [], [], 0.2)
                if ws.sock in readable:
                    try:
                        opcode, data = ws.recv()
                    except WebSocketError:
                        break
                    if opcode == OPCODE_CLOSE:
                        break
                    if opcode in (OPCODE_TEXT, OPCODE_BINARY):
                        write(data)
                        flush()
                if std_in in readable:
                    try:
                        chunk = std_in.read(4096)
                    except OSError:
                        break
                    if not chunk:
                        break
                    ws.send_binary(chunk)
        finally:
            signal.signal(signal.SIGINT, old_handlers[signal.SIGINT])
            signal.signal(signal.SIGTERM, old_handlers[signal.SIGTERM])
            try:
                termios.tcsetattr(sys.stdin.fileno(), termios.TCSADRAIN, old)
            except Exception:
                pass
    finally:
        try:
            ws.close()
        except Exception:
            pass


def run_cmd(
    url: str,
    *,
    token: str,
    cmd: str,
    timeout: float = 10.0,
) -> Tuple[int, str]:
    """Run *cmd* on the remote shell server via the /cmd HTTP route.

    Converts a ``ws://``/``wss://`` URL to ``http://``/``https://`` host,
    appends ``/cmd?token=...&cmd=...`` as a query string (matching the existing
    ``/files?token=...`` pattern), sends a GET, and returns ``(exit_code, output)``
    where the server writes the exit code on the first line followed by the
    command's combined stdout/stderr.

    Raises :class:`WebSocketError` on connection failure or non-2xx responses.
    """
    host, port, _path, secure = parse_url(url)
    scheme = "https" if secure else "http"
    full_url = f"{scheme}://{host}:{port}/cmd?{urllib.parse.urlencode({'token': token, 'cmd': cmd})}"
    req = urllib.request.Request(full_url, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", errors="replace")
        raise WebSocketError(f"/cmd failed with HTTP {exc.code}: {body.strip() or exc.reason}")
    except (urllib.error.URLError, OSError) as exc:
        raise WebSocketError(f"/cmd request failed: {exc}")

    # Server convention: first line is the exit code, remainder is command output.
    head, sep, tail = body.partition("\n")
    try:
        code = int(head.strip()) if sep else 0
    except ValueError:
        code = -1
        tail = body
    return code, tail

