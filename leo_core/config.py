"""Configuration and persistent settings management for LEO AI Agent."""

from __future__ import annotations

import json
import os
import sys
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any

APP_NAME = "LEO_AI"

if getattr(sys, "frozen", False):
    BUNDLE_DIR = Path(sys._MEIPASS)  # type: ignore[attr-defined]
    APP_ROOT = Path(sys.executable).resolve().parent
else:
    APP_ROOT = Path(__file__).resolve().parent.parent
    BUNDLE_DIR = APP_ROOT


def get_data_dir() -> Path:
    """Return the persistent per-user application data directory."""
    local_app_data = os.environ.get("LOCALAPPDATA")
    if local_app_data:
        base = Path(local_app_data) / APP_NAME
    else:
        base = Path.home() / f".{APP_NAME.lower()}"
    base.mkdir(parents=True, exist_ok=True)
    return base


DATA_DIR = get_data_dir()
CONFIG_PATH = DATA_DIR / "config.json"
DB_PATH = DATA_DIR / "leo_memory.db"
AUDIO_CACHE_DIR = DATA_DIR / "audio_cache"
AUDIO_CACHE_DIR.mkdir(parents=True, exist_ok=True)
SCREENSHOTS_DIR = DATA_DIR / "screenshots"
SCREENSHOTS_DIR.mkdir(parents=True, exist_ok=True)


@dataclass
class LeoConfig:
    """Persistent user configuration for LEO."""

    user_name: str = "Sir"
    honorific: str = "Sir"
    preferred_language: str = "si-en"  # "si-en" (Sinhala/Singlish+English), "si", "en"
    gemini_api_key: str = ""
    model_name: str = "gemini-3.5-flash-lite"
    coding_model_name: str = "gemini-3.5-flash"
    sinhala_voice: str = "si-LK-ThiliniNeural"
    english_voice: str = "en-US-AvaMultilingualNeural"
    voice_enabled: bool = True
    auto_listen: bool = False
    wake_word_enabled: bool = False
    barge_in: bool = True  # interrupt LEO's speech by talking over her (hands-free mode)
    allow_lan: bool = False  # let phones on the same Wi-Fi / VPN open LEO (needs restart)
    remote_token: str = ""  # secret key phones must present; generated automatically
    workspace_dir: str = str(Path.home())
    always_on_top: bool = False
    start_with_windows: bool = False
    confirm_destructive_actions: bool = True
    extra: dict[str, Any] = field(default_factory=dict)

    def resolved_api_key(self) -> str:
        """Return configured API key or fall back to environment variables."""
        return (
            self.gemini_api_key.strip()
            or os.environ.get("GEMINI_API_KEY", "").strip()
            or os.environ.get("GOOGLE_API_KEY", "").strip()
        )


def load_config() -> LeoConfig:
    """Load configuration from disk, creating defaults if absent."""
    deprecated = {
        "gemini-2.5-flash": "gemini-3.5-flash-lite",
        "gemini-2.0-flash": "gemini-3.5-flash-lite",
        "gemini-2.5-pro": "gemini-3.5-flash",
    }
    if CONFIG_PATH.exists():
        try:
            raw = json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
            known = {f.name for f in LeoConfig.__dataclass_fields__.values()}
            filtered = {k: v for k, v in raw.items() if k in known}
            cfg = LeoConfig(**filtered)
            changed = False
            if cfg.model_name in deprecated:
                cfg.model_name = deprecated[cfg.model_name]
                changed = True
            if cfg.coding_model_name in deprecated:
                cfg.coding_model_name = deprecated[cfg.coding_model_name]
                changed = True
            if changed:
                save_config(cfg)
            return cfg
        except Exception:
            pass
    cfg = LeoConfig()
    save_config(cfg)
    return cfg


def save_config(cfg: LeoConfig) -> None:
    """Persist configuration to disk."""
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    CONFIG_PATH.write_text(
        json.dumps(asdict(cfg), indent=2, ensure_ascii=False),
        encoding="utf-8",
    )


def set_windows_startup(enable: bool, launch_cmd: str | None = None) -> tuple[bool, str]:
    """Enable or disable launching LEO automatically at Windows logon."""
    if os.name != "nt":
        return False, "Windows startup registry is only supported on Windows."
    try:
        import winreg

        key_path = r"Software\Microsoft\Windows\CurrentVersion\Run"
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, key_path, 0, winreg.KEY_SET_VALUE) as key:
            if enable:
                if not launch_cmd:
                    if getattr(sys, "frozen", False):
                        launch_cmd = f'"{sys.executable}"'
                    else:
                        pythonw = Path(sys.executable).with_name("pythonw.exe")
                        exe = str(pythonw if pythonw.exists() else sys.executable)
                        launch_cmd = f'"{exe}" "{APP_ROOT / "main.py"}"'
                winreg.SetValueEx(key, "LEO_AI_Agent", 0, winreg.REG_SZ, launch_cmd)
                return True, "Enabled Windows startup for LEO."
            else:
                try:
                    winreg.DeleteValue(key, "LEO_AI_Agent")
                except FileNotFoundError:
                    pass
                return True, "Disabled Windows startup for LEO."
    except Exception as exc:
        return False, f"Could not update Windows startup: {exc}"
