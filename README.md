# IRA Android Device Agent

A single-module Kotlin and Jetpack Compose Android client for IRA-OS. The phone transcribes speech locally and sends text to the separately hosted brain over one authenticated WebSocket request at a time.

## Build and test

Requirements: JDK 17, Android SDK Platform 35, and Android Build Tools installed. The starting repository did not contain Gradle wrapper files. With Gradle 8.9 installed once, generate them from the root:

```sh
gradle wrapper --gradle-version 8.9
```

Then run:

```sh
./gradlew test
./gradlew assembleDebug
```

On Windows use `gradlew.bat` with the same tasks. Install `app/build/outputs/apk/debug/app-debug.apk` on the emulator or phone. AGP 8.7.3 is paired with Gradle 8.9.

## Emulator

Start IRA-OS on the laptop listening on port 8765. In IRA Device, pair with:

```text
Brain URL: ws://10.0.2.2:8765/v1/device
Token:     the token configured in IRA-OS
```

`10.0.2.2` is the Android emulator's route to the host computer. Use **Test connection**, then save. Type a message or hold **Hold to talk** while speaking; Android SpeechRecognizer transcribes on the device and sends only the resulting text. The test request sends the harmless text `ping` using the standard device request frame.

## Real phone over Tailscale

Install and connect Tailscale on the phone and laptop. Configure IRA-OS to listen on an address reachable through the laptop's Tailscale interface and allow the phone through the host firewall. Pair using the laptop's MagicDNS name, for example:

```text
wss://my-laptop.example.ts.net:8765/v1/device
```

Use `wss://` for remote connections. The app accepts cleartext `ws://` only for localhost/127.0.0.1, the emulator host `10.0.2.2`, and `*.ts.net`; TLS protects the bearer token and conversation in transit on other networks.

## Permissions

- **INTERNET**: connect to the configured IRA-OS WebSocket endpoint.
- **RECORD_AUDIO**: requested on the first voice-input attempt; used while speaking to Android SpeechRecognizer. The app prefers offline recognition, and sends the transcription rather than audio to IRA-OS.
- **MODIFY_AUDIO_SETTINGS**: set the media stream volume for `set_volume` actions.
- **CAMERA**: requested only when a flashlight action needs it. Android requires camera permission to control the torch; this app does not take camera photos or video.

The app does not request location, contacts, phone, or storage access. Apps can be opened only when their exact package names are explicitly listed in Settings. Capabilities with malformed arguments and unknown capability names are refused. Actions requiring confirmation are denied unless **Yes** is explicitly selected.

## Data and network

The URL, token, allowlisted packages, and generated device ID are stored in Android Keystore-backed encrypted preferences. Cloud backup and device transfer are disabled for app data. Tokens are masked in the UI and are not written to logs. Network security configuration restricts cleartext transport as listed above. The app has no analytics or ad SDK and makes no network requests except the configured brain connection.
