/* LEO Holographic HUD Frontend Controller */

const state = {
  config: {},
  agentState: "idle", // idle | listening | thinking | speaking
  codingMode: false,
  voiceEnabled: true,
  isListening: false,
  audioLevel: 0,
  freqBins: new Array(48).fill(0),
  ws: null,
  audioCtx: null,
  analyser: null,
  dataArray: null,
  greeted: false,
};

const el = (id) => document.getElementById(id);

const audioEl = el("leoAudio");
const avatarImg = el("avatarImg");
const avatarRig = el("avatarRig");
const avatarAura = el("avatarAura");
const captionText = el("captionText");
const liveToolChips = el("liveToolChips");
const statusDot = el("statusDot");
const statusPill = el("statusPill");
const chatFeed = el("chatFeed");
const promptInput = el("promptInput");
const btnSend = el("btnSend");
const btnMic = el("btnMic");
const micLabel = el("micLabel");
const avatarVideo = el("avatarVideo");
const greetVideo = el("greetVideo");
const btnHandsFree = el("btnHandsFree");

const isLocalClient = ["127.0.0.1", "localhost", "[::1]"].includes(location.hostname) && !window.LEO_FORCE_LOCAL;
if (!isLocalClient) document.body.classList.add("remote");

// -------------------------------------------------------------------
// Talking-head video: greeting wave + talking loop (speed follows her voice)
// -------------------------------------------------------------------
let videoOk = true;
let greetPlaying = false;
for (const v of [avatarVideo, greetVideo]) {
  v.addEventListener("error", () => {
    videoOk = false;
    v.classList.remove("on");
  });
}

function syncAvatarVideo() {
  if (videoOk && state.agentState === "speaking" && !greetPlaying) {
    avatarVideo.classList.add("on");
    avatarVideo.play().catch(() => {});
  } else {
    avatarVideo.classList.remove("on");
    clearTimeout(avatarVideo._t);
    avatarVideo._t = setTimeout(() => {
      if (!avatarVideo.classList.contains("on")) avatarVideo.pause();
    }, 350);
  }
}

function playGreetVideo() {
  if (!videoOk) return false;
  greetPlaying = true;
  avatarVideo.classList.remove("on");
  greetVideo.currentTime = 0;
  greetVideo.classList.add("on");
  greetVideo.play().catch(endGreetVideo);
  return true;
}

function endGreetVideo() {
  greetPlaying = false;
  greetVideo.classList.remove("on");
  greetVideo.pause();
  syncAvatarVideo();
}
greetVideo.addEventListener("ended", endGreetVideo);

// -------------------------------------------------------------------
// Hands-free conversation state (see "Hands-free engine" section below)
// -------------------------------------------------------------------
const ACTIVE_MS = 60000; // after "Hey Leo", stay in conversation this long
const hf = {
  on: false,
  engine: "browser", // browser (Web Speech API) | python (PC microphone fallback)
  rec: null,
  restartT: null,
  activeUntil: 0,
  ignoreUntil: 0,
  speakStart: 0,
  pyRunning: false,
  lastErr: "",
  errCount: 0,
  paused: false, // Android app is in the background (and the wake-word service is off)
  wantOn: null, // hands-free start waiting for the microphone permission dialog
  idle: 0,
  softErr: 0,
};

const nativeApp = () => (window.LeoNative && typeof window.LeoNative.hasMicPermission === "function" ? window.LeoNative : null);
// Android app: the always-on voice loop (wake word "Leo", chime, STT, brain, TTS) runs in WakeWordService, so it also
// works with the screen off. The page only starts/stops it and mirrors what it hears and says.
const svcVoice = () => {
  const n = window.LeoNative;
  try { return n && typeof n.voiceStart === "function" && n.mode() !== "pc" ? n : null; } catch (_) { return null; }
};
const voiceLang = () => (state.config.preferred_language === "en" ? "en-US" : "si-LK");
const micGranted = () => {
  const n = nativeApp();
  try { return !n || n.hasMicPermission(); } catch (_) { return true; }
};
// Tell the Android app whether hands-free / the "Leo" wake word are on (it runs the foreground service + echo guard).
function syncNativeListenMode() {
  const n = window.LeoNative;
  if (n && typeof n.setListenMode === "function") {
    try { n.setListenMode(Boolean(hf.on), Boolean(state.config.wake_word_enabled), state.config.barge_in !== false); } catch (_) {}
  }
}
function hfLog(msg) {
  console.log("[LEO] " + msg);
  (window.__leoLog = window.__leoLog || []).push(new Date().toISOString().slice(11, 19) + " " + msg);
  if (window.__leoLog.length > 80) window.__leoLog.shift();
}

// -------------------------------------------------------------------
// Holographic HUD Canvas (Rotating Rings + Emitter Base + Waveform)
// -------------------------------------------------------------------
const canvas = el("hudCanvas");
const ctx = canvas.getContext("2d");
const particles = Array.from({ length: 42 }, () => ({
  angle: Math.random() * Math.PI * 2,
  radius: 120 + Math.random() * 140,
  speed: (Math.random() - 0.5) * 0.006,
  size: 1 + Math.random() * 2,
  alpha: 0.25 + Math.random() * 0.55,
}));

function resizeCanvas() {
  const rect = canvas.parentElement.getBoundingClientRect();
  const dpr = window.devicePixelRatio || 1;
  canvas.width = rect.width * dpr;
  canvas.height = rect.height * dpr;
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
}
window.addEventListener("resize", resizeCanvas);

function setupAudioAnalyser() {
  if (state.audioCtx) return;
  try {
    const AudioContext = window.AudioContext || window.webkitAudioContext;
    state.audioCtx = new AudioContext();
    const src = state.audioCtx.createMediaElementSource(audioEl);
    state.analyser = state.audioCtx.createAnalyser();
    state.analyser.fftSize = 128;
    src.connect(state.analyser);
    state.analyser.connect(state.audioCtx.destination);
    state.dataArray = new Uint8Array(state.analyser.frequencyBinCount);
  } catch (e) {
    // Fallback if WebAudio blocked
  }
}

