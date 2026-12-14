# Provenance

Record of where the `scooter-service/` code came from, what has changed since,
and what is still inconsistent. Last verified: 2026-12-14.

This is a documentation record only. It does not change any Kotlin, Gradle,
manifest, or proto file.

## Upstream source

| Field | Value |
|-------|-------|
| Repository | [`madebymaybe/ola-ha`](https://github.com/madebymaybe/ola-ha) |
| Pinned commit | `50e67ddd16fd972fb91bbe2f8c5c32f840491a85` |
| License | GPL-3.0 (`LICENSE` and `NOTICE` carried over byte-identically) |
| Integration | Source snapshot, not a Git submodule |

## How the snapshot was verified

Every file under `scooter-service/` was hashed with `git hash-object` and
compared against `git ls-tree` for the pinned commit in a local clone of the
upstream repository. Files whose blob hash matches are byte-identical. No
network fetch was performed; re-run the comparison against the upstream remote
if the clone is ever in doubt.

## Snapshot inventory

### Upstream-derived and byte-identical (20 files)

All upstream `scooter-service/` files at the pinned commit are present and
unmodified:

- Build: `build.gradle.kts`, `settings.gradle.kts`, `app/build.gradle.kts`,
  `gradlew`, `gradlew.bat`, `gradle/wrapper/gradle-wrapper.{jar,properties}`,
  `gradle/gradle-daemon-jvm.properties`
- Source: `app/src/main/java/com/olaha/service/` — `ApiServer.kt`,
  `BootReceiver.kt`, `CanDecoder.kt`, `MainActivity.kt`, `NsdAdvertiser.kt`,
  `StateStore.kt`, `TelemetryService.kt`
- `app/src/main/AndroidManifest.xml`
- `app/src/main/assets/can_database.json`
- `app/src/main/proto/wifican.proto`
- `app/src/main/res/values/styles.xml`
- `README.md`

No upstream file is missing or locally modified.

### Local additions (not upstream)

| Path | Purpose | Notes |
|------|---------|-------|
| `app/src/main/proto/sync.proto` | Project-authored scooter-to-phone transport contract | New file; describes framing only, not encryption |
| `local.properties` | Local Android SDK path | Machine-specific, listed in `.gitignore` |

### Generated, not provenance

`scooter-service/app/build/` and `scooter-service/.gradle/` exist in the
working tree from earlier builds. Both are gitignored build output.

### Outside `scooter-service/`

`LICENSE` and `NOTICE` are byte-identical to upstream. Everything else in this
repository (root `README.md`, `docs/`, `protocol/`, `phone-app/`, `relay/`) is
this project's own work. `docs/ARCHITECTURE.md` shares a path with an upstream
file but has been rewritten and is not part of the pinned snapshot.

## Current package identity

All values below are inherited verbatim from the pinned upstream commit
(`app/build.gradle.kts` is byte-identical to upstream).

| Setting | Value | Location |
|---------|-------|----------|
| `applicationId` | `com.olaha.telemetry` | `scooter-service/app/build.gradle.kts` |
| `namespace` | `com.olaha.service` | `scooter-service/app/build.gradle.kts` |
| Kotlin package | `com.olaha.service` | all seven files under `app/src/main/java/com/olaha/service/` |
| Manifest components | `com.olaha.service.MainActivity`, `.TelemetryService`, `.BootReceiver` | `AndroidManifest.xml` |
| Protobuf Java package | `com.olaha.sync.v1` (`sync.proto`); `wifican` package only (`wifican.proto`) | proto files |
| Gradle root project | `OlaTelemetryService` | `settings.gradle.kts` |
| Version | `versionCode 9`, `versionName "0.3.7"` | `app/build.gradle.kts` |
| Install/launch | `adb shell am start -n com.olaha.telemetry/com.olaha.service.MainActivity` | `scooter-service/README.md` |

## Known drift and open items

1. **`com.olaha` vs `s1scope` naming (open question).** ADR-0001 names the
   intended repositories `s1scope-node` (head-unit service) and
   `s1scope-mobile` (companion app and relay), but the Android identifiers are
   still `com.olaha.*`. A repository-wide search for `s1scope` finds it only in
   `docs/adr/0001-repository-boundaries.md`; the Gradle files do **not** set
   `com.s1scope.node`. Whether a package rename is intended has not been
   decided. It should be a deliberate decision, not a drive-by edit: changing
   `applicationId` changes app identity, update compatibility, and the on-device
   data location, and renaming `namespace` requires moving source directories
   and updating manifest component names.
2. **"Snapshot" is only true for the upstream file set.** `sync.proto` is
   locally authored, so the module as a whole is not purely upstream code.
3. **`local.properties` is environment-specific** and gitignored; it is not part
   of the snapshot or of reproducible builds.
4. **Root `README.md` copy-at-commit claim** is verified for the upstream files
   listed above. It should be re-checked if upstream history changes.
