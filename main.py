"""Native Windows desktop launcher for LEO AI Agent using PyWebView (Edge WebView2)."""

from __future__ import annotations

import argparse
import asyncio
import sys
import threading
import time
import webbrowser

import webview

from leo_core.config import BUNDLE_DIR
from server import LeoServer, find_free_port, start_background_server


def run_server_thread(leo_server: LeoServer, port: int, ready_event: threading.Event, lan: bool | None = None) -> None:
    async def runner_main() -> None:
        runner = await start_background_server(leo_server, host="127.0.0.1", port=port, lan=lan)
        ready_event.set()
        try:
            while True:
                await asyncio.sleep(3600)
        except asyncio.CancelledError:
            await runner.cleanup()

    asyncio.run(runner_main())


def main() -> None:
    parser = argparse.ArgumentParser(description="LEO Personal AI Agent")
    parser.add_argument("--browser", action="store_true", help="Open LEO in the default web browser instead of desktop window")
    parser.add_argument("--port", type=int, default=0, help="Port for local server")
    parser.add_argument("--lan", action="store_true", help="Allow phones on your Wi-Fi to open LEO (HTTPS on port+1, secret key required)")
    args = parser.parse_args()

    port = args.port or find_free_port(8765)
    leo_server = LeoServer()
    ready = threading.Event()
    t = threading.Thread(target=run_server_thread, args=(leo_server, port, ready, True if args.lan else None), daemon=True)
    t.start()
    ready.wait(timeout=10)

    url = f"http://127.0.0.1:{port}/"

    if args.browser:
        webbrowser.open(url)
        try:
            while True:
                time.sleep(1)
        except KeyboardInterrupt:
            leo_server.daemon.stop()
            sys.exit(0)

    window = webview.create_window(
        title="LEO — Personal AI Agent",
        url=url,
        width=1260,
        height=820,
        min_size=(900, 640),
        background_color="#05080f",
        on_top=leo_server.cfg.always_on_top,
    )
    leo_server.window_controller = window

    def on_closed() -> None:
        leo_server.daemon.stop()

    window.events.closed += on_closed
    icon_path = BUNDLE_DIR / "assets" / "leo_icon.ico"
    webview.start(
        debug=False,
        gui="edgechromium",
        icon=str(icon_path) if icon_path.exists() else None,
    )


if __name__ == "__main__":
    main()
