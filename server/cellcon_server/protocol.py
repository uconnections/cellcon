"""Minimal zero-dependency HTTP/1.1 and RFC 6455 WebSocket protocol helpers."""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import struct
from dataclasses import dataclass
from typing import Any
from urllib.parse import parse_qs, urlsplit

WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
MAX_HEADER_BYTES = 64 * 1024
MAX_WS_FRAME_BYTES = 1 * 1024 * 1024

HTTP_STATUS_TEXT = {
    101: "Switching Protocols",
    200: "OK",
    201: "Created",
    204: "No Content",
    400: "Bad Request",
    401: "Unauthorized",
    403: "Forbidden",
    404: "Not Found",
    405: "Method Not Allowed",
    409: "Conflict",
    413: "Payload Too Large",
    429: "Too Many Requests",
    500: "Internal Server Error",
    502: "Bad Gateway",
    503: "Service Unavailable",
}


@dataclass
class HttpRequest:
    method: str
    path: str
    query: dict[str, list[str]]
    headers: dict[str, str]
    body: bytes
    client_ip: str

    def header(self, name: str, default: str = "") -> str:
        return self.headers.get(name.lower(), default)

    def query_param(self, name: str, default: str | None = None) -> str | None:
        vals = self.query.get(name)
        if not vals:
            return default
        return vals[0]

    def json_body(self) -> Any:
        if not self.body:
            return {}
        return json.loads(self.body.decode("utf-8"))


class HttpProtocolError(Exception):
    def __init__(self, status: int, message: str) -> None:
        super().__init__(message)
        self.status = status
        self.message = message


async def read_http_request(
    reader: asyncio.StreamReader,
    client_ip: str,
    *,
    max_body_bytes: int,
    read_timeout: float = 30.0,
) -> HttpRequest | None:
    """Read a single HTTP/1.1 request from the stream. Returns None on clean EOF."""
    try:
        head_bytes = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=read_timeout)
    except asyncio.IncompleteReadError:
        return None
    except asyncio.LimitOverrunError as exc:
        raise HttpProtocolError(413, "HTTP headers too large") from exc

    if len(head_bytes) > MAX_HEADER_BYTES:
        raise HttpProtocolError(413, "HTTP headers too large")

    head_text = head_bytes[:-4].decode("iso-8859-1")
    lines = head_text.split("\r\n")
    if not lines or not lines[0]:
        return None

    parts = lines[0].split(" ")
    if len(parts) < 2:
        raise HttpProtocolError(400, "Malformed request line")
    method = parts[0].upper()
    raw_target = parts[1]
    split = urlsplit(raw_target)
    path = split.path or "/"
    query = parse_qs(split.query, keep_blank_values=True)

    headers: dict[str, str] = {}
    for line in lines[1:]:
        if ":" not in line:
            raise HttpProtocolError(400, "Malformed header line")
        k, v = line.split(":", 1)
        headers[k.strip().lower()] = v.strip()

    body = b""
    transfer_encoding = headers.get("transfer-encoding", "").lower()
    if "chunked" in transfer_encoding:
        body = await _read_chunked_body(reader, max_body_bytes, read_timeout)
    elif "content-length" in headers:
        try:
            length = int(headers["content-length"])
        except ValueError as exc:
            raise HttpProtocolError(400, "Invalid Content-Length") from exc
        if length < 0:
            raise HttpProtocolError(400, "Invalid Content-Length")
        if length > max_body_bytes:
            raise HttpProtocolError(413, "Request body exceeds limit")
        if length > 0:
            try:
                body = await asyncio.wait_for(reader.readexactly(length), timeout=read_timeout)
            except asyncio.IncompleteReadError as exc:
                raise HttpProtocolError(400, "Truncated request body") from exc

    return HttpRequest(
        method=method,
        path=path,
        query=query,
        headers=headers,
        body=body,
        client_ip=client_ip,
    )


async def _read_chunked_body(
    reader: asyncio.StreamReader, max_body_bytes: int, read_timeout: float
) -> bytes:
    buf = bytearray()
    while True:
        size_line = await asyncio.wait_for(reader.readuntil(b"\r\n"), timeout=read_timeout)
        size_token = size_line[:-2].split(b";", 1)[0].strip()
        try:
            size = int(size_token, 16)
        except ValueError as exc:
            raise HttpProtocolError(400, "Invalid chunk size") from exc
        if size == 0:
            await asyncio.wait_for(reader.readuntil(b"\r\n"), timeout=read_timeout)
            break
        if len(buf) + size > max_body_bytes:
            raise HttpProtocolError(413, "Chunked request body exceeds limit")
        chunk = await asyncio.wait_for(reader.readexactly(size), timeout=read_timeout)
        crlf = await asyncio.wait_for(reader.readexactly(2), timeout=read_timeout)
        if crlf != b"\r\n":
            raise HttpProtocolError(400, "Malformed chunk terminator")
        buf.extend(chunk)
    return bytes(buf)


