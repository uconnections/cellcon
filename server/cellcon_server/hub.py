"""Real-time WebSocket hub for per-account sync and remote command delivery."""

from __future__ import annotations

import asyncio
from typing import Any

from .protocol import WebSocketConnection


class WebSocketHub:
    """Tracks live WebSocket connections grouped by account and device."""

    def __init__(self) -> None:
        self._lock = asyncio.Lock()
        # account_id -> device_id -> set[WebSocketConnection]
        self._conns: dict[str, dict[str, set[WebSocketConnection]]] = {}

    async def register(self, account_id: str, device_id: str, ws: WebSocketConnection) -> bool:
        """Register a socket. Returns True if device transitioned offline -> online."""
        async with self._lock:
            acct = self._conns.setdefault(account_id, {})
            dev_set = acct.setdefault(device_id, set())
            became_online = len(dev_set) == 0
            dev_set.add(ws)
            return became_online

    async def unregister(self, account_id: str, device_id: str, ws: WebSocketConnection) -> bool:
        """Unregister a socket. Returns True if device transitioned online -> offline."""
        async with self._lock:
            acct = self._conns.get(account_id)
            if not acct:
                return False
            dev_set = acct.get(device_id)
            if not dev_set:
                return False
            dev_set.discard(ws)
            went_offline = len(dev_set) == 0
            if went_offline:
                del acct[device_id]
            if not acct:
                del self._conns[account_id]
            return went_offline

    async def online_device_ids(self, account_id: str) -> set[str]:
        async with self._lock:
            acct = self._conns.get(account_id)
            if not acct:
                return set()
            return set(acct.keys())

    async def broadcast_account(
        self,
        account_id: str,
        payload: dict[str, Any],
        *,
        exclude_device_id: str | None = None,
    ) -> int:
        async with self._lock:
            acct = self._conns.get(account_id)
            if not acct:
                return 0
            targets: list[tuple[str, WebSocketConnection]] = []
            for dev_id, sockets in acct.items():
                if exclude_device_id and dev_id == exclude_device_id:
                    continue
                for ws in sockets:
                    targets.append((dev_id, ws))

        sent = 0
        for dev_id, ws in targets:
            try:
                await ws.send_json(payload)
                sent += 1
            except Exception:
                await self.unregister(account_id, dev_id, ws)
        return sent

    async def send_to_device(
        self, account_id: str, device_id: str, payload: dict[str, Any]
    ) -> int:
        async with self._lock:
            acct = self._conns.get(account_id)
            if not acct:
                return 0
            targets = list(acct.get(device_id, ()))

        sent = 0
        for ws in targets:
            try:
                await ws.send_json(payload)
                sent += 1
            except Exception:
                await self.unregister(account_id, device_id, ws)
        return sent

    async def close_device(self, account_id: str, device_id: str, reason: str = "Device revoked") -> None:
        async with self._lock:
            acct = self._conns.get(account_id)
            if not acct:
                return
            sockets = list(acct.pop(device_id, ()))
            if not acct:
                del self._conns[account_id]

        for ws in sockets:
            try:
                await ws.send_json({"type": "device.revoked", "deviceId": device_id})
            except Exception:
                pass
            await ws.close(4001, reason)

    async def close_all(self) -> None:
        async with self._lock:
            all_ws: list[WebSocketConnection] = []
            for acct in self._conns.values():
                for sockets in acct.values():
                    all_ws.extend(sockets)
            self._conns.clear()
        for ws in all_ws:
            await ws.close(1001, "Server shutting down")