let tTick = 0;
function renderHudFrame() {
  tTick += 0.016;
  const w = canvas.clientWidth;
  const h = canvas.clientHeight;
  ctx.clearRect(0, 0, w, h);

  // Sample audio amplitude if speaking
  let level = 0;
  if (state.agentState === "speaking" && state.analyser && state.dataArray && !state.ttsActive) {
    state.analyser.getByteFrequencyData(state.dataArray);
    let sum = 0;
    for (let i = 0; i < 48; i++) {
      const val = (state.dataArray[i] || 0) / 255;
      state.freqBins[i] = state.freqBins[i] * 0.55 + val * 0.45;
      sum += val;
    }
    level = sum / 48;
  } else if (state.agentState === "speaking") {
    level = 0.28 + Math.abs(Math.sin(tTick * 9)) * 0.35;
    for (let i = 0; i < 48; i++) {
      state.freqBins[i] = Math.abs(Math.sin(tTick * 8 + i * 0.45)) * 0.6;
    }
  } else if (state.agentState === "thinking") {
    level = 0.16;
    for (let i = 0; i < 48; i++) {
      state.freqBins[i] = 0.12 + 0.18 * Math.sin(tTick * 5 - i * 0.28);
    }
  } else if (state.agentState === "listening") {
    level = 0.22;
    for (let i = 0; i < 48; i++) {
      state.freqBins[i] = 0.16 + 0.26 * Math.abs(Math.sin(tTick * 6 + i * 0.3));
    }
  } else {
    for (let i = 0; i < 48; i++) {
      state.freqBins[i] *= 0.88;
    }
  }
  state.audioLevel = level;

  // Lip-sync approximation: the talking loop speeds up/slows down with her voice.
  if (avatarVideo.classList.contains("on")) {
    const target = 0.4 + Math.min(level, 0.5) * 3.0;
    state.vidRate = (state.vidRate || 1) * 0.85 + target * 0.15;
    avatarVideo.playbackRate = Math.max(0.3, Math.min(2.4, state.vidRate));
  }

  // Pulse avatar aura & brightness with speech
  const auraScale = 1 + level * 0.35;
  avatarAura.style.transform = `scale(${auraScale.toFixed(3)})`;
  avatarImg.style.filter = `drop-shadow(0 0 ${(22 + level * 32).toFixed(1)}px rgba(56, 226, 255, ${(0.32 + level * 0.45).toFixed(2)}))`;

  // Center of hologram rig
  const rigRect = avatarRig.getBoundingClientRect();
  const stageRect = canvas.getBoundingClientRect();
  const cx = rigRect.left - stageRect.left + rigRect.width / 2;
  const cy = rigRect.top - stageRect.top + rigRect.height / 2;
  const baseR = Math.max(150, rigRect.width * 0.52);

  const primary = state.codingMode
    ? "rgba(157, 123, 255,"
    : state.agentState === "listening"
    ? "rgba(255, 169, 77,"
    : "rgba(56, 226, 255,";

  // 1. Outer fine tick ring
  ctx.save();
  ctx.translate(cx, cy);
  ctx.rotate(tTick * 0.12);
  ctx.strokeStyle = `${primary} 0.32)`;
  ctx.lineWidth = 1.2;
  const tickR = baseR + 22;
  for (let i = 0; i < 72; i++) {
    const a = (i / 72) * Math.PI * 2;
    const len = i % 6 === 0 ? 12 : 5;
    ctx.beginPath();
    ctx.moveTo(Math.cos(a) * tickR, Math.sin(a) * tickR);
    ctx.lineTo(Math.cos(a) * (tickR + len), Math.sin(a) * (tickR + len));
    ctx.stroke();
  }
  ctx.restore();

  // 2. Counter-rotating segmented arc ring
  ctx.save();
  ctx.translate(cx, cy);
  ctx.rotate(-tTick * 0.22);
  ctx.lineWidth = 2.4;
  ctx.strokeStyle = `${primary} ${(0.45 + level * 0.4).toFixed(2)})`;
  for (let i = 0; i < 4; i++) {
    const start = i * (Math.PI / 2) + 0.16;
    const end = (i + 1) * (Math.PI / 2) - 0.18;
    ctx.beginPath();
    ctx.arc(0, 0, baseR + 6, start, end);
    ctx.stroke();
  }
  ctx.restore();

  // 3. Inner soft glow ring
  ctx.save();
  ctx.beginPath();
  ctx.arc(cx, cy, baseR - 6 + level * 8, 0, Math.PI * 2);
  ctx.strokeStyle = `${primary} 0.24)`;
  ctx.lineWidth = 1.5;
  ctx.stroke();
  ctx.restore();

  // 4. Hologram Emitter Ellipses below LEO (matching the video!)
  const emitY = cy + rigRect.height * 0.46;
  for (let ring = 0; ring < 3; ring++) {
    ctx.save();
    ctx.beginPath();
    ctx.ellipse(
      cx,
      emitY + ring * 5,
      baseR * (0.78 - ring * 0.18),
      15 - ring * 3,
      0,
      0,
      Math.PI * 2
    );
    ctx.strokeStyle = `${primary} ${(0.42 - ring * 0.1 + level * 0.25).toFixed(2)})`;
    ctx.lineWidth = ring === 0 ? 2 : 1.2;
    ctx.stroke();
    ctx.restore();
  }

  // 5. Audio Waveform Bars right under the emitter disc
  const waveY = emitY + 12;
  const barCount = 44;
  const barWidth = 4;
  const gap = 4;
  const totalW = barCount * (barWidth + gap);
  const startX = cx - totalW / 2;

  for (let i = 0; i < barCount; i++) {
    const amp = Math.max(0.06, state.freqBins[i] || 0);
    const bh = 4 + amp * 34;
    const bx = startX + i * (barWidth + gap);
    ctx.fillStyle = `${primary} ${(0.35 + amp * 0.65).toFixed(2)})`;
    ctx.fillRect(bx, waveY - bh / 2, barWidth, bh);
  }

  // 6. Floating holographic particles
  for (const p of particles) {
    p.angle += p.speed;
    const px = cx + Math.cos(p.angle) * (p.radius + level * 16);
    const py = cy + Math.sin(p.angle) * (p.radius * 0.85);
    ctx.fillStyle = `${primary} ${p.alpha})`;
    ctx.beginPath();
    ctx.arc(px, py, p.size, 0, Math.PI * 2);
    ctx.fill();
  }

  requestAnimationFrame(renderHudFrame);
}

// -------------------------------------------------------------------
// State & UI Helpers
// -------------------------------------------------------------------
function hfStandbyLabel() {
  return state.config.wake_word_enabled && !hfActive() ? 'SAY "HEY LEO"' : "HANDS-FREE";
}

function setAgentState(newState, labelText = "") {
  // In hands-free mode "idle" means "listening for the next thing you say".
  if (newState === "idle" && hf.on) {
    newState = "listening";
    labelText = hfStandbyLabel();
  }
  state.agentState = newState;
  statusDot.className = "pulse-dot " + newState;
  avatarRig.classList.toggle("speaking", newState === "speaking");
  statusPill.textContent = (labelText || newState).toUpperCase();
  syncAvatarVideo();

  if (newState === "listening") {
    micLabel.textContent = hf.on ? "Hands-free" : "Listening...";
    btnMic.classList.add("recording");
  } else {
    micLabel.textContent = "Speak";
    btnMic.classList.remove("recording");
  }
}

function setPose(pose) {
  if (pose === "wave" && playGreetVideo()) return;
  const target = pose === "wave" ? "assets/leo_avatar_wave.png" : "assets/leo_avatar_idle.png";
  if (!avatarImg.src.endsWith(target)) {
    avatarImg.src = target;
  }
}

function escapeHtml(str) {
  return str
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;");
}

