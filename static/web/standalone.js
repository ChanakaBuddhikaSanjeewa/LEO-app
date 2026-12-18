/* LEO on-device brain (Gemini + Groq Edition).
 *
 * Lets the LEO web UI run WITHOUT the PC: the same /api/* calls that app.js makes are answered
 * here in the browser/app. Supports both Google Gemini (AIza...) and Groq (gsk_...) API keys.
 * Memories / reminders / chat history live in this device's storage, and speech uses the phone's own TTS.
 */
(function () {
  "use strict";

  const realFetch = window.fetch.bind(window);
  const params = new URLSearchParams(location.search);
  const FORCE_LOCAL = params.get("standalone") === "1" || location.protocol === "file:";
  if (FORCE_LOCAL) window.LEO_FORCE_LOCAL = true;

  const GEMINI = "https://generativelanguage.googleapis.com/v1beta";
  const GROQ = "https://api.groq.com/openai/v1/chat/completions";
  const DEFAULT_MODELS = [
    "gemini-3.5-flash-lite",
    "gemini-3.5-flash",
    "gemini-3.5-pro",
    "gemini-3-flash-preview",
    "gemini-3-pro-preview",
    "llama-3.1-8b-instant",
    "llama-3.3-70b-versatile",
  ];
  const SINHALA_RE = /[\u0D80-\u0DFF]/;
  const native = () => (window.LeoNative && typeof window.LeoNative.mode === "function" ? window.LeoNative : null);

  // -------------------------------------------------------------------
  // Small helpers
  // -------------------------------------------------------------------
  const pad = (n) => String(n).padStart(2, "0");
  function localIso(d) {
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
  }
  const DAYS = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"];
  function nowText() {
    const d = new Date();
    return `${localIso(d).replace("T", " ")} (${DAYS[d.getDay()]})`;
  }
  function parseDue(str) {
    let t = String(str || "").trim().replace(" ", "T").replace(/Z$/, "");
    if (/^\d{4}-\d{2}-\d{2}$/.test(t)) t += "T09:00:00";
    const d = new Date(t);
    if (isNaN(d.getTime())) {
      throw new Error(`Invalid date/time format '${str}'. Use ISO format like '2026-12-16T15:30:00'.`);
    }
    return d;
  }
  const clamp = (n, lo, hi) => Math.max(lo, Math.min(hi, Number.isFinite(+n) ? +n : lo));
  const jsonResponse = (obj, status = 200) =>
    new Response(JSON.stringify(obj), { status, headers: { "Content-Type": "application/json" } });

  // -------------------------------------------------------------------
  // Storage (localStorage, with an in-memory fallback)
  // -------------------------------------------------------------------
  const DB_KEY = "leo.db.v1";
  const CFG_KEY = "leo.cfg.v1";
  const DEFAULT_CFG = {
    user_name: "Sir",
    honorific: "Sir",
    preferred_language: "si-en",
    gemini_api_key: "",
    model_name: "gemini-3.5-flash-lite",
    coding_model_name: "gemini-3.5-flash",
    voice_enabled: true,
    auto_listen: false,
    wake_word_enabled: false,
    barge_in: true,
  };

  function lsGet(key) {
    try {
      return JSON.parse(localStorage.getItem(key) || "null");
    } catch (_) {
      return null;
    }
  }
  function lsSet(key, val) {
    try {
      localStorage.setItem(key, JSON.stringify(val));
    } catch (_) {}
  }

  let cfg = Object.assign({}, DEFAULT_CFG, lsGet(CFG_KEY) || {});
  let db = Object.assign({ memories: [], chat: [], reminders: [], nextId: 1 }, lsGet(DB_KEY) || {});
  const saveCfg = () => lsSet(CFG_KEY, cfg);
  const saveDb = () => lsSet(DB_KEY, db);
  const newId = () => db.nextId++;

  function safeConfig() {
    const key = cfg.gemini_api_key.trim();
    return Object.assign({}, cfg, {
      gemini_api_key: undefined,
      has_api_key: Boolean(key),
      api_key_masked: key.length >= 4 ? `••••${key.slice(-4)}` : "",
      sinhala_voice: "si-LK-ThiliniNeural",
      english_voice: "en-US-AvaMultilingualNeural",
      workspace_dir: "",
      always_on_top: false,
      start_with_windows: false,
      confirm_destructive_actions: true,
      allow_lan: false,
    });
  }

  // -------------------------------------------------------------------
  // Memories
  // -------------------------------------------------------------------
  const Memory = {
    remember(args) {
      const fact = String(args.fact || "").trim();
      if (!fact) return { status: "error", message: "Empty memory cannot be saved." };
      const category = String(args.category || "general");
      const importance = clamp(args.importance ?? 3, 1, 5);
      const tags = String(args.tags || "");
      const now = localIso(new Date());
      const existing = db.memories.find((m) => m.fact.toLowerCase() === fact.toLowerCase());
      if (existing) {
        Object.assign(existing, { category, importance, tags, updated_at: now });
        saveDb();
        return { status: "updated", id: existing.id, fact, category };
      }
      const m = { id: newId(), category, fact, importance, tags, created_at: now, updated_at: now };
      db.memories.push(m);
      saveDb();
      return { status: "saved", id: m.id, fact, category, importance };
    },
    recall(args = {}) {
      const limit = clamp(args.limit ?? 12, 1, 50);
      const category = String(args.category || "").trim();
      const q = String(args.query || "").trim().toLowerCase();
      let rows = db.memories.filter((m) => !category || m.category === category);
      const byImportance = (a, b) =>
        b.importance - a.importance || String(b.updated_at).localeCompare(String(a.updated_at));
      if (q) {
        const toks = q.match(/[\p{L}\p{M}\p{N}]+/gu) || [];
        rows = rows
          .map((m) => {
            const hay = `${m.fact} ${m.tags} ${m.category}`.toLowerCase();
            let s = hay.includes(q) ? 2 : 0;
            for (const t of toks) if (hay.includes(t)) s++;
            return { m, s };
          })
          .filter((x) => x.s > 0)
          .sort((a, b) => b.s - a.s || byImportance(a.m, b.m))
          .map((x) => x.m);
      } else {
        rows = rows.slice().sort(byImportance);
      }
      return rows.slice(0, limit);
    },
    forget(id) {
      const n = db.memories.length;
      db.memories = db.memories.filter((m) => m.id !== Number(id));
      saveDb();
      return db.memories.length < n;
    },
    coreContext(limit = 25) {
      const rows = Memory.recall({ limit });
      if (!rows.length) return "No saved user memories yet.";
      return rows.map((r) => `- [#${r.id} | ${r.category} | p${r.importance}] ${r.fact}`).join("\n");
    },
  };

  // -------------------------------------------------------------------
  // Chat history
  // -------------------------------------------------------------------
  const Chat = {
    add(role, content, tools) {
      db.chat.push({
        id: newId(),
        role,
        content,
        tool_calls_json: tools && tools.length ? JSON.stringify(tools) : "",
        created_at: localIso(new Date()),
      });
      if (db.chat.length > 300) db.chat = db.chat.slice(-300);
      saveDb();
    },
    recent(limit) {
      return db.chat.slice(-limit);
    },
    clear() {
      db.chat = [];
      saveDb();
    },
  };

  // -------------------------------------------------------------------
  // Reminders
  // -------------------------------------------------------------------
  const listeners = new Set();
  const emit = (msg) => listeners.forEach((fn) => { try { fn(msg); } catch (_) {} });

  const Reminders = {
    add(args) {
      const title = String(args.title || "").trim();
      if (!title) throw new Error("Reminder title is empty.");
      const due = parseDue(args.due_at);
      const rec = ["none", "daily", "weekly"].includes(args.recurrence) ? args.recurrence : "none";
      const r = {
        id: newId(),
        title,
        notes: String(args.notes || "").trim(),
        due_at: localIso(due),
        recurrence: rec,
        status: "pending",
        created_at: localIso(new Date()),
        triggered_at: "",
      };
      db.reminders.push(r);
      saveDb();
      Reminders.sync();
      Notify.askPermissionSoon();
      return { status: "scheduled", id: r.id, title: r.title, due_at: r.due_at, recurrence: rec };
    },
    list(includeCompleted) {
      const rows = db.reminders.filter((r) => includeCompleted || r.status === "pending" || r.status === "triggered");
      return rows.slice().sort((a, b) => a.due_at.localeCompare(b.due_at));
    },
    setStatus(id, status) {
      if (!["pending", "triggered", "completed", "cancelled"].includes(status)) return false;
      const r = db.reminders.find((x) => x.id === Number(id));
      if (!r) return false;
      r.status = status;
      saveDb();
      Reminders.sync();
      return true;
    },
    remove(id) {
      const n = db.reminders.length;
      db.reminders = db.reminders.filter((r) => r.id !== Number(id));
      saveDb();
      Reminders.sync();
      return db.reminders.length < n;
    },
    popDue() {
      const now = new Date();
      const out = [];
      for (const r of db.reminders) {
        if (r.status !== "pending") continue;
        const due = new Date(r.due_at);
        if (isNaN(due.getTime()) || due > now) continue;
        out.push(Object.assign({}, r, { late_ms: now - due }));
        if (r.recurrence === "daily" || r.recurrence === "weekly") {
          const step = (r.recurrence === "daily" ? 1 : 7) * 86400000;
          let next = new Date(due.getTime() + step);
          while (next <= now) next = new Date(next.getTime() + step);
          r.due_at = localIso(next);
        } else {
          r.status = "triggered";
        }
        r.triggered_at = localIso(now);
      }
      if (out.length) {
        saveDb();
        Reminders.sync();
      }
      return out;
    },
    sync() {
      const n = native();
      if (!n || typeof n.syncReminders !== "function") return;
      try {
        const items = db.reminders
          .filter((r) => r.status === "pending")
          .map((r) => ({ id: r.id, title: r.title, notes: r.notes, at: new Date(r.due_at).getTime(), rec: r.recurrence }))
          .filter((x) => !isNaN(x.at));
        n.syncReminders(JSON.stringify(items));
      } catch (_) {}
    },
    async tick() {
      const due = Reminders.popDue();
      for (const r of due) {
        const missed = r.late_ms > 120000;
        const honorific = cfg.honorific || "Sir";
        let msg =
          cfg.preferred_language !== "en"
            ? `${honorific}, මතක් කිරීමක් තියෙනවා: ${r.title}.`
            : `${honorific}, here is your reminder: ${r.title}.`;
        if (r.notes) msg += ` ${r.notes}`;
        Notify.show("LEO Reminder", `${r.title}${r.notes ? "\n" + r.notes : ""}`.trim(), !missed);
        emit({
          type: "reminder_due",
          reminder: r,
          message: msg,
          audio_url: !missed && cfg.voice_enabled ? ttsUrl(msg) : "",
        });
      }
    },
  };
  setInterval(() => Reminders.tick(), 5000);
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) Reminders.tick();
  });

  // -------------------------------------------------------------------
  // Notifications
  // -------------------------------------------------------------------
  const Notify = {
    wantPermission: false,
    askPermissionSoon() {
      if (native() || !("Notification" in window) || Notification.permission !== "default" || this.wantPermission) return;
      this.wantPermission = true;
      document.addEventListener(
        "pointerdown",
        () => { try { Notification.requestPermission(); } catch (_) {} },
        { once: true }
      );
    },
    show(title, body, foreground) {
      const n = native();
      if (n && typeof n.notify === "function") {
        if (document.hidden || !foreground) { try { n.notify(title, body); } catch (_) {} }
        return;
      }
      if (!("Notification" in window) || Notification.permission !== "granted") return;
      try {
        if (navigator.serviceWorker && navigator.serviceWorker.ready) {
          navigator.serviceWorker.ready
            .then((reg) => reg.showNotification(title, { body, icon: "assets/leo_pwa_192.png", vibrate: [200, 100, 200] }))
            .catch(() => new Notification(title, { body }));
        } else {
          new Notification(title, { body });
        }
      } catch (_) {}
    },
  };

  // -------------------------------------------------------------------
  // Voice output (TTS)
  // -------------------------------------------------------------------
  function cleanForSpeech(text) {
    let t = String(text || "")
      .replace(/```[\s\S]*?```/g, " I have prepared the code on screen. ")
      .replace(/\[([^\]]+)\]\([^)]+\)/g, "$1")
      .replace(/`([^`]+)`/g, "$1")
      .replace(/https?:\/\/\S+/g, " ")
      .replace(/[*_#>~|]/g, " ")
      .replace(/\s+/g, " ")
      .trim();
    if (t.length > 750) t = t.slice(0, 740).replace(/\s+\S*$/, "") + ".";
    return t;
  }
  const ttsUrl = (text) => "leo-tts:" + encodeURIComponent(text);
  const langFor = (text) => (SINHALA_RE.test(text) || cfg.preferred_language === "si" ? "si-LK" : "en-US");

  const TTS = {
    resolve: null,
    stopped: true,
    _finish(ok) {
      const r = TTS.resolve;
      TTS.resolve = null;
      if (r) r(ok);
    },
    stop() {
      TTS.stopped = true;
      const n = native();
      try { if (n && typeof n.ttsStop === "function") n.ttsStop(); } catch (_) {}
      try { if ("speechSynthesis" in window) speechSynthesis.cancel(); } catch (_) {}
      TTS._finish(false);
    },
    speak(rawText) {
      TTS.stop();
      const text = cleanForSpeech(rawText);
      if (!text) return Promise.resolve(false);
      TTS.stopped = false;
      const lang = langFor(text);
      const n = native();
      if (n && typeof n.ttsSpeak === "function") {
        return new Promise((resolve) => {
          TTS.resolve = resolve;
          try { n.ttsSpeak(text, lang); } catch (_) { TTS._finish(false); }
        });
      }
      if (!("speechSynthesis" in window)) {
        emit({ type: "notice", message: "This browser cannot speak. Replies are shown as text." });
        return Promise.resolve(false);
      }
      return new Promise((resolve) => {
        TTS.resolve = resolve;
        const voices = speechSynthesis.getVoices();
        const want = lang.toLowerCase();
        let voice = voices.find((v) => v.lang.replace("_", "-").toLowerCase() === want) ||
          voices.find((v) => v.lang.toLowerCase().startsWith(want.slice(0, 2)));
        if (!voice && lang === "si-LK" && voices.length) {
          emit({ type: "notice", message: "No Sinhala voice on this device. Install it in Settings → Text-to-speech (Google). Showing text only." });
          return TTS._finish(false);
        }
        const chunks = [];
        let cur = "";
        for (const s of text.match(/[^.!?\n।]+[.!?\n।]*/g) || [text]) {
          if ((cur + s).length > 180 && cur) { chunks.push(cur); cur = s; } else cur += s;
        }
        if (cur.trim()) chunks.push(cur);
        chunks.forEach((c, i) => {
          const u = new SpeechSynthesisUtterance(c.trim());
          u.lang = lang;
          if (voice) u.voice = voice;
          u.pitch = 1.05;
          if (i === chunks.length - 1) u.onend = () => TTS._finish(true);
          u.onerror = () => { if (i === chunks.length - 1 || TTS.stopped) TTS._finish(false); };
          speechSynthesis.speak(u);
        });
      });
    },
  };
  window.__leoTTS = {
    done: (ok) => TTS._finish(Boolean(ok)),
    unsupported: (lang) => {
      emit({ type: "notice", message: `Your phone has no ${lang === "si-LK" ? "Sinhala" : lang} voice. Install it: Settings → System → Languages → Text-to-speech (Google). Showing text only.` });
      TTS._finish(false);
    },
  };

  // -------------------------------------------------------------------
  // Tools
  // -------------------------------------------------------------------
  const S = (type, description, extra) => Object.assign({ type, description }, extra || {});
  const obj = (properties, required) => ({ type: "OBJECT", properties, required: required || [] });
  const TOOL_DECLS = [
    {
      name: "remember_fact",
      description: "Save an important fact, preference, personal detail, project note, or instruction about the user into permanent long-term memory.",
      parameters: obj(
        {
          fact: S("STRING", "Clear self-contained fact to remember."),
          category: S("STRING", "Category: personal, preference, coding, project, schedule, general."),
          importance: S("INTEGER", "Priority from 1 (low) to 5 (critical)."),
          tags: S("STRING", "Comma-separated search keywords."),
        },
        ["fact"]
      ),
    },
    {
      name: "recall_memories",
      description: "Search LEO's permanent long-term memory for facts about the user or past projects.",
      parameters: obj({
        query: S("STRING", "Search keywords (empty returns top memories)."),
        category: S("STRING", "Optional category filter."),
        limit: S("INTEGER", "Max results to return."),
      }),
    },
    {
      name: "forget_memory",
      description: "Delete a saved memory by its numeric ID.",
      parameters: obj({ memory_id: S("INTEGER", "Memory ID to delete.") }, ["memory_id"]),
    },
    {
      name: "schedule_reminder",
      description: "Schedule a reminder at an exact local ISO datetime (e.g. 2026-12-16T17:30:00). Supports one-time, daily, or weekly recurrence.",
      parameters: obj(
        {
          title: S("STRING", "Short reminder message."),
          due_at: S("STRING", "ISO datetime YYYY-MM-DDTHH:MM:SS in local time."),
          notes: S("STRING", "Optional extra notes."),
          recurrence: S("STRING", "none, daily, or weekly."),
        },
        ["title", "due_at"]
      ),
    },
    {
      name: "list_reminders",
      description: "List scheduled reminders.",
      parameters: obj({ include_completed: S("BOOLEAN", "Include completed/cancelled reminders.") }),
    },
    {
      name: "get_device_status",
      description: "Check this phone/device: current local time, battery level, charging state and whether it is online.",
      parameters: obj({}),
    },
    {
      name: "open_url",
      description: "Open a website (https URL) on this phone in the browser / matching app.",
      parameters: obj({ url: S("STRING", "Target https URL.") }, ["url"]),
    },
    {
      name: "play_youtube",
      description: "Open YouTube search results for a song or video on this phone.",
      parameters: obj({ query: S("STRING", "Song, artist, or video search query.") }, ["query"]),
    },
  ];

  async function openExternal(url) {
    if (!/^https?:\/\//i.test(url)) throw new Error("Only http(s) links can be opened.");
    const n = native();
    if (n && typeof n.openUrl === "function") n.openUrl(url);
    else window.open(url, "_blank", "noopener");
    return { ok: true, opened: url };
  }

  const TOOL_IMPL = {
    remember_fact: async (a) => Memory.remember(a),
    recall_memories: async (a) => ({ ok: true, memories: Memory.recall(a) }),
    forget_memory: async (a) => ({ ok: Memory.forget(a.memory_id) }),
    schedule_reminder: async (a) => Reminders.add(a),
    list_reminders: async (a) => ({ ok: true, reminders: Reminders.list(Boolean(a.include_completed)) }),
    get_device_status: async () => {
      const out = { ok: true, time: nowText(), online: navigator.onLine };
      try {
        if (navigator.getBattery) {
          const b = await navigator.getBattery();
          out.battery_percent = Math.round(b.level * 100);
          out.charging = b.charging;
        }
      } catch (_) {}
      return out;
    },
    open_url: async (a) => openExternal(String(a.url || "")),
    play_youtube: async (a) =>
      openExternal("https://www.youtube.com/results?search_query=" + encodeURIComponent(String(a.query || ""))),
  };

  function systemInstruction(coding) {
    const user = cfg.user_name || "Sir";
    const langRule =
      {
        si: "Always reply primarily in natural, warm, polite Sri Lankan Sinhala (සිංහල script) while keeping technical/code terms clear in English.",
        en: "Reply in clear, warm, intelligent English.",
        "si-en":
          "Match the user's language seamlessly: if the user speaks/writes in Sinhala or Singlish (like 'oyaata kohomada', 'youtube ekata yanna'), respond in natural, friendly Sri Lankan Sinhala (using clean සිංහල Unicode script so the Sinhala voice pronounces it accurately, keeping code/app names in English). If the user writes in pure English, respond in English.",
      }[cfg.preferred_language] || "Match the user's language naturally (Sinhala or English).";
    const reminders = Reminders.list(false)
      .slice(0, 12)
      .map((r) => `- [#${r.id}] ${r.title} @ ${r.due_at} (recurrence: ${r.recurrence}, status: ${r.status})`)
      .join("\n") || "No active reminders.";
    const codingNote = coding
      ? "\n[CODING FOCUS ACTIVE]: Prioritize deep software architecture, clean bug-free production code and careful reasoning. You cannot run or save files here, so show complete code in markdown code blocks."
      : "";
    return `You are **LEO**, a personal, loyal, highly intelligent female AI assistant living inside ${user}'s phone.
You speak warmly, confidently, and respectfully (addressing the user as "${user}" or "${cfg.honorific || "Sir"}").

Current Date & Time: ${nowText()}
Running mode: ON-DEVICE (no PC connected).

LANGUAGE & VOICE STYLE:
- ${langRule}
- Keep conversational replies concise and natural when read aloud; put code inside markdown code blocks.

SAVED LONG-TERM MEMORIES ABOUT ${user.toUpperCase()}:
${Memory.coreContext(25)}

ACTIVE REMINDERS:
${reminders}${codingNote}`;
  }

  // -------------------------------------------------------------------
  // API Helpers (Gemini + Groq)
  // -------------------------------------------------------------------
  class GeminiError extends Error {
    constructor(message, status) {
      super(message);
      this.status = status;
    }
  }

  async function geminiPost(path, body, key, method = "POST") {
    const ctl = new AbortController();
    const timer = setTimeout(() => ctl.abort(), 90000);
    let resp;
    try {
      resp = await realFetch(GEMINI + path, {
        method,
        headers: Object.assign({ "x-goog-api-key": key }, method === "POST" ? { "Content-Type": "application/json" } : {}),
        body: method === "POST" ? JSON.stringify(body) : undefined,
        signal: ctl.signal,
      });
    } catch (e) {
      throw new GeminiError(e.name === "AbortError" ? "timeout" : "network", 0);
    } finally {
      clearTimeout(timer);
    }
    const raw = await resp.text();
    let data = null;
    try { data = JSON.parse(raw); } catch (_) {}
    if (!resp.ok) throw new GeminiError((data && data.error && data.error.message) || raw.slice(0, 300), resp.status);
    return data;
  }

  async function listModels(key) {
    if (!key) return DEFAULT_MODELS.slice();
    if (key.startsWith("gsk_")) return ["llama-3.1-8b-instant", "llama-3.3-70b-versatile"];
    try {
      const found = [];
      let token = "";
      for (let i = 0; i < 5; i++) {
        const d = await geminiPost(`/models?pageSize=200${token ? "&pageToken=" + token : ""}`, null, key, "GET");
        for (const m of d.models || []) {
          const name = String(m.name || "").replace(/^models\//, "");
          if (!name.startsWith("gemini-")) continue;
          if (/embedding|imagen|veo|tts|audio|robotics|computer-use|image/.test(name)) continue;
          const acts = m.supportedGenerationMethods || [];
          if (acts.length && !acts.includes("generateContent")) continue;
          found.push(name);
        }
        token = d.nextPageToken || "";
        if (!token) break;
      }
      if (found.length) {
        const ordered = DEFAULT_MODELS.filter((m) => found.includes(m));
        found.sort().forEach((m) => { if (!ordered.includes(m)) ordered.push(m); });
        return ordered;
      }
    } catch (_) {}
    return DEFAULT_MODELS.slice();
  }

  const SEARCH_FLAG = "leo.searchCombo";
  const searchComboOk = () => { try { return localStorage.getItem(SEARCH_FLAG) !== "off"; } catch (_) { return true; } };
  const disableSearchCombo = () => { try { localStorage.setItem(SEARCH_FLAG, "off"); } catch (_) {} };

  function friendlyError(e) {
    const msg = String(e && e.message || e);
    if (e && e.status === 0) {
      return msg === "timeout"
        ? "Server එකට ගොඩක් වෙලා ගියා. Internet එක check කරලා ආයෙ try කරන්න Sir."
        : "Internet connection එකක් නෑ වගේ Sir. Wi-Fi / Data check කරලා ආයෙ try කරන්න.";
    }
    if (e && (e.status === 401 || e.status === 403 || (e.status === 400 && /api key/i.test(msg)))) {
      return { needsKey: true, text: `API Key එක වැරදියි වගේ Sir (${e.status}). Settings වල නිවැරදි key එක paste කරන්න.` };
    }
    if (e && e.status === 429) {
      return `Rate limit එක පිරිලා Sir (429): ${msg}`;
    }
    return `API Error (${e ? e.status : "?"}): ${msg}`;
  }

  function buildContents(userText) {
    const hist = Chat.recent(19).slice(0, -1);
    const contents = [];
    for (const m of hist) {
      const role = m.role === "user" ? "user" : "model";
      const last = contents[contents.length - 1];
      if (last && last.role === role) last.parts[0].text += "\n" + m.content;
      else contents.push({ role, parts: [{ text: m.content }] });
    }
    while (contents.length && contents[0].role !== "user") contents.shift();
    const last = contents[contents.length - 1];
    if (last && last.role === "user") last.parts[0].text += "\n" + userText;
    else contents.push({ role: "user", parts: [{ text: userText }] });
    return contents;
  }

  async function groqChat(userText, key, coding) {
    const model = coding ? "llama-3.3-70b-versatile" : "llama-3.1-8b-instant";
    Chat.add("user", userText);

    const recent = Chat.recent(14).slice(0, -1).map((m) => ({
      role: m.role === "user" ? "user" : "assistant",
      content: m.content,
    }));

    const messages = [
      { role: "system", content: systemInstruction(coding) },
      ...recent,
      { role: "user", content: userText },
    ];

    emit({ type: "state", state: "thinking", detail: `Using Groq (${model})...` });

    const ctl = new AbortController();
    const timer = setTimeout(() => ctl.abort(), 90000);
    let resp;
    try {
      resp = await realFetch(GROQ, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Authorization: `Bearer ${key}`,
        },
        body: JSON.stringify({
          model,
          messages,
          temperature: coding ? 0.4 : 0.7,
          max_tokens: 1024,
        }),
        signal: ctl.signal,
      });
    } catch (e) {
      throw new GeminiError(e.name === "AbortError" ? "timeout" : "network", 0);
    } finally {
      clearTimeout(timer);
    }

    const raw = await resp.text();
    let data = null;
    try { data = JSON.parse(raw); } catch (_) {}
    if (!resp.ok) {
      throw new GeminiError((data && data.error && data.error.message) || raw.slice(0, 300), resp.status);
    }

    const finalText = (data.choices && data.choices[0] && data.choices[0].message && data.choices[0].message.content) || "හරි Sir, මම වැඩේ complete කළා.";
    Chat.add("assistant", finalText, []);
    return { ok: true, reply: finalText, tools_used: [], model };
  }

  async function agentChat(userText, coding) {
    const key = cfg.gemini_api_key.trim();
    if (!key) {
      return {
        ok: false,
        needs_api_key: true,
        reply: "මට වැඩ කරන්න API Key එකක් ඕනෙ Sir! Settings icon එක click කරලා Groq (gsk_...) හෝ Gemini (AIza...) API Key එක paste කරන්න.",
        tools_used: [],
      };
    }

    // Use Groq automatically if the key starts with gsk_
    if (key.startsWith("gsk_")) {
      try {
        return await groqChat(userText, key, coding);
      } catch (e) {
        const fe = friendlyError(e);
        const text = typeof fe === "string" ? fe : fe.text;
        return { ok: false, needs_api_key: typeof fe !== "string", reply: text, tools_used: [] };
      }
    }

    // Otherwise use Google Gemini
    let model = (coding ? cfg.coding_model_name || cfg.model_name : cfg.model_name) || DEFAULT_MODELS[0];
    Chat.add("user", userText);
    const contents = buildContents(userText);
    const tools_used = [];
    let finalText = "";
    let useSearch = searchComboOk();
    let triedFallbackModel = false;

    for (let step = 0; step < 8; step++) {
      emit({ type: "state", state: "thinking", detail: `Using ${model}...` });
      const body = () => ({
        systemInstruction: { parts: [{ text: systemInstruction(coding) }] },
        contents,
        tools: useSearch
          ? [{ functionDeclarations: TOOL_DECLS }, { googleSearch: {} }]
          : [{ functionDeclarations: TOOL_DECLS }],
        generationConfig: { temperature: coding ? 0.4 : 0.7 },
      });
      let data;
      try {
        data = await geminiPost(`/models/${model}:generateContent`, body(), key);
      } catch (e) {
        if (e.status === 400 && useSearch && /tool|search|function/i.test(e.message) && !/api key/i.test(e.message)) {
          useSearch = false;
          disableSearchCombo();
          step--;
          continue;
        }
        if ((e.status === 404 || /not found/i.test(e.message)) && !triedFallbackModel) {
          triedFallbackModel = true;
          const avail = await listModels(key);
          const fb = avail.find((m) => m !== model);
          if (fb) {
            model = fb;
            if (coding) cfg.coding_model_name = fb; else cfg.model_name = fb;
            saveCfg();
            step--;
            continue;
          }
        }
        const fe = friendlyError(e);
        const text = typeof fe === "string" ? fe : fe.text;
        return { ok: false, needs_api_key: typeof fe !== "string", reply: text, tools_used };
      }

      const cand = data.candidates && data.candidates[0];
      if (!cand || !cand.content) {
        const why = (data.promptFeedback && data.promptFeedback.blockReason) || (cand && cand.finishReason) || "";
        if (why && why !== "STOP") finalText = `Gemini ඒ ඉල්ලීමට පිළිතුරක් දුන්නේ නෑ (${why}). වෙන විදිහකට අහලා බලන්න Sir.`;
        break;
      }
      contents.push(cand.content);
      const parts = cand.content.parts || [];
      const calls = parts.filter((p) => p.functionCall);
      if (!calls.length) {
        finalText = parts.filter((p) => p.text && !p.thought).map((p) => p.text).join("").trim();
        break;
      }
      const responses = [];
      for (const p of calls) {
        const name = p.functionCall.name;
        const args = p.functionCall.args || {};
        emit({ type: "tool", name, args });
        let result;
        try {
          const fn = TOOL_IMPL[name];
          result = fn ? await fn(args) : { ok: false, error: `Unknown tool '${name}'.` };
        } catch (err) {
          result = { ok: false, error: String(err && err.message || err) };
        }
        if (result && typeof result === "object" && !Array.isArray(result) && result.ok === undefined && result.status === undefined) result.ok = true;
        tools_used.push({ name, args, result });
        emit({ type: "tool_result", name, result });
        responses.push({ functionResponse: { name, response: { result } } });
      }
      contents.push({ role: "user", parts: responses });
    }

    if (!finalText) finalText = "හරි Sir, මම වැඩේ complete කළා.";
    Chat.add("assistant", finalText, tools_used);
    quickMemoryCapture(userText, key, model);
    return { ok: true, reply: finalText, tools_used, model };
  }

  async function quickMemoryCapture(userText, key, model) {
    if (key.startsWith("gsk_")) return;
    const cues = /\b(my name|i am|i'm|i live|i work|i like|i love|i prefer|my birthday|mage nama|mama inne|mama kamathi|remember|mathaka)\b/i;
    if (userText.length < 12 || !cues.test(userText)) return;
    try {
      const d = await geminiPost(
        `/models/${model}:generateContent`,
        {
          contents: [{ role: "user", parts: [{ text:
            "Extract ONLY genuinely lasting personal facts, preferences, or life/project details from this user message. " +
            `Return JSON array of strings (max 2 short facts), or [] if nothing permanent.\nUser message: ${userText}` }] }],
          generationConfig: { responseMimeType: "application/json", temperature: 0.1 },
        },
        key
      );
      const txt = d.candidates?.[0]?.content?.parts?.[0]?.text || "[]";
      const arr = JSON.parse(txt);
      if (Array.isArray(arr)) {
        for (const f of arr.slice(0, 2)) if (typeof f === "string" && f.trim()) Memory.remember({ fact: f.trim(), category: "auto", importance: 3 });
      }
    } catch (_) {}
  }

  // -------------------------------------------------------------------
  // API Router (Intercepts /api/* calls when running on-device)
  // -------------------------------------------------------------------
  async function handleLocalApi(url, options) {
    const u = new URL(url, location.href);
    const path = u.pathname;
    const method = (options && options.method || "GET").toUpperCase();
    let body = {};
    if (options && options.body) {
      try { body = typeof options.body === "string" ? JSON.parse(options.body) : options.body; } catch (_) {}
    }

    if (path === "/api/state" && method === "GET") {
      return jsonResponse({
        ok: true,
        mode: "standalone",
        config: safeConfig(),
        memories_count: db.memories.length,
        reminders_count: Reminders.list(false).length,
        recent_chat: Chat.recent(40),
      });
    }

    if (path === "/api/config" && method === "GET") {
      return jsonResponse({ ok: true, config: safeConfig() });
    }

    if (path === "/api/config" && (method === "POST" || method === "PUT")) {
      if (typeof body.gemini_api_key === "string" && body.gemini_api_key.trim()) {
        cfg.gemini_api_key = body.gemini_api_key.trim();
      }
      ["user_name", "honorific", "preferred_language", "model_name", "coding_model_name", "voice_enabled", "auto_listen", "wake_word_enabled", "barge_in"].forEach((k) => {
        if (body[k] !== undefined) cfg[k] = body[k];
      });
      saveCfg();
      return jsonResponse({ ok: true, config: safeConfig() });
    }

    if (path === "/api/models" && method === "GET") {
      const models = await listModels(cfg.gemini_api_key.trim());
      return jsonResponse({ ok: true, models });
    }

    if (path === "/api/chat" && method === "POST") {
      const text = String(body.message || body.text || "").trim();
      const coding = Boolean(body.coding || body.coding_mode);
      if (!text) return jsonResponse({ ok: false, reply: "Message is empty." }, 400);
      const res = await agentChat(text, coding);
      return jsonResponse(res);
    }

    if (path === "/api/chat/clear" && method === "POST") {
      Chat.clear();
      return jsonResponse({ ok: true });
    }

    if (path === "/api/memories" && method === "GET") {
      return jsonResponse({ ok: true, memories: Memory.recall({ limit: 50 }) });
    }

    if (path === "/api/memories" && method === "POST") {
      return jsonResponse(Memory.remember(body));
    }

    if (path.startsWith("/api/memories/") && method === "DELETE") {
      const id = path.split("/").pop();
      return jsonResponse({ ok: Memory.forget(id) });
    }

    if (path === "/api/reminders" && method === "GET") {
      return jsonResponse({ ok: true, reminders: Reminders.list(true) });
    }

    if (path === "/api/reminders" && method === "POST") {
      try { return jsonResponse(Reminders.add(body)); } catch (e) { return jsonResponse({ ok: false, error: e.message }, 400); }
    }

    if (path.startsWith("/api/reminders/") && method === "DELETE") {
      const id = path.split("/").pop();
      return jsonResponse({ ok: Reminders.remove(id) });
    }

    return jsonResponse({ ok: false, error: `Unknown endpoint: ${path}` }, 404);
  }

  // Override fetch to intercept /api/* calls in standalone mode
  window.fetch = function (input, init) {
    const urlStr = typeof input === "string" ? input : (input && input.url) || "";
    if (urlStr.startsWith("/api/") || (FORCE_LOCAL && urlStr.includes("/api/"))) {
      return handleLocalApi(urlStr, init);
    }
    return realFetch(input, init);
  };

  // Expose helpers for app.js
  window.LeoStandalone = {
    isLocal: true,
    onEvent: (fn) => { listeners.add(fn); return () => listeners.delete(fn); },
    speak: (text) => TTS.speak(text),
    stopSpeaking: () => TTS.stop(),
    getConfig: safeConfig,
  };
})();
