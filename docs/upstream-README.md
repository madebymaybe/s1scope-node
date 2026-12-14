# OlaHA Telemetry Service

Standalone Android service intended to run on the scooter head unit. It uses
the local `127.0.0.1:50005` `wifican` service, decodes the community CAN
database, and exposes the same read-only API as the PC gateway on port 8765.

## Prerequisites

- Android SDK with platform 37 (`compileSdk 37`, `minSdk 29`, `targetSdk 35`).
- `local.properties` containing `sdk.dir=<path-to-sdk>`, or `ANDROID_HOME` set.
- JDK 25 for the Gradle daemon (Java 11 bytecode target). Gradle 9.6 via the
  wrapper.

## Build

```bash
./gradlew :app:assembleDebug          # gradlew.bat :app:assembleDebug on Windows
```

## Install and start

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.olaha.telemetry/com.olaha.service.MainActivity
```

## Pairing

The activity displays the service status, host/port, 6-digit pairing code, a
compact QR pairing payload, and the fallback API key. Home Assistant can
discover the service over mDNS (`_ola-telemetry._tcp`) and exchange the code for
the key at `POST /api/v1/pair`. Manual host/API-key configuration also works.

The QR contains an `ola-scooter://pair` URI with version, host, port, and the
one-time pairing code. It does not contain the permanent API key. A normal
phone-camera scan does not automatically launch Home Assistant; use mDNS
discovery in Home Assistant and enter the displayed code.

The pairing code is single-use: a successful pairing immediately rotates it to
a fresh random code (shown in the activity and encoded in the QR payload). You
do not need to clear app data to pair another Home Assistant instance - just use
the code currently on screen.

This version is deliberately read-only. It does not use ADB, root, arbitrary
shell commands, CAN writes, or vehicle controls.