function formatMessageHtml(text) {
  // Parse fenced code blocks cleanly
  const parts = text.split(/(```[\s\S]*?```)/g);
  return parts
    .map((part) => {
      if (part.startsWith("```") && part.endsWith("```")) {
        const inner = part.slice(3, -3);
        const nl = inner.indexOf("\n");
        const lang = nl > -1 ? inner.slice(0, nl).trim() || "code" : "code";
        const code = nl > -1 ? inner.slice(nl + 1) : inner;
        const safeCode = escapeHtml(code);
        return `
          <div class="code-block-wrap">
            <div class="code-block-head">
              <span>${escapeHtml(lang)}</span>
              <button class="mini-btn copy-code-btn" data-code="${encodeURIComponent(code)}">Copy</button>
            </div>
            <pre><code>${safeCode}</code></pre>
          </div>`;
      }
      let html = escapeHtml(part)
        .replace(/`([^`]+)`/g, '<span class="inline-code">$1</span>')
        .replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>")
        .replace(/\n/g, "<br>");
      return html;
    })
    .join("");
}

function appendChatMessage(role, content, tools = []) {
  const div = document.createElement("div");
  div.className = `msg ${role}`;
  const label = role === "user" ? (state.config.user_name || "You").toUpperCase() : "LEO";
  let toolsHtml = "";
  if (tools && tools.length) {
    toolsHtml =
      `<div class="tool-chips" style="justify-content:flex-start;margin-top:6px;">` +
      tools.map((t) => `<span class="tool-chip">⚡ ${escapeHtml(t.name)}</span>`).join("") +
      `</div>`;
  }
  div.innerHTML = `
    <div class="msg-role">${escapeHtml(label)}</div>
    <div class="msg-body">${formatMessageHtml(content)}</div>
    ${toolsHtml}
  `;
  chatFeed.appendChild(div);
  chatFeed.scrollTop = chatFeed.scrollHeight;
}

chatFeed.addEventListener("click", (e) => {
  const btn = e.target.closest(".copy-code-btn");
  if (!btn) return;
  const code = decodeURIComponent(btn.dataset.code || "");
  navigator.clipboard.writeText(code);
  btn.textContent = "Copied!";
  setTimeout(() => (btn.textContent = "Copy"), 1500);
});

async function playAudioUrl(url) {
  if (!url || !state.voiceEnabled) return;
  if (url.startsWith("leo-tts:") && window.LeoStandalone) {
    // On-device voice (phone text-to-speech): no audio file, so the HUD animates itself.
    audioEl.pause();
    state.ttsActive = true;
    hf.speakStart = Date.now();
    setAgentState("speaking", "SPEAKING");
    // Watchdog: if the phone's TTS engine never reports "done", don't stay in "speaking" forever
    // (in that state the hands-free mic would ignore everything you say).
    clearTimeout(state.ttsWatch);
    const spoken = decodeURIComponent(url.slice("leo-tts:".length));
    state.ttsWatch = setTimeout(() => {
      if (!state.ttsActive) return;
      hfLog("TTS watchdog: voice never finished, resetting");
      stopSpeaking();
    }, 15000 + spoken.length * 110);
    window.LeoStandalone.speak(url).then(() => {
      if (!state.ttsActive) return; // stopped or replaced
      state.ttsActive = false;
      onSpeechEnded();
    });
    return;
  }
  state.ttsActive = false;
  setupAudioAnalyser();
  if (state.audioCtx && state.audioCtx.state === "suspended") {
    await state.audioCtx.resume();
  }
  audioEl.src = url;
  hf.speakStart = Date.now();
  setAgentState("speaking", "SPEAKING");
  try {
    await audioEl.play();
  } catch (e) {
    setAgentState("idle", "STANDBY");
  }
}

function onSpeechEnded() {
  clearTimeout(state.ttsWatch);
  hf.ignoreUntil = Date.now() + 900; // ignore the room echo tail of her own voice
  setAgentState("idle", "STANDBY");
  setPose("idle");
}
audioEl.addEventListener("ended", onSpeechEnded);

function stopSpeaking() {
  // Android app: also cut off the background voice service (it owns LEO's real voice)
  try { const sv = window.LeoNative; if (sv && typeof sv.voiceHush === "function") sv.voiceHush(); } catch (_) {}
  clearTimeout(state.ttsWatch);
  audioEl.pause();
  audioEl.currentTime = 0;
  if (state.ttsActive) {
    state.ttsActive = false;
    if (window.LeoStandalone) window.LeoStandalone.stopSpeak();
  }
  hf.ignoreUntil = Date.now() + 600;
  if (greetPlaying) endGreetVideo();
  setAgentState("idle", "STANDBY");
  setPose("idle");
}

// -------------------------------------------------------------------
// API Calls & Messaging
// -------------------------------------------------------------------
async function fetchState() {
  const res = await fetch("/api/state");
  const data = await res.json();
  state.config = data.config || {};
  state.voiceEnabled = Boolean(state.config.voice_enabled);
  el("btnVoiceToggle").textContent = `Voice: ${state.voiceEnabled ? "ON" : "OFF"}`;
  el("btnVoiceToggle").classList.toggle("active", state.voiceEnabled);
  el("activeModelLabel").textContent = `Model: ${state.codingMode ? state.config.coding_model_name : state.config.model_name}`;

  updateTelemetry(data.system);
  renderMemories(data.memories || []);
  renderReminders(data.reminders || []);

  chatFeed.innerHTML = "";
  for (const m of data.history || []) {
    appendChatMessage(m.role, m.content);
  }

  populateSettingsForm();

  if (!state.config.has_api_key) {
    el("settingsModal").classList.remove("hidden");
    captionText.textContent = "Welcome! Please enter your Gemini API Key in Settings to activate LEO.";
  } else if (!state.greeted) {
    state.greeted = true;
    triggerGreeting();
    if ((state.config.auto_listen || state.config.wake_word_enabled) && !hf.on) setTimeout(() => toggleHandsFree(true, false), 600);
  }
}

function updateTelemetry(sys) {
  if (!sys) return;
  el("teleCpu").textContent = sys.cpu_label || `CPU ${Math.round(sys.cpu_percent)}%`;
  el("teleRam").textContent = sys.ram_label || `RAM ${Math.round(sys.ram_percent)}%`;
  el("teleTime").textContent = (sys.time || "").slice(11, 16);
}

async function triggerGreeting() {
  setPose("wave");
  const res = await fetch("/api/greeting", { method: "POST" });
  const data = await res.json();
  if (data.greeting) {
    captionText.textContent = data.greeting;
    state.lastReplyNorm = norm(data.greeting);
  }
  if (data.audio_url) {
    await playAudioUrl(data.audio_url);
  } else {
    setTimeout(() => setPose("idle"), 2800);
  }
}

async function sendMessage(textOverride = null) {
  const text = (textOverride ?? promptInput.value).trim();
  if (!text) return;
  if (!textOverride) {
    promptInput.value = "";
    promptInput.style.height = "auto";
  }

  stopSpeaking();
  setPose("idle");
  appendChatMessage("user", text);
  liveToolChips.innerHTML = "";
  captionText.textContent = "Thinking...";
  setAgentState("thinking", "THINKING");
  btnSend.disabled = true;

  try {
    const res = await Promise.race([
      fetch("/api/chat", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          text,
          coding_mode: state.codingMode,
          speak: state.voiceEnabled,
        }),
      }),
      // A hung request must not leave LEO stuck in "thinking" (hands-free ignores speech in that state).
      new Promise((_, rej) => setTimeout(() => rej(new Error("LEO took too long to answer. Try again.")), 120000)),
    ]);
    const data = await res.json();

    if (data.needs_api_key) {
      el("settingsModal").classList.remove("hidden");
    }

    const reply = data.reply || "Done.";
    state.lastReplyNorm = norm(reply);
    captionText.textContent = reply.replace(/```[\s\S]*?```/g, "[Code shown in Chat & Code panel]");
    appendChatMessage("assistant", reply, data.tools_used || []);

    // Auto-open chat drawer if reply includes code blocks
    if (reply.includes("```") && el("chatDrawer").classList.contains("hidden")) {
      el("chatDrawer").classList.remove("hidden");
      el("btnToggleChat").classList.add("active");
    }

    if (data.memories) renderMemories(data.memories);
    if (data.reminders) renderReminders(data.reminders);

    if (data.audio_url && state.voiceEnabled) {
      await playAudioUrl(data.audio_url);
    } else {
      setAgentState("idle", "STANDBY");
    }
  } catch (err) {
    captionText.textContent = "Connection error: " + err.message;
    setAgentState("idle", "STANDBY");
  } finally {
    btnSend.disabled = false;
  }
}

