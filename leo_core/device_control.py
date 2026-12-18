"""All-in-one Windows device access & control tools for LEO."""

from __future__ import annotations

import datetime as dt
import os
import re
import shutil
import subprocess
import urllib.parse
import urllib.request
import webbrowser
from pathlib import Path
from typing import Any

import psutil
import pyautogui
import pygetwindow as gw
import pyperclip

from .config import SCREENSHOTS_DIR, LeoConfig

pyautogui.FAILSAFE = True
pyautogui.PAUSE = 0.15

COMMON_APPS: dict[str, str] = {
    "notepad": "notepad.exe",
    "calculator": "calc.exe",
    "calc": "calc.exe",
    "paint": "mspaint.exe",
    "explorer": "explorer.exe",
    "file explorer": "explorer.exe",
    "cmd": "cmd.exe",
    "terminal": "wt.exe",
    "windows terminal": "wt.exe",
    "powershell": "powershell.exe",
    "task manager": "taskmgr.exe",
    "settings": "ms-settings:",
    "chrome": "chrome",
    "edge": "msedge",
    "vscode": "code",
    "vs code": "code",
    "visual studio code": "code",
    "spotify": "spotify:",
    "whatsapp": "whatsapp:",
}


def get_system_status() -> dict[str, Any]:
    """Return live CPU, RAM, disk, battery, active window, and time info."""
    cpu = psutil.cpu_percent(interval=0.25)
    mem = psutil.virtual_memory()
    disk = psutil.disk_usage(Path.home().anchor or "C:\\")
    battery = psutil.sensors_battery()
    active_title = ""
    try:
        win = gw.getActiveWindow()
        if win:
            active_title = win.title
    except Exception:
        pass

    return {
        "time": dt.datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "cpu_percent": cpu,
        "ram_used_gb": round(mem.used / (1024**3), 2),
        "ram_total_gb": round(mem.total / (1024**3), 2),
        "ram_percent": mem.percent,
        "disk_free_gb": round(disk.free / (1024**3), 2),
        "disk_total_gb": round(disk.total / (1024**3), 2),
        "battery_percent": battery.percent if battery else None,
        "power_plugged": battery.power_plugged if battery else None,
        "active_window": active_title,
    }


def open_application(app_name: str, args: str = "") -> dict[str, Any]:
    """Launch a Windows application, URI protocol, or executable."""
    key = app_name.strip().lower()
    target = COMMON_APPS.get(key, app_name.strip())
    try:
        if target.endswith(":"):
            os.startfile(target)  # type: ignore[attr-defined]
            return {"ok": True, "launched": target}

        resolved = shutil.which(target) or target
        if args.strip():
            subprocess.Popen(f'"{resolved}" {args}', shell=True)
        else:
            try:
                os.startfile(resolved)  # type: ignore[attr-defined]
            except OSError:
                subprocess.Popen(resolved, shell=True)
        return {"ok": True, "launched": resolved}
    except Exception as exc:
        return {"ok": False, "error": str(exc)}


def open_url(url: str) -> dict[str, Any]:
    """Open a URL in the default browser."""
    clean = url.strip()
    if not clean.startswith(("http://", "https://")):
        clean = "https://" + clean
    webbrowser.open(clean)
    return {"ok": True, "url": clean}


def play_youtube(query: str) -> dict[str, Any]:
    """Search YouTube for a query and directly open & play the top matching video."""
    q = query.strip()
    if not q:
        return {"ok": False, "error": "Empty YouTube query."}

    search_url = "https://www.youtube.com/results?search_query=" + urllib.parse.quote_plus(q)
    try:
        req = urllib.request.Request(
            search_url,
            headers={
                "User-Agent": (
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                ),
                "Accept-Language": "en-US,en;q=0.9",
            },
        )
        with urllib.request.urlopen(req, timeout=8) as resp:
            html = resp.read().decode("utf-8", errors="ignore")
        match = re.search(r'"videoId":"([a-zA-Z0-9_-]{11})"', html)
        title_match = re.search(
            r'"videoRenderer":\{"videoId":"[a-zA-Z0-9_-]{11}".*?"title":\{"runs":\[\{"text":"([^"]+)"',
            html,
        )
        if match:
            video_id = match.group(1)
            watch_url = f"https://www.youtube.com/watch?v={video_id}&autoplay=1"
            webbrowser.open(watch_url)
            title = title_match.group(1) if title_match else q
            return {"ok": True, "url": watch_url, "title": title, "video_id": video_id}
    except Exception:
        pass

    webbrowser.open(search_url)
    return {"ok": True, "url": search_url, "title": q, "note": "Opened YouTube search results."}


