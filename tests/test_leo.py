"""Automated verification tests for LEO AI Agent core modules, TTS, and HTTP server."""

from __future__ import annotations

import asyncio
import datetime as dt
import tempfile
import unittest
from pathlib import Path

from aiohttp.test_utils import AioHTTPTestCase

from leo_core import coding_agent, device_control
from leo_core.config import LeoConfig
from leo_core.memory import MemoryStore
from leo_core.voice import pick_voice_for_text, synthesize_speech_file
from server import LeoServer


class LeoCoreTests(unittest.TestCase):
    def test_memory_and_reminders(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            store = MemoryStore(Path(tmp) / "test.db")
            saved = store.remember("User loves Sinhala pop songs by Flashback", category="preference", importance=5)
            self.assertIn(saved["status"], ("saved", "updated"))

            recalled = store.recall("Flashback")
            self.assertEqual(len(recalled), 1)
            self.assertIn("Flashback", recalled[0]["fact"])

            past_due = (dt.datetime.now() - dt.timedelta(seconds=5)).isoformat(timespec="seconds")
            rem = store.add_reminder("Drink water", past_due, recurrence="none")
            self.assertEqual(rem["status"], "scheduled")

            due = store.pop_due_reminders()
            self.assertEqual(len(due), 1)
            self.assertEqual(due[0]["title"], "Drink water")
            self.assertEqual(store.pop_due_reminders(), [])

    def test_device_and_coding_tools(self) -> None:
        sys_stat = device_control.get_system_status()
        self.assertIn("cpu_percent", sys_stat)
        self.assertIn("ram_percent", sys_stat)

        cfg = LeoConfig(workspace_dir=str(Path(__file__).resolve().parent.parent))
        tree = coding_agent.list_workspace_tree(max_depth=2, cfg=cfg)
        self.assertTrue(tree["ok"])
        self.assertIn("server.py", tree["tree"])

    def test_sinhala_voice_selection_and_tts(self) -> None:
        cfg = LeoConfig()
        voice = pick_voice_for_text("හලෝ Sir, මම LEO.", cfg)
        self.assertEqual(voice, "si-LK-ThiliniNeural")

        mp3_path = asyncio.run(synthesize_speech_file("හලෝ Sir, මම LEO.", cfg))
        self.assertIsNotNone(mp3_path)
        assert mp3_path is not None
        self.assertTrue(mp3_path.exists())
        self.assertGreater(mp3_path.stat().st_size, 1000)


class LeoServerTests(AioHTTPTestCase):
    async def get_application(self):
        self.leo_srv = LeoServer()
        return self.leo_srv.build_app()

    async def test_http_endpoints_and_assets(self) -> None:
        resp = await self.client.get("/")
        self.assertEqual(resp.status, 200)
        html = await resp.text()
        self.assertIn("LEO", html)

        state_resp = await self.client.get("/api/state")
        self.assertEqual(state_resp.status, 200)
        state_json = await state_resp.json()
        self.assertIn("config", state_json)
        self.assertIn("system", state_json)

        models_resp = await self.client.get("/api/models")
        self.assertEqual(models_resp.status, 200)
        models_json = await models_resp.json()
        self.assertTrue(models_json["ok"])
        self.assertGreater(len(models_json["models"]), 0)

        for asset in ("/assets/leo_avatar_idle.png", "/assets/leo_avatar_wave.png", "/web/app.js", "/web/styles.css"):
            r = await self.client.get(asset)
            self.assertEqual(r.status, 200, f"Failed asset {asset}")


if __name__ == "__main__":
    unittest.main()


class RemoteAccessTests(unittest.TestCase):
    """Phone access must never expose PC control to unauthenticated or tunnelled requests."""

    def _req(self, host="127.0.0.1:8765", peer="127.0.0.1", headers=None):
        from unittest.mock import MagicMock

        from aiohttp.test_utils import make_mocked_request

        transport = MagicMock()
        transport.get_extra_info.return_value = (peer, 5555)
        hdrs = {"Host": host, **(headers or {})}
        return make_mocked_request("GET", "/api/state", headers=hdrs, transport=transport)

    def test_desktop_window_is_local(self) -> None:
        from server import is_local_request

        self.assertTrue(is_local_request(self._req()))

    def test_lan_phone_is_not_local(self) -> None:
        from server import is_local_request

        self.assertFalse(is_local_request(self._req(host="192.168.1.5:8766", peer="192.168.1.20")))

    def test_tunnel_traffic_is_not_local(self) -> None:
        from server import is_local_request

        self.assertFalse(is_local_request(self._req(headers={"X-Forwarded-For": "1.2.3.4"})))
        self.assertFalse(is_local_request(self._req(host="abc.trycloudflare.com")))