// -------------------------------------------------------------------
// Voice Recognition (Web Speech API + Python Microphone Fallback)
// -------------------------------------------------------------------
async function listenOnce() {
  if (state.isListening) return;
  if (!micGranted()) {
    captionText.textContent = "Please allow the microphone, then tap Speak again.";
    try { window.LeoNative.requestMicPermission(); } catch (_) {}
    return;
  }
  stopSpeaking();
  const svc = svcVoice();
  if (svc) {
    captionText.textContent = "Listening... say your request.";
    setAgentState("listening", "LISTENING");
    try { svc.voiceActivate(voiceLang()); } catch (e) { hfLog("voiceActivate failed: " + e); }
    return;
  }
  state.isListening = true;
  setAgentState("listening", "LISTENING");
  captionText.textContent = "Listening... speak in Sinhala or English.";

  const SpeechRec = window.SpeechRecognition || window.webkitSpeechRecognition;
  if (SpeechRec) {
    try {
      const rec = new SpeechRec();
      rec.lang = state.config.preferred_language === "en" ? "en-US" : "si-LK";
      rec.interimResults = true;
      rec.maxAlternatives = 1;

      let finalTranscript = "";
      rec.onresult = (event) => {
        let interim = "";
        for (let i = event.resultIndex; i < event.results.length; i++) {
          const chunk = event.results[i][0].transcript;
          if (event.results[i].isFinal) finalTranscript += chunk;
          else interim += chunk;
        }
        captionText.textContent = finalTranscript || interim || "Listening...";
      };
      let failed = false;
      rec.onerror = async (ev) => {
        state.isListening = false;
        const err = (ev && ev.error) || "";
        hfLog("listenOnce error: " + err);
        if (nativeApp()) {
          // In the Android app there is no PC microphone to fall back to: say what went wrong instead.
          failed = true;
          captionText.textContent = {
            "not-allowed": "Microphone permission is off. Allow it for LEO in Android settings.",
            "service-not-allowed": "No speech recognizer found. Install or enable the Google app (Speech Recognition & Synthesis).",
            network: "Can't reach the speech service. Check the internet connection.",
            "audio-capture": "The microphone is busy or unavailable.",
            "language-not-supported": "This phone can't recognise that language. Set Language to English in Settings.",
          }[err] || "Speech recognition failed (" + err + "). Try again.";
          setAgentState("idle", "STANDBY");
          return;
        }
        await fallbackMicListen();
      };
      rec.onend = () => {
        state.isListening = false;
        if (finalTranscript.trim()) {
          sendMessage(finalTranscript.trim());
        } else if (!failed) {
          if (nativeApp()) captionText.textContent = "I didn't catch that. Tap Speak and try again.";
          setAgentState("idle", "STANDBY");
        }
      };
      rec.start();
      return;
    } catch (_) {
      // Fall through to Python microphone backend
    }
  }
  await fallbackMicListen();
}

async function fallbackMicListen() {
  if (!isLocalClient) {
    state.isListening = false;
    captionText.textContent = "Voice input needs Chrome (or Safari) over the https link. You can also type below.";
    setAgentState("idle", "STANDBY");
    return;
  }
  try {
    const res = await fetch("/api/voice-listen", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        language: state.config.preferred_language === "en" ? "en-US" : "si-LK",
      }),
    });
    const data = await res.json();
    state.isListening = false;
    if (data.ok && data.text) {
      await sendMessage(data.text);
    } else {
      captionText.textContent = data.error || "Didn't catch that. Try again or type below.";
      setAgentState("idle", "STANDBY");
    }
  } catch (err) {
    state.isListening = false;
    setAgentState("idle", "STANDBY");
  }
}

// -------------------------------------------------------------------
// Memories & Reminders Rendering
// -------------------------------------------------------------------
function renderMemories(memories) {
  el("memBadge").textContent = memories.length;
  const list = el("memoryList");
  list.innerHTML = "";
  if (!memories.length) {
    list.innerHTML = `<div style="color:var(--text-dim);font-size:12px;">No saved memories yet. Tell LEO about yourself!</div>`;
    return;
  }
  for (const m of memories) {
    const card = document.createElement("div");
    card.className = "item-card";
    card.innerHTML = `
      <div>
        <div class="meta">${escapeHtml(m.category)} • P${m.importance}</div>
        <div class="text">${escapeHtml(m.fact)}</div>
      </div>
      <button class="mini-btn del-mem" data-id="${m.id}">🗑</button>
    `;
    list.appendChild(card);
  }
}

function renderReminders(reminders) {
  const list = el("reminderList");
  list.innerHTML = "";
  if (!reminders.length) {
    list.innerHTML = `<div style="color:var(--text-dim);font-size:12px;">No reminders scheduled.</div>`;
    return;
  }
  for (const r of reminders) {
    const card = document.createElement("div");
    card.className = "item-card";
    card.innerHTML = `
      <div>
        <div class="meta">${escapeHtml(r.status)} • ${escapeHtml(r.due_at)} (${escapeHtml(r.recurrence)})</div>
        <div class="text">${escapeHtml(r.title)}</div>
      </div>
      <div style="display:flex;gap:4px;">
        ${r.status !== "completed" ? `<button class="mini-btn done-rem" data-id="${r.id}">✓</button>` : ""}
        <button class="mini-btn del-rem" data-id="${r.id}">🗑</button>
      </div>
    `;
    list.appendChild(card);
  }
}

el("memoryList").addEventListener("click", async (e) => {
  const btn = e.target.closest(".del-mem");
  if (!btn) return;
  const res = await fetch(`/api/memories/${btn.dataset.id}`, { method: "DELETE" });
  const data = await res.json();
  renderMemories(data.memories || []);
});

el("reminderList").addEventListener("click", async (e) => {
  const doneBtn = e.target.closest(".done-rem");
  if (doneBtn) {
    const res = await fetch(`/api/reminders/${doneBtn.dataset.id}`, {
      method: "PATCH",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ status: "completed" }),
    });
    const data = await res.json();
    renderReminders(data.reminders || []);
    return;
  }
  const delBtn = e.target.closest(".del-rem");
  if (delBtn) {
    const res = await fetch(`/api/reminders/${delBtn.dataset.id}`, { method: "DELETE" });
    const data = await res.json();
    renderReminders(data.reminders || []);
  }
});

el("addMemoryForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const fact = el("newMemoryText").value.trim();
  const category = el("newMemoryCategory").value;
  if (!fact) return;
  const res = await fetch("/api/memories", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ fact, category, importance: 4 }),
  });
  const data = await res.json();
  el("newMemoryText").value = "";
  renderMemories(data.memories || []);
});

el("addReminderForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const title = el("newReminderTitle").value.trim();
  const dueVal = el("newReminderDue").value;
  const recurrence = el("newReminderRecurrence").value;
  if (!title || !dueVal) return;
  const due_at = dueVal.length === 16 ? `${dueVal}:00` : dueVal;
  const res = await fetch("/api/reminders", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ title, due_at, recurrence }),
  });
  const data = await res.json();
  if (data.ok) {
    el("newReminderTitle").value = "";
    renderReminders(data.reminders || []);
  }
});

// -------------------------------------------------------------------
// Settings Modal
// -------------------------------------------------------------------
async function refreshAvailableModels() {
  try {
    const res = await fetch("/api/models");
    const data = await res.json();
    if (!data.ok || !Array.isArray(data.models) || !data.models.length) return;
    for (const [id, current] of [
      ["cfgModel", state.config.model_name || "gemini-3.5-flash-lite"],
      ["cfgCodingModel", state.config.coding_model_name || "gemini-3.5-flash"],
    ]) {
      const sel = el(id);
      sel.innerHTML = "";
      const list = data.models.includes(current) ? data.models : [current, ...data.models];
      for (const m of list) {
        const opt = document.createElement("option");
        opt.value = m;
        opt.textContent = m;
        sel.appendChild(opt);
      }
      sel.value = current;
    }
  } catch (_) {}
}