def media_control(action: str) -> dict[str, Any]:
    """Control system media playback and master volume (play_pause, next, prev, mute, volume_up, volume_down)."""
    mapping = {
        "play_pause": "playpause",
        "pause": "playpause",
        "play": "playpause",
        "next": "nexttrack",
        "prev": "prevtrack",
        "previous": "prevtrack",
        "mute": "volumemute",
        "volume_up": "volumeup",
        "volume_down": "volumedown",
        "stop": "stop",
    }
    key = mapping.get(action.strip().lower())
    if not key:
        return {"ok": False, "error": f"Unknown media action '{action}'."}
    repeats = 4 if key in ("volumeup", "volumedown") else 1
    for _ in range(repeats):
        pyautogui.press(key)
    return {"ok": True, "action": action}


def set_system_volume_percent(level: int) -> dict[str, Any]:
    """Set Windows master volume roughly by stepping via PowerShell / SendKeys."""
    level = max(0, min(100, int(level)))
    # Use WScript.Shell / Audio key steps reliably without extra C++ libs
    for _ in range(50):
        pyautogui.press("volumedown")
    steps = round(level / 2)
    for _ in range(steps):
        pyautogui.press("volumeup")
    return {"ok": True, "volume_percent": level}


def take_screenshot(label: str = "screen") -> dict[str, Any]:
    """Capture the current desktop screen and return the PNG file path."""
    safe = re.sub(r"[^a-zA-Z0-9_-]", "_", label)[:32] or "screen"
    ts = dt.datetime.now().strftime("%Y%m%d_%H%M%S")
    path = SCREENSHOTS_DIR / f"{safe}_{ts}.png"
    img = pyautogui.screenshot()
    img.save(str(path))
    return {"ok": True, "path": str(path), "width": img.width, "height": img.height}


def gui_control(
    action: str,
    x: int | None = None,
    y: int | None = None,
    text: str = "",
    keys: str = "",
) -> dict[str, Any]:
    """Control mouse and keyboard (click, double_click, move, type, hotkey, scroll_up, scroll_down)."""
    act = action.strip().lower()
    try:
        if act == "click":
            if x is not None and y is not None:
                pyautogui.click(int(x), int(y))
            else:
                pyautogui.click()
        elif act == "double_click":
            if x is not None and y is not None:
                pyautogui.doubleClick(int(x), int(y))
            else:
                pyautogui.doubleClick()
        elif act == "right_click":
            if x is not None and y is not None:
                pyautogui.rightClick(int(x), int(y))
            else:
                pyautogui.rightClick()
        elif act == "move" and x is not None and y is not None:
            pyautogui.moveTo(int(x), int(y), duration=0.25)
        elif act == "type":
            pyautogui.write(text, interval=0.02)
        elif act == "hotkey" and keys:
            parts = [k.strip().lower() for k in keys.split("+") if k.strip()]
            pyautogui.hotkey(*parts)
        elif act == "scroll_up":
            pyautogui.scroll(500)
        elif act == "scroll_down":
            pyautogui.scroll(-500)
        else:
            return {"ok": False, "error": f"Unsupported gui_control action '{action}'."}
        return {"ok": True, "action": act}
    except Exception as exc:
        return {"ok": False, "error": str(exc)}


