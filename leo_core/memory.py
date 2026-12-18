"""Persistent SQLite + FTS5 long-term memory, conversation log, and reminder scheduler."""

from __future__ import annotations

import datetime as dt
import sqlite3
import threading
import time
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Callable, Iterator

from .config import DB_PATH


def _now_iso() -> str:
    return dt.datetime.now().isoformat(timespec="seconds")


class MemoryStore:
    """Thread-safe SQLite store for LEO's long-term memories, chat history, and reminders."""

    def __init__(self, db_path: Path = DB_PATH) -> None:
        self.db_path = db_path
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._init_db()

    @contextmanager
    def _session(self) -> Iterator[sqlite3.Connection]:
        with self._lock:
            conn = sqlite3.connect(str(self.db_path), check_same_thread=False)
            conn.row_factory = sqlite3.Row
            conn.execute("PRAGMA journal_mode=WAL;")
            conn.execute("PRAGMA foreign_keys=ON;")
            try:
                yield conn
                conn.commit()
            except Exception:
                conn.rollback()
                raise
            finally:
                conn.close()

    def _init_db(self) -> None:
        with self._session() as conn:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS memories (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    category TEXT NOT NULL DEFAULT 'general',
                    fact TEXT NOT NULL,
                    importance INTEGER NOT NULL DEFAULT 3,
                    tags TEXT NOT NULL DEFAULT '',
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                );

                CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts5(
                    fact,
                    category,
                    tags,
                    content='memories',
                    content_rowid='id'
                );

                CREATE TRIGGER IF NOT EXISTS memories_ai AFTER INSERT ON memories BEGIN
                    INSERT INTO memories_fts(rowid, fact, category, tags)
                    VALUES (new.id, new.fact, new.category, new.tags);
                END;

                CREATE TRIGGER IF NOT EXISTS memories_ad AFTER DELETE ON memories BEGIN
                    INSERT INTO memories_fts(memories_fts, rowid, fact, category, tags)
                    VALUES('delete', old.id, old.fact, old.category, old.tags);
                END;

                CREATE TRIGGER IF NOT EXISTS memories_au AFTER UPDATE ON memories BEGIN
                    INSERT INTO memories_fts(memories_fts, rowid, fact, category, tags)
                    VALUES('delete', old.id, old.fact, old.category, old.tags);
                    INSERT INTO memories_fts(rowid, fact, category, tags)
                    VALUES (new.id, new.fact, new.category, new.tags);
                END;

                CREATE TABLE IF NOT EXISTS chat_history (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    role TEXT NOT NULL,
                    content TEXT NOT NULL,
                    tool_calls_json TEXT DEFAULT '',
                    created_at TEXT NOT NULL
                );

                CREATE TABLE IF NOT EXISTS reminders (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    notes TEXT NOT NULL DEFAULT '',
                    due_at TEXT NOT NULL,
                    recurrence TEXT NOT NULL DEFAULT 'none', -- none | daily | weekly
                    status TEXT NOT NULL DEFAULT 'pending',  -- pending | triggered | completed | cancelled
                    created_at TEXT NOT NULL,
                    triggered_at TEXT DEFAULT ''
                );
                """
            )

    # ------------------------------------------------------------------
    # Long-term memories
    # ------------------------------------------------------------------
    def remember(
        self,
        fact: str,
        category: str = "general",
        importance: int = 3,
        tags: str = "",
    ) -> dict[str, Any]:
        fact = fact.strip()
        if not fact:
            return {"status": "error", "message": "Empty memory cannot be saved."}
        now = _now_iso()
        importance = max(1, min(5, int(importance)))
        with self._session() as conn:
            # Avoid exact/near-duplicate facts
            existing = conn.execute(
                "SELECT id, fact FROM memories WHERE LOWER(fact) = LOWER(?)",
                (fact,),
            ).fetchone()
            if existing:
                conn.execute(
                    "UPDATE memories SET category=?, importance=?, tags=?, updated_at=? WHERE id=?",
                    (category, importance, tags, now, existing["id"]),
                )
                return {
                    "status": "updated",
                    "id": existing["id"],
                    "fact": fact,
                    "category": category,
                }
            cur = conn.execute(
                """
                INSERT INTO memories (category, fact, importance, tags, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                (category.strip() or "general", fact, importance, tags.strip(), now, now),
            )
            return {
                "status": "saved",
                "id": cur.lastrowid,
                "fact": fact,
                "category": category,
                "importance": importance,
            }

    def recall(self, query: str = "", limit: int = 12, category: str = "") -> list[dict[str, Any]]:
        limit = max(1, min(50, int(limit)))
        with self._session() as conn:
            if query.strip():
                # Sanitize FTS5 query tokens
                tokens = [
                    f'"{tok.replace(chr(34), "")}"'
                    for tok in query.strip().split()
                    if tok.strip()
                ]
                fts_expr = " OR ".join(tokens)
                try:
                    if category.strip():
                        rows = conn.execute(
                            """
                            SELECT m.* FROM memories m
                            JOIN memories_fts f ON m.id = f.rowid
                            WHERE memories_fts MATCH ? AND m.category = ?
                            ORDER BY m.importance DESC, m.updated_at DESC
                            LIMIT ?
                            """,
                            (fts_expr, category.strip(), limit),
                        ).fetchall()
                    else:
                        rows = conn.execute(
                            """
                            SELECT m.* FROM memories m
                            JOIN memories_fts f ON m.id = f.rowid
                            WHERE memories_fts MATCH ?
                            ORDER BY m.importance DESC, m.updated_at DESC
                            LIMIT ?
                            """,
                            (fts_expr, limit),
                        ).fetchall()
                    if rows:
                        return [dict(r) for r in rows]
                except sqlite3.OperationalError:
                    pass
                like_q = f"%{query.strip()}%"
                rows = conn.execute(
                    """
                    SELECT * FROM memories
                    WHERE (fact LIKE ? OR tags LIKE ? OR category LIKE ?)
                    ORDER BY importance DESC, updated_at DESC
                    LIMIT ?
                    """,
                    (like_q, like_q, like_q, limit),
                ).fetchall()
                return [dict(r) for r in rows]

            if category.strip():
                rows = conn.execute(
                    """
                    SELECT * FROM memories WHERE category = ?
                    ORDER BY importance DESC, updated_at DESC LIMIT ?
                    """,
                    (category.strip(), limit),
                ).fetchall()
            else:
                rows = conn.execute(
                    """
                    SELECT * FROM memories
                    ORDER BY importance DESC, updated_at DESC LIMIT ?
                    """,
                    (limit,),
                ).fetchall()
            return [dict(r) for r in rows]

    def delete_memory(self, memory_id: int) -> bool:
        with self._session() as conn:
            cur = conn.execute("DELETE FROM memories WHERE id = ?", (int(memory_id),))
            return cur.rowcount > 0

    def get_core_profile_context(self, limit: int = 20) -> str:
        """Build a concise memory summary injected into LEO's system prompt."""
        rows = self.recall(limit=limit)
        if not rows:
            return "No saved user memories yet."
        lines = [f"- [#{r['id']} | {r['category']} | p{r['importance']}] {r['fact']}" for r in rows]
        return "\n".join(lines)

    # ------------------------------------------------------------------
    # Chat history
    # ------------------------------------------------------------------
    def add_message(self, role: str, content: str, tool_calls_json: str = "") -> int:
        with self._session() as conn:
            cur = conn.execute(
                "INSERT INTO chat_history (role, content, tool_calls_json, created_at) VALUES (?, ?, ?, ?)",
                (role, content, tool_calls_json, _now_iso()),
            )
            return int(cur.lastrowid or 0)

    def get_recent_messages(self, limit: int = 24) -> list[dict[str, Any]]:
        with self._session() as conn:
            rows = conn.execute(
                "SELECT * FROM (SELECT * FROM chat_history ORDER BY id DESC LIMIT ?) ORDER BY id ASC",
                (limit,),
            ).fetchall()
            return [dict(r) for r in rows]

    def clear_chat_history(self) -> None:
        with self._session() as conn:
            conn.execute("DELETE FROM chat_history")

    # ------------------------------------------------------------------
    # Reminders
    # ------------------------------------------------------------------
    def add_reminder(
        self,
        title: str,
        due_at: str,
        notes: str = "",
        recurrence: str = "none",
    ) -> dict[str, Any]:
        """Add a reminder with ISO-8601 due_at string (YYYY-MM-DD HH:MM:SS or ISO)."""
        parsed_due = self._parse_due_at(due_at)
        recurrence = recurrence if recurrence in ("none", "daily", "weekly") else "none"
        with self._session() as conn:
            cur = conn.execute(
                """
                INSERT INTO reminders (title, notes, due_at, recurrence, status, created_at)
                VALUES (?, ?, ?, ?, 'pending', ?)
                """,
                (title.strip(), notes.strip(), parsed_due.isoformat(timespec="seconds"), recurrence, _now_iso()),
            )
            return {
                "status": "scheduled",
                "id": cur.lastrowid,
                "title": title.strip(),
                "due_at": parsed_due.isoformat(timespec="seconds"),
                "recurrence": recurrence,
            }

    @staticmethod
    def _parse_due_at(due_at: str) -> dt.datetime:
        txt = due_at.strip()
        # Handle ISO format or YYYY-MM-DD HH:MM(:SS)
        try:
            return dt.datetime.fromisoformat(txt.replace("Z", ""))
        except ValueError:
            pass
        for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%d/%m/%Y %H:%M"):
            try:
                return dt.datetime.strptime(txt, fmt)
            except ValueError:
                continue
        raise ValueError(
            f"Invalid date/time format '{due_at}'. Use ISO format like '2026-12-16T15:30:00'."
        )

    def list_reminders(self, include_completed: bool = False) -> list[dict[str, Any]]:
        with self._session() as conn:
            if include_completed:
                rows = conn.execute(
                    "SELECT * FROM reminders ORDER BY due_at ASC"
                ).fetchall()
            else:
                rows = conn.execute(
                    "SELECT * FROM reminders WHERE status IN ('pending', 'triggered') ORDER BY due_at ASC"
                ).fetchall()
            return [dict(r) for r in rows]

    def update_reminder_status(self, reminder_id: int, status: str) -> bool:
        if status not in ("pending", "triggered", "completed", "cancelled"):
            return False
        with self._session() as conn:
            cur = conn.execute(
                "UPDATE reminders SET status = ? WHERE id = ?",
                (status, int(reminder_id)),
            )
            return cur.rowcount > 0

    def delete_reminder(self, reminder_id: int) -> bool:
        with self._session() as conn:
            cur = conn.execute("DELETE FROM reminders WHERE id = ?", (int(reminder_id),))
            return cur.rowcount > 0

    def pop_due_reminders(self) -> list[dict[str, Any]]:
        """Return pending reminders whose due_at <= now, updating their status or rescheduling recurrence."""
        now = dt.datetime.now()
        due_list: list[dict[str, Any]] = []
        with self._session() as conn:
            rows = conn.execute(
                "SELECT * FROM reminders WHERE status = 'pending' ORDER BY due_at ASC"
            ).fetchall()
            for r in rows:
                try:
                    due_dt = dt.datetime.fromisoformat(r["due_at"])
                except ValueError:
                    continue
                if due_dt <= now:
                    item = dict(r)
                    due_list.append(item)
                    recurrence = r["recurrence"]
                    if recurrence == "daily":
                        next_due = due_dt + dt.timedelta(days=1)
                        while next_due <= now:
                            next_due += dt.timedelta(days=1)
                        conn.execute(
                            "UPDATE reminders SET due_at=?, triggered_at=? WHERE id=?",
                            (next_due.isoformat(timespec="seconds"), _now_iso(), r["id"]),
                        )
                    elif recurrence == "weekly":
                        next_due = due_dt + dt.timedelta(weeks=1)
                        while next_due <= now:
                            next_due += dt.timedelta(weeks=1)
                        conn.execute(
                            "UPDATE reminders SET due_at=?, triggered_at=? WHERE id=?",
                            (next_due.isoformat(timespec="seconds"), _now_iso(), r["id"]),
                        )
                    else:
                        conn.execute(
                            "UPDATE reminders SET status='triggered', triggered_at=? WHERE id=?",
                            (_now_iso(), r["id"]),
                        )
        return due_list


class ReminderDaemon:
    """Background daemon polling due reminders and invoking callback notifications."""

    def __init__(
        self,
        store: MemoryStore,
        on_due: Callable[[dict[str, Any]], None],
        interval_seconds: float = 10.0,
    ) -> None:
        self.store = store
        self.on_due = on_due
        self.interval_seconds = interval_seconds
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, daemon=True, name="LeoReminderDaemon")
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()

    def _run(self) -> None:
        while not self._stop.is_set():
            try:
                due_items = self.store.pop_due_reminders()
                for item in due_items:
                    self.on_due(item)
            except Exception:
                pass
            self._stop.wait(self.interval_seconds)
