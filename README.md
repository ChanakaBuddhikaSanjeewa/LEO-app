# LEO — Personal Holographic AI Agent

LEO is a personal, bilingual (Sinhala / Singlish / English) female desktop AI agent built for Windows. She combines a sci-fi holographic HUD interface with full Windows PC control, expert coding tools, persistent SQLite long-term memory, and scheduled voice reminders.

## Features
- **Holographic Female Avatar & Voice**: Custom holographic HUD with rotating reticles, emitter base, real-time audio-reactive waveform, and Sri Lankan Sinhala (`si-LK-ThiliniNeural`) + English (`en-US-AvaMultilingualNeural`) female neural voice via `edge-tts`.
- **All-in-One Device Control**: Open apps, play songs/videos directly on YouTube, control media & volume, inspect the live screen via Gemini Vision, automate mouse/keyboard, manage windows, read/write clipboard, search local files, monitor CPU/RAM/battery, and lock/sleep/restart/shutdown (with safety confirmation).
- **Expert Coding Mode**: Explore project trees, read line-numbered files, search code with regex, apply targeted edits, write files, and execute PowerShell commands/tests.
- **Persistent Memory & Reminders**: Remembers personal facts, preferences, and project context across sessions in `%LOCALAPPDATA%\LEO_AI\leo_memory.db` (SQLite + FTS5) and speaks scheduled reminders aloud with Windows notifications.

## New: Talking face, Hands-free mode, Phone access

**Talking face** - `assets/leo_talking.mp4` plays while LEO speaks and its speed follows her voice (mouth slows in pauses). `assets/leo_greet.mp4` (the wave) plays on greeting. The blue HUD rings still pulse with the audio. If a video is missing the old PNG is used.

**Hands-free mode** - press **Hands-free** (or tick *Start Hands-free automatically* in Settings). No Speak button needed:
- LEO answers, then starts listening again by herself.
- *Wake word* (Settings): only reacts after "Hey Leo" / "Leo" / "ලියෝ", then stays in conversation for 60 s.
- *Barge-in*: talk while she is speaking and she stops and listens. Say "stop" / "නවත්තන්න" to just silence her. Works best with headphones (with speakers she can hear herself - turn Barge-in off if she interrupts herself).
- Say **"end session"** / "bye Leo" / "සැසිය අවසන්" to finish.
- In the desktop window, if the built-in browser speech engine is blocked, LEO falls back to the PC microphone (no barge-in in that mode).

**Phone access** - Settings -> tick *Allow phone access* -> Save -> restart LEO (or run `python main.py --lan`).
Settings -> **Phone Access** shows a QR code. Scan it with the phone (same Wi-Fi). First time the browser warns about the self-signed certificate: *Advanced -> Proceed*. Then *Add to Home screen* to install it like an app. Phones need `https` for the microphone, which is why LEO serves an HTTPS port (main port + 1) for the LAN.
- Security: every non-PC request needs the secret key from the QR link. Phones cannot use the PC microphone, change settings, or close the window. *New key* invalidates old links. Keep the key private: whoever has it can control your PC through LEO.
- Outside your home Wi-Fi: use Tailscale (best), or `cloudflared tunnel --url http://127.0.0.1:<port>`; tunnelled requests are treated as remote and still need the key.
- Windows Firewall may ask to allow LEO the first time: choose *Private networks*.

## New in v4: LEO without the PC (web app + Android app)

LEO's brain can now run **on the phone itself**: `web/standalone.js` answers the same `/api/*` calls that the PC server does
(Gemini called directly with your API key, memories / chat / reminders in the device storage, the phone's own text-to-speech).
If a LEO PC server is reachable, it is used instead (PC mode, full PC control).

**Install as a web app (PWA, Android / iPhone / PC):** run `python tools/build_static.py`, upload the `static/` folder to any
HTTPS static host (GitHub Pages with the `Deploy LEO web app` workflow on a public repo, Netlify Drop, Cloudflare Pages), open the
address in Chrome (Safari on iPhone) -> *Add to Home screen* / *Install app*. The GitHub workflow *Build LEO Android APK* also
produces a ready `LEO-web` artifact.

**Install as an Android app:** see `android/README.md` (APK built by GitHub Actions; the UI is bundled inside the APK).

Notes: the Gemini key is stored only on the device. In the web app reminders ring only while LEO is open; the Android app uses
real alarms. Sinhala voice needs a Sinhala text-to-speech voice installed on the phone.

## Quick Install on Windows
1. Double-click **`Install_LEO.bat`** (or run `Install_LEO.ps1`).
2. It installs LEO to `%LOCALAPPDATA%\LEO_AI`, creates **Desktop** and **Start Menu** shortcuts (`LEO AI Agent`), and launches LEO.
3. On first launch, enter your **Name** and **Gemini API Key** (from Google AI Studio) in the setup modal.

## Run Directly Without Installing
- Double-click **`Launch_LEO.bat`** or run:
  ```powershell
  python main.py
  ```
- Optional browser mode:
  ```powershell
  python main.py --browser
  ```

## Build Standalone `LEO.exe`
Run **`build_exe.bat`** to package LEO into `dist\LEO.exe` using PyInstaller.
