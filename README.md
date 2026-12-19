# S1Scope Node

[![CI](https://github.com/madebymaybe/s1scope-node/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/madebymaybe/s1scope-node/actions/workflows/ci.yml)

S1Scope Node is the Android head-unit service for the Ola S1. It runs on the
scooter's Android unit, talks to the local `wifican` service, decodes the
community CAN database, and exposes a read-only telemetry API on port `8765`.
It also samples telemetry into a durable on-device queue for S1Scope Mobile.

This is one of three repositories split out of the earlier combined checkout:

| Repository | Contents |
|------------|----------|
| **s1scope-node** (this one) | S1Scope Node Android head-unit service |
| [s1scope-mobile](https://github.com/madebymaybe/s1scope-mobile) | S1Scope Mobile Android phone app and optional self-hosted S1Scope Relay |
| [s1scope-protocol](https://github.com/madebymaybe/s1scope-protocol) | Shared record/protocol code and design documents |
| [ola-ha](https://github.com/madebymaybe/ola-ha) | S1Scope for Home Assistant integration (legacy repo name) |

## Layout

- `app/` - the Android application (`com.olaha.telemetry`, namespace
  `com.olaha.service`).
- `docs/PROVENANCE.md` - where this code came from, what is upstream-identical,
  and known drift.
- `docs/RECORD_SCHEMA.md` - the on-scooter companion record format.
- `docs/upstream-README.md` - the service README carried over from the upstream
  snapshot (build, install, pairing notes in their original form).

## Build

Prerequisites: JDK 25, Android SDK with platform 37 (`compileSdk 37`,
`minSdk 29`, `targetSdk 35`), and `local.properties` containing
`sdk.dir=<path-to-sdk>` (or `ANDROID_HOME` set). `local.properties` is
machine-specific and is not committed.

The service consumes the shared protocol project as a Gradle composite build.
`settings.gradle.kts` includes it at the relative path
`../s1scope-protocol`, so check out the protocol repository as a sibling
directory first:

```text
s1scope-node/
s1scope-protocol/
```

```bash
./gradlew :app:assembleDebug          # gradlew.bat :app:assembleDebug on Windows
./gradlew :app:testDebugUnitTest      # gradlew.bat :app:testDebugUnitTest on Windows
```

### CI

The GitHub Actions workflow
([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) runs on pushes to
`main` and on pull requests with JDK 25 (Temurin), the Android SDK (platform 37)
and Gradle caching. It executes `:app:assembleDebug :app:testDebugUnitTest`.

The workflow checks the public `s1scope-protocol` repository out next to this
repository; it needs no repository secrets. GitHub Actions cannot be run
locally; use the Gradle commands above.

### Release build and signing

Release builds use the existing stable node key so installed head units can
update without uninstalling. Configure it through environment variables (never
commit the key or passwords):

```text
OLA_RELEASE_KEYSTORE=/path/to/ola-ha-release.p12
OLA_RELEASE_KEYSTORE_PASSWORD=...
OLA_RELEASE_KEY_ALIAS=ola-ha-release
OLA_RELEASE_KEY_PASSWORD=...
```

Back up the keystore and password separately; losing them prevents shipping
updates to existing release installs. Bump `versionCode` and `versionName` for
each release, run `.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease`,
and publish from this repository as
`s1scope-node-<version>-scooter.apk` with a matching `.sha256` file.

## S1Scope Mobile sync settings

The activity also shows a **S1Scope Mobile sync settings** section, separate from
Home Assistant pairing (changing it never touches the HA API key):

- **Sampler** - enable/disable (on by default), sample interval (ms), full
  refresh every N samples, queue cap (MB), retention days (default 7), fsync on
  append (durable but slower), and whether old records may be evicted when the
  queue is full. Caching runs even when relay sync is off or no phone is
  reachable; records sync later.
- **Relay sync** - enable/disable, relay host and port, TLS, and the 16-byte
  phone ID (32 hex characters) shown under *S1Scope Mobile -> Relay settings*.
- **Live status** - sampler, queue and sync status, refreshed every second.
- A dev-only DANGEROUS option can delete queue records on an unverified relay
  ack. It is off by default; enabling it violates the relay trust model
  (ADR-0004).

Saving restarts only the S1Scope Mobile sync jobs; Home Assistant telemetry
keeps running.

## Install and start

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.olaha.telemetry/com.olaha.service.MainActivity
```

## Pairing

The activity shows service status, host/port, a 6-digit pairing code, a compact
QR pairing payload, and the fallback API key. Home Assistant can discover the
service over mDNS (`_ola-telemetry._tcp`) and exchange the code for the key at
`POST /api/v1/pair`. The code is single-use: a successful pairing rotates it to
a fresh code shown on screen. Manual host/API-key configuration also works. See
[`docs/upstream-README.md`](docs/upstream-README.md) for the full description.

The service is deliberately read-only: no ADB, root, arbitrary shell commands,
CAN writes, or vehicle controls.

## Related documentation

The protocol repository holds the shared design documents:
[ARCHITECTURE.md](https://github.com/madebymaybe/s1scope-protocol/blob/main/docs/ARCHITECTURE.md),
[CONTRACT_SPEC.md](https://github.com/madebymaybe/s1scope-protocol/blob/main/docs/CONTRACT_SPEC.md),
[SECURITY_CONTRACT.md](https://github.com/madebymaybe/s1scope-protocol/blob/main/docs/SECURITY_CONTRACT.md),
and the [ADRs](https://github.com/madebymaybe/s1scope-protocol/tree/main/docs/adr).

## Provenance and license

The Android project was copied from
[`madebymaybe/ola-ha`](https://github.com/madebymaybe/ola-ha) at commit
`50e67ddd16fd972fb91bbe2f8c5c32f840491a85`. All upstream `scooter-service/`
files were verified byte-identical at that commit; `sync.proto` is a local
addition. See [`docs/PROVENANCE.md`](docs/PROVENANCE.md) for the verified
inventory.

One upstream file is intentionally modified in this repository:
`settings.gradle.kts` now points `includeBuild` at `../s1scope-protocol`
instead of `../protocol`, to match the repository split. Everything else is as
copied.

This project is GPL-3.0. Keep `LICENSE` and `NOTICE` with redistributed source
and binaries. It is an independent community interoperability project, not
affiliated with, endorsed by, or supported by Ola Electric.