def build_json_response(
    status: int,
    payload: dict[str, Any] | None,
    *,
    extra_headers: dict[str, str] | None = None,
) -> bytes:
    status_text = HTTP_STATUS_TEXT.get(status, "OK")
    body = b""
    headers = {
        "X-Content-Type-Options": "nosniff",
        "X-Frame-Options": "DENY",
        "Cache-Control": "no-store",
        "Connection": "close",
    }
    if payload is not None:
        body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    headers["Content-Length"] = str(len(body))
    if extra_headers:
        headers.update(extra_headers)
    head = f"HTTP/1.1 {status} {status_text}\r\n" + "".join(
        f"{k}: {v}\r\n" for k, v in headers.items()
    )
    return head.encode("iso-8859-1") + b"\r\n" + body


def compute_ws_accept(sec_websocket_key: str) -> str:
    digest = hashlib.sha1((sec_websocket_key.strip() + WS_MAGIC_GUID).encode("ascii")).digest()
    return base64.b64encode(digest).decode("ascii")


def build_ws_handshake_response(sec_websocket_key: str) -> bytes:
    accept = compute_ws_accept(sec_websocket_key)
    return (
        "HTTP/1.1 101 Switching Protocols\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        f"Sec-WebSocket-Accept: {accept}\r\n"
        "\r\n"
    ).encode("iso-8859-1")


class WebSocketConnection:
    """Server-side RFC 6455 WebSocket connection wrapper."""

    def __init__(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        self._reader = reader
        self._writer = writer
        self._write_lock = asyncio.Lock()
        self.closed = False

    async def send_frame(self, opcode: int, payload: bytes) -> None:
        if self.closed:
            return
        length = len(payload)
        header = bytearray([0x80 | (opcode & 0x0F)])
        if length < 126:
            header.append(length)
        elif length <= 0xFFFF:
            header.append(126)
            header.extend(struct.pack("!H", length))
        else:
            header.append(127)
            header.extend(struct.pack("!Q", length))
        async with self._write_lock:
            if self.closed:
                return
            self._writer.write(bytes(header) + payload)
            await self._writer.drain()

    async def send_json(self, obj: dict[str, Any]) -> None:
        data = json.dumps(obj, separators=(",", ":")).encode("utf-8")
        await self.send_frame(0x1, data)

    async def send_pong(self, payload: bytes = b"") -> None:
        await self.send_frame(0xA, payload)

    async def close(self, code: int = 1000, reason: str = "") -> None:
        if self.closed:
            return
        self.closed = True
        try:
            payload = struct.pack("!H", code) + reason.encode("utf-8")[:123]
            async with self._write_lock:
                self._writer.write(bytes([0x88, len(payload)]) + payload)
                await self._writer.drain()
        except Exception:
            pass
        try:
            self._writer.close()
            await self._writer.wait_closed()
        except Exception:
            pass

    async def recv_message(self) -> str | None:
        """Receive the next complete text message. Handles pings & fragmentation.

        Returns None when the connection closes cleanly.
        """
        fragments = bytearray()
        in_fragment = False

        while not self.closed:
            try:
                b0, b1 = await self._reader.readexactly(2)
            except (asyncio.IncompleteReadError, ConnectionError):
                self.closed = True
                return None

            fin = bool(b0 & 0x80)
            opcode = b0 & 0x0F
            masked = bool(b1 & 0x80)
            length = b1 & 0x7F

            if length == 126:
                ext = await self._reader.readexactly(2)
                length = struct.unpack("!H", ext)[0]
            elif length == 127:
                ext = await self._reader.readexactly(8)
                length = struct.unpack("!Q", ext)[0]

            if length > MAX_WS_FRAME_BYTES:
                await self.close(1009, "Message too big")
                return None

            mask_key = await self._reader.readexactly(4) if masked else b""
            payload = await self._reader.readexactly(length) if length > 0 else b""

            if masked and payload:
                unmasked = bytearray(length)
                for i, byte in enumerate(payload):
                    unmasked[i] = byte ^ mask_key[i & 3]
                payload = bytes(unmasked)

            if opcode == 0x8:  # Close
                await self.close(1000)
                return None
            if opcode == 0x9:  # Ping
                await self.send_pong(payload)
                continue
            if opcode == 0xA:  # Pong
                continue

            if opcode == 0x0:  # Continuation
                if not in_fragment:
                    await self.close(1002, "Unexpected continuation")
                    return None
                fragments.extend(payload)
                if len(fragments) > MAX_WS_FRAME_BYTES:
                    await self.close(1009, "Message too big")
                    return None
                if fin:
                    msg = fragments.decode("utf-8", errors="replace")
                    fragments.clear()
                    in_fragment = False
                    return msg
                continue

            if opcode in (0x1, 0x2):  # Text / Binary
                if fin:
                    return payload.decode("utf-8", errors="replace")
                fragments.clear()
                fragments.extend(payload)
                in_fragment = True
                continue

            await self.close(1003, "Unsupported opcode")
            return None

        return None
