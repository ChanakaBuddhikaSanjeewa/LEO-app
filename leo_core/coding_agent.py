"""Expert coding & workspace engineering tools for LEO."""

from __future__ import annotations

import os
import re
import subprocess
from pathlib import Path
from typing import Any

from .config import LeoConfig

SKIP_DIRS = {
    ".git",
    "node_modules",
    "__pycache__",
    ".venv",
    "venv",
    "dist",
    "build",
    ".next",
    ".idea",
    ".vscode",
}


def _resolve_path(path_str: str, cfg: LeoConfig) -> Path:
    p = Path(path_str).expanduser()
    if not p.is_absolute():
        p = Path(cfg.workspace_dir).expanduser() / p
    return p.resolve()


def list_workspace_tree(folder: str = "", max_depth: int = 3, cfg: LeoConfig | None = None) -> dict[str, Any]:
    """Return a clean tree of files and directories inside the target workspace."""
    base = Path(folder).expanduser().resolve() if folder.strip() else Path(cfg.workspace_dir if cfg else Path.home()).resolve()
    if not base.exists():
        return {"ok": False, "error": f"Path does not exist: {base}"}

    lines: list[str] = [str(base)]
    max_depth = max(1, min(5, int(max_depth)))

    def walk(cur: Path, depth: int, prefix: str) -> None:
        if depth > max_depth or len(lines) > 220:
            return
        try:
            entries = sorted(cur.iterdir(), key=lambda e: (not e.is_dir(), e.name.lower()))
        except PermissionError:
            return
        filtered = [e for e in entries if e.name not in SKIP_DIRS]
        for idx, entry in enumerate(filtered):
            if len(lines) > 220:
                lines.append(f"{prefix}... (truncated)")
                return
            is_last = idx == len(filtered) - 1
            branch = "└── " if is_last else "├── "
            label = f"{entry.name}/" if entry.is_dir() else entry.name
            lines.append(f"{prefix}{branch}{label}")
            if entry.is_dir():
                ext = "    " if is_last else "│   "
                walk(entry, depth + 1, prefix + ext)

    walk(base, 1, "")
    return {"ok": True, "root": str(base), "tree": "\n".join(lines)}


def read_code_file(path: str, start_line: int = 1, end_line: int = 250, cfg: LeoConfig | None = None) -> dict[str, Any]:
    """Read a source/text file with 1-indexed line numbers."""
    target = _resolve_path(path, cfg or LeoConfig())
    if not target.exists() or not target.is_file():
        return {"ok": False, "error": f"File not found: {target}"}
    try:
        text = target.read_text(encoding="utf-8", errors="replace")
    except Exception as exc:
        return {"ok": False, "error": str(exc)}

    lines = text.splitlines()
    start = max(1, int(start_line))
    end = min(len(lines), max(start, int(end_line)))
    numbered = [f"{idx:4d} | {lines[idx - 1]}" for idx in range(start, end + 1)]
    return {
        "ok": True,
        "path": str(target),
        "total_lines": len(lines),
        "range": f"{start}-{end}",
        "content": "\n".join(numbered),
    }


def write_code_file(path: str, content: str, cfg: LeoConfig | None = None) -> dict[str, Any]:
    """Create or overwrite a code/text file cleanly."""
    target = _resolve_path(path, cfg or LeoConfig())
    try:
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
        return {"ok": True, "path": str(target), "bytes": len(content.encode("utf-8"))}
    except Exception as exc:
        return {"ok": False, "error": str(exc)}


def edit_code_file(path: str, old_text: str, new_text: str, cfg: LeoConfig | None = None) -> dict[str, Any]:
    """Replace an exact snippet inside a code file."""
    target = _resolve_path(path, cfg or LeoConfig())
    if not target.exists():
        return {"ok": False, "error": f"File not found: {target}"}
    try:
        src = target.read_text(encoding="utf-8")
        count = src.count(old_text)
        if count == 0:
            return {"ok": False, "error": "Target snippet not found in file."}
        if count > 1:
            return {"ok": False, "error": f"Target snippet matched {count} times; provide more surrounding lines."}
        updated = src.replace(old_text, new_text, 1)
        target.write_text(updated, encoding="utf-8")
        return {"ok": True, "path": str(target), "replaced": True}
    except Exception as exc:
        return {"ok": False, "error": str(exc)}


def search_code(pattern: str, folder: str = "", file_glob: str = "", cfg: LeoConfig | None = None) -> dict[str, Any]:
    """Search for a text or regex pattern across code files in a folder."""
    base = Path(folder).expanduser().resolve() if folder.strip() else Path(cfg.workspace_dir if cfg else Path.home()).resolve()
    if not base.exists():
        return {"ok": False, "error": f"Folder not found: {base}"}

    try:
        regex = re.compile(pattern, re.IGNORECASE)
    except re.error:
        regex = re.compile(re.escape(pattern), re.IGNORECASE)

    results: list[dict[str, Any]] = []
    for dirpath, dirnames, filenames in os.walk(base):
        dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
        for fn in filenames:
            if file_glob and not Path(fn).match(file_glob):
                continue
            fp = Path(dirpath) / fn
            if fp.stat().st_size > 1_000_000:
                continue
            try:
                content = fp.read_text(encoding="utf-8", errors="ignore")
            except Exception:
                continue
            for idx, line in enumerate(content.splitlines(), 1):
                if regex.search(line):
                    results.append({"file": str(fp), "line": idx, "text": line.strip()[:180]})
                    if len(results) >= 45:
                        return {"ok": True, "matches": results, "truncated": True}
    return {"ok": True, "matches": results, "truncated": False}


def run_terminal_command(
    command: str,
    cwd: str = "",
    timeout_seconds: int = 30,
    cfg: LeoConfig | None = None,
) -> dict[str, Any]:
    """Execute a PowerShell command in the workspace and return stdout/stderr/exit_code."""
    work_dir = Path(cwd).expanduser().resolve() if cwd.strip() else Path(cfg.workspace_dir if cfg else Path.home()).resolve()
    if not work_dir.exists():
        work_dir = Path.home()
    timeout_seconds = max(5, min(120, int(timeout_seconds)))
    try:
        proc = subprocess.run(
            ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", command],
            cwd=str(work_dir),
            capture_output=True,
            text=True,
            timeout=timeout_seconds,
            encoding="utf-8",
            errors="replace",
        )
        stdout = (proc.stdout or "").strip()
        stderr = (proc.stderr or "").strip()
        if len(stdout) > 6000:
            stdout = stdout[:6000] + "\n... [stdout truncated]"
        if len(stderr) > 3000:
            stderr = stderr[:3000] + "\n... [stderr truncated]"
        return {
            "ok": proc.returncode == 0,
            "exit_code": proc.returncode,
            "cwd": str(work_dir),
            "stdout": stdout,
            "stderr": stderr,
        }
    except subprocess.TimeoutExpired:
        return {"ok": False, "error": f"Command timed out after {timeout_seconds}s."}
    except Exception as exc:
        return {"ok": False, "error": str(exc)}
