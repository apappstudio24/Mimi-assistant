# Mimi Assistant (100% Offline Android AI Assistant)

A privacy-first Android AI assistant written in Kotlin (`package: com.mimi.assistant`) that runs **100% offline by default** (Local GGUF via `llama.cpp`). An optional cloud AI provider (Gemini / OpenAI-compatible / Anthropic) can be enabled in Settings with the user's own API key, stored encrypted on-device with Android Keystore. `INTERNET` permission is declared only for that optional feature.  
Built around a local **Gemma 2B Q4 (`.gguf`)** model via **NDK / `llama.cpp`**, Tamil-first offline voice (STT + TTS), Android control via `AccessibilityService` & `NotificationListenerService`, local SQLite memory, smart 3-stage reminders, and strict DND / Silent / Auto-Sleep rules.

---

## Architecture (2 Clear Parts)

### Part 1 — Local Brain & Offline Voice
- **NDK / C++ Bridge**: `app/src/main/cpp/CMakeLists.txt`, `app/src/main/cpp/llama_bridge.cpp`, and `com.mimi.assistant.llm.LlamaBridge`.
  - Auto-checks `Downloads/MimiModel` for a `.gguf` model file and includes a file & folder picker (SAF) to import into app-internal storage (`filesDir/models/`).
  - Real `llama.cpp` backend pinned to release `b13729` (cloned automatically in GitHub Actions).
  - When `app/src/main/cpp/llama.cpp` is absent locally, CMake gracefully builds a diagnostic stub so Gradle remains inspectable.
- **Strict Language Rule**: Defaults to **Tamil and natural Tanglish** for all replies, UI messages, and check-ins. Replies in English only when the user explicitly asks (e.g., *"in English"*, *"English la sollu"*).
- **Warm Persona & Honorifics**: Caring sibling/partner/friend + loyal assistant. Configurable honorific in Settings: **பாஸ்** (Boss), **அப்துல்** (Abdul), or **சார்** (Sir).
- **Strict Honesty Rule**: When uncertain, replies strictly `"எனக்கு இது சரியா தெரியல"`.
- **Offline Tamil Voice Pipeline**:
  - `OfflineSttEngine`: Android on-device `SpeechRecognizer` (`ta-IN`, `EXTRA_PREFER_OFFLINE = true`).
  - `OfflineTtsEngine`: Selects only offline (`!isNetworkConnectionRequired`) Tamil voices with rate/pitch/voice controls and clear status guidance if an offline Tamil voice pack is missing.
  - `ConversationManager`: Hands-free loop (`listen -> transcribe -> route/Gemma -> speak -> optional re-listen`) with echo suppression.

### Part 2 — Android Control & Automation
- **`MimiAccessibilityService`**: Open apps by name (Tamil/English aliases + installed app scan), scroll YouTube Shorts / Instagram Reels, double-tap like, open Settings, type text, and click Send **only after explicit OK confirmation**.
- **`ActionFlowStateMachine`**: Mandatory confirmation flows for:
  - **Messaging**: `"யாருக்கு மெசேஜ் பண்ணனும்?"` → `"என்ன மெசேஜ் பண்ணனும்?"` → draft → `"சென்ட் பண்ணவா?"` → sends only after OK.
  - **Calling**: `"யாருக்கு கால் பண்ணனும்?"` → confirms before dialing.
  - **YouTube**: `"என்ன சாங் சர்ச் பண்ணனும்?"` → opens YouTube & searches.
- **`MimiNotificationListenerService`**: Caches notifications locally in memory and reads them aloud in Tamil on request.

### UI & Overlay
- **In-app Dark Material 3 Chat UI** (`MainActivity`): Master ON/OFF toggle, model picker pill, offline voice/quiet/permission status pills, animated inline waveform bar, and chat view.
- **Floating Bottom Overlay** (`MimiOverlayService` + lock-screen `OverlayPromptActivity`): Google Assistant-style bottom sheet with animated `VoiceWaveformView`, compact live Tamil reply preview, mic toggle, and cancel button. Triggered by wake-word service (`WakeWordService`: *"Hey Mimi"* / *"ஹே மிமி"*) or quick launch.

### Local SQLite Memory & 3-Stage Reminders
- **Memories**: Save and recall item locations & personal facts (e.g., `"bike key is upstairs"` / `"பைக் கீ மாடியில இருக்கு"`).
- **3-Stage Reminders** (`AlarmManager` + `ReminderReceiver`):
  1. **1 hour before**: silent top notification.
  2. **12 minutes before** (10–15 min window): spoken Tamil voice alert (`"நீங்க ஞாபகப்படுத்த சொன்ன டாஸ்க் இருக்கு பாஸ்"`).
  3. **Exact time**: final reminder alert.
- **Proactive Check-ins & Water Reminders**: Gentle Tamil check-ins (*"வீட்டுக்கு போயிட்டியா?"*, *"எங்க இருக்க?"*, *"என்ன பண்ற?"*) and water-drinking nudges.

### DND, Silent & Auto-Sleep Rules
- Detects DND and Silent/Vibrate mode; suppresses speech and posts quiet notifications only.
- Home override toggle: **Speak even in Silent mode**.
- Temporary Quiet command: e.g. `"மதியம் 1 மணி வரை பேசாத"` / `"quiet until 1 pm"` + Settings time picker.
- Auto-silent inactivity timer: 30–60 minutes configurable while the screen is off; resumes cleanly on wake.

---

## Building the APK

### Option 1 — GitHub Actions (Recommended)
Push to `main` or manually run **Actions → Build Mimi Assistant Debug APK**. Download **`Mimi-Assistant-debug-apk`** (`app-debug.apk`) from the workflow run artifacts.

### Option 2 — Local Build
```bash
git clone --depth 1 --branch b13729 https://github.com/ggml-org/llama.cpp.git app/src/main/cpp/llama.cpp
./gradlew assembleDebug
```

## Using a Local Gemma 2B Q4 Model
1. Copy a quantized Gemma 2B Q4 `.gguf` file into `Downloads/MimiModel/` on your Android phone.
2. Open **Mimi Assistant** (or tap **Pick .gguf** / **Pick Folder** in Settings) to connect it.
3. Optional: Download an offline **Tamil (India)** voice pack in Android TTS Settings for spoken Tamil replies.

## Extension Hooks for Future Modules
All components live under `com.mimi.assistant` with clean interfaces:
- `com.mimi.assistant.llm.LlamaEngine` & `LlamaBridge`
- `com.mimi.assistant.core.CommandRouter`
- `com.mimi.assistant.llm.PromptBuilder`
- `com.mimi.assistant.data.MimiDatabaseHelper`
- `com.mimi.assistant.core.MimiAssistantController`
