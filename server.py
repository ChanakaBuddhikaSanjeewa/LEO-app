"""Local aiohttp HTTP + WebSocket server powering LEO's holographic UI and background reminder daemon."""

from __future__ import annotations

import asyncio
import hmac
import ipaddress
import json
import os
import socket
from pathlib import Path
from typing import Any

from aiohttp import WSMsgType, web

from leo_core import device_control
from leo_core.agent import LeoAgent, list_available_models
from leo_core.config import (
    APP_ROOT,
    AUDIO_CACHE_DIR,
    BUNDLE_DIR,
    LeoConfig,
    load_config,
    save_config,
    set_windows_startup,
)
from leo_core.memory import MemoryStore, ReminderDaemon
from leo_core import remote
from leo_core.voice import synthesize_speech_file, transcribe_microphone_once


def find_free_port(preferred: int = 8765) -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        try:
            s.bind(("127.0.0.1", preferred))
            return preferred
        except OSError:
            s.bind(("127.0.0.1", 0))
            return int(s.getsockname()[1])


LOCAL_HOSTS = {"127.0.0.1", "localhost", "[::1]", "::1"}
PUBLIC_PATHS = {"/manifest.webmanifest", "/sw.js", "/assets/leo_pwa_192.png", "/assets/leo_pwa_512.png"}
COOKIE_NAME = "leo_key"

LOCKED_HTML = """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>LEO locked</title><body style="background:#040812;color:#e6f4ff;font-family:system-ui;display:grid;place-items:center;height:100vh;margin:0;text-align:center">
<div style="max-width:320px;padding:24px"><h2 style="color:#38e2ff">LEO is locked</h2>
<p>Open LEO on your PC &rarr; Settings &rarr; <b>Phone Access</b> and scan the QR code (or open the full link) from this phone.</p></div>"""


def is_local_request(request: web.Request) -> bool:
    """True only for the desktop window itself (not LAN phones, not tunnels like ngrok/cloudflared)."""
    if any(h in request.headers for h in ("X-Forwarded-For", "Forwarded", "CF-Connecting-IP", "X-Real-IP", "CF-Ray")):
        return False
    host = request.url.host or ""
    if host not in LOCAL_HOSTS:
        return False
    peer = request.transport.get_extra_info("peername") if request.transport else None
    ip = (peer[0] if peer else request.remote) or ""
    try:
        return ipaddress.ip_address(ip.split("%")[0]).is_loopback
    except ValueError:
        return False


def make_auth_middleware(server: "LeoServer"):
    @web.middleware
    async def auth_middleware(request: web.Request, handler):
        if is_local_request(request) or request.path in PUBLIC_PATHS:
            return await handler(request)
        token = remote.ensure_token(server.cfg)
        supplied = request.query.get("key", "")
        if supplied and hmac.compare_digest(supplied, token):
            resp = web.HTTPFound("/")
            resp.set_cookie(COOKIE_NAME, token, max_age=31536000, httponly=True, samesite="Lax", secure=request.secure)
            raise resp
        cookie = request.cookies.get(COOKIE_NAME, "")
        if cookie and hmac.compare_digest(cookie, token):
            return await handler(request)
        if request.path.startswith("/api/") or request.path == "/ws":
            return web.json_response({"ok": False, "error": "locked"}, status=401)
        return web.Response(text=LOCKED_HTML, content_type="text/html", status=401)

    return auth_middleware