function populateSettingsForm() {
  const c = state.config;
  el("cfgUserName").value = c.user_name || "Sir";
  el("cfgHonorific").value = c.honorific || "Sir";
  el("cfgLanguage").value = c.preferred_language || "si-en";
  el("cfgModel").value = c.model_name || "gemini-3.5-flash-lite";
  el("cfgCodingModel").value = c.coding_model_name || "gemini-3.5-flash";
  refreshAvailableModels();
  el("cfgSinhalaVoice").value = c.sinhala_voice || "si-LK-ThiliniNeural";
  el("cfgWorkspace").value = c.workspace_dir || "";
  el("cfgApiKey").value = "";
  el("apiKeyHint").textContent = c.has_api_key
    ? `(Saved: ${c.api_key_masked} — leave blank to keep)`
    : "(Required — Gemini AIza... or Groq gsk_... key)";
  el("cfgVoiceEnabled").checked = Boolean(c.voice_enabled);
  el("cfgAlwaysOnTop").checked = Boolean(c.always_on_top);
  el("cfgStartWithWindows").checked = Boolean(c.start_with_windows);
  el("cfgConfirmPower").checked = c.confirm_destructive_actions !== false;
  el("cfgAutoListen").checked = Boolean(c.auto_listen);
  el("cfgWakeWord").checked = Boolean(c.wake_word_enabled);
  el("cfgBargeIn").checked = c.barge_in !== false;
  el("cfgAllowLan").checked = Boolean(c.allow_lan);
}

el("settingsForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const payload = {
    user_name: el("cfgUserName").value,
    honorific: el("cfgHonorific").value,
    preferred_language: el("cfgLanguage").value,
    model_name: el("cfgModel").value,
    coding_model_name: el("cfgCodingModel").value,
    sinhala_voice: el("cfgSinhalaVoice").value,
    workspace_dir: el("cfgWorkspace").value,
    voice_enabled: el("cfgVoiceEnabled").checked,
    always_on_top: el("cfgAlwaysOnTop").checked,
    start_with_windows: el("cfgStartWithWindows").checked,
    confirm_destructive_actions: el("cfgConfirmPower").checked,
    auto_listen: el("cfgAutoListen").checked,
    wake_word_enabled: el("cfgWakeWord").checked,
    barge_in: el("cfgBargeIn").checked,
    allow_lan: el("cfgAllowLan").checked,
  };
  const key = el("cfgApiKey").value.trim();
  if (key) payload.gemini_api_key = key;

  const res = await fetch("/api/settings", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  });
  const data = await res.json();
  if (data.ok) {
    state.config = data.config;
    state.voiceEnabled = Boolean(data.config.voice_enabled);
    el("btnVoiceToggle").textContent = `Voice: ${state.voiceEnabled ? "ON" : "OFF"}`;
    el("btnVoiceToggle").classList.toggle("active", state.voiceEnabled);
    el("activeModelLabel").textContent = `Model: ${state.codingMode ? state.config.coding_model_name : state.config.model_name}`;
    el("settingsModal").classList.add("hidden");
    if (state.config.wake_word_enabled && !hf.on) toggleHandsFree(true, false); // wake word = always listening for "Leo"
    else syncNativeListenMode(); // wake / barge-in switches changed while hands-free is already on
    if (isLocalClient) loadRemoteInfo();
    if (!state.greeted && state.config.has_api_key) {
      state.greeted = true;
      triggerGreeting();
    }
  }
});

// -------------------------------------------------------------------
// WebSocket Live Events (Tool Logs + Reminders)
// -------------------------------------------------------------------
async function handleWsMsg(msg) {
  try {
    if (msg.type === "state") {
      if (state.agentState !== "speaking") {
        setAgentState(msg.state || "idle", msg.detail || "");
      }
    } else if (msg.type === "tool") {
      const chip = document.createElement("span");
      chip.className = "tool-chip";
      chip.textContent = `⚡ ${msg.name}`;
      liveToolChips.appendChild(chip);
    } else if (msg.type === "memories") {
      renderMemories(msg.memories || []);
    } else if (msg.type === "notice") {
      captionText.textContent = msg.message || "";
    } else if (msg.type === "reminder_due") {
      el("toastTitle").textContent = `Reminder: ${msg.reminder?.title || "Alert"}`;
      el("toastMessage").textContent = msg.message || "";
      el("reminderToast").classList.remove("hidden");
      captionText.textContent = msg.message || "";
      state.lastReplyNorm = norm(msg.message || "");
      if (msg.audio_url && state.voiceEnabled) {
        await playAudioUrl(msg.audio_url);
      }
      fetchState();
    }
  } catch (_) {}
}

async function connectWs() {
  // On-device mode (no PC): the brain lives in standalone.js and pushes events directly.
  if (window.LeoStandalone && (await window.LeoStandalone.isLocal())) {
    window.LeoStandalone.subscribe(handleWsMsg);
    return;
  }
  const proto = location.protocol === "https:" ? "wss" : "ws";
  const ws = new WebSocket(`${proto}://${location.host}/ws`);
  state.ws = ws;

  ws.onmessage = (event) => {
    try {
      handleWsMsg(JSON.parse(event.data));
    } catch (_) {}
  };

  ws.onclose = () => {
    setTimeout(connectWs, 2500);
  };
}

// -------------------------------------------------------------------
// Wire Buttons & Keyboard Shortcuts
// -------------------------------------------------------------------
el("btnSend").addEventListener("click", () => sendMessage());
// Tap LEO (the hologram) while she talks: she stops at once and listens.
(function () {
  const stage = document.getElementById("hologramStage");
  if (!stage) return;
  stage.addEventListener("click", () => {
    if (state.agentState === "speaking") { stopSpeaking(); if (svcVoice()) listenOnce(); }
  });
})();
el("btnMic").addEventListener("click", () => {
  if (state.agentState === "speaking") stopSpeaking(); // tapping the mic while LEO talks = barge-in
  if (hf.on && !svcVoice()) toggleHandsFree(false); // mic button turns hands-free off
  else listenOnce(); // (Android app: wakes LEO right now, same as saying "Leo")
});
btnHandsFree.addEventListener("click", () => toggleHandsFree());
el("btnPhone").addEventListener("click", () => {
  populateSettingsForm();
  el("settingsModal").classList.remove("hidden");
  loadRemoteInfo();
  setTimeout(() => el("phoneBox").scrollIntoView({ behavior: "smooth", block: "center" }), 60);
});
el("btnSkipReply").addEventListener("click", stopSpeaking);
el("btnGreet").addEventListener("click", triggerGreeting);
el("btnEndSession").addEventListener("click", async () => {
  stopSpeaking();
  await fetch("/api/clear-chat", { method: "POST" });
  chatFeed.innerHTML = "";
  captionText.textContent = "Session reset. Long-term memories remain safely stored.";
});

el("btnCodingMode").addEventListener("click", () => {
  state.codingMode = !state.codingMode;
  el("btnCodingMode").classList.toggle("coding-active", state.codingMode);
  el("activeModelLabel").textContent = `Model: ${state.codingMode ? state.config.coding_model_name : state.config.model_name}`;
  if (state.codingMode) {
    el("chatDrawer").classList.remove("hidden");
    el("btnToggleChat").classList.add("active");
  }
});

