# Strawberry — Hands-Free AI Voice Assistant for Android

**Fast, natural AI voice assistant built natively for Android.** Replace Google Assistant with your power button or home swipe, talk eyes-free over Bluetooth in Car Mode, run instant offline on-device actions, and choose from 46 studio HD voices.

- **Website:** [https://strawberry.li](https://strawberry.li)
- **Download on Google Play:** [Strawberry: AI Voice Assistant](https://play.google.com/store/apps/details?id=com.lorem.strawberry&referrer=utm_source%3Dgithub%26utm_medium%3Dreadme%26utm_campaign%3Drepository)
- **Preview HD Voices:** [strawberry.li/voices](https://strawberry.li/voices)
- **Replace Google Assistant Guides (Samsung, Xiaomi, Pixel, OnePlus, Nothing, Motorola):** [strawberry.li/replace-google-assistant](https://strawberry.li/replace-google-assistant)
- **Strawberry Pro & Christmas 2026 Offer:** [strawberry.li/pro](https://strawberry.li/pro) · [strawberry.li/christmas-2026](https://strawberry.li/christmas-2026)
- **Community Discord:** [discord.gg/swer96yR8F](https://discord.gg/swer96yR8F)

## Key Features

- **Instant Free Guest Mode:** Start talking right away with zero login or account required.
- **46 Studio HD Voices:** Natural streaming speech synthesis with live playback speed control (`0.75x`–`1.5x`) and automatic offline voice failover.
- **Hands-Free Bluetooth Car Mode:** Automatic Bluetooth HFP/SCO audio routing and continuous voice loop built for driving.
- **Android Default Digital Assistant:** Invoke Strawberry from the power button, home swipe, Home Screen Widget, or Quick Settings tile.
- **Offline On-Device Actions:** Instant local execution for timers, alarms, opening apps, and placing calls without waiting on the cloud.
- **Multimodal & Local Privacy:** Share text or photos straight into Strawberry; chat history and personal memory stay stored locally on your Android device.
- **Pure `#000000` OLED UI:** Clean, dark-first Jetpack Compose interface.

## Architecture

The Android app is built with Kotlin, Jetpack Compose, Hilt, Room, and Ktor, organized around a reactive voice-loop state machine:

- **`core/`** — Core abstractions (`TtsEngine`, `LlmClient`, `SpeechInput`, `ScoController`) and structured logging.
- **`conversation/`** — `ConversationOrchestrator` drives the listen → think → speak → listen loop as a sealed `ConversationState` machine; `ConversationService` manages foreground audio.
- **`offline/`** — `OfflineActionRouter` handles instant on-device actions (timers, alarms, calls, app launch).
- **`audio/`** — Native Android `SpeechRecognizer` wrapper with automatic language detection and Bluetooth SCO audio routing.
- **`chat/`** — Account-scoped Room database persistence (`ChatStore`) and image attachment pipeline (`ImageStore`).
- **`review/`** — Retention-aware Google Play In-App Review manager with Car Mode safety guards.
- **`di/`** — Hilt dependency graph and runtime engine registry.

## Building Locally

1. Clone the repository and open `android/` in Android Studio (JDK 17, Android SDK 36).
2. Add your local build configuration values in `local.properties` (`GOOGLE_WEB_CLIENT_ID`, `AUTH_SERVER_URL`).
3. Run unit tests:
   ```bash
   ./gradlew testDebugUnitTest
   ```
4. Build debug APK:
   ```bash
   ./gradlew assembleDebug
   ```

## License

MIT License
