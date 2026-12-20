# Personal AI Command Center (Android, API 26+)

Native Kotlin + Jetpack Compose app. All 12 modules are in this one project:
command center, phone control, memory, AI engine (Qwen2.5 0.5B / SmolLM2 360M offline; Gemini, Groq, any OpenAI-compatible API online),
multi-agent team + workflows, productivity, learning, research, files/documents, voice, security, automation.

## Build
1. Open this folder in Android Studio (Koala or newer), let Gradle sync.
2. (For offline AI) run `scripts/setup_llama.sh` once, install NDK + CMake via SDK Manager, re-sync.
   Without this step the app builds and works with online providers; local models show "engine not in this build".
3. (Android Studio creates the Gradle wrapper on sync.) Build > Build APK(s), or `./gradlew assembleRelease` (debug-signed, sideloadable). Install on the phone.
4. In the app: Settings > download Qwen2.5 0.5B (~400 MB, Wi-Fi recommended), or paste a free Gemini/Groq key.

## Notes
- Written without an Android SDK available, so it has NOT been compiled here. Expect to fix a few compile errors on first build.
- llama.cpp's C API changes often; if the NDK build fails in cpp/llama_jni.cpp, adjust the renamed calls.
- Android limits: Wi-Fi/Bluetooth toggling is blocked on newer Android (settings panel opens instead); wake-word is intentionally off.

## Get the APK without Android Studio
1. Create a free GitHub repo and upload this folder (keep the `.github` folder).
2. Open the repo's Actions tab > "Build APK" > Run workflow.
3. When it finishes (about 10-15 min), download "AI-Command-Center-apk" from the run page, unzip, and install the .apk on your phone (allow "install unknown apps").
If the build fails, the log shows the compile error; send it to me and I'll fix it.