el("btnToggleChat").addEventListener("click", () => {
  el("memoryDrawer").classList.add("hidden");
  el("btnToggleMemory").classList.remove("active");
  const hidden = el("chatDrawer").classList.toggle("hidden");
  el("btnToggleChat").classList.toggle("active", !hidden);
});
el("btnCloseChat").addEventListener("click", () => {
  el("chatDrawer").classList.add("hidden");
  el("btnToggleChat").classList.remove("active");
});

el("btnToggleMemory").addEventListener("click", () => {
  el("chatDrawer").classList.add("hidden");
  el("btnToggleChat").classList.remove("active");
  const hidden = el("memoryDrawer").classList.toggle("hidden");
  el("btnToggleMemory").classList.toggle("active", !hidden);
});
el("btnCloseMemory").addEventListener("click", () => {
  el("memoryDrawer").classList.add("hidden");
  el("btnToggleMemory").classList.remove("active");
});

document.querySelectorAll(".tab-btn").forEach((btn) => {
  btn.addEventListener("click", () => {
    document.querySelectorAll(".tab-btn").forEach((b) => b.classList.remove("active"));
    btn.classList.add("active");
    const tab = btn.dataset.tab;
    el("tabMemories").classList.toggle("hidden", tab !== "memories");
    el("tabReminders").classList.toggle("hidden", tab !== "reminders");
  });
});

el("btnVoiceToggle").addEventListener("click", async () => {
  state.voiceEnabled = !state.voiceEnabled;
  if (!state.voiceEnabled) stopSpeaking();
  el("btnVoiceToggle").textContent = `Voice: ${state.voiceEnabled ? "ON" : "OFF"}`;
  el("btnVoiceToggle").classList.toggle("active", state.voiceEnabled);
  await fetch("/api/settings", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ voice_enabled: state.voiceEnabled }),
  });
});

el("btnSettings").addEventListener("click", () => {
  populateSettingsForm();
  el("settingsModal").classList.remove("hidden");
});
el("btnCloseSettings").addEventListener("click", () => el("settingsModal").classList.add("hidden"));
el("btnClearChat").addEventListener("click", async () => {
  await fetch("/api/clear-chat", { method: "POST" });
  chatFeed.innerHTML = "";
});
el("btnDismissToast").addEventListener("click", () => el("reminderToast").classList.add("hidden"));

promptInput.addEventListener("keydown", (e) => {
  if (e.key === "Enter" && !e.shiftKey) {
    e.preventDefault();
    sendMessage();
  }
});

promptInput.addEventListener("input", () => {
  promptInput.style.height = "auto";
  promptInput.style.height = Math.min(promptInput.scrollHeight, 110) + "px";
});


// -------------------------------------------------------------------
// Hands-free engine: continuous conversation, wake word, barge-in
// -------------------------------------------------------------------
const WAKE_RE = /(?:\b(?:hey|hi|ok|okay)\s+)?\b(?:leo|leon|lio|lyo|leyo|liyo|lee\s?o)\b|ලියෝ|ලීයෝ|ලියො|ලියෝන්/i;
const WAKE_RE_G = new RegExp(WAKE_RE.source, "gi");
const STOP_RE = /^\s*(?:leo[\s,]*)?(?:stop|stop it|stop talking|enough|quiet|shut up|ඇති|නවත්තන්න|නවත්වන්න|හරි ඇති)\s*[.!]?\s*$/i;
const END_RE = /\b(?:end session|stop listening|goodbye|good bye|bye bye|bye leo)\b|සැසිය අවසන්|ඇහුම්කන් දෙන්න එපා|ගුඩ් බයි/i;

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function norm(t) {
  return (t || "").toLowerCase().replace(/[^\p{L}\p{N}\s]/gu, " ").replace(/\s+/g, " ").trim();
}

function trigrams(s) {
  const g = new Set();
  const t = s.replace(/\s/g, "");
  for (let i = 0; i <= t.length - 3; i++) g.add(t.slice(i, i + 3));
  return g;
}

// True when what the mic heard is mostly LEO's own reply coming out of the speakers.
function looksLikeEcho(text) {
  const ref = state.lastReplyNorm;
  const heard = norm(text);
  if (!ref || !heard) return false;
  const h = trigrams(heard);
  if (!h.size) return ref.includes(heard);
  const r = trigrams(ref);
  let hit = 0;
  h.forEach((x) => r.has(x) && hit++);
  return hit / h.size >= 0.55;
}

function hfActive() {
  return !state.config.wake_word_enabled || Date.now() < hf.activeUntil;
}

function chime() {
  try {
    const AC = window.AudioContext || window.webkitAudioContext;
    state.chimeCtx = state.chimeCtx || new AC();
    const c = state.chimeCtx;
    const o = c.createOscillator();
    const g = c.createGain();
    o.type = "sine";
    o.frequency.value = 880;
    g.gain.setValueAtTime(0.0001, c.currentTime);
    g.gain.exponentialRampToValueAtTime(0.12, c.currentTime + 0.02);
    g.gain.exponentialRampToValueAtTime(0.0001, c.currentTime + 0.22);
    o.connect(g).connect(c.destination);
    o.start();
    o.stop(c.currentTime + 0.25);
  } catch (_) {}
}

function endHandsFreeSession() {
  stopSpeaking();
  if (state.config.wake_word_enabled) {
    hf.activeUntil = 0;
    captionText.textContent = 'Okay. Say "Hey Leo" when you need me.';
    setAgentState("idle");
  } else {
    toggleHandsFree(false);
    captionText.textContent = "Hands-free ended.";
  }
}

async function handleUtterance(raw) {
  const text = (raw || "").trim();
  if (!text) return;
  if (END_RE.test(text)) return endHandsFreeSession();

  let cmd = text;
  if (state.config.wake_word_enabled) {
    const woke = WAKE_RE.test(text);
    if (!hfActive() && !woke) {
      captionText.textContent = `Standby. Say "Hey Leo" first. (heard: ${text})`;
      return;
    }
    hf.activeUntil = Date.now() + ACTIVE_MS;
    if (woke) {
      cmd = text.replace(WAKE_RE_G, " ").replace(/^[\s,.:!?-]+/, "").trim();
      chime();
      if (cmd.length < 2) {
        captionText.textContent = "Yes? I'm listening...";
        setAgentState("idle");
        return;
      }
    }
  }
  if (STOP_RE.test(cmd)) return; // "stop" when she's already silent
  await sendMessage(cmd);
  if (state.config.wake_word_enabled) hf.activeUntil = Date.now() + ACTIVE_MS;
}

// Called for every interim/final transcript from the browser recognizer.
function onHeard(txt, isFinal) {
  const st = state.agentState;
  const inEchoWindow = st === "speaking" || Date.now() < hf.ignoreUntil;
  if (inEchoWindow && looksLikeEcho(txt)) return;

  if (st === "speaking") {
    if (state.config.barge_in === false) return; // mic ignored while LEO talks
    if (Date.now() - hf.speakStart < 1200) return; // recognizer lag at start of speech
    // Wake-word mode: while LEO talks only "Leo ..." / "stop" may interrupt her (her own voice never does).
    if (state.config.wake_word_enabled && !STOP_RE.test(txt) && !WAKE_RE.test(txt)) return;
    const words = txt.split(/\s+/).filter(Boolean).length;
    if (STOP_RE.test(txt) || words >= 3) {
      stopSpeaking(); // barge-in: she goes quiet and listens
      captionText.textContent = txt;
    }
    if (!isFinal) return;
  }
  if (st === "thinking") return;
  if (!isFinal) {
    captionText.textContent = txt;
    return;
  }
  handleUtterance(txt);
}

