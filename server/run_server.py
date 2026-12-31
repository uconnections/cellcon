#!/usr/bin/env python3
"""Entry point to launch the CellCon zero-knowledge sync & backup server."""

from __future__ import annotations

import asyncio
import logging
import signal
import sys

from cellcon_server.app import CellConApp
from cellcon_server.config import ServerConfig


async def _run() -> None:
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
    )
    config = ServerConfig.from_env()
    app = CellConApp(config)
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, lambda: asyncio.create_task(app.stop()))
        except NotImplementedError:
            pass
    await app.start()
    await app.serve_forever()


if __name__ == "__main__":
    try:
        asyncio.run(_run())
    except KeyboardInterrupt:
        sys.exit(0)
