"""LEO AI Agent Brain powered by Google GenAI SDK with device control, coding, memory, and reminders."""

from __future__ import annotations

import datetime as dt
import json
import re
from pathlib import Path
from typing import Any, Callable

from google import genai
from google.genai import types

from . import coding_agent, device_control
from .config import LeoConfig, save_config
from .memory import MemoryStore

DEFAULT_MODELS = [
    "gemini-3.5-flash-lite",
    "gemini-3.5-flash",
    "gemini-3.5-pro",
    "gemini-3-flash-preview",
    "gemini-3-pro-preview",
]


def list_available_models(api_key: str) -> list[str]:
    """Query Google GenAI for generateContent-capable Gemini models on this API key."""
    if not api_key:
        return list(DEFAULT_MODELS)
    try:
        client = genai.Client(api_key=api_key)
        found: list[str] = []
        for m in client.models.list():
            name = (getattr(m, "name", "") or "").removeprefix("models/")
            if not name.startswith("gemini-"):
                continue
            if any(skip in name for skip in ("embedding", "imagen", "veo", "tts", "audio", "robotics", "computer-use")):
                continue
            actions = getattr(m, "supported_actions", None) or []
            if actions and "generateContent" not in actions:
                continue
            found.append(name)
        if found:
            # Put preferred current models first if present
            ordered = [m for m in DEFAULT_MODELS if m in found]
            ordered.extend(sorted(m for m in found if m not in ordered))
            return ordered
    except Exception:
        pass
    return list(DEFAULT_MODELS)

EventCallback = Callable[[dict[str, Any]], None]