function startBrowserRec() {
  const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
  if (!SR || !hf.on) return false;
  const rec = new SR();
  const prefLang = state.config.preferred_language === "en" ? "en-US" : "si-LK";
  rec.lang = state.config.wake_word_enabled && !hfActive() ? "en-US" : prefLang; // standby only needs to catch "Leo"
  rec.continuous = true;
  rec.interimResults = true;
  rec.maxAlternatives = 1;
  hf.rec = rec;
  hf.lastErr = "";

  rec.onresult = (ev) => {
    hf.errCount = 0;
    hf.softErr = 0;
    hf.idle = 0;
    hf.lastErr = "";
    for (let i = ev.resultIndex; i < ev.results.length; i++) {
      const txt = (ev.results[i][0].transcript || "").trim();
      if (txt) onHeard(txt, ev.results[i].isFinal);
    }
  };
  rec.onerror = (ev) => {
    hf.lastErr = ev.error || "";
    console.log("[LEO] speech recognizer error:", hf.lastErr);
    if (hf.lastErr === "language-not-supported") {
      hf.errCount++;
      captionText.textContent = "This phone's speech recognizer doesn't support that language. Set Language to English in Settings, or install Sinhala in the Google app.";
      if (hf.errCount >= 3) hfFatal(hf.lastErr);
      return;
    }
    if (["busy", "server", "aborted"].includes(hf.lastErr)) {
      hf.softErr = (hf.softErr || 0) + 1;
      if (hf.softErr === 6) captionText.textContent = `Speech recognizer keeps failing (${hf.lastErr}). Check that the Google app is installed and the microphone is allowed.`;
      return;
    }
    if (hf.lastErr === "no-speech") {
      hf.idle = (hf.idle || 0) + 1;
      if (hf.idle === 12 && !state.config.wake_word_enabled && state.agentState === "listening") {
        captionText.textContent = "I'm listening but can't hear speech. Speak closer to the mic, or check the Google speech app.";
      }
    }
    if (["not-allowed", "service-not-allowed", "network", "audio-capture"].includes(hf.lastErr)) {
      hf.errCount++;
      if (hf.lastErr === "network" && hf.errCount < 3) return; // transient: onend will retry
      hfFatal(hf.lastErr);
    }
  };
  rec.onend = () => {
    if (hf.rec === rec) hf.rec = null;
    if (hf.paused) return; // resumed by the "leo-app-resume" event
    if (hf.on && hf.engine === "browser") {
      // Back off while nobody talks (saves battery), restart quickly when speech was heard.
      const delay = hf.lastErr === "busy" ? 900 : hf.lastErr === "no-speech" ? Math.min(150 + (hf.idle || 0) * 120, 1500) : 350;
      hf.restartT = setTimeout(startBrowserRec, delay);
    }
  };
  try {
    rec.start();
    return true;
  } catch (_) {
    return false;
  }
}

// Browser speech failed: on the PC use the Python microphone, on a phone just explain.
function hfFatal(err) {
  if (!hf.on) return;
  if (isLocalClient && hf.engine === "browser") {
    hf.engine = "python";
    stopRec();
    captionText.textContent = "Hands-free using the PC microphone.";
    pyLoop();
    return;
  }
  const why = {
    "not-allowed": "Microphone permission was blocked. Allow the mic for this page, then tap Hands-free again.",
    "service-not-allowed": "This browser blocked speech recognition. Use Chrome and the https link.",
    network: "Can't reach the speech service. Check the internet connection.",
    "audio-capture": "No microphone found.",
    "language-not-supported": "Speech recognition doesn't support this language on this phone. Set Language to English in Settings.",
  }[err] || "Speech recognition stopped.";
  toggleHandsFree(false, false);
  captionText.textContent = why;
}

function stopRec() {
  clearTimeout(hf.restartT);
  if (hf.rec) {
    const r = hf.rec;
    hf.rec = null;
    r.onend = null;
    r.onerror = null;
    try {
      r.abort();
    } catch (_) {}
  }
}

// PC microphone loop (desktop window): listen -> answer -> wait until she finishes -> listen again.
async function pyLoop() {
  if (hf.pyRunning) return;
  hf.pyRunning = true;
  try {
    while (hf.on && hf.engine === "python") {
      if (state.agentState === "thinking" || state.agentState === "speaking") {
        await sleep(250);
        continue;
      }
      try {
        const res = await fetch("/api/voice-listen", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ language: state.config.preferred_language === "en" ? "en-US" : "si-LK" }),
        });
        const d = await res.json();
        if (!hf.on) break;
        if (d.ok && d.text) {
          await handleUtterance(d.text);
        } else if (d.error && !/understand/i.test(d.error)) {
          captionText.textContent = d.error;
          await sleep(1500);
        }
      } catch (_) {
        await sleep(1500);
      }
    }
  } finally {
    hf.pyRunning = false;
  }
}

async function toggleHandsFree(on = !hf.on, persist = true) {
  if (on === hf.on) return;
  if (on && !micGranted()) {
    // First run: ask for the microphone, then continue automatically (see "leo-mic-granted").
    hf.wantOn = { persist };
    captionText.textContent = "Please allow the microphone so I can hear you...";
    try { window.LeoNative.requestMicPermission(); } catch (_) {}
    return;
  }
  const sv = svcVoice();
  hf.on = on;
  hf.paused = false;
  btnHandsFree.classList.toggle("active", on);
  btnHandsFree.querySelector(".lbl").textContent = on ? "Hands-free: ON" : "Hands-free";

  if (on && sv) {
    hf.engine = "service";
    hf.activeUntil = 0;
    stopSpeaking();
    const wake = Boolean(state.config.wake_word_enabled);
    captionText.textContent = wake
      ? 'Say "Leo" any time. I keep listening in the background, even with the screen off.'
      : 'Hands-free is on. Just talk. Say "stop" to pause.';
    setAgentState("idle");
    try { sv.voiceStart(wake ? "standby" : "continuous", voiceLang()); } catch (e) { hfLog("voiceStart failed: " + e); }
    try {
      // Phones may kill background microphone apps to save battery: ask once to be exempt.
      if (wake && !localStorage.getItem("leo.batteryAsked")) {
        localStorage.setItem("leo.batteryAsked", "1");
        sv.requestBatteryExemption();
      }
    } catch (_) {}
  } else if (on) {
    hf.errCount = 0;
    // Auto-started wake-word listening begins in standby (needs "Leo" first); the Hands-free button opens a 60 s window.
    hf.activeUntil = state.config.wake_word_enabled && persist === false ? 0 : Date.now() + ACTIVE_MS;
    stopSpeaking();
    setupAudioAnalyser(); // unlock audio inside this click
    if (state.audioCtx && state.audioCtx.state === "suspended") state.audioCtx.resume();
    const hasBrowserSR = Boolean(window.SpeechRecognition || window.webkitSpeechRecognition);
    hf.engine = hasBrowserSR ? "browser" : isLocalClient ? "python" : "none";
    if (hf.engine === "none") {
      toggleHandsFree(false, false);
      captionText.textContent = "This browser has no speech recognition. Use Chrome on Android, or Safari on iOS 14.5+.";
      return;
    }
    captionText.textContent = state.config.wake_word_enabled
      ? 'Hands-free ready. Say "Hey Leo", then your request.'
      : 'Hands-free is on. Just talk. Say "end session" to stop.';
    setAgentState("idle");
    if (hf.engine === "browser") {
      if (!startBrowserRec()) hfFatal("service-not-allowed");
    } else {
      pyLoop();
    }
  } else {
    stopRec();
    if (sv) { try { sv.voiceStop(); } catch (_) {} }
    setAgentState("idle", "STANDBY");
  }
  if (!sv) syncNativeListenMode();

  if (persist && isLocalClient) {
    fetch("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ auto_listen: on }),
    }).catch(() => {});
  }
}