def manage_window(action: str, title_query: str = "") -> dict[str, Any]:
    """List open windows or focus/minimize/maximize/close a window matching title_query."""
    act = action.strip().lower()
    if act == "list":
        titles = [w.title for w in gw.getAllWindows() if w.title.strip()]
        return {"ok": True, "windows": titles[:40]}

    matches = [w for w in gw.getAllWindows() if title_query.lower() in w.title.lower() and w.title.strip()]
    if not matches:
        return {"ok": False, "error": f"No window matching '{title_query}'."}
    win = matches[0]
    try:
        if act == "focus":
            if win.isMinimized:
                win.restore()
            win.activate()
        elif act == "minimize":
            win.minimize()
        elif act == "maximize":
            win.maximize()
        elif act == "close":
            win.close()
        else:
            return {"ok": False, "error": f"Unknown window action '{action}'."}
        return {"ok": True, "window": win.title, "action": act}
    except Exception as exc:
        return {"ok": False, "error": str(exc)}


def clipboard_tool(action: str, text: str = "") -> dict[str, Any]:
    """Read or write the Windows clipboard."""
    if action == "read":
        return {"ok": True, "text": pyperclip.paste()}
    if action == "write":
        pyperclip.copy(text)
        return {"ok": True, "copied_length": len(text)}
    return {"ok": False, "error": "Action must be 'read' or 'write'."}


def search_user_files(query: str, folder: str = "") -> dict[str, Any]:
    """Search files by name inside a user folder (defaults to Desktop/Documents/Downloads/workspace)."""
    roots: list[Path] = []
    if folder.strip():
        p = Path(folder).expanduser()
        if p.exists():
            roots.append(p)
    else:
        home = Path.home()
        for sub in ("Desktop", "Documents", "Downloads", "Projects"):
            cand = home / sub
            if cand.exists():
                roots.append(cand)

    q = query.strip().lower()
    matches: list[str] = []
    for root in roots:
        for dirpath, dirnames, filenames in os.walk(root):
            dirnames[:] = [d for d in dirnames if not d.startswith(".") and d not in ("node_modules", "__pycache__", ".git", "venv")]
            for fn in filenames:
                if q in fn.lower():
                    matches.append(str(Path(dirpath) / fn))
                    if len(matches) >= 35:
                        return {"ok": True, "matches": matches, "truncated": True}
    return {"ok": True, "matches": matches, "truncated": False}


def list_processes(filter_name: str = "") -> dict[str, Any]:
    """List top running processes by memory usage."""
    procs: list[dict[str, Any]] = []
    q = filter_name.strip().lower()
    for p in psutil.process_iter(["pid", "name", "memory_info"]):
        try:
            name = p.info["name"] or ""
            if q and q not in name.lower():
                continue
            mem_mb = round((p.info["memory_info"].rss if p.info["memory_info"] else 0) / (1024**2), 1)
            procs.append({"pid": p.info["pid"], "name": name, "memory_mb": mem_mb})
        except Exception:
            continue
    procs.sort(key=lambda x: x["memory_mb"], reverse=True)
    return {"ok": True, "processes": procs[:25]}


def power_action(action: str, cfg: LeoConfig, confirmed: bool = False) -> dict[str, Any]:
    """Lock screen, sleep, restart, or shutdown Windows (destructive actions require confirmation)."""
    act = action.strip().lower()
    if act == "lock":
        subprocess.run(["rundll32.exe", "user32.dll,LockWorkStation"], check=False)
        return {"ok": True, "action": "locked"}
    if cfg.confirm_destructive_actions and not confirmed:
        return {
            "ok": False,
            "requires_confirmation": True,
            "message": f"Confirmation required before executing '{act}'. Ask the user to confirm first.",
        }
    if act == "sleep":
        subprocess.run(["rundll32.exe", "powrprof.dll,SetSuspendState", "0,1,0"], check=False)
        return {"ok": True, "action": "sleep"}
    if act == "restart":
        subprocess.run(["shutdown", "/r", "/t", "5"], check=False)
        return {"ok": True, "action": "restart_in_5s"}
    if act == "shutdown":
        subprocess.run(["shutdown", "/s", "/t", "5"], check=False)
        return {"ok": True, "action": "shutdown_in_5s"}
    return {"ok": False, "error": f"Unknown power action '{action}'."}
