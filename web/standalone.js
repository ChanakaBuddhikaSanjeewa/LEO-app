/* LEO on-device brain.
 *
 * Lets the LEO web UI run WITHOUT the PC: the same /api/* calls that app.js makes are answered
 * here in the browser/app. Gemini is called directly from the device, memories / reminders / chat
 * history live in this device's storage, and speech uses the phone's own text-to-speech.
 *
 * If a real LEO PC server answers /api/state (JSON), nothing here is used (PC mode).
 */
(function () {
  "use strict";

  const realFetch = window.fetch.bind(window);
  const params = new URLSearchParams(location.search);
  const FORCE_LOCAL = params.get("standalone") === "1" || location.protocol === "file:";
  if (FORCE_LOCAL) window.LEO_FORCE_LOCAL = true;

  const GEMINI = "https://generativelanguage.googleapis.com/v1beta";
  const DEFAULT_MODELS = [
    "gemini-3.5-flash-lite",
    "gemini-3.5-flash",
    "gemini-3.5-pro",
    "gemini-3-flash-preview",
    "gemini-3-pro-preview",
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
  // The Android app has two WebViews sharing this storage: the visible UI and the background voice "brain".
  // Re-read before every chat turn so neither overwrites what the other just saved.
  function reloadFromStorage() {
    const c = lsGet(CFG_KEY);
    if (c) cfg = Object.assign({}, DEFAULT_CFG, c);
    const d = lsGet(DB_KEY);
    if (d) db = Object.assign({ memories: [], chat: [], reminders: [], nextId: 1 }, d);
  }
  const HEADLESS = Boolean(window.LEO_HEADLESS);
  let turnNo = 0;
  const newId = () => {
    const id = db.nextId++;
    return id;
  };

  function safeConfig() {
    const key = cfg.gemini_api_key.trim();
    return Object.assign({}, cfg, {
      gemini_api_key: undefined, // never sent back to the page; has_api_key / api_key_masked are used instead
      provider: key ? providerOf(key) : "",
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
  // Reminders (checked every 10 s while LEO is open + native alarms in the Android app)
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
    // Hand the pending list to the Android app so it can ring even when LEO is closed.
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
        const missed = r.late_ms > 120000; // Android already notified, or the phone was off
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
  if (!HEADLESS) setInterval(() => Reminders.tick(), 5000);
  // First run in the Android app: walk through the one-time phone permissions (contacts, calls, overlay, assistant...).
  if (!HEADLESS) setTimeout(() => { try { const n = native(); if (n && typeof n.runPhoneSetup === "function") n.runPhoneSetup(false); } catch (_) {} }, 6000);
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) Reminders.tick();
  });

  // -------------------------------------------------------------------
  // Notifications (PWA) – the Android app has its own native ones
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
  // Voice output: Android TextToSpeech (app) or speechSynthesis (browser/PWA)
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
          if (i === chunks.length - 1) {
            u.onend = () => TTS._finish(true);
          }
          u.onerror = () => { if (i === chunks.length - 1 || TTS.stopped) TTS._finish(false); };
          speechSynthesis.speak(u);
        });
      });
    },
  };
  // Called by the Android app when its TextToSpeech finishes / fails / lacks the language.
  window.__leoTTS = {
    done: (ok) => TTS._finish(Boolean(ok)),
    unsupported: (lang) => {
      emit({ type: "notice", message: `Your phone has no ${lang === "si-LK" ? "Sinhala" : lang} voice. Install it: Settings → System → Languages → Text-to-speech (Google). Showing text only.` });
      TTS._finish(false);
    },
  };

  // -------------------------------------------------------------------
  // Gemini agent (port of leo_core/agent.py for the phone)
  // -------------------------------------------------------------------
  // Promise wrapper for LeoNative methods that answer later through window.__leoCb (Android app only).
  const cbWait = {};
  let cbSeq = 0;
  window.__leoCb = {
    resolve(id, json) {
      const f = cbWait[id];
      if (!f) return;
      delete cbWait[id];
      let v;
      try { v = JSON.parse(json); } catch (e) { v = { ok: false, error: String(e) }; }
      f(v);
    },
  };
  function nativeCall(name, ...args) {
    return new Promise((resolve) => {
      const n = native();
      if (!n || typeof n[name] !== "function") return resolve({ ok: false, error: "Not available in this app." });
      const id = ++cbSeq;
      cbWait[id] = resolve;
      setTimeout(() => {
        if (cbWait[id]) { delete cbWait[id]; resolve({ ok: false, error: "Timed out." }); }
      }, 120000);
      try { n[name](...args, id); } catch (e) { delete cbWait[id]; resolve({ ok: false, error: String(e && e.message || e) }); }
    });
  }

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
      description: "Schedule a reminder at an exact local ISO datetime (e.g. 2026-12-16T17:30:00). Supports one-time, daily, or weekly recurrence. Rings on the phone.",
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
      description: "Find the best matching YouTube video for a song or video and start playing it on this phone (opens the YouTube app and plays it; falls back to search results).",
      parameters: obj({ query: S("STRING", "Song, artist, or video search query.") }, ["query"]),
    },
  ];

  const SCREEN_DECL = {
    name: "look_at_screen",
    description:
      "Look at the phone screen (needs the user to allow screen sharing) and describe or answer questions about what is displayed. " +
      "By default LEO steps aside for a few seconds so the screenshot shows the OTHER app the user has open; set delay_seconds to 0 to capture LEO's own screen immediately.",
    parameters: obj({ delay_seconds: S("INTEGER", "Seconds to wait before capturing (default 5, 0-20).") }),
  };
  const CONTACT_DECLS = [
    {
      name: "find_contact",
      description:
        "Look up a person in the phone's contacts and get their phone number. Works with Sinhala or English names and partial names. " +
        "NEVER ask the user for a phone number before trying this.",
      parameters: obj(
        {
          name: S("STRING", "Name as the user said it (Sinhala or English), e.g. 'සුදූ' or 'Amma'."),
          alt_names: S("STRING", "Optional other spellings / transliterations to try, comma-separated (e.g. 'Sudu, Sudhu')."),
        },
        ["name"]
      ),
    },
    {
      name: "send_whatsapp",
      description:
        "Send a WhatsApp message to a contact by NAME (the phone number is looked up automatically in the contacts). " +
        "Two-step safety flow: call it first WITHOUT confirmed to get the recipient, read back 'send <message> to <name>?' to the user in one short sentence and WAIT for their yes. " +
        "Only after the user says yes, call it again with confirmed=true. WhatsApp opens with the message typed in; the user may need to tap Send.",
      parameters: obj(
        {
          contact_name: S("STRING", "Contact name as the user said it (Sinhala or English)."),
          alt_names: S("STRING", "Optional other spellings / transliterations, comma-separated."),
          phone: S("STRING", "Only if the user spoke a number themselves; otherwise leave empty."),
          message: S("STRING", "The exact message text to send."),
          confirmed: S("BOOLEAN", "true ONLY after the user explicitly confirmed in their latest message."),
        },
        ["message"]
      ),
    },
  ];
  const PHONE_DECLS = [
    {
      name: "open_app",
      description: "Open ANY installed app on this phone by name (WhatsApp, Camera, Settings, Calculator, Gallery, Maps, Facebook, Chrome, Play Store...).",
      parameters: obj({ name: S("STRING", "App name, preferably in English as it appears on the phone.") }, ["name"]),
    },
    {
      name: "call_contact",
      description: "Make a phone call: dials a contact by NAME (looked up automatically, Sinhala or English) or a number the user said. NEVER ask for a number before trying the name.",
      parameters: obj(
        {
          name: S("STRING", "Contact name as the user said it."),
          alt_names: S("STRING", "Optional other spellings, comma-separated."),
          phone: S("STRING", "Only if the user spoke a number themselves."),
        },
        []
      ),
    },
    {
      name: "phone_control",
      description:
        "Control phone settings. action is one of: flashlight_on, flashlight_off, volume_up, volume_down, volume_max, volume_mute, volume_set (value 0-100), " +
        "wifi_settings, bluetooth_settings, airplane_settings, location_settings, battery_settings, open_settings, go_home.",
      parameters: obj({ action: S("STRING", "The action name."), value: S("INTEGER", "Only for volume_set: 0-100.") }, ["action"]),
    },
    {
      name: "set_alarm",
      description: "Set an alarm in the phone's clock app (24-hour time).",
      parameters: obj({ hour: S("INTEGER", "0-23"), minute: S("INTEGER", "0-59"), label: S("STRING", "Optional label.") }, ["hour"]),
    },
    {
      name: "set_timer",
      description: "Start a countdown timer in the phone's clock app.",
      parameters: obj({ seconds: S("INTEGER", "Duration in seconds."), label: S("STRING", "Optional label.") }, ["seconds"]),
    },
    {
      name: "read_notifications",
      description: "Read the notifications currently on the phone (needs the user to allow notification access once). Summarise them briefly.",
      parameters: obj({ limit: S("INTEGER", "Max notifications (default 8).") }),
    },
  ];
  const toolDecls = () => {
    const n = native();
    let t = TOOL_DECLS;
    if (n && typeof n.phoneAction === "function") t = t.concat(PHONE_DECLS);
    if (n && typeof n.captureScreen === "function") t = t.concat([SCREEN_DECL]);
    if (n && typeof n.findContact === "function") t = t.concat(CONTACT_DECLS);
    return t;
  };
  let waPending = null; // { number, name, turn, at }: a WhatsApp message waiting for the user's "yes"
  const YES_RE = /^\s*(yes|yeah|yep|yup|ok|okay|sure|send|send it|go ahead|do it|please do|confirm|confirmed|ow|ou|hari|ඔව්|ඔව|හරි|හරියි|යවන්න|යවපන්|කරන්න)\s*(sir|please|leo|ලියෝ)?[\s.!,]*$/i;
  const NO_RE = /^\s*(no|nope|nah|don'?t|do not|cancel|stop|never ?mind|epa|එපා|නෑ|නැහැ|එපා එපා|ඕනේ නෑ)\s*(sir|please|leo)?[\s.!,]*$/i;
  // A plain "yes" / "no" right after LEO asked "send this WhatsApp message?" is handled here, without asking the model:
  // faster, uses no tokens and cannot be lost by a rate limit.
  async function waQuickAnswer(text) {
    const w = waPending;
    if (!w || Date.now() - w.at > 5 * 60000 || w.turn >= turnNo) return null;
    const si = cfg.preferred_language !== "en";
    if (NO_RE.test(text)) {
      waPending = null;
      return { ok: true, reply: si ? "හරි, යවන්නේ නෑ." : "Okay, I won't send it.", tools_used: [] };
    }
    if (!YES_RE.test(text)) return null;
    const tools_used = [];
    const r = await execTool("send_whatsapp", { contact_name: w.name, phone: w.number, message: w.message, confirmed: true }, tools_used);
    let reply;
    if (r && r.ok) {
      reply = r.mode === "notification"
        ? si ? "WhatsApp message එක ready. Notification එක tap කරන්න, එතකොට chat එක message එකත් එක්ක open වෙනවා." : "Your WhatsApp message is ready. Tap the notification to open the chat."
        : si ? `${w.name || "ඒ කෙනාට"} message එක WhatsApp එකේ ready. Send බොත්තම එබුවාම ඉවරයි.` : "WhatsApp is open with your message typed in. Just tap Send.";
    } else {
      reply = si ? "සමාවෙන්න, WhatsApp එක open කරන්න බැරි වුණා. LEO app එකේ permissions බලන්න." : "Sorry, I couldn't open WhatsApp. Please check LEO's permissions.";
    }
    return { ok: true, reply, tools_used };
  }
  let pendingImages = []; // base64 JPEGs produced by tools during the current turn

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
      const nn = native();
      if (nn && typeof nn.phoneAction === "function") {
        const d = await nativeCall("phoneAction", "device_status", "{}");
        if (d && d.ok) return Object.assign(out, d);
      }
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
    play_youtube: async (a) => {
      const q = String(a.query || "").trim();
      if (!q) return { ok: false, error: "Empty search query." };
      const n = native();
      if (n && typeof n.playYoutube === "function") {
        const r = await nativeCall("playYoutube", q);
        if (r && r.ok) {
          // found the top video and started it in YouTube (or, if LEO is in the background, posted a tap-to-play notification)
          if (r.mode === "video") r.note = `Now playing${r.title ? ": " + r.title : ""}. Do not tell the user to tap anything.`;
          return r;
        }
        if (r && r.error && /background/i.test(r.error)) return r; // Android blocked it: report that honestly
      }
      const r = await openExternal("https://www.youtube.com/results?search_query=" + encodeURIComponent(q));
      return Object.assign(r, { mode: "search", note: "Opened YouTube search results; the user must tap a video." });
    },
    find_contact: async (a) => {
      const n = native();
      if (!n || typeof n.findContact !== "function") return { ok: false, error: "Contacts only work in the Android app." };
      const q = [String(a.name || "").trim()].concat(String(a.alt_names || "").split(",")).map((x) => x.trim()).filter(Boolean).join("|");
      if (!q) return { ok: false, error: "No name given." };
      const r = await nativeCall("findContact", q);
      if (!r.ok) return r;
      if (!r.matches || !r.matches.length) return { ok: false, error: `No contact matches "${a.name}". Try another spelling (alt_names) or ask the user to say it differently.` };
      return { ok: true, matches: r.matches.slice(0, 5) };
    },
    send_whatsapp: async (a) => {
      const n = native();
      if (!n || typeof n.sendWhatsapp !== "function") return { ok: false, error: "WhatsApp sending only works in the Android app." };
      const pend = waPending && Date.now() - waPending.at < 5 * 60000 && waPending.turn < turnNo ? waPending : null;
      const confirmed = a.confirmed === true;
      let message = String(a.message || "").trim();
      if (!message && confirmed && pend) message = pend.message;
      if (!message) return { ok: false, error: "The message text is empty." };
      let number = String(a.phone || "").replace(/[^\d+]/g, "");
      let name = String(a.contact_name || "").trim();
      if (!number && !name && confirmed && pend) { number = pend.number; name = pend.name; } // "yes" without repeating the recipient
      if (!number) {
        if (!name) return { ok: false, error: "Need contact_name (or phone)." };
        const q = [name].concat(String(a.alt_names || "").split(",")).map((x) => x.trim()).filter(Boolean).join("|");
        const r = await nativeCall("findContact", q);
        if (!r.ok) {
          if (r.error === "no_permission") return { ok: false, error: "no_permission", note: "Tell the user in one short sentence to open the LEO app once and allow Contacts." };
          return r;
        }
        const m = r.matches || [];
        if (!m.length) return { ok: false, error: `No contact matches "${name}". Ask the user for another spelling, or the number.` };
        if (m.length > 1 && m[0].score - m[1].score < 15) {
          return { ok: false, ambiguous: true, matches: m.slice(0, 4).map((x) => ({ name: x.name, number: x.number })), note: "Several contacts match. Ask the user which one." };
        }
        number = m[0].number;
        name = m[0].name;
      } else if (number.startsWith("+")) number = number.slice(1);
      number = number.replace(/\D/g, "");
      // Real confirmation gate: "confirmed" only counts if THIS recipient was proposed in an EARLIER turn.
      const ok = confirmed && pend && pend.number === number;
      if (!ok) {
        waPending = { number, name, message, turn: turnNo, at: Date.now() };
        return {
          ok: false,
          needs_confirmation: true,
          to: name || number,
          number,
          message,
          note: "NOT sent yet. Ask the user in one short sentence to confirm (send this message to this person?). When they say yes, call send_whatsapp again with confirmed=true.",
        };
      }
      waPending = null;
      const r = await nativeCall("sendWhatsapp", number, message);
      return Object.assign({ to: name || number }, r);
    },
    open_app: async (a) => nativeCall("phoneAction", "open_app", JSON.stringify({ name: String(a.name || "") })),
    call_contact: async (a) => {
      let number = String(a.phone || "").replace(/[^\d+]/g, "");
      let name = String(a.name || "").trim();
      if (!number) {
        if (!name) return { ok: false, error: "Need a name or a number." };
        const q = [name].concat(String(a.alt_names || "").split(",")).map((x) => x.trim()).filter(Boolean).join("|");
        const r = await nativeCall("findContact", q);
        if (!r.ok) {
          if (r.error === "no_permission") return { ok: false, error: "no_permission", note: "Tell the user in one short sentence to open the LEO app once and allow Contacts." };
          return r;
        }
        const m = r.matches || [];
        if (!m.length) return { ok: false, error: `No contact matches "${name}". Try another spelling (alt_names).` };
        if (m.length > 1 && m[0].score - m[1].score < 15) {
          return { ok: false, ambiguous: true, matches: m.slice(0, 4).map((x) => ({ name: x.name, number: x.number })), note: "Several contacts match. Ask the user which one." };
        }
        number = m[0].number;
        name = m[0].name;
      }
      const r = await nativeCall("phoneAction", "call", JSON.stringify({ number, name }));
      return Object.assign({ to: name || number }, r);
    },
    phone_control: async (a) => nativeCall("phoneAction", "control", JSON.stringify({ action: String(a.action || ""), value: a.value })),
    set_alarm: async (a) => nativeCall("phoneAction", "set_alarm", JSON.stringify({ hour: a.hour, minute: a.minute || 0, label: String(a.label || "LEO") })),
    set_timer: async (a) => nativeCall("phoneAction", "set_timer", JSON.stringify({ seconds: a.seconds, label: String(a.label || "LEO") })),
    read_notifications: async (a) => nativeCall("phoneAction", "notifications", JSON.stringify({ limit: a.limit || 8 })),
    look_at_screen: async (a) => {
      const n = native();
      if (!n || typeof n.captureScreen !== "function") return { ok: false, error: "Screen capture only works in the Android app." };
      const delay = a.delay_seconds === undefined || a.delay_seconds === null ? 5 : clamp(a.delay_seconds, 0, 20);
      if (!n.screenActive()) {
        const st = await nativeCall("startScreenShare");
        if (!st.ok) return { ok: false, error: "The user did not allow screen sharing." };
      }
      const r = await nativeCall("captureScreen", Math.round(delay * 1000));
      if (!r.ok) return { ok: false, error: r.error || "Screen capture failed." };
      return { ok: true, note: `Screenshot attached (captured after ${delay}s).`, _image: r.image };
    },
  };

  function systemInstruction(coding, provider) {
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
- Keep conversational replies SHORT (1-3 sentences) and natural when read aloud, unless the user asks for detail; put code inside markdown code blocks.
- Never read out error codes, JSON or technical error text. If a tool fails, say in one short friendly sentence what went wrong.

YOUR SUPERPOWERS & RULES:
1. **Knowledge & help**: answer questions, explain, translate, plan, write, and help with code as an expert senior developer. ${provider === "groq" ? "You have no internet search in this mode: for very recent events say you may not know." : "Use Google Search for anything current (news, prices, weather, scores, recent facts) when that tool is available."}
2. **Phone actions**: open websites (open_url), play a song/video directly on YouTube (play_youtube), check the phone (get_device_status).${native() && typeof native().phoneAction === "function" ? "\n   - Phone control: open_app (any installed app), call_contact (phone calls by contact name), phone_control (flashlight, volume, Wi-Fi/Bluetooth settings), set_alarm, set_timer, read_notifications (summarise briefly). Use the tool immediately when asked; do not just describe how to do it." : ""}${native() && typeof native().findContact === "function" ? "\n   - WhatsApp: to message someone use send_whatsapp with their NAME (Sinhala or English, add alt_names with likely spellings). NEVER ask for a phone number: the contacts are searched automatically. Always get a clear yes from the user before the final send (the tool enforces it), and say honestly that WhatsApp opens with the message ready if the user still has to press Send." : ""}${native() && typeof native().captureScreen === "function" ? "\n   - You can SEE the phone screen with look_at_screen (the user must allow screen sharing). Use it whenever they ask what is on their screen / in another app. Tell them in one short sentence that you are about to look, then describe what you see." : ""}
3. **Long-term memory & reminders**:
   - Whenever ${user} shares personal details, preferences, goals, birthdays, projects, habits, or says "remember this" / "mathaka thiyaaganna", IMMEDIATELY call remember_fact.
   - When asked about past facts, check recall_memories if it is not already in the memory list below.
   - When asked to remind them ("mata mathak karanna..."), convert relative times (like "in 15 minutes", "tomorrow 8am", "hawasa 5ta") into an exact local ISO datetime (YYYY-MM-DDTHH:MM:SS) using the current time ${nowText()}, then call schedule_reminder.
4. **Honesty about limits**: you are not connected to the Windows PC right now, so you cannot control the PC, its files or its apps. If asked, say that works only when the phone app is linked to the PC (PC mode). Never pretend an action succeeded if a tool failed.

SAVED LONG-TERM MEMORIES ABOUT ${user.toUpperCase()}:
${Memory.coreContext(provider === "groq" ? 10 : 25)}

ACTIVE REMINDERS:
${reminders}${codingNote}`;
  }

  // ---------------------------------------------------------------
  // Providers: Google Gemini (AIza...) and Groq (gsk_...)
  // ---------------------------------------------------------------
  const GROQ = "https://api.groq.com/openai/v1";
  // 70B is the best at tool calls and has a bigger free token budget (12k/min) than gpt-oss-120b (8k/min, which caused the 429s).
  const GROQ_CHAT_MODEL = "llama-3.3-70b-versatile";
  const GROQ_FAST_MODEL = "llama-3.1-8b-instant";
  const GROQ_CODING_MODEL = "llama-3.3-70b-versatile";
  // Tried in this order when a model is rate limited (429), too big (413), overloaded (5xx) or missing (404). No waiting.
  const GROQ_FALLBACKS = [GROQ_CHAT_MODEL, GROQ_FAST_MODEL, "openai/gpt-oss-20b", "meta-llama/llama-4-scout-17b-16e-instruct", "qwen/qwen3-32b"];
  const GROQ_DEFAULT_MODELS = [GROQ_CHAT_MODEL, GROQ_FAST_MODEL, "openai/gpt-oss-20b"];
  // Saved by older versions after an automatic model switch; too slow / too small a token budget for voice chat.
  const GROQ_AVOID = /gpt-oss-120b/i;
  const PROVIDER_NAME = { gemini: "Gemini", groq: "Groq" };

  // The key decides the provider. A gsk_ key is NEVER sent to Google, an AIza key is never sent to Groq.
  const providerOf = (key) => (String(key || "").trim().startsWith("gsk_") ? "groq" : "gemini");

  class ApiError extends Error {
    constructor(message, status, provider) {
      super(message);
      this.status = status;
      this.provider = provider;
    }
  }

  async function httpJson(provider, url, headers, body, method) {
    const ctl = new AbortController();
    const timer = setTimeout(() => ctl.abort(), 90000);
    let resp;
    try {
      resp = await realFetch(url, {
        method,
        headers,
        body: body ? JSON.stringify(body) : undefined,
        signal: ctl.signal,
      });
    } catch (e) {
      throw new ApiError(e.name === "AbortError" ? "Request timed out after 90 s" : `Network error: ${e.message || e}`, 0, provider);
    } finally {
      clearTimeout(timer);
    }
    const raw = await resp.text();
    let data = null;
    try { data = JSON.parse(raw); } catch (_) {}
    if (!resp.ok) {
      let m = data && data.error ? data.error.message || data.error : "";
      if (!m) m = raw.slice(0, 500) || resp.statusText || "(empty response)";
      const err = new ApiError(typeof m === "string" ? m : JSON.stringify(m), resp.status, provider);
      err.raw = raw.slice(0, 1500);
      console.error(`[LEO] ${provider} HTTP ${resp.status}:`, raw.slice(0, 1500));
      throw err;
    }
    return data;
  }

  function geminiPost(path, body, key, method = "POST") {
    if (providerOf(key) === "groq") throw new ApiError("Refusing to send a Groq (gsk_) key to the Gemini API.", 0, "gemini");
    const headers = { "x-goog-api-key": key };
    if (method === "POST") headers["Content-Type"] = "application/json";
    return httpJson("gemini", GEMINI + path, headers, method === "POST" ? body : null, method);
  }

  function groqPost(path, body, key, method = "POST") {
    if (providerOf(key) !== "groq") throw new ApiError("Refusing to send a non-Groq key to the Groq API.", 0, "groq");
    const headers = { Authorization: `Bearer ${key}` };
    if (method === "POST") headers["Content-Type"] = "application/json";
    return httpJson("groq", GROQ + path, headers, method === "POST" ? body : null, method);
  }

  async function listGroqModels(key) {
    try {
      const d = await groqPost("/models", null, key, "GET");
      const ids = (d.data || [])
        .filter((m) => m.active !== false)
        .map((m) => m.id)
        .filter((id) => !/whisper|guard|tts|playai|orpheus|embed/i.test(id));
      if (ids.length) {
        const ordered = GROQ_DEFAULT_MODELS.filter((m) => ids.includes(m));
        ids.sort().forEach((m) => { if (!ordered.includes(m)) ordered.push(m); });
        return ordered;
      }
    } catch (_) {}
    return GROQ_DEFAULT_MODELS.slice();
  }

  async function listModels(key) {
    if (!key) return DEFAULT_MODELS.slice();
    if (providerOf(key) === "groq") return listGroqModels(key);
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

  // Shows the exact HTTP status and provider message (no masking, never re-opens the key popup).
  function friendlyError(e) {
    const where = PROVIDER_NAME[e && e.provider] || "API";
    const status = e && e.status ? e.status : "network";
    const msg = String((e && e.message) || e);
    return `API Error (${status}): ${msg}\n[${where}${e && e.model ? ", model " + e.model : ""}]`;
  }

  // What LEO may SAY out loud when something fails: one short friendly sentence, never the raw API error.
  function softSpoken(userText, why) {
    const si = cfg.preferred_language === "si" || /[\u0D80-\u0DFF]/.test(String(userText || ""));
    if (why === "rate") {
      return si ? "සමාවෙන්න, දැන් ටිකක් busy. තත්පර කීපයකින් ආයෙත් කියන්න." : "Sorry, I'm a bit busy right now. Please ask me again in a few seconds.";
    }
    return si ? "සමාවෙන්න, දැන් පොඩි ප්‍රශ්නයක්. ටිකකින් ආයෙත් try කරන්න." : "Sorry, I'm having a little trouble right now. Please try again in a moment.";
  }
  const shortErr = (s, n) => { s = String(s || ""); return s.length > n ? s.slice(0, n - 1).trimEnd() + "\u2026" : s; };
  // Per-model cool-down after a 429, so the next request skips it instead of failing again.
  const cooling = {};
  function coolDown(model, e) {
    let ms = 20000;
    const m = /try again in\s+([\d.]+)\s*(ms|s|m)/i.exec(String(e && e.message || ""));
    if (m) ms = parseFloat(m[1]) * (m[2] === "ms" ? 1 : m[2] === "m" ? 60000 : 1000) + 500;
    cooling[model] = Date.now() + Math.min(Math.max(ms, 3000), 60000);
  }
  const isCooling = (model) => (cooling[model] || 0) > Date.now();
  const isRetryable = (e) => e && (e.status === 429 || e.status === 413 || e.status === 500 || e.status === 502 || e.status === 503 || e.status === 504 || /rate.?limit|overloaded|capacity|too many requests|request too large/i.test(String(e.message || "")));
  const clipMsg = (t, n) => { t = String(t == null ? "" : t); return t.length > n ? t.slice(0, n) + "\u2026" : t; };

  // When the saved model names belong to the other provider, switch to this provider's defaults.
  function normalizeModels() {
    const key = cfg.gemini_api_key.trim();
    if (!key) return;
    const groq = providerOf(key) === "groq";
    const isGemini = (m) => /^gemini-/i.test(m || "");
    if (groq) {
      if (!cfg.model_name || isGemini(cfg.model_name) || GROQ_AVOID.test(cfg.model_name)) cfg.model_name = GROQ_CHAT_MODEL;
      if (!cfg.coding_model_name || isGemini(cfg.coding_model_name) || GROQ_AVOID.test(cfg.coding_model_name)) cfg.coding_model_name = GROQ_CODING_MODEL;
    } else {
      if (!isGemini(cfg.model_name)) cfg.model_name = DEFAULT_CFG.model_name;
      if (!isGemini(cfg.coding_model_name)) cfg.coding_model_name = DEFAULT_CFG.coding_model_name;
    }
  }

  function buildContents(userText) {
    const hist = Chat.recent(9).slice(0, -1); // current message was just added; short history keeps every request small
    const contents = [];
    for (const m of hist) {
      const role = m.role === "user" ? "user" : "model";
      const last = contents[contents.length - 1];
      const txt = clipMsg(m.content, 600);
      if (last && last.role === role) last.parts[0].text += "\n" + txt;
      else contents.push({ role, parts: [{ text: txt }] });
    }
    while (contents.length && contents[0].role !== "user") contents.shift();
    const last = contents[contents.length - 1];
    if (last && last.role === "user") last.parts[0].text += "\n" + userText;
    else contents.push({ role: "user", parts: [{ text: userText }] });
    return contents;
  }

  async function execTool(name, args, tools_used) {
    emit({ type: "tool", name, args });
    let result;
    try {
      const fn = TOOL_IMPL[name];
      result = fn ? await fn(args) : { ok: false, error: `Unknown tool '${name}'.` };
    } catch (err) {
      result = { ok: false, error: String((err && err.message) || err) };
    }
    if (result && typeof result === "object" && result._image) {
      pendingImages.push(result._image);
      delete result._image; // the picture goes to the model as an image, not as text
    }
    if (result && typeof result === "object" && !Array.isArray(result) && result.ok === undefined && result.status === undefined) result.ok = true;
    tools_used.push({ name, args, result });
    emit({ type: "tool_result", name, result });
    return result;
  }

  // ---- Gemini ----
  async function runGemini(userText, coding, key) {
    let model = (coding ? cfg.coding_model_name || cfg.model_name : cfg.model_name) || DEFAULT_MODELS[0];
    if (!/^gemini-/i.test(model)) model = DEFAULT_MODELS[0];
    const contents = buildContents(userText);
    const tools_used = [];
    pendingImages = [];
    let finalText = "";
    let useSearch = searchComboOk();
    let triedFallbackModel = false;
    let rateSwitches = 0;

    for (let step = 0; step < 8; step++) {
      emit({ type: "state", state: "thinking", detail: `Using ${model}...` });
      const body = {
        systemInstruction: { parts: [{ text: systemInstruction(coding, "gemini") }] },
        contents,
        tools: useSearch ? [{ functionDeclarations: toolDecls() }, { googleSearch: {} }] : [{ functionDeclarations: toolDecls() }],
        generationConfig: { temperature: coding ? 0.4 : 0.7 },
      };
      let data;
      try {
        data = await geminiPost(`/models/${model}:generateContent`, body, key);
      } catch (e) {
        e.model = model;
        if (e.status === 400 && useSearch && /tool|search|function/i.test(e.message) && !/api key/i.test(e.message)) {
          useSearch = false; // this model can't mix Google Search with function calls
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
        if ((e.status === 429 || e.status === 503 || e.status === 500) && rateSwitches < 3) {
          rateSwitches++;
          const alt = DEFAULT_MODELS.concat(await listModels(key)).find((m) => m !== model && /^gemini-/i.test(m) && !isCooling(m));
          if (e.status === 429) coolDown(model, e);
          if (alt) { model = alt; step--; continue; }
        }
        return { ok: false, needs_api_key: false, reply: friendlyError(e), spoken: softSpoken(userText, e.status === 429 ? "rate" : ""), tools_used };
      }

      const cand = data.candidates && data.candidates[0];
      if (!cand || !cand.content) {
        const why = (data.promptFeedback && data.promptFeedback.blockReason) || (cand && cand.finishReason) || "";
        if (why && why !== "STOP") finalText = `Gemini ඒ ඉල්ලීමට පිළිතුරක් දුන්නේ නෑ (${why}). වෙන විදිහකට අහලා බලන්න Sir.`;
        break;
      }
      contents.push(cand.content); // keep the whole content (thought signatures etc.)
      const parts = cand.content.parts || [];
      const calls = parts.filter((p) => p.functionCall);
      if (!calls.length) {
        finalText = parts.filter((p) => p.text && !p.thought).map((p) => p.text).join("").trim();
        break;
      }
      const responses = [];
      for (const p of calls) {
        const result = await execTool(p.functionCall.name, p.functionCall.args || {}, tools_used);
        responses.push({ functionResponse: { name: p.functionCall.name, response: { result } } });
      }
      contents.push({ role: "user", parts: responses });
      if (pendingImages.length) {
        const imgParts = pendingImages.splice(0).map((data) => ({ inlineData: { mimeType: "image/jpeg", data } }));
        contents.push({ role: "user", parts: [{ text: "Here is the screenshot of the user's phone screen, captured just now:" }, ...imgParts] });
      }
    }
    return { ok: true, reply: finalText, tools_used, model };
  }

  // ---- Groq (OpenAI-compatible chat completions) ----
  const lowerTypes = (o) =>
    Array.isArray(o)
      ? o.map(lowerTypes)
      : o && typeof o === "object"
      ? Object.fromEntries(Object.entries(o).map(([k, v]) => [k, k === "type" && typeof v === "string" ? v.toLowerCase() : lowerTypes(v)]))
      : o;

  let visionModelCache = "";
  async function groqVisionModel(key) {
    if (visionModelCache) return visionModelCache;
    let ids = [];
    try {
      const d = await groqPost("/models", null, key, "GET");
      ids = (d.data || []).filter((m) => m.active !== false).map((m) => m.id);
    } catch (_) {}
    const pick =
      ids.find((m) => /llama-4-scout/i.test(m)) ||
      ids.find((m) => /llama-4-maverick/i.test(m)) ||
      ids.find((m) => /vision|-vl\b/i.test(m));
    visionModelCache = pick || "";
    return visionModelCache;
  }

  function groqModel(coding) {
    const want = coding ? cfg.coding_model_name : cfg.model_name;
    if (want && !/^gemini-/i.test(want) && !GROQ_AVOID.test(want)) return want;
    if (want && GROQ_AVOID.test(want)) { // heal the saved setting once
      if (coding) cfg.coding_model_name = GROQ_CODING_MODEL; else cfg.model_name = GROQ_CHAT_MODEL;
      try { saveCfg(); } catch (_) {}
    }
    return coding ? GROQ_CODING_MODEL : GROQ_CHAT_MODEL;
  }

  async function runGroq(userText, coding, key) {
    // Fallback chain: the chosen model first, then the others. A 429 never makes the user wait: just move on.
    const chain = [];
    for (const m of [groqModel(coding)].concat(GROQ_FALLBACKS)) if (m && !chain.includes(m) && !GROQ_AVOID.test(m)) chain.push(m);
    const dead = new Set(); // models that do not exist / not allowed for this key
    const pick = (cur) => {
      const ok = chain.filter((m) => !dead.has(m) && m !== cur);
      return ok.find((m) => !isCooling(m)) || null;
    };
    let model = chain.find((m) => !isCooling(m)) || chain[0];
    let histN = 7; // messages of history; shrinks when a request is "too large"
    const build = () => {
      const msgs = [{ role: "system", content: systemInstruction(coding, "groq") }];
      for (const m of Chat.recent(histN + 1).slice(0, -1)) {
        msgs.push({ role: m.role === "user" ? "user" : "assistant", content: clipMsg(m.content, coding ? 1200 : 500) });
      }
      msgs.push({ role: "user", content: userText });
      return msgs;
    };
    let messages = build();
    const tools = toolDecls().map((d) => ({
      type: "function",
      function: { name: d.name, description: d.description, parameters: lowerTypes(d.parameters) },
    }));
    const tools_used = [];
    pendingImages = [];
    let finalText = "";
    let useTools = true;
    let lastErr = null;
    let sawRate = false;
    let switches = 0;

    for (let step = 0; step < 10; step++) {
      emit({ type: "state", state: "thinking", detail: `Using ${model} (Groq)...` });
      // Groq counts max_tokens as part of the per-minute budget, so keep it small for spoken answers.
      const body = { model, messages, temperature: coding ? 0.4 : 0.6, max_tokens: coding ? 1500 : 500 };
      if (useTools) {
        body.tools = tools;
        body.tool_choice = "auto";
      }
      let data;
      try {
        data = await groqPost("/chat/completions", body, key);
      } catch (e) {
        e.model = model;
        lastErr = e;
        // Llama sometimes emits a malformed tool call: answer without tools instead of failing.
        if (e.status === 400 && useTools && /tool_use_failed|failed_generation|tool call/i.test(e.message + (e.raw || ""))) {
          useTools = false;
          step--;
          continue;
        }
        // Model retired / not enabled for this key.
        if (e.status === 404 || /decommission|model_not_found|does not exist|do not have access|not found/i.test(e.message)) {
          dead.add(model);
          const next = pick(model) || (await listGroqModels(key)).find((m) => !dead.has(m) && m !== model && !GROQ_AVOID.test(m));
          if (next && switches++ < 6) {
            if (!chain.includes(next)) chain.push(next);
            model = next;
            step--;
            continue;
          }
        }
        // Rate limit / too big / overloaded: switch to the next model immediately (no waiting).
        if (isRetryable(e) && switches < 8) {
          if (e.status === 429 || /rate.?limit/i.test(e.message)) { sawRate = true; coolDown(model, e); }
          if (e.status === 413 || /request too large/i.test(e.message)) {
            histN = Math.max(0, histN - 4);
            if (!tools_used.length) messages = build(); // rebuild with less history (only before any tool ran)
            useTools = useTools && histN > 0; // last resort: drop the tool list too
          }
          const next = pick(model);
          if (next) {
            switches++;
            console.warn(`[LEO] ${model} -> ${e.status}; switching to ${next}`);
            model = next;
            step--;
            continue;
          }
          // Everything is cooling down: wait a moment for the soonest one (max 4 s), once.
          if (sawRate && switches < 8) {
            const soonest = chain.filter((m) => !dead.has(m)).sort((x, y) => (cooling[x] || 0) - (cooling[y] || 0))[0];
            const wait = Math.min(4000, Math.max(0, (cooling[soonest] || 0) - Date.now()));
            if (soonest && wait > 0) {
              switches = 8; // only once
              await new Promise((r) => setTimeout(r, wait));
              model = soonest;
              step--;
              continue;
            }
          }
        }
        const rate = sawRate || e.status === 429;
        return {
          ok: false,
          needs_api_key: false,
          reply: rate ? `${shortErr(softSpoken(userText, "rate"), 200)}\n\n${friendlyError(e)}` : friendlyError(e),
          spoken: softSpoken(userText, rate ? "rate" : ""),
          tools_used,
        };
      }
      const msg = data.choices && data.choices[0] && data.choices[0].message;
      if (!msg) break;
      const calls = msg.tool_calls || [];
      if (!calls.length) {
        finalText = (msg.content || "").replace(/<think>[\s\S]*?<\/think>/gi, "").trim();
        break;
      }
      messages.push({ role: "assistant", content: msg.content || "", tool_calls: calls });
      for (const c of calls) {
        const name = (c.function && c.function.name) || "";
        let args = {};
        try { args = JSON.parse((c.function && c.function.arguments) || "{}") || {}; } catch (_) {}
        const result = await execTool(name, args, tools_used);
        messages.push({ role: "tool", tool_call_id: c.id, content: clipMsg(JSON.stringify(result), 1500) });
      }
      if (pendingImages.length) {
        // Text-only Llama models cannot see pictures: switch to a Groq vision model for the rest of this turn.
        const vm = await groqVisionModel(key);
        if (!vm) {
          return {
            ok: false,
            needs_api_key: false,
            reply: "API Error: no Groq vision model is available for this key, so I cannot read screenshots. Use a Gemini (AIza...) key for screen questions.",
            spoken: softSpoken(userText, ""),
            tools_used,
          };
        }
        model = vm;
        const content = [{ type: "text", text: "Here is the screenshot of the user's phone screen, captured just now:" }];
        for (const data of pendingImages.splice(0)) content.push({ type: "image_url", image_url: { url: "data:image/jpeg;base64," + data } });
        messages.push({ role: "user", content });
      }
    }
    return { ok: true, reply: finalText, tools_used, model };
  }

  async function agentChat(userText, coding) {
    reloadFromStorage();
    turnNo++;
    const key = cfg.gemini_api_key.trim();
    if (!key) {
      return {
        ok: false,
        needs_api_key: true,
        reply: "මට වැඩ කරන්න API Key එකක් ඕනෙ Sir! Settings icon එක click කරලා Gemini (AIza...) හෝ Groq (gsk_...) key එකක් paste කරන්න.",
        tools_used: [],
      };
    }
    Chat.add("user", userText);
    const quick = await waQuickAnswer(userText);
    if (quick) {
      Chat.add("assistant", quick.reply, quick.tools_used || []);
      return quick;
    }
    const out = providerOf(key) === "groq" ? await runGroq(userText, coding, key) : await runGemini(userText, coding, key);
    if (!out.ok) { // exact error text goes to the chat (shown, never spoken); the key popup is NOT reopened
      if (!out.spoken) out.spoken = softSpoken(userText, "");
      return out;
    }
    const reply = out.reply || "හරි Sir, මම වැඩේ complete කළා.";
    Chat.add("assistant", reply, out.tools_used);
    quickMemoryCapture(userText, key, out.model); // runs in the background
    if (document.hidden) Notify.show("LEO", reply.replace(/```[\s\S]*?```/g, " [code] ").slice(0, 180), false);
    return { ok: true, reply, tools_used: out.tools_used, model: out.model };
  }

  async function quickMemoryCapture(userText, key, model) {
    const cues = /\b(my name|i am|i'm|i live|i work|i like|i love|i prefer|my birthday|mage nama|mama inne|mama kamathi|remember|mathaka)\b/i;
    if (userText.length < 12 || !cues.test(userText)) return;
    const prompt =
      "Extract ONLY genuinely lasting personal facts, preferences, or life/project details from this user message. " +
      `Return JSON array of strings (max 2 short facts), or [] if nothing permanent.\nUser message: ${userText}`;
    try {
      let facts;
      if (providerOf(key) === "groq") {
        const d = await groqPost(
          "/chat/completions",
          {
            model: GROQ_FAST_MODEL,
            messages: [{ role: "user", content: prompt.replace("Return JSON array of strings (max 2 short facts), or [] if nothing permanent.", 'Return a JSON object {"facts": [up to 2 short strings]} (empty array if nothing permanent).') }],
            response_format: { type: "json_object" },
            temperature: 0.1,
          },
          key
        );
        facts = (JSON.parse(d.choices[0].message.content) || {}).facts;
      } else {
        const d = await geminiPost(
          `/models/${model}:generateContent`,
          { contents: [{ role: "user", parts: [{ text: prompt }] }], generationConfig: { responseMimeType: "application/json", temperature: 0.1 } },
          key
        );
        facts = JSON.parse(d.candidates[0].content.parts.map((p) => p.text || "").join(""));
      }
      if (Array.isArray(facts)) {
        for (const f of facts.slice(0, 2)) {
          if (typeof f === "string" && f.trim().length > 4) Memory.remember({ fact: f.trim(), category: "auto-profile", importance: 3 });
        }
        emit({ type: "memories", memories: Memory.recall({ limit: 50 }) });
      }
    } catch (_) {}
  }

  // -------------------------------------------------------------------
  // /api/* router (what server.py does on the PC)
  // -------------------------------------------------------------------
  async function systemInfo() {
    let bat = "";
    try {
      if (navigator.getBattery) {
        const b = await navigator.getBattery();
        bat = `BAT ${Math.round(b.level * 100)}%${b.charging ? "⚡" : ""}`;
      }
    } catch (_) {}
    return {
      cpu_label: bat || "PHONE",
      ram_label: navigator.onLine ? "ONLINE" : "OFFLINE",
      cpu_percent: 0,
      ram_percent: 0,
      time: localIso(new Date()),
    };
  }

  function greeting() {
    return cfg.preferred_language === "en"
      ? `Hi ${cfg.user_name}! I am LEO, online and ready. How can I help you today?`
      : `හලෝ ${cfg.user_name}! මම LEO. අද මම ඔයාට මොනවද කරන්න ඕනේ?`;
  }

  async function route(method, sub, body) {
    const parts = sub.split("/").filter(Boolean);
    const head = parts[0];
    const memories = () => Memory.recall({ limit: 50 });
    const reminders = () => Reminders.list(true);

    if (head === "state") {
      return {
        config: safeConfig(),
        system: await systemInfo(),
        memories: memories(),
        reminders: reminders(),
        history: Chat.recent(30).map((m) => ({ role: m.role, content: m.content })),
      };
    }
    if (head === "models") return { ok: true, models: await listModels(cfg.gemini_api_key.trim()) };
    if (head === "chat") {
      const text = String(body.text || "").trim();
      if (!text) return { ok: false, error: "Empty prompt." };
      emit({ type: "state", state: "thinking", detail: "LEO is thinking..." });
      const res = await agentChat(text, Boolean(body.coding_mode));
      const speak = body.speak !== undefined ? Boolean(body.speak) : cfg.voice_enabled;
      emit({ type: "state", state: "idle", detail: "Ready" });
      return Object.assign({}, res, {
        audio_url: speak ? (res.ok ? (res.reply ? ttsUrl(res.reply) : "") : res.spoken ? ttsUrl(res.spoken) : "") : "",
        memories: memories(),
        reminders: reminders(),
      });
    }
    if (head === "greeting") {
      const g = greeting();
      return { ok: true, greeting: g, audio_url: cfg.voice_enabled ? ttsUrl(g) : "" };
    }
    if (head === "voice-listen") {
      return { ok: false, error: "Voice input needs the phone's speech recognizer. Use the app (or Chrome) and allow the microphone." };
    }
    if (head === "memories") {
      if (method === "POST") {
        const res = Memory.remember(body);
        return { ok: true, result: res, memories: memories() };
      }
      if (method === "DELETE") return { ok: Memory.forget(parts[1]), memories: memories() };
    }
    if (head === "reminders") {
      if (method === "POST") {
        try {
          const res = Reminders.add(body);
          return { ok: true, result: res, reminders: reminders() };
        } catch (e) {
          return { ok: false, error: e.message, _status: 400 };
        }
      }
      if (method === "PATCH") return { ok: Reminders.setStatus(parts[1], String(body.status || "completed")), reminders: reminders() };
      if (method === "DELETE") return { ok: Reminders.remove(parts[1]), reminders: reminders() };
    }
    if (head === "settings") {
      for (const f of ["user_name", "honorific", "preferred_language", "model_name", "coding_model_name"]) {
        if (typeof body[f] === "string") cfg[f] = body[f].trim();
      }
      for (const f of ["voice_enabled", "auto_listen", "wake_word_enabled", "barge_in"]) {
        if (f in body) cfg[f] = Boolean(body[f]);
      }
      if (typeof body.gemini_api_key === "string" && body.gemini_api_key.trim()) cfg.gemini_api_key = body.gemini_api_key.trim();
      normalizeModels();
      saveCfg();
      return { ok: true, config: safeConfig() };
    }
    if (head === "clear-chat") {
      Chat.clear();
      return { ok: true };
    }
    if (head === "window") return { ok: true };
    if (head === "remote-info") return { ok: true, enabled: false, active: false, urls: [], qr_svg: "" };
    return { ok: false, error: `Unknown endpoint /api/${sub}`, _status: 404 };
  }

  // -------------------------------------------------------------------
  // Backend detection + fetch shim
  // -------------------------------------------------------------------
  let modePromise = null;
  function detectMode() {
    if (modePromise) return modePromise;
    modePromise = (async () => {
      const n = native();
      if (n) return n.mode() === "pc" ? "remote" : "local";
      if (FORCE_LOCAL) return "local";
      const ctl = new AbortController();
      const timer = setTimeout(() => ctl.abort(), 2500);
      try {
        const r = await realFetch("/api/state", { cache: "no-store", signal: ctl.signal });
        if ((r.headers.get("content-type") || "").includes("json")) return "remote"; // real LEO server (even if locked)
      } catch (_) {
      } finally {
        clearTimeout(timer);
      }
      return "local";
    })();
    modePromise.then((m) => {
      if (m === "local") {
        document.body.classList.add("standalone", "remote");
        const hint = document.querySelector("#apiKeyHint");
        if (hint && !hint.textContent.includes("Saved")) hint.textContent = "(stored only on this phone)";
      }
    });
    return modePromise;
  }

  window.fetch = async function (input, init) {
    let url;
    try {
      url = new URL(typeof input === "string" ? input : input.url, location.href);
    } catch (_) {
      return realFetch(input, init);
    }
    const idx = url.pathname.indexOf("/api/");
    if (url.origin !== location.origin || idx === -1) return realFetch(input, init);
    if ((await detectMode()) === "remote") return realFetch(input, init);
    const method = ((init && init.method) || (typeof input !== "string" && input.method) || "GET").toUpperCase();
    let body = {};
    try {
      if (init && init.body) body = JSON.parse(init.body);
    } catch (_) {}
    try {
      const out = await route(method, url.pathname.slice(idx + 5), body);
      const status = out && out._status ? out._status : 200;
      if (out && out._status) delete out._status;
      return jsonResponse(out, status);
    } catch (e) {
      return jsonResponse({ ok: false, error: String(e && e.message || e) }, 500);
    }
  };

  window.LeoStandalone = {
    isLocal: async () => (await detectMode()) === "local",
    subscribe: (fn) => listeners.add(fn),
    speak: (audioUrl) => TTS.speak(decodeURIComponent(String(audioUrl).slice("leo-tts:".length))),
    stopSpeak: () => TTS.stop(),
    reload: reloadFromStorage,
    exportData: () => JSON.stringify({ cfg: Object.assign({}, cfg, { gemini_api_key: "" }), db }),
  };

  // Start the reminder loop once the page knows which mode it is in.
  detectMode().then((m) => {
    if (m === "local") {
      if (!HEADLESS) {
        Reminders.sync();
        Reminders.tick();
      }
    }
  });
})();