// Keep the "say Hey Leo" label fresh when the conversation window times out.
setInterval(() => {
  if (hf.on && state.agentState === "listening") statusPill.textContent = hfStandbyLabel();
}, 1000);

// -------------------------------------------------------------------
// Phone access panel (PC window only)
// -------------------------------------------------------------------
async function loadRemoteInfo(regenerate = false) {
  if (!isLocalClient) return;
  try {
    const res = await fetch("/api/remote-info" + (regenerate ? "?regenerate=1" : ""));
    const d = await res.json();
    const stateEl = el("phoneState");
    const help = el("phoneHelp");
    stateEl.textContent = d.active ? "ON" : d.enabled ? "restart LEO" : "OFF";
    stateEl.classList.toggle("on", Boolean(d.active));
    el("phoneQr").innerHTML = d.qr_svg || (d.urls?.length ? "Install the <b>segno</b> package<br>for a QR code" : "");
    el("phoneUrl").value = (d.urls && d.urls[0]) || "";
    if (d.active) {
      help.innerHTML =
        "Phone and PC must be on the same Wi-Fi. Scan the QR code with the phone camera. " +
        "The first time, the browser warns the certificate is self-signed: choose <b>Advanced &rarr; Proceed</b>. " +
        (d.https_ok ? "" : "<b>https is unavailable (install 'cryptography'), so the phone microphone will not work.</b> ") +
        "Then use the browser menu &rarr; <b>Add to Home screen</b>.";
    } else if (d.needs_restart) {
      help.textContent = "Saved. Close LEO completely and start it again to switch phone access on.";
    } else {
      help.textContent = 'Tick "Allow phone access", press Save, then restart LEO. Anyone opening the link needs the secret key inside it.';
    }
  } catch (_) {}
}
el("btnCopyPhoneUrl").addEventListener("click", () => {
  const v = el("phoneUrl").value;
  if (v) navigator.clipboard.writeText(v);
});
el("btnNewKey").addEventListener("click", async () => {
  if (confirm("Create a new key? Phones that already opened LEO must scan the new QR code.")) await loadRemoteInfo(true);
});

// Boot
resizeCanvas();
requestAnimationFrame(renderHudFrame);
connectWs();
fetchState();
setInterval(async () => {
  try {
    const res = await fetch("/api/state");
    const d = await res.json();
    updateTelemetry(d.system);
  } catch (_) {}
}, 10000);

if ("serviceWorker" in navigator && location.protocol === "https:" && !window.LeoNative) {
  navigator.serviceWorker.register("sw.js").catch(() => {});
}
if (isLocalClient) loadRemoteInfo();


// -------------------------------------------------------------------
// Android app extras: mic permission result, recognizer status, screen sharing button
// -------------------------------------------------------------------
window.addEventListener("leo-mic-granted", () => {
  hfLog("microphone permission granted");
  if (hf.wantOn) {
    const w = hf.wantOn;
    hf.wantOn = null;
    toggleHandsFree(true, w.persist);
  } else if ((state.config.wake_word_enabled || state.config.auto_listen) && !hf.on && state.config.has_api_key) {
    toggleHandsFree(true, false);
  }
});
window.addEventListener("leo-mic-denied", (e) => {
  hf.wantOn = null;
  hfLog("microphone permission denied");
  captionText.textContent =
    e.detail && e.detail.permanent
      ? "Microphone is blocked. Allow Microphone for LEO in the Android settings I just opened, then tap Hands-free."
      : "I need the microphone to hear you. Tap Hands-free and choose Allow.";
});
window.addEventListener("leo-sr-status", (e) => {
  const k = e.detail;
  if (k === "lang-fallback") {
    captionText.textContent = "Sinhala recognition isn't available on this phone, so I'm listening in English.";
  } else if (k === "wake-service-failed") {
    captionText.textContent = "Couldn't start background listening. LEO will listen only while this screen is open.";
  } else if (k === "listening" || k === "speech") {
    hf.heardAt = Date.now();
  }
  if (k !== "speech") hfLog("recognizer: " + k);
});
// The Android app went to the background (wake-word service off): stop the listen loop; resume when it returns.
window.addEventListener("leo-app-pause", () => {
  if (!hf.on) return;
  try { if (window.LeoNative.wakeServiceRunning()) return; } catch (_) {} // wake word on: keep listening in the background
  hf.paused = true;
  clearTimeout(hf.restartT);
});
window.addEventListener("leo-app-resume", () => {
  if (!hf.on || !hf.paused) return;
  hf.paused = false;
  if (hf.engine === "browser" && !hf.rec) {
    stopSpeaking();
    startBrowserRec();
  }
});
// "Stop" tapped in the wake-word notification: turn hands-free and the wake word off.
window.addEventListener("leo-wake-stopped", () => {
  if (!hf.on) { setAgentState("idle", "STANDBY"); return; } // a one-shot mic-button session simply ended
  state.config.wake_word_enabled = false;
  const box = el("cfgWakeWord");
  if (box) box.checked = false;
  fetch("/api/settings", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ wake_word_enabled: false }) }).catch(() => {});
  if (hf.on) toggleHandsFree(false, false);
  captionText.textContent = "Wake word listening stopped.";
});
// Events from the background voice service (WakeWordService) while this screen is open.
window.__leoVoice = {
  state(s, detail) {
    hfLog("voice service: " + s + (detail ? " - " + detail : ""));
    if (s === "standby") {
      hf.activeUntil = 0;
      if (state.agentState !== "thinking") setAgentState("idle");
    } else if (s === "active") {
      hf.activeUntil = Date.now() + ACTIVE_MS;
      setAgentState("listening", "LISTENING");
    } else if (s === "thinking") {
      setAgentState("thinking", "THINKING");
    } else if (s === "speaking") {
      hf.speakStart = Date.now();
      setAgentState("speaking", "SPEAKING");
    } else if (s === "error" && detail) {
      captionText.textContent = detail;
    }
  },
  heard(text, final) {
    captionText.textContent = (final ? "Heard: " : "") + text;
  },
  turn(role, text) {
    appendChatMessage(role === "user" ? "user" : "assistant", text);
    if (role !== "user") captionText.textContent = text;
  },
};
// Back on screen: pick up turns the background service handled while the UI was asleep.
window.addEventListener("leo-app-resume", () => {
  if (!svcVoice()) return;
  try { window.LeoStandalone.reload(); } catch (_) {}
  fetchState().catch(() => {});
});

(function setupScreenButton() {
  const btn = el("btnScreen");
  const n = window.LeoNative;
  if (!btn || !n || typeof n.startScreenShare !== "function") return;
  btn.classList.remove("hidden");
  const paint = (on) => {
    btn.classList.toggle("active", Boolean(on));
    btn.querySelector(".lbl").textContent = on ? "Sharing screen" : "Share screen";
  };
  window.__leoScreen = paint;
  paint(n.screenActive());
  btn.addEventListener("click", () => {
    if (n.screenActive()) n.stopScreenShare();
    else n.startScreenShare(0);
  });
})();
