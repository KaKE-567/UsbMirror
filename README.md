# UsbMirror

Android-to-Android USB Debugging (ADB) screen and audio mirroring app built with Jetpack Compose, Navigation 3, and a bundled scrcpy-style capture server.

## Architecture

- **`:server`** (`com.usbmirror.server`): Lightweight Java DEX capture server (`mirror-server.jar`) compiled and bundled automatically into `:app` assets during Gradle build. Runs on the target device via `app_process` over ADB, mirroring the display to a hardware H.264/HEVC `MediaCodec` encoder (`VideoStreamer`) and capturing system audio (`AudioStreamer`, Android 11+ targets) over `localabstract:` sockets.
- **`:app`** (`com.usbmirror`):
  - **USB OTG & ADB (`usb/`, `adb/`)**: Enumerates ADB USB interfaces (`0xFF/0x42/0x01`), manages explicit mutable USB permission `PendingIntent`s, performs RSA-2048 ADB authentication (`AdbCrypto`), pushes `mirror-server.jar` via `sync:`, and multiplexes streams (`AdbClient`).
  - **Low-Latency Decoding (`stream/`, `mirror/`)**: Hardware-accelerated `MediaCodec` H.264/HEVC decoding directly onto a Compose-hosted `SurfaceView` with dynamic rotation handling, plus AAC audio decoding into a low-latency `AudioTrack`.
  - **UI (`ui/`)**: Material 3 Jetpack Compose UI with Edge-to-Edge, adaptive phone/tablet layout, and Navigation 3 (`HomeRoute`, `MirrorRoute`, `SettingsRoute`).

## Building with GitHub Actions

Push this directory to a GitHub repository (`main` or `master` branch) and the workflow in `.github/workflows/build.yml` will automatically:

1. Run local JUnit unit tests (`./gradlew :app:testDebugUnitTest`)
2. Run Android Lint (`./gradlew :app:lintDebug`)
3. Build Debug & Release APKs (`./gradlew :app:assembleDebug :app:assembleRelease`)
4. Upload the built APKs as downloadable workflow artifacts (`usbmirror-debug-apk`, `usbmirror-release-apk`).

## Usage

1. Enable **USB Debugging** in Developer Options on the second Android phone.
2. Connect the two Android devices using a USB-C / OTG data cable.
3. Open **UsbMirror** on the host phone, tap **Grant USB Access**, then tap **Mirror Screen**.
4. Approve the *"Allow USB debugging?"* RSA prompt on the second phone.