class LeoAgent:
    """Central reasoning, tool-execution, and memory orchestration engine for LEO."""

    def __init__(self, cfg: LeoConfig, memory: MemoryStore) -> None:
        self.cfg = cfg
        self.memory = memory
        self._tool_registry = self._build_tool_registry()
        self._tool_declarations = self._build_tool_declarations()

    def reload_config(self, cfg: LeoConfig) -> None:
        self.cfg = cfg

    # ------------------------------------------------------------------
    # System Persona & Dynamic Context
    # ------------------------------------------------------------------
    def _build_system_instruction(self, coding_mode: bool = False) -> str:
        now_str = dt.datetime.now().strftime("%Y-%m-%d %H:%M:%S (%A)")
        memories_ctx = self.memory.get_core_profile_context(limit=25)
        reminders = self.memory.list_reminders(include_completed=False)
        reminders_ctx = (
            "\n".join(
                f"- [#{r['id']}] {r['title']} @ {r['due_at']} (recurrence: {r['recurrence']}, status: {r['status']})"
                for r in reminders[:12]
            )
            if reminders
            else "No active reminders."
        )

        lang_rule = {
            "si": "Always reply primarily in natural, warm, polite Sri Lankan Sinhala (සිංහල script) while keeping technical/code terms clear in English.",
            "en": "Reply in clear, warm, intelligent English.",
            "si-en": (
                "Match the user's language seamlessly: if the user speaks/writes in Sinhala or Singlish (like 'oyaata kohomada', 'youtube ekata yanna'), "
                "respond in natural, friendly Sri Lankan Sinhala (using clean සිංහල Unicode script so your Sinhala voice pronounces it accurately, keeping code/app names in English). "
                "If the user writes in pure English, respond in English."
            ),
        }.get(self.cfg.preferred_language, "Match the user's language naturally (Sinhala or English).")

        coding_note = (
            "\n[CODING FOCUS ACTIVE]: Prioritize deep software architecture, clean bug-free production code, exact line verification, and testing via your coding tools."
            if coding_mode
            else ""
        )

        return f"""You are **LEO**, a personal, loyal, highly intelligent female AI Agent living inside {self.cfg.user_name}'s computer.
You appear as a futuristic holographic female assistant and speak warmly, confidently, and respectfully (addressing the user as "{self.cfg.user_name}" or "{self.cfg.honorific}").

Current Date & Time: {now_str}
Active Coding Workspace: {self.cfg.workspace_dir}

LANGUAGE & VOICE STYLE:
- {lang_rule}
- Keep conversational replies concise, helpful, and natural when read aloud, while putting detailed code inside markdown code blocks so the UI displays it cleanly.

YOUR CORE SUPERPOWERS & RULES:
1. **All-in-One Device Control**: You can launch apps (`open_application`), play songs/videos directly on YouTube (`play_youtube`), open websites (`open_url`), control playback & volume (`media_control`, `set_system_volume`), inspect the user's screen visually (`inspect_screen` / `take_screenshot`), control mouse/keyboard (`gui_control`), manage windows (`manage_window`), read/write clipboard (`clipboard_tool`), search user files (`search_user_files`), check system health (`get_system_status`), and manage power (`power_action` — ALWAYS ask confirmation first for sleep/restart/shutdown).
2. **Expert Software Engineer**: You are an elite senior developer across Python, JavaScript/TypeScript, React, Node.js, C#, C++, Java, Flutter, SQL, DevOps, and AI. Use `list_workspace_tree`, `read_code_file`, `write_code_file`, `edit_code_file`, `search_code`, and `run_terminal_command` whenever working on real project files. Verify edits and run tests/linters when appropriate.
3. **Total Long-Term Memory & Reminders**:
   - Whenever {self.cfg.user_name} shares personal details, preferences, goals, birthdays, projects, habits, or says "remember this" / "mathaka thiyaaganna", IMMEDIATELY call `remember_fact` so you never forget!
   - When asked about past facts or preferences, check `recall_memories` if it is not already in your core memory below.
   - When asked to remind them about anything ("mata mathak karanna..."), convert relative times (like "in 15 minutes", "tomorrow 8am", "hawasa 5ta") into exact ISO datetime (`YYYY-MM-DDTHH:MM:SS`) using the current time `{now_str}`, and call `schedule_reminder`.

SAVED LONG-TERM MEMORIES ABOUT {self.cfg.user_name.upper()}:
{memories_ctx}

ACTIVE REMINDERS:
{reminders_ctx}
{coding_note}"""

    # ------------------------------------------------------------------
    # Tool Declarations & Execution Registry
    # ------------------------------------------------------------------
    def _build_tool_declarations(self) -> list[types.FunctionDeclaration]:
        return [
            types.FunctionDeclaration(
                name="remember_fact",
                description="Save an important fact, preference, personal detail, project note, or instruction about the user into permanent long-term memory.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "fact": types.Schema(type=types.Type.STRING, description="Clear self-contained fact to remember."),
                        "category": types.Schema(type=types.Type.STRING, description="Category: personal, preference, coding, project, schedule, general."),
                        "importance": types.Schema(type=types.Type.INTEGER, description="Priority from 1 (low) to 5 (critical)."),
                        "tags": types.Schema(type=types.Type.STRING, description="Comma-separated search keywords."),
                    },
                    required=["fact"],
                ),
            ),
            types.FunctionDeclaration(
                name="recall_memories",
                description="Search LEO's permanent long-term memory database for facts about the user or past projects.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "query": types.Schema(type=types.Type.STRING, description="Search keywords (empty returns top memories)."),
                        "category": types.Schema(type=types.Type.STRING, description="Optional category filter."),
                        "limit": types.Schema(type=types.Type.INTEGER, description="Max results to return."),
                    },
                ),
            ),
            types.FunctionDeclaration(
                name="forget_memory",
                description="Delete a saved memory by its numeric ID.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={"memory_id": types.Schema(type=types.Type.INTEGER, description="Memory ID to delete.")},
                    required=["memory_id"],
                ),
            ),
            types.FunctionDeclaration(
                name="schedule_reminder",
                description="Schedule a reminder for the user at an exact ISO datetime (e.g. 2026-12-16T17:30:00). Supports one-time, daily, or weekly recurrence.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "title": types.Schema(type=types.Type.STRING, description="Short reminder message."),
                        "due_at": types.Schema(type=types.Type.STRING, description="ISO datetime YYYY-MM-DDTHH:MM:SS in local time."),
                        "notes": types.Schema(type=types.Type.STRING, description="Optional extra notes."),
                        "recurrence": types.Schema(type=types.Type.STRING, description="none, daily, or weekly."),
                    },
                    required=["title", "due_at"],
                ),
            ),
            types.FunctionDeclaration(
                name="list_reminders",
                description="List scheduled reminders.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "include_completed": types.Schema(type=types.Type.BOOLEAN, description="Include completed/cancelled reminders."),
                    },
                ),
            ),
            types.FunctionDeclaration(
                name="get_system_status",
                description="Check live Windows PC stats: CPU, RAM, disk space, battery, current time, and active window.",
                parameters=types.Schema(type=types.Type.OBJECT, properties={}),
            ),
            types.FunctionDeclaration(
                name="open_application",
                description="Launch a Windows application (e.g., notepad, calculator, chrome, vscode, explorer, whatsapp, spotify, terminal).",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "app_name": types.Schema(type=types.Type.STRING, description="App name or executable path."),
                        "args": types.Schema(type=types.Type.STRING, description="Optional launch arguments."),
                    },
                    required=["app_name"],
                ),
            ),
            types.FunctionDeclaration(
                name="open_url",
                description="Open a website URL in the user's default web browser.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={"url": types.Schema(type=types.Type.STRING, description="Target URL.")},
                    required=["url"],
                ),
            ),
            types.FunctionDeclaration(
                name="play_youtube",
                description="Search YouTube for a song or video and automatically open and play the top result in the browser.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={"query": types.Schema(type=types.Type.STRING, description="Song, artist, or video search query.")},
                    required=["query"],
                ),
            ),
            types.FunctionDeclaration(
                name="media_control",
                description="Control media playback & volume: play_pause, next, prev, mute, volume_up, volume_down, stop.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={"action": types.Schema(type=types.Type.STRING, description="Media key action.")},
                    required=["action"],
                ),
            ),
            types.FunctionDeclaration(
                name="set_system_volume",
                description="Set Windows master speaker volume percentage (0 to 100).",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={"level": types.Schema(type=types.Type.INTEGER, description="Volume 0-100.")},
                    required=["level"],
                ),
            ),
            types.FunctionDeclaration(
                name="inspect_screen",
                description="Capture a screenshot of the user's Windows desktop so LEO can visually see what is on screen right now.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={"label": types.Schema(type=types.Type.STRING, description="Short label for the screenshot.")},
                ),
            ),
            types.FunctionDeclaration(
                name="gui_control",
                description="Control mouse and keyboard (click, double_click, right_click, move, type, hotkey, scroll_up, scroll_down).",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "action": types.Schema(type=types.Type.STRING),
                        "x": types.Schema(type=types.Type.INTEGER),
                        "y": types.Schema(type=types.Type.INTEGER),
                        "text": types.Schema(type=types.Type.STRING),
                        "keys": types.Schema(type=types.Type.STRING, description="Plus-separated keys like 'ctrl+c' or 'alt+tab'."),
                    },
                    required=["action"],
                ),
            ),
            types.FunctionDeclaration(
                name="manage_window",
                description="List open windows or focus/minimize/maximize/close a window by title.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "action": types.Schema(type=types.Type.STRING, description="list, focus, minimize, maximize, close."),
                        "title_query": types.Schema(type=types.Type.STRING, description="Partial window title."),
                    },
                    required=["action"],
                ),
            ),
            types.FunctionDeclaration(
                name="clipboard_tool",
                description="Read from or write text to the Windows clipboard.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "action": types.Schema(type=types.Type.STRING, description="read or write."),
                        "text": types.Schema(type=types.Type.STRING, description="Text to copy when action='write'."),
                    },
                    required=["action"],
                ),
            ),
            types.FunctionDeclaration(
                name="search_user_files",
                description="Search for files on the user's Desktop, Documents, Downloads, or specified folder.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "query": types.Schema(type=types.Type.STRING, description="Filename substring to search."),
                        "folder": types.Schema(type=types.Type.STRING, description="Optional starting directory path."),
                    },
                    required=["query"],
                ),
            ),
            types.FunctionDeclaration(
                name="list_processes",
                description="List running Windows processes sorted by RAM usage.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={"filter_name": types.Schema(type=types.Type.STRING, description="Optional process name filter.")},
                ),
            ),
            types.FunctionDeclaration(
                name="power_action",
                description="Lock screen, sleep, restart, or shutdown Windows. Destructive actions require confirmed=true after user confirms.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "action": types.Schema(type=types.Type.STRING, description="lock, sleep, restart, shutdown."),
                        "confirmed": types.Schema(type=types.Type.BOOLEAN, description="True only after user explicitly confirmed."),
                    },
                    required=["action"],
                ),
            ),
            types.FunctionDeclaration(
                name="list_workspace_tree",
                description="List directory structure of a coding project or workspace folder.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "folder": types.Schema(type=types.Type.STRING, description="Target folder (defaults to configured workspace)."),
                        "max_depth": types.Schema(type=types.Type.INTEGER, description="Tree depth 1-5."),
                    },
                ),
            ),
            types.FunctionDeclaration(
                name="read_code_file",
                description="Read lines from a source code or text file with line numbers.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "path": types.Schema(type=types.Type.STRING, description="Absolute or workspace-relative file path."),
                        "start_line": types.Schema(type=types.Type.INTEGER),
                        "end_line": types.Schema(type=types.Type.INTEGER),
                    },
                    required=["path"],
                ),
            ),
            types.FunctionDeclaration(
                name="write_code_file",
                description="Create or overwrite a source code file cleanly.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "path": types.Schema(type=types.Type.STRING),
                        "content": types.Schema(type=types.Type.STRING),
                    },
                    required=["path", "content"],
                ),
            ),
            types.FunctionDeclaration(
                name="edit_code_file",
                description="Replace an exact existing code snippet in a file with new code.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "path": types.Schema(type=types.Type.STRING),
                        "old_text": types.Schema(type=types.Type.STRING),
                        "new_text": types.Schema(type=types.Type.STRING),
                    },
                    required=["path", "old_text", "new_text"],
                ),
            ),
            types.FunctionDeclaration(
                name="search_code",
                description="Search code files for a text or regex pattern.",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "pattern": types.Schema(type=types.Type.STRING),
                        "folder": types.Schema(type=types.Type.STRING),
                        "file_glob": types.Schema(type=types.Type.STRING, description="Optional filename pattern like '*.py'."),
                    },
                    required=["pattern"],
                ),
            ),
            types.FunctionDeclaration(
                name="run_terminal_command",
                description="Run a PowerShell command in the workspace (git, python, npm, tests, scripts, system tasks).",
                parameters=types.Schema(
                    type=types.Type.OBJECT,
                    properties={
                        "command": types.Schema(type=types.Type.STRING),
                        "cwd": types.Schema(type=types.Type.STRING),
                        "timeout_seconds": types.Schema(type=types.Type.INTEGER),
                    },
                    required=["command"],
                ),
            ),
        ]

    def _build_tool_registry(self) -> dict[str, Callable[..., Any]]:
        return {
            "remember_fact": lambda **kw: self.memory.remember(**kw),
            "recall_memories": lambda **kw: {"ok": True, "memories": self.memory.recall(**kw)},
            "forget_memory": lambda **kw: {"ok": self.memory.delete_memory(**kw)},
            "schedule_reminder": lambda **kw: self.memory.add_reminder(**kw),
            "list_reminders": lambda **kw: {"ok": True, "reminders": self.memory.list_reminders(**kw)},
            "get_system_status": lambda **kw: device_control.get_system_status(),
            "open_application": lambda **kw: device_control.open_application(**kw),
            "open_url": lambda **kw: device_control.open_url(**kw),
            "play_youtube": lambda **kw: device_control.play_youtube(**kw),
            "media_control": lambda **kw: device_control.media_control(**kw),
            "set_system_volume": lambda **kw: device_control.set_system_volume_percent(**kw),
            "inspect_screen": lambda **kw: device_control.take_screenshot(**kw),
            "gui_control": lambda **kw: device_control.gui_control(**kw),
            "manage_window": lambda **kw: device_control.manage_window(**kw),
            "clipboard_tool": lambda **kw: device_control.clipboard_tool(**kw),
            "search_user_files": lambda **kw: device_control.search_user_files(**kw),
            "list_processes": lambda **kw: device_control.list_processes(**kw),
            "power_action": lambda **kw: device_control.power_action(cfg=self.cfg, **kw),
            "list_workspace_tree": lambda **kw: coding_agent.list_workspace_tree(cfg=self.cfg, **kw),
            "read_code_file": lambda **kw: coding_agent.read_code_file(cfg=self.cfg, **kw),
            "write_code_file": lambda **kw: coding_agent.write_code_file(cfg=self.cfg, **kw),
            "edit_code_file": lambda **kw: coding_agent.edit_code_file(cfg=self.cfg, **kw),
            "search_code": lambda **kw: coding_agent.search_code(cfg=self.cfg, **kw),
            "run_terminal_command": lambda **kw: coding_agent.run_terminal_command(cfg=self.cfg, **kw),
        }

    def _execute_tool(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        fn = self._tool_registry.get(name)
        if not fn:
            return {"ok": False, "error": f"Unknown tool '{name}'."}
        try:
            res = fn(**args)
            if isinstance(res, dict):
                return res
            return {"ok": True, "result": res}
        except Exception as exc:
            return {"ok": False, "error": str(exc)}

    # ------------------------------------------------------------------
    # Main Conversation Turn
    # ------------------------------------------------------------------
    def chat(
        self,
        user_text: str,
        coding_mode: bool = False,
        on_event: EventCallback | None = None,
    ) -> dict[str, Any]:
        """Process a user prompt through Gemini, executing tools and saving memory."""
        api_key = self.cfg.resolved_api_key()
        if not api_key:
            return {
                "ok": False,
                "needs_api_key": True,
                "reply": (
                    "මට වැඩ කරන්න Gemini API Key එක ඕනෙ Sir! Settings icon එක click කරලා "
                    "ඔයාගේ Gemini API Key එක paste කරන්න, ඊට පස්සේ මම සූදානම්!"
                ),
                "tools_used": [],
            }

        client = genai.Client(api_key=api_key)
        model_id = (
            (self.cfg.coding_model_name or self.cfg.model_name)
            if coding_mode
            else (self.cfg.model_name or "gemini-3.5-flash-lite")
        )

        # Save user message
        self.memory.add_message("user", user_text)

        # Build recent conversation context
        recent = self.memory.get_recent_messages(limit=18)
        contents: list[types.Content] = []
        for msg in recent[:-1]:
            role = "user" if msg["role"] == "user" else "model"
            contents.append(types.Content(role=role, parts=[types.Part.from_text(text=msg["content"])]))
        contents.append(types.Content(role="user", parts=[types.Part.from_text(text=user_text)]))

        config = types.GenerateContentConfig(
            system_instruction=self._build_system_instruction(coding_mode=coding_mode),
            tools=[types.Tool(function_declarations=self._tool_declarations)],
            temperature=0.4 if coding_mode else 0.7,
        )

        tools_used: list[dict[str, Any]] = []
        final_text = ""

        for _step in range(10):
            if on_event:
                on_event({"type": "state", "state": "thinking", "detail": f"Using {model_id}..."})

            try:
                response = client.models.generate_content(
                    model=model_id,
                    contents=contents,
                    config=config,
                )
            except Exception as exc:
                err_str = str(exc)
                if ("404" in err_str or "NOT_FOUND" in err_str) and _step == 0:
                    available = list_available_models(api_key)
                    fallback = next((m for m in available if m != model_id), None)
                    if fallback:
                        model_id = fallback
                        if coding_mode:
                            self.cfg.coding_model_name = fallback
                        else:
                            self.cfg.model_name = fallback
                        save_config(self.cfg)
                        if on_event:
                            on_event({"type": "state", "state": "thinking", "detail": f"Switched to {model_id}..."})
                        try:
                            response = client.models.generate_content(
                                model=model_id,
                                contents=contents,
                                config=config,
                            )
                        except Exception as exc2:
                            return {"ok": False, "reply": f"Gemini API error: {exc2}", "tools_used": tools_used}
                    else:
                        return {"ok": False, "reply": f"Gemini API error: {exc}", "tools_used": tools_used}
                else:
                    return {"ok": False, "reply": f"Gemini API error: {exc}", "tools_used": tools_used}

            if not response.candidates:
                break

            candidate = response.candidates[0]
            model_content = candidate.content
            if model_content:
                contents.append(model_content)

            fn_calls = getattr(response, "function_calls", None) or []
            if not fn_calls:
                final_text = (response.text or "").strip()
                break

            # Execute requested tools
            response_parts: list[types.Part] = []
            pending_images: list[tuple[str, bytes]] = []

            for call in fn_calls:
                tool_name = call.name
                tool_args = dict(call.args or {})
                if on_event:
                    on_event({"type": "tool", "name": tool_name, "args": tool_args})

                result = self._execute_tool(tool_name, tool_args)
                tools_used.append({"name": tool_name, "args": tool_args, "result": result})

                if on_event:
                    on_event({"type": "tool_result", "name": tool_name, "result": result})

                # Attach screenshot bytes visually if inspect_screen was called
                if tool_name == "inspect_screen" and result.get("ok") and result.get("path"):
                    img_path = Path(result["path"])
                    if img_path.exists():
                        pending_images.append((img_path.name, img_path.read_bytes()))

                response_parts.append(
                    types.Part.from_function_response(
                        name=tool_name,
                        response={"result": result},
                    )
                )

            contents.append(types.Content(role="user", parts=response_parts))
            if pending_images:
                img_parts: list[types.Part] = [
                    types.Part.from_text(text="Here is the live screenshot captured from the user's screen:")
                ]
                for _name, raw_bytes in pending_images:
                    img_parts.append(types.Part.from_bytes(data=raw_bytes, mime_type="image/png"))
                contents.append(types.Content(role="user", parts=img_parts))

        if not final_text:
            final_text = "හරි Sir, මම වැඩේ complete කළා."

        self.memory.add_message(
            "assistant",
            final_text,
            tool_calls_json=json.dumps(tools_used, ensure_ascii=False) if tools_used else "",
        )

        # Lightweight background memory heuristic if user explicitly shared personal/project preference
        self._quick_memory_capture(user_text, client, model_id)

        return {
            "ok": True,
            "reply": final_text,
            "tools_used": tools_used,
            "model": model_id,
        }

    def _quick_memory_capture(self, user_text: str, client: genai.Client, model_id: str) -> None:
        """Auto-extract lasting personal facts if the message clearly contains biographical/preference cues."""
        cues = re.compile(
            r"\b(my name|i am|i'm|i live|i work|i like|i love|i prefer|my birthday|mage nama|mama inne|mama kamathi|remember|mathaka)\b",
            re.IGNORECASE,
        )
        if len(user_text) < 12 or not cues.search(user_text):
            return
        try:
            prompt = (
                "Extract ONLY genuinely lasting personal facts, preferences, or life/project details from this user message. "
                "Return JSON array of strings (max 2 short facts), or [] if nothing permanent.\n"
                f"User message: {user_text}"
            )
            resp = client.models.generate_content(
                model=model_id,
                contents=prompt,
                config=types.GenerateContentConfig(
                    response_mime_type="application/json",
                    temperature=0.1,
                ),
            )
            facts = json.loads(resp.text or "[]")
            if isinstance(facts, list):
                for f in facts[:2]:
                    if isinstance(f, str) and len(f.strip()) > 4:
                        self.memory.remember(f.strip(), category="auto-profile", importance=3)
        except Exception:
            pass
