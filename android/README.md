# LEO Android app (v2: works WITHOUT the PC)

The app has two modes (switch with the small gear button at the bottom-left):

1. **On-phone LEO (default, no PC).** The whole LEO UI (talking face, hands-free, wake word, barge-in) is
   inside the APK and the brain runs on the phone:
   - Gemini is called directly from the phone with *your* Gemini API key (typed once in Settings, stored only in the app).
   - Memories, chat history and reminders are stored on the phone.
   - Voice in: Android's native recognizer (`si-LK` / `en-US`). Voice out: Android Text-to-speech.
   - Reminders ring as notifications even when the app is closed.
   - Phone actions: open links, YouTube search, device status. Google Search for current info (when the model allows it).
2. **PC mode.** Same as v1: scan the *Phone Access* QR in LEO on the PC; LEO then also controls the PC.

## Get the APK (no Android Studio needed)
1. Upload everything in the `leo-ai-agent` folder to a **private** GitHub repo (the `.github` folder must be included).
2. Repo -> **Actions** -> *Build LEO Android APK* -> **Run workflow**.
3. When green: open the run -> **Artifacts** -> `LEO-apk` -> unzip -> `app-debug.apk`.
4. Copy to the phone, allow "install unknown apps", install.

(Or open the `android/` folder in Android Studio and press Run. Gradle copies `../web` and `../assets` into the APK.)

## First run
Open the app -> Settings opens by itself -> enter your name and the Gemini API key
(https://aistudio.google.com/apikey) -> Save. Tap **Hands-free** and talk.
For Sinhala voice replies install the Sinhala voice in Android: Settings -> System -> Languages -> Text-to-speech (Google).

## Voice, wake word, YouTube, screen sharing (v2.1)
- **YouTube**: "play <song>" finds the top video and starts it in the YouTube app (search results only if that fails).
- **Hands-free** shows speech-recognizer problems on screen. If the phone has no Sinhala recognizer it falls back to English by itself.
- **Wake word**: Settings -> tick *Wake word* -> Save. LEO then keeps listening (screen on, app open) and answers only after "Leo" / "ලියෝ". While she is speaking only "Leo ..." or "stop" can interrupt her.
- **Share screen** button: Android asks for permission (a "LEO can see your screen" notification stays while it is on). Ask "what is on my screen?": LEO steps aside for ~5 s, takes a screenshot of the app you opened and answers with a vision model (Gemini key, or a Groq Llama-4 vision model). Tap the notification to come back.

## Limits
- Hands-free listens only while the app is open (screen on).
- On-phone LEO cannot control the PC (use PC mode for that) and needs internet for Gemini.
- Debug APK. For Play Store you need release signing.
