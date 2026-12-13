# IRA Android Device Agent

A single-module Kotlin and Jetpack Compose Android client for IRA-OS. The phone transcribes speech locally and sends text to the separately hosted brain.

By default the phone stays connected to IRA-OS in the background (a foreground service with a small ongoing notification), so your other devices can control it: say "turn on the phone's flashlight" or "what's my phone battery?" to the laptop. It reconnects on its own, including after the phone restarts. Turn off **Stay connected** in Settings to connect only while sending a request; other devices then cannot reach the phone.

## Build and test

Requirements: JDK 17 or newer (Android Studio's bundled JDK works; point `JAVA_HOME` at it, for example `E:\Android Studio\jbr`), Android SDK Platform 35, and Android Build Tools. Then run:

```sh
./gradlew test
./gradlew assembleDebug
```

On Windows use `gradlew.bat` with the same tasks. Install `app/build/outputs/apk/debug/app-debug.apk` on the emulator or phone. Android lint (`lintDebug`) crashes with AGP 8.7.3 when Gradle runs on Java 25; tests and builds are unaffected.

## Emulator

Start IRA-OS on the laptop listening on port 8765. In IRA Device, pair with:

```text
Brain URL: ws://10.0.2.2:8765/v1/device
Token:     a device token from `python -m ira_os.devices add "Phone" phone` on the IRA-OS machine
```

`10.0.2.2` is the Android emulator's route to the host computer. Use **Test connection**, then save. Type a message or hold **Hold to talk** while speaking; Android SpeechRecognizer transcribes on the device and sends only the resulting text. The test request sends the harmless text `ping` using the standard device request frame.

## Real phone over Tailscale

Install and connect Tailscale on the phone. When IRA-OS runs on an always-on server with Tailscale Serve (see IRA-OS `deploy/DEPLOY.md`), pair with the server's HTTPS address. No port number is needed:

```text
wss://ira-brain.your-tailnet.ts.net/v1/device
```

With the free old-phone setup (IRA-OS `deploy/STANDBY.md`), put the old phone's address in **Brain URL** and your laptop's in **Standby brain URL**, for example `ws://your-laptop.your-tailnet.ts.net:8765/v1/device`. The app uses the standby while the main brain is unreachable and moves back within about 5 minutes of it returning.

If the brain still runs on your laptop instead, use the laptop's MagicDNS name and port, for example `ws://my-laptop.your-tailnet.ts.net:8765/v1/device`.

Use `wss://` for remote connections. The app accepts cleartext `ws://` only for localhost/127.0.0.1, the emulator host `10.0.2.2`, and `*.ts.net`; TLS protects the bearer token and conversation in transit on other networks.

## Permissions

- **INTERNET**: connect to the configured IRA-OS WebSocket endpoint.
- **RECORD_AUDIO**: requested on the first voice-input attempt; used while speaking to Android SpeechRecognizer. The app prefers offline recognition, and sends the transcription rather than audio to IRA-OS.
- **MODIFY_AUDIO_SETTINGS**: set the media stream volume for `set_volume` actions.
- **CAMERA**: requested only when a flashlight action needs it. Android requires camera permission to control the torch; this app does not take camera photos or video.
- **FOREGROUND_SERVICE, FOREGROUND_SERVICE_SPECIAL_USE**: keep the connection to IRA-OS open while the app is in the background.
- **POST_NOTIFICATIONS**: show the ongoing "Connected to IRA" notification (requested when you save pairing on Android 13+).
- **RECEIVE_BOOT_COMPLETED**: reconnect after the phone restarts.

The app does not request location, contacts, phone, or storage access. Apps can be opened only when their exact package names are explicitly listed in Settings. Capabilities with malformed arguments and unknown capability names are refused. Actions requiring confirmation are denied unless **Yes** is explicitly selected.

Actions sent from other devices go through the same checks. Because nobody may be looking at the phone, those that need a local **Yes** are refused. Opening an app from another device works only while IRA is on screen (Android blocks background apps from opening others). The flashlight works only after camera permission was granted once. When IRA-OS asks to approve a risky action on another device (for example "shut down my laptop"), the phone shows and speaks the question; only **Yes** approves it.

## Data and network

The URL, token, allowlisted packages, phone name, and generated device ID are stored in Android Keystore-backed encrypted preferences. Cloud backup and device transfer are disabled for app data. Tokens are masked in the UI and are not written to logs. Network security configuration restricts cleartext transport as listed above. The app has no analytics or ad SDK and makes no network requests except the configured brain connection.