class LeoServer:
    """Encapsulates the web server, WebSocket clients, agent, memory, and reminder daemon."""

    def __init__(self) -> None:
        self.cfg: LeoConfig = load_config()
        self.memory = MemoryStore()
        self.agent = LeoAgent(self.cfg, self.memory)
        self.ws_clients: set[web.WebSocketResponse] = set()
        self.loop: asyncio.AbstractEventLoop | None = None
        self.daemon = ReminderDaemon(self.memory, on_due=self._on_reminder_due, interval_seconds=10.0)
        self.window_controller: Any = None  # Optional pywebview window reference
        self.lan_active = False
        self.lan_https = False
        self.lan_port = 0

    def _on_reminder_due(self, reminder: dict[str, Any]) -> None:
        if not self.loop:
            return
        asyncio.run_coroutine_threadsafe(self._handle_due_reminder(reminder), self.loop)

    async def _handle_due_reminder(self, reminder: dict[str, Any]) -> None:
        title = reminder.get("title", "Reminder")
        notes = reminder.get("notes", "")
        spoken_msg = (
            f"{self.cfg.honorific}, මතක් කිරීමක් තියෙනවා: {title}."
            if self.cfg.preferred_language != "en"
            else f"{self.cfg.honorific}, here is your reminder: {title}."
        )
        if notes:
            spoken_msg += f" {notes}"

        audio_url = ""
        if self.cfg.voice_enabled:
            audio_path = await synthesize_speech_file(spoken_msg, self.cfg)
            if audio_path:
                audio_url = f"/api/audio/{audio_path.name}"

        # Windows toast fallback via PowerShell Balloon/Toast if minimized
        self._show_windows_notification("LEO Reminder", f"{title}\n{notes}".strip())

        await self.broadcast(
            {
                "type": "reminder_due",
                "reminder": reminder,
                "message": spoken_msg,
                "audio_url": audio_url,
            }
        )

    @staticmethod
    def _show_windows_notification(title: str, body: str) -> None:
        if os.name != "nt":
            return
        try:
            import subprocess

            safe_title = title.replace("'", "''")
            safe_body = body.replace("'", "''")
            ps = (
                "Add-Type -AssemblyName System.Windows.Forms; "
                "$n = New-Object System.Windows.Forms.NotifyIcon; "
                "$n.Icon = [System.Drawing.SystemIcons]::Information; "
                "$n.Visible = $true; "
                f"$n.ShowBalloonTip(5000, '{safe_title}', '{safe_body}', [System.Windows.Forms.ToolTipIcon]::Info); "
                "Start-Sleep -Seconds 5; $n.Dispose()"
            )
            subprocess.Popen(
                ["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps],
                creationflags=0x08000000,
            )
        except Exception:
            pass

    async def broadcast(self, payload: dict[str, Any]) -> None:
        dead: list[web.WebSocketResponse] = []
        raw = json.dumps(payload, ensure_ascii=False)
        for ws in list(self.ws_clients):
            try:
                await ws.send_str(raw)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.ws_clients.discard(ws)

    def _emit_sync(self, payload: dict[str, Any]) -> None:
        if self.loop:
            asyncio.run_coroutine_threadsafe(self.broadcast(payload), self.loop)

    def _safe_config_dict(self) -> dict[str, Any]:
        key = self.cfg.resolved_api_key()
        masked = f"••••{key[-4:]}" if len(key) >= 4 else ""
        return {
            "user_name": self.cfg.user_name,
            "honorific": self.cfg.honorific,
            "preferred_language": self.cfg.preferred_language,
            "has_api_key": bool(key),
            "api_key_masked": masked,
            "model_name": self.cfg.model_name,
            "coding_model_name": self.cfg.coding_model_name,
            "sinhala_voice": self.cfg.sinhala_voice,
            "english_voice": self.cfg.english_voice,
            "voice_enabled": self.cfg.voice_enabled,
            "auto_listen": self.cfg.auto_listen,
            "wake_word_enabled": self.cfg.wake_word_enabled,
            "barge_in": self.cfg.barge_in,
            "allow_lan": self.cfg.allow_lan,
            "workspace_dir": self.cfg.workspace_dir,
            "always_on_top": self.cfg.always_on_top,
            "start_with_windows": self.cfg.start_with_windows,
            "confirm_destructive_actions": self.cfg.confirm_destructive_actions,
        }

    # ------------------------------------------------------------------
    # HTTP Handlers
    # ------------------------------------------------------------------
    async def handle_index(self, request: web.Request) -> web.FileResponse:
        return web.FileResponse(BUNDLE_DIR / "web" / "index.html")

    async def handle_ws(self, request: web.Request) -> web.WebSocketResponse:
        ws = web.WebSocketResponse()
        await ws.prepare(request)
        self.ws_clients.add(ws)
        try:
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    pass
                elif msg.type == WSMsgType.ERROR:
                    break
        finally:
            self.ws_clients.discard(ws)
        return ws

    async def handle_state(self, request: web.Request) -> web.Response:
        sys_stat = await asyncio.to_thread(device_control.get_system_status)
        return web.json_response(
            {
                "config": self._safe_config_dict(),
                "system": sys_stat,
                "memories": self.memory.recall(limit=50),
                "reminders": self.memory.list_reminders(include_completed=True),
                "history": self.memory.get_recent_messages(limit=30),
            }
        )

    async def handle_chat(self, request: web.Request) -> web.Response:
        data = await request.json()
        user_text = str(data.get("text", "")).strip()
        coding_mode = bool(data.get("coding_mode", False))
        speak = bool(data.get("speak", self.cfg.voice_enabled))

        if not user_text:
            return web.json_response({"ok": False, "error": "Empty prompt."}, status=400)

        await self.broadcast({"type": "state", "state": "thinking", "detail": "LEO is thinking..."})

        res = await asyncio.to_thread(
            self.agent.chat,
            user_text,
            coding_mode,
            self._emit_sync,
        )

        audio_url = ""
        if speak and res.get("reply"):
            audio_path = await synthesize_speech_file(res["reply"], self.cfg)
            if audio_path:
                audio_url = f"/api/audio/{audio_path.name}"

        await self.broadcast({"type": "state", "state": "idle", "detail": "Ready"})

        return web.json_response(
            {
                **res,
                "audio_url": audio_url,
                "memories": self.memory.recall(limit=50),
                "reminders": self.memory.list_reminders(include_completed=True),
            }
        )

    async def handle_greeting(self, request: web.Request) -> web.Response:
        """Synthesize LEO's startup greeting matching the video vibe."""
        if self.cfg.preferred_language == "en":
            greeting = f"Hi {self.cfg.user_name}! I am LEO, online and ready. How can I help you today?"
        else:
            greeting = f"හලෝ {self.cfg.user_name}! මම LEO. අද මම ඔයාට මොනවද කරන්න ඕනේ?"

        audio_url = ""
        if self.cfg.voice_enabled:
            audio_path = await synthesize_speech_file(greeting, self.cfg)
            if audio_path:
                audio_url = f"/api/audio/{audio_path.name}"
        return web.json_response({"ok": True, "greeting": greeting, "audio_url": audio_url})

    async def handle_voice_listen(self, request: web.Request) -> web.Response:
        if not is_local_request(request):
            return web.json_response({"ok": False, "error": "PC microphone is only available on the PC itself."}, status=403)
        data = await request.json() if request.can_read_body else {}
        lang = str(data.get("language", "si-LK" if self.cfg.preferred_language != "en" else "en-US"))
        await self.broadcast({"type": "state", "state": "listening", "detail": "Listening on microphone..."})
        res = await asyncio.to_thread(transcribe_microphone_once, lang)
        await self.broadcast({"type": "state", "state": "idle", "detail": "Ready"})
        return web.json_response(res)

    async def handle_audio(self, request: web.Request) -> web.Response:
        name = request.match_info["filename"]
        if "/" in name or "\\" in name or ".." in name:
            raise web.HTTPForbidden()
        path = AUDIO_CACHE_DIR / name
        if not path.exists():
            raise web.HTTPNotFound()
        return web.FileResponse(path)

    async def handle_add_memory(self, request: web.Request) -> web.Response:
        data = await request.json()
        res = self.memory.remember(
            fact=str(data.get("fact", "")),
            category=str(data.get("category", "general")),
            importance=int(data.get("importance", 3)),
            tags=str(data.get("tags", "")),
        )
        return web.json_response({"ok": True, "result": res, "memories": self.memory.recall(limit=50)})

    async def handle_delete_memory(self, request: web.Request) -> web.Response:
        mem_id = int(request.match_info["id"])
        ok = self.memory.delete_memory(mem_id)
        return web.json_response({"ok": ok, "memories": self.memory.recall(limit=50)})

    async def handle_add_reminder(self, request: web.Request) -> web.Response:
        data = await request.json()
        try:
            res = self.memory.add_reminder(
                title=str(data.get("title", "")),
                due_at=str(data.get("due_at", "")),
                notes=str(data.get("notes", "")),
                recurrence=str(data.get("recurrence", "none")),
            )
            return web.json_response({"ok": True, "result": res, "reminders": self.memory.list_reminders(True)})
        except Exception as exc:
            return web.json_response({"ok": False, "error": str(exc)}, status=400)

    async def handle_update_reminder(self, request: web.Request) -> web.Response:
        rem_id = int(request.match_info["id"])
        data = await request.json()
        ok = self.memory.update_reminder_status(rem_id, str(data.get("status", "completed")))
        return web.json_response({"ok": ok, "reminders": self.memory.list_reminders(True)})

    async def handle_delete_reminder(self, request: web.Request) -> web.Response:
        rem_id = int(request.match_info["id"])
        ok = self.memory.delete_reminder(rem_id)
        return web.json_response({"ok": ok, "reminders": self.memory.list_reminders(True)})

    async def handle_settings(self, request: web.Request) -> web.Response:
        data = await request.json()
        if not is_local_request(request):
            data = {k: v for k, v in data.items() if k in ("voice_enabled",)}  # phones may only toggle voice
        for field_name in (
            "user_name",
            "honorific",
            "preferred_language",
            "model_name",
            "coding_model_name",
            "sinhala_voice",
            "english_voice",
            "workspace_dir",
        ):
            if field_name in data and isinstance(data[field_name], str):
                setattr(self.cfg, field_name, data[field_name].strip())

        for bool_field in (
            "voice_enabled",
            "auto_listen",
            "wake_word_enabled",
            "barge_in",
            "allow_lan",
            "always_on_top",
            "start_with_windows",
            "confirm_destructive_actions",
        ):
            if bool_field in data:
                setattr(self.cfg, bool_field, bool(data[bool_field]))

        if "gemini_api_key" in data and str(data["gemini_api_key"]).strip():
            self.cfg.gemini_api_key = str(data["gemini_api_key"]).strip()

        save_config(self.cfg)
        self.agent.reload_config(self.cfg)

        if "start_with_windows" in data:
            set_windows_startup(self.cfg.start_with_windows)

        if "always_on_top" in data and self.window_controller is not None:
            try:
                self.window_controller.on_top = self.cfg.always_on_top
            except Exception:
                pass

        return web.json_response({"ok": True, "config": self._safe_config_dict()})

    async def handle_clear_chat(self, request: web.Request) -> web.Response:
        self.memory.clear_chat_history()
        return web.json_response({"ok": True})

    async def handle_models(self, request: web.Request) -> web.Response:
        models = await asyncio.to_thread(list_available_models, self.cfg.resolved_api_key())
        return web.json_response({"ok": True, "models": models})

    async def handle_window_action(self, request: web.Request) -> web.Response:
        if not is_local_request(request):
            raise web.HTTPForbidden()
        data = await request.json()
        action = str(data.get("action", ""))
        if self.window_controller is not None:
            try:
                if action == "minimize":
                    self.window_controller.minimize()
                elif action == "toggle_fullscreen":
                    self.window_controller.toggle_fullscreen()
                elif action == "close":
                    self.window_controller.destroy()
            except Exception:
                pass
        return web.json_response({"ok": True})

    async def handle_remote_info(self, request: web.Request) -> web.Response:
        """Phone-access links + QR (desktop window only)."""
        if not is_local_request(request):
            raise web.HTTPForbidden()
        if request.query.get("regenerate") == "1":
            remote.regenerate_token(self.cfg)
        token = remote.ensure_token(self.cfg)
        urls = [f"https://{ip}:{self.lan_port}/?key={token}" for ip in remote.lan_ips()] if self.lan_active else []
        return web.json_response(
            {
                "ok": True,
                "enabled": self.cfg.allow_lan,
                "active": self.lan_active,
                "needs_restart": self.cfg.allow_lan and not self.lan_active,
                "https_ok": self.lan_https,
                "urls": urls,
                "qr_svg": remote.qr_svg(urls[0]) if urls else "",
            }
        )

    async def handle_manifest(self, request: web.Request) -> web.Response:
        return web.json_response(
            {
                "name": "LEO AI Agent",
                "short_name": "LEO",
                "start_url": "/",
                "display": "standalone",
                "background_color": "#040812",
                "theme_color": "#040812",
                "icons": [
                    {"src": "/assets/leo_pwa_192.png", "sizes": "192x192", "type": "image/png", "purpose": "any maskable"},
                    {"src": "/assets/leo_pwa_512.png", "sizes": "512x512", "type": "image/png", "purpose": "any maskable"},
                ],
            },
            content_type="application/manifest+json",
        )

    async def handle_sw(self, request: web.Request) -> web.Response:
        # Minimal service worker: makes LEO installable. Never caches API calls.
        js = "self.addEventListener('install',e=>self.skipWaiting());self.addEventListener('activate',e=>e.waitUntil(self.clients.claim()));self.addEventListener('fetch',()=>{});"
        return web.Response(text=js, content_type="application/javascript")

    def build_app(self) -> web.Application:
        app = web.Application(middlewares=[make_auth_middleware(self)])
        app.router.add_get("/manifest.webmanifest", self.handle_manifest)
        app.router.add_get("/sw.js", self.handle_sw)
        app.router.add_get("/api/remote-info", self.handle_remote_info)
        app.router.add_get("/", self.handle_index)
        app.router.add_get("/ws", self.handle_ws)
        app.router.add_get("/api/state", self.handle_state)
        app.router.add_get("/api/models", self.handle_models)
        app.router.add_post("/api/chat", self.handle_chat)
        app.router.add_post("/api/greeting", self.handle_greeting)
        app.router.add_post("/api/voice-listen", self.handle_voice_listen)
        app.router.add_get("/api/audio/{filename}", self.handle_audio)
        app.router.add_post("/api/memories", self.handle_add_memory)
        app.router.add_delete("/api/memories/{id}", self.handle_delete_memory)
        app.router.add_post("/api/reminders", self.handle_add_reminder)
        app.router.add_patch("/api/reminders/{id}", self.handle_update_reminder)
        app.router.add_delete("/api/reminders/{id}", self.handle_delete_reminder)
        app.router.add_post("/api/settings", self.handle_settings)
        app.router.add_post("/api/clear-chat", self.handle_clear_chat)
        app.router.add_post("/api/window", self.handle_window_action)

        web_dir = BUNDLE_DIR / "web"
        assets_dir = BUNDLE_DIR / "assets"
        web_dir.mkdir(parents=True, exist_ok=True)
        assets_dir.mkdir(parents=True, exist_ok=True)
        app.router.add_static("/web/", path=str(web_dir), name="web")
        app.router.add_static("/assets/", path=str(assets_dir), name="assets")
        return app


async def start_background_server(
    server: LeoServer, host: str = "127.0.0.1", port: int = 8765, lan: bool | None = None
) -> web.AppRunner:
    server.loop = asyncio.get_running_loop()
    app = server.build_app()
    runner = web.AppRunner(app)
    await runner.setup()
    # Desktop window: always plain http on loopback only.
    await web.TCPSite(runner, host, port).start()

    # Phone access: HTTPS on all interfaces (port + 1), guarded by the secret key.
    if lan if lan is not None else server.cfg.allow_lan:
        ips = remote.lan_ips()
        ssl_ctx = remote.ensure_lan_cert(ips)
        server.lan_port = port + 1
        try:
            if ssl_ctx is not None:
                await web.TCPSite(runner, "0.0.0.0", server.lan_port, ssl_context=ssl_ctx).start()
                server.lan_https = True
            else:  # `cryptography` missing: plain http (phone mic will NOT work, but UI will)
                await web.TCPSite(runner, "0.0.0.0", server.lan_port).start()
            server.lan_active = True
            token = remote.ensure_token(server.cfg)
            scheme = "https" if server.lan_https else "http"
            for ip in ips:
                print(f"[LEO] Phone link: {scheme}://{ip}:{server.lan_port}/?key={token}")
        except OSError as exc:
            print(f"[LEO] Phone access could not start: {exc}")

    server.daemon.start()
    return runner
