# BLE unlock protocol (scooter side, Phase 2: binder actuation)

Experimental scooter-side implementation of BLE unlock for the Ola HA
telemetry app (`com.olaha.telemetry`). **Phase 2 actuates for real:**
requests are authenticated, passed through the safety interlocks and rate
limiting (unchanged from Phase 1), and — only when everything passes — an
unlock command is sent to the stock vehicle-parser (VDP) commander service
over binder (see [Phase 2 — binder actuation](#phase-2--binder-actuation)).
When the vehicle CAN bus is asleep, one fixed CAN wake frame is sent first
(see [Phase 2b — vehicle wake](#phase-2b--vehicle-wake)); it is the only
CAN frame this app writes.
The Phase-1 log-only actuator (`LogOnlyUnlockActuator`) has been removed;
there is no log-only mode any more. This document describes the wire
protocol, the scooter-side state machines, the security model, and the
Phase-2 binder path.

Two independent behaviours mirror the OEM app. Both are **off by default**
and can be enabled separately in MainActivity ("BLE unlock (experimental)"):

1. **Connection unlock** — the phone connects over GATT, authenticates with
   a challenge–response proof, then requests unlock.
2. **Proximity unlock** — the phone advertises an authenticated token; the
   scooter scans for it and, after a dwell check, requests unlock. (The
   token is the authentication; there is no GATT connection in this flow.)

Settings live in their own preferences file `ola_ble_unlock` (separate from
`ola_telemetry` and `ola_companion`, ADR-0002):

| Key | Default | Meaning |
|---|---|---|
| `connection_unlock_enabled` | `false` | Enable connection unlock |
| `proximity_unlock_enabled` | `false` | Enable proximity unlock |
| `ble_secret_hex` | `""` | 32-byte shared secret as 64 hex chars |
| `proximity_rssi_threshold_dbm` | `-70` | Clamped to −90…−50 dBm |
| `last_proximity_counter` | `0` | Last accepted proximity counter (persisted) |

Enabling either toggle without a valid 64-hex secret is rejected by
`BleSettingsValidator`; nothing is saved in that case.

## Provisioning

The phone does not need the 64-char secret retyped by hand. Once the phone
has paired with the scooter (it holds the scooter API key from
`POST /api/v1/pair`), it can fetch the currently provisioned BLE secret over
the LAN from the existing scooter HTTP API (port 8765, plaintext — trusted
LAN only, like the rest of `ApiServer`):

```
GET /api/v1/ble-secret
x-api-key: <scooter API key>
```

Auth is the same `x-api-key` check as `GET /api/v1/state`, and non-read
methods are rejected the same way. Responses:

| Status | Body | Meaning |
|---|---|---|
| `200 OK` | `{"ble_secret_hex":"<64 lowercase hex>"}` | A secret is provisioned |
| `401 Unauthorized` | `{"detail":"invalid API key"}` | API key missing or wrong |
| `404 Not Found` | `{"detail":"ble secret not provisioned"}` | Authorized, but no valid secret provisioned |
| `405 Method Not Allowed` | `{"detail":"method not allowed"}` | Non-read method (e.g. `POST`) |

The secret is read fresh from `BleConfigStore` on every request, so rotating
or clearing it in MainActivity takes effect immediately. The value is never
written to logs. In the phone app this is the "Fetch secret from scooter
(LAN)" action; MainActivity's selectable secret display remains as a manual
fallback.

## UUIDs

Constants in `BleUnlockController`. The GATT service/characteristic UUIDs
are fixed random v4 UUIDs; the proximity service UUID is instead a 16-bit
UUID (see [Proximity flow](#proximity-flow)):

| Role | UUID |
|---|---|
| GATT service (connection unlock) | `f3f9d4f9-59a1-43a0-ad0b-b8f68a5a5af6` |
| Challenge characteristic | `4652ecce-b9be-4b99-9f90-8a48a70e35a1` |
| Command characteristic | `472f5a69-392c-4d54-a56d-8780a8093d33` |
| Status characteristic | `67a1c98f-bedd-40c8-b2ee-b9b0785b3573` |
| Client Characteristic Configuration (CCCD, standard) | `00002902-0000-1000-8000-00805f9b34fb` |
| Proximity service (phone advertises this UUID) | `0000fea1-0000-1000-8000-00805f9b34fb` (16-bit UUID `0xFEA1` in Bluetooth-base canonical form) |

## GATT characteristics

| Characteristic | Properties | Payload |
|---|---|---|
| Challenge | READ | 32-byte nonce (see below) |
| Command | WRITE (with response) | `0x01 ‖ proof[32]` (33 bytes). Anything else is malformed. |
| Status | READ, NOTIFY (via CCCD) | 1-byte result code (below) |

Reads support byte-offset chunking (`core` specification style): the server
returns `payload[offset..]`; a bad offset returns `GATT_INVALID_OFFSET`.

### Challenge / nonce lifecycle

- A fresh 32-byte nonce is issued per device address when the device
  connects.
- Each read of the challenge characteristic generates a **fresh** nonce and
  replaces the previous one for that device — only the most recently issued
  nonce is valid ("latest read wins"). Clients should read once, then write.
- The nonce is **single-use**: it is consumed on *any* command write that
  carries a well-formed proof, whether verification succeeds or fails. A
  failed attempt cannot be retried against the same nonce, and a successful
  proof cannot be replayed.
- Disconnecting clears the device's pending nonce.

### Connection auth flow

```
Phone                                    Scooter
  |  connect (GATT)                        |
  |--------------------------------------->|
  |  read challenge                        |  fresh nonce issued
  |<---------------------------------------|
  |  proof = HMAC-SHA256(secret,           |
  |          ASCII "unlock-v1" ‖ nonce)    |
  |  write command: 0x01 ‖ proof           |
  |--------------------------------------->|
  |                                        |  consume nonce, verify proof
  |                                        |  (constant-time compare)
  |                                        |  record auth outcome, run
  |                                        |  UnlockGate, then actuator
  |  write response: 1 result-code byte    |
  |<---------------------------------------|
  |  (optional) subscribe to status        |
  |  notifications for later results       |
  |<---------------------------------------|
```

Proof verification uses `MessageDigest.isEqual` (constant-time). The secret
never crosses the link; only the HMAC does.

### Result codes

One byte, returned as the command write response (transport still reports
`GATT_SUCCESS` so the client can read the application result) and mirrored
in the status characteristic (read + notify on change):

| Code | Meaning |
|---:|---|
| 0 | Idle (no request evaluated yet this run) |
| 1 | Accepted — the unlock command was dispatched successfully: actuator `CONFIRMED` (the `0x144` transition to unlocked was observed) **or** `DISPATCHED_UNCONFIRMED` (transaction succeeded, no transition observed within the confirmation window — 8 s if CAN was fresh at dispatch, 20 s if it was stale; see [Phase 2 — binder actuation](#phase-2--binder-actuation)) both map here |
| 2 | Authentication failed (bad/missing/stale proof or nonce) |
| 3 | Denied by interlock (`DISABLED`, `NO_SECRET`, `ALREADY_UNLOCKED`, `NOT_LOCKED_KNOWN`, `MOVING_OR_SPEED_UNKNOWN`, `VEHICLE_NOT_PARKED`). `STALE_CAN` is retained in the `UnlockDenyReason` enum for compatibility but is no longer emitted — stale CAN is decided by the last-known-state checks instead (see [Interlock gate](#interlock-gate-unlockgate)) |
| 4 | Rate limited or locked out (`RATE_LIMITED`, `LOCKED_OUT`) |
| 5 | Actuator `NOT_IMPLEMENTED`. Retained for compatibility only — the Phase-2 binder actuator never returns it, so the default build does not emit 5 |
| 6 | Malformed payload (not exactly `0x01 ‖ 32-byte proof`) |
| 7 | Vehicle command failed — actuator `FAILED`: bind timeout/failure, commander lookup (tx2) failure, or command transaction (tx5) failure/exception. The specific reason (exception type/message only) is recorded in the controller's `lastError` status. The Phase-2b wake step never produces this code: a rejected or failed wake is logged and the unlock command is still dispatched |

Phase 2 therefore emits exactly codes **0, 1, 2, 3, 4, 6 and 7** in the
default configuration (5 only if a non-binder actuator were ever plugged
in). Code 8 is **not** used/needed: `CONFIRMED` and
`DISPATCHED_UNCONFIRMED` deliberately share code 1 (the command was
accepted and dispatched either way); the distinction is recorded in the
`actuatorResult` field of the request status and in the logs.

Malformed payloads are not counted as authentication failures. Auth
failures are only counted when a well-formed proof fails verification.

## Proximity flow

The **phone** advertises (the scooter only scans). The phone advertises
with **legacy advertising** — `AdvertiseSettings` /
`BluetoothLeAdvertiser.startAdvertising`, i.e. the classic 31-byte legacy
payload — under the 16-bit proximity service UUID `0xFEA1`
(`0000fea1-0000-1000-8000-00805f9b34fb`, the Bluetooth-base canonical form
of that 16-bit UUID). It must **not** use extended advertising: extended
advertising is unsupported on some phones (on the user's Pixel it fails
with Error 4), and a 128-bit UUID list element for the service UUID plus
the 20-byte service data would not fit a 31-byte legacy payload anyway.

Legacy byte budget (≤ 31 bytes total):

| Element | Bytes |
|---|---:|
| Flags | ≤ 3 |
| Service UUID list (16-bit `0xFEA1`: length + type + 2-byte UUID) | 4 |
| Service data (length + type + 2-byte UUID + 20-byte payload) | 24 |
| **Total** | **≤ 31** |

The phone must include, as **service data for the proximity service UUID**,
exactly 20 bytes (token/auth format unchanged by the advertising-mode and
UUID-width change):

```
counter[8] || token[12]
counter = unsigned 64-bit big-endian, strictly increasing per advertisement
token   = HMAC-SHA256(secret, ASCII "prox-v1" ‖ counter)[0..12)
```

The counter cannot be omitted: a token alone cannot be checked for replay.
The phone increments the counter for every advertisement it sends and
persists it (the counter must survive phone restarts, otherwise an old
counter will be permanently rejected as stale).

Scooter side (`BleUnlockController` scan callback, `BleAuth`):

- Scan filter (`ScanFilter.setServiceUuid(ParcelUuid(PROXIMITY_SERVICE_UUID))`)
  matches only the proximity service UUID; scan mode is
  `SCAN_MODE_LOW_POWER`. The 16-bit UUID needs no scanner-side special
  casing: `ParcelUuid` equality is by UUID value, the framework expands
  short UUIDs to the Bluetooth-base canonical form
  (`0000fea1-0000-1000-8000-00805f9b34fb`), and the callback extracts the
  payload with `getServiceData(ParcelUuid(PROXIMITY_SERVICE_UUID))` exactly
  as before.
- Service data that is not exactly 20 bytes is ignored.
- The token is verified in constant time and accepted only if
  `counter > lastAcceptedCounter`. On acceptance the new counter is
  persisted immediately (even if the RSSI is too weak to count towards
  dwell — a captured weak advertisement must not be replayable closer).
- A failed verification with a *newer* — or current — counter counts as an
  auth failure towards lockout. A stale counter (`counter <
  lastAcceptedCounter`) is ignored entirely (already-seen advertisements
  replayed later must not penalise the owner or count towards anything).
- Genuine duplicate advertisements (same *current* counter,
  `counter == lastAcceptedCounter`, with a token that matches that counter)
  count towards dwell, using each sample's RSSI — the phone repeats one
  counter for an extended period, so without this the 3-samples-in-60-s
  dwell requirement would be nearly unreachable. Nothing is persisted for
  duplicates (the counter is unchanged); replay protection is preserved
  because only the current counter's duplicates count — older-counter
  replays never count towards dwell.
- A verified token resets the gate's consecutive-auth-failure count.

### Dwell gate (`ProximityGate`)

Advertisements alone do not trigger anything. The scooter requires
**3 valid-token samples with RSSI ≥ threshold** (default −70 dBm,
configurable −90…−50) **within a sliding 60 s window**, then runs the
unlock gate once and enters a 60 s cooldown. Evidence older than 60 s is
pruned; more than 60 s without any valid-token sample clears the evidence.
Invalid-token samples never count and never reset the count (documented
choice: unauthenticated noise/spoofing nearby must not erase evidence of
the legitimate phone approaching; expiry is purely time-based and applied
on the next valid sample).

### Why a counter, not time windows

The scooter's wall clock is unreliable (it boots without network time and
can drift/jump), so time-window token validity cannot be trusted on this
hardware. A persisted monotonic counter gives replay protection using only
state both sides control. Gaps are fine (advertisements are lossy); only
strictly increasing counters advance the persisted counter, so once a
newer counter has been seen any older advertisement is rejected forever
(duplicates of the *current* counter only count towards dwell, as above).

## Interlock gate (`UnlockGate`)

Pure, deterministic (injected clock). Checks, in order — first denial wins:

1. `DISABLED` — the toggle for the request's source is off.
2. `NO_SECRET` — no usable 32-byte secret provisioned.
3. `LOCKED_OUT` — 60 s lockout after 5 consecutive auth failures.
4. `RATE_LIMITED` — less than 5 000 ms since the last *accepted* request.
5. `NOT_LOCKED_KNOWN` — lock state unknown (`locked == null`); fail closed.
6. `ALREADY_UNLOCKED` — vehicle already unlocked.
7. `MOVING_OR_SPEED_UNKNOWN` — speed unknown/null or ≠ exactly 0.0 km/h
   (NaN counts as unknown). **Fail-closed on speed is mandatory.**
8. `VEHICLE_NOT_PARKED` — vehicle state is known and not `"Parked"`
   (including `"Unknown"`). A *null* vehicle state is allowed to pass this
   check only because the stronger interlocks above (known-locked,
   known-zero speed) have already passed.

CAN freshness (`canFresh` = `StateStore.telemetryFresh()`, i.e. vehicle
frames within 15 s) is **not** a hard denial. It selects which snapshot
checks 5–8 run against, with the toggle/secret/lockout/rate-limit checks
(1–4) keeping their precedence in both cases:

- **Fresh CAN** — the inputs are a live snapshot and every check above
  applies exactly as ordered.
- **Stale CAN** — the inputs are the *last-known* values retained in
  `StateStore`, and the request is allowed **only if** those last-known
  values pass the same checks 5–8: `locked == true` exactly, `speedKmh`
  exactly `0.0` (null or non-zero denies), and `vehicleState` null or
  `"Parked"` (same tolerance as the fresh path). Denial reasons are the
  specific per-check ones: `locked == null` → `NOT_LOCKED_KNOWN`,
  `locked == false` → `ALREADY_UNLOCKED`, speed null/≠ 0.0 →
  `MOVING_OR_SPEED_UNKNOWN`, known non-`"Parked"` state →
  `VEHICLE_NOT_PARKED`. (`STALE_CAN` remains in the `UnlockDenyReason`
  enum for compatibility and is no longer emitted.)

Rationale: stale CAN (`vehicle_asleep`) is the *normal parked state* —
the exact locked-and-parked state unlock exists for — not evidence of
motion. CAN asleep implies the vehicle is off/parked; the request wakes
the vehicle first (Phase-2b wake frame) and then sends the binder unlock
command (tx5), and fresh telemetry resumes once the vehicle wakes; and a
genuinely moving vehicle is awake and produces fresh
non-zero speed, which check 7 denies. The former hard `STALE_CAN`
denial made unlock unreachable in that normal state (observed on
device: phone tokens validating continuously while the parked, locked,
asleep vehicle never actuated). Note the stale path still fails closed
on every unknown: unknown lock state, unknown/non-zero speed and known
non-parked state all deny — only *known*-locked, *known*-stationary
last-known state passes.

**Persisted last-known gate state.** The stale path above reads the
last-known values retained in `StateStore`, which are lost on a process
restart — after a restart with the vehicle CAN asleep they are all null,
so the stale rule could never pass until the vehicle next wakes. To
survive restarts, the gate inputs are also persisted in the
`ola_telemetry` SharedPreferences (`ble_unlock_gate_locked`,
`ble_unlock_gate_speed_kmh`, `ble_unlock_gate_vehicle_state`, plus
`ble_unlock_gate_saved_at_ms`). Writes are change-only: one `apply()` of
the whole snapshot with a fresh saved-at fires only when a decoded frame
changes `locked`, changes `vehicleState`, or moves `speedKmh` to/from
exactly `0.0` — repeated `0x144` lock frames (~5 Hz) and
non-zero-to-non-zero speed updates while riding never write. On startup
the persisted snapshot is restored into `StateStore` **only if it was
saved within the last 48 hours**, and only into fields that are still
null, so live CAN values always win; older snapshots (or an
invalid/future saved-at) are ignored and the stale path then fails closed
on the null fields as before. The 48 h window is a trust bound on
last-known state, not a freshness extension: within it `canFresh` stays
false while asleep and the same stale-path checks 5–8 apply unchanged to
the restored values, and frames that merely confirm the restored values
do not refresh the saved-at (confirmation is not a change), so the
window always ages from the last actual transition.

Auth outcomes are fed in separately: failures increment the consecutive
count (5th failure starts the lockout; failures during an active lockout
do not extend it, and lockout expiry resets the count), a success resets
the count and clears lockout. The gate instance survives controller
restarts, so a settings restart cannot bypass a lockout.

The actuator is invoked **only** when authentication succeeded and the gate
allowed the request.

## Security notes

- **Secret provisioning/rotation.** The 32-byte secret is generated in
  MainActivity ("Generate new BLE secret") and displayed once, selectable,
  like the HA API-key fallback. A paired phone can fetch it automatically
  over the LAN (see [Provisioning](#provisioning)); manual entry is only a
  fallback. Rotating or clearing the scooter secret invalidates the phone
  until the phone is updated with the same value — the UI warns about this.
  The secret is never logged in full anywhere; logs/status only ever say
  provisioned / not provisioned.
- **No link-layer encryption needed for secret secrecy.** Both flows send
  only HMAC outputs (connection proof, proximity token). An observer
  cannot recover the secret from them (HMAC preimage resistance), and each
  proof is bound to a fresh single-use nonce (connection) or a monotonic
  counter (proximity). BLE pairing/encryption is therefore not required.
  (This does not make the *presence* of advertisements or device
  addresses private — see residual risks.)
- **Brute force.** Connection proof is a full 256-bit HMAC over a 256-bit
  nonce; proximity token is a truncated 96-bit HMAC over a known counter.
  Online guessing is infeasible; the 5-failure lockout is defence-in-depth
  and anti-spam, not the primary barrier.
- **Residual proximity risks (accepted; unchanged by Phase 2 — the same
  dwell + interlock path now actuates):**
  - *Relay / first-seen replay.* An attacker who captures a
    not-yet-seen advertisement can replay it (possibly amplified) before
    the legitimate phone's next advertisement advances the counter. RSSI
    checks raise the bar (the replay must appear strong and repeated for
    60 s) but do not cryptographically prove distance. BLE RSSI is not a
    secure ranging primitive.
  - *Residual replay via phone counter regression.* If the phone loses or
    resets its persisted counter, its advertisements will be rejected as
    stale until its counter passes the scooter's stored value; conversely
    the phone must never reuse counter values.
  - *Availability.* An attacker flooding spoofed advertisements with newer
    counters but bad tokens can drive the scooter into lockout (60 s
    cycles), and a strong nearby transmitter can fake RSSI. Phase 2
    includes this in its design review: proximity actuation goes through
    the identical dwell gate, `UnlockGate` interlocks and 5 s rate limit
    as connection unlock, and the residual risks above remain accepted
    (they should be re-reviewed before any wider rollout).
- **Fail-closed posture.** Everything denies by default: toggles off, no
  secret, unknown lock/speed state, known non-parked or moving state,
  invalid/stale tokens, missing permissions, absent adapter — all
  recorded in status, never crashes. (Stale CAN alone no longer denies:
  it is the normal parked/asleep state, and the stale path still
  requires last-known locked + exactly 0.0 km/h — see
  [Interlock gate](#interlock-gate-unlockgate).)

## Controller behaviour summary

- `BleUnlockController` (in `TelemetryService`) is fully contained: every
  failure is caught, recorded in `BleUnlockStatus.lastError`, and logged;
  nothing throws into the telemetry service. It starts independently of the
  companion pipeline and keeps working when that pipeline is disabled.
- Capabilities are probed at start (adapter present/enabled, LE advertiser
  present, multiple advertisements, LE 2M / coded PHY / extended
  advertising) and surfaced in status.
- Connection unlock: GATT server + `ADVERTISE_MODE_LOW_POWER` advertising
  of the GATT service UUID (connectable, no timeout) — only when its toggle
  and a secret are present. `onStartFailure` and `SecurityException`
  (missing `BLUETOOTH_ADVERTISE`/`BLUETOOTH_CONNECT` on API 31+) are
  captured into status.
- Proximity: filtered low-power scan — only when its toggle and a secret
  are present. `SecurityException` (missing `BLUETOOTH_SCAN`, or
  `ACCESS_FINE_LOCATION` on API 29–30) is recorded, not fatal.
- Callbacks never block binder threads: all processing is posted to a
  dedicated `OlaBleUnlock` handler thread (**not** the main looper).
  Phase-2 actuation blocks that thread (bind latch + confirmation poll);
  that is acceptable there, and the main thread is never blocked. The
  actuator posts `bindService` to the main looper itself and waits on the
  handler thread.
- `start()`/`stop()`/`restart()` are idempotent; stop closes the GATT
  server, stops advertising/scanning, drops pending nonces, subscriptions
  and the cached secret bytes, and unbinds the vehicle-parser service
  (guarded). The handler thread lives for the controller's lifetime.

## Phase 2 — binder actuation

`BinderUnlockActuator` (default-constructed by `BleUnlockController`)
replaces the removed log-only actuator. It actuates through the stock
commander service over binder. It writes to CAN only in the Phase-2b wake
step below, and only when a wake source is configured and CAN is stale:
one fixed frame (`0x6D1`), never the unlock command itself. The earlier
CAN-actuation TODOs (`0x690` semantics, sending the unlock over CAN) are
superseded by this path.

**Binder path (verified on device beforehand):**

| Step | Detail |
|---|---|
| Component | `ComponentName("com.olaelectric.vehicleparser", "com.olaelectric.vehicleparser.services.VehicleParserService")`, bound with `BIND_AUTO_CREATE` via the application context |
| Vehicle binder descriptor | `com.olaelectric.vehicleinterface.IVehicleService` |
| Commander lookup | Transaction **2** on the vehicle binder, interface token `com.olaelectric.vehicleinterface.IVehicleService`, no further writes; returns the commander binder (`readStrongBinder()`) |
| Commander descriptor/token | `com.olaelectric.vehicleinterface.ICommanderService` |
| Command | Transaction **5** (`sendCloudCommandToScooter`, per AIDL Stub constants) on the commander binder |

**Command parcel — replicated exactly from the known-good client; do not
add writes:**

```
data.writeInterfaceToken("com.olaelectric.vehicleinterface.ICommanderService")
data.writeInt(1)                 # meaning unknown; replicated verbatim
data.writeInt(commandOrdinal)    # 1 = vehicle unlock, 2 = vehicle lock
commanderBinder.transact(5, data, reply, 0)
reply.readException()
```

Only ordinal **1 (unlock)** is ever sent by this feature; ordinal 2
(lock) exists in the referenced client code but is never written here.
Both parcels are recycled in `finally`. Failures (bind timeout/failure,
tx2 lookup failure, tx5 returning false or throwing) map to actuator
`FAILED` → result code **7**, with the reason (exception type/message
only, never parcel contents) recorded in the controller's `lastError`.

**Confirmation.** After a successful tx5, the actuator polls the injected
lock-state provider — the same `StateStore.locked` snapshot the
controller uses for interlocks, i. e. the `0x144` frame's
`Vehicle_state_BCM_ULock` (3.0 = locked → `true`, 1.0 = unlocked → `false`)
— immediately, then every **250 ms** up to the confirmation deadline
selected from the injected `canFreshProvider`
(`StateStore.telemetryFresh()`, wired by `BleUnlockController` to
`vehicleSnapshot().canFresh`), sampled once per request before any binder
work: **8 s** if CAN was fresh at dispatch, or **20 s** if it was stale —
the normal parked/asleep state, where the vehicle must first be woken
(Phase 2b) and then execute the command before a fresh `0x144`
transition can appear. The actuator computes the deadline
(`UnlockConfirmationPoll.timeoutMsFor(canFresh)`) and passes it as
`timeoutMs` into the pure `awaitUnlockConfirmation` helper:

- `locked == false` → `CONFIRMED` → result code **1**.
- Still `true` (or unknown/`null`) at the deadline →
  `DISPATCHED_UNCONFIRMED` → result code **1** as well (the command was
  dispatched without error; only the observation is missing). Code 8 is
  deliberately not introduced for this distinction — state exactly: the
  emitted codes are 0, 1, 2, 3, 4, 6, 7 (see result-code table).

**Binding lifecycle.** The commander binder is cached (`@Volatile`) and
both binders get death recipients that clear the cache, so binder death
mid-session just makes the next request rebind lazily. The bind wait is
**15 s** (first bind may cold-start the service), performed with a
`CountDownLatch`: `bindService` is posted to a main-looper `Handler` and
the caller thread waits. `BleUnlockController.stop()` unbinds (guarded
`try/catch`, recorded in `lastError` on failure, never thrown). The
temporary `VdpBinderProbe`, whose binding pattern this reuses, has been
removed.

**Threading.** `requestUnlock` blocks for up to ~15 s (bind) + ~8 s
(confirmation; ~20 s when CAN was stale at dispatch and the vehicle must
wake first), plus — with stale CAN and a wake source — the Phase-2b wake
step before the bind (at most 2 requests 150 ms apart, each limited to a
3 s deadline). It is called from the controller's dedicated handler
thread, where that blocking is acceptable; it must not be called on the
Android main thread (the actuator refuses with `FAILED` if it detects the
main thread). The actuator serializes requests internally.

**Safety interlocks.** Actuation still happens only after
authentication succeeds and `UnlockGate` allows the request (toggle on,
secret provisioned, no lockout/rate-limit, known-locked, exactly
0.0 km/h, parked when state known — on fresh CAN from the live snapshot,
on stale CAN from the last-known values, which must pass the same checks;
see [Interlock gate](#interlock-gate-unlockgate)). The actuator performs no
interlock checks of its own. Also re-review before any wider rollout:
proximity relay risk (above), and whether BLE link encryption/pairing
should be required for the connection path.

## Phase 2b — vehicle wake

**Why.** The stock unlock command is ignored while the vehicle CAN bus is
asleep. Observed on device: `0x6A1 = 1` (unlock) was sent while the
vehicle was parked and asleep, no ACK followed and the vehicle stayed
locked. Phase 2 alone therefore dispatches tx5 into a sleeping vehicle
and, at best, reports `DISPATCHED_UNCONFIRMED` after the 20 s stale
window.

**What.** When CAN telemetry is stale at dispatch
(`StateStore.telemetryFresh() == false`, the normal parked/asleep state),
the actuator first asks the vehicle to wake by writing **one fixed CAN
frame** through the scooter's local `wifican` gRPC service
(`127.0.0.1:50005`):

| Field | Value |
|---|---|
| CAN id | `0x6D1` (`VCU_Features` in the bundled CAN database) |
| DLC | 8 |
| Signal | `ALL_WAKEUP` = 1 (start bit 6, 4 bits, intel) |
| Data bytes | `40 00 00 00 00 00 00 00` |
| RPC | `wifican.WifiCanRpc/WriteCanFrame` (`CANPacket.can_frame`), 3 s deadline |

`CANPacket.can_frame` uses the 16-byte layout that `CanDumpStream` also
delivers, which `CanDecoder` reads and which Axiom's
`CanCommand.buildCanFrameBytes` sends: bytes 0..3 CAN id big-endian, byte
4 DLC, bytes 5..7 zero padding, bytes 8..15 data.

```
00 00 06 D1 08 00 00 00 40 00 00 00 00 00 00 00
```

The frame is built only by `CanWakeFrame.encode()` (it takes no
parameters, so it cannot encode anything else) and sent only by
`GrpcCanWake`, which reuses the telemetry CAN loop's channel: no second
connection is opened, and if the loop is between reconnects (no channel)
the wake is skipped. **This is the only CAN write in the app.**
`WriteCanFrame` was added to `wifican.proto` for it alone; `WriteCanStream`
and `ExecuteADBCommand` remain omitted.

**Ordering** (`BinderUnlockActuator.requestUnlock`, on the BLE unlock
handler thread):

1. Sample CAN freshness once.
2. If it is stale and a wake source is configured, send the wake frame —
   up to **2** times, **150 ms** apart, stopping at the first
   `RESP_SUCCESS`.
3. Bind the vehicle-parser service and look up the commander binder
   (tx2), exactly as in Phase 2.
4. Send the unlock command (tx5, ordinal 1) — **regardless of the wake
   outcome**.
5. Confirm as in Phase 2 (8 s window if CAN was fresh, 20 s if it was
   stale).

With fresh CAN no wake frame is sent. Every wake failure — no channel,
RPC error, deadline, `RESP_FAIL`, service stopping — is contained: it is
logged under the `CanWake` tag, counted as "not accepted", and never maps
to result code 7. A rejected wake therefore leaves the behaviour exactly
as in Phase 2.

The **lock** ordinal is never sent, and no CAN frame other than the wake
frame is ever written.

`RESP_SUCCESS` means the local `wifican` service accepted the write. It is
**not** proof that the frame reached the vehicle or that the vehicle woke.

**Logging.** Tag `CanWake`: `wake frame result: canId=0x6d1
status=RESP_SUCCESS accepted=true`. Tag `BinderUnlock`:
`vehicle wake step: attempts=1 accepted=true canFreshAtDispatch=false
canFreshAfterWake=…` (sampled immediately after the request, so `false`
does not prove the bus stayed asleep), then
`awaiting unlock confirmation: … canFreshAfterDispatch=…`.

**Lifecycle.** `GrpcCanWake` is owned by `TelemetryService` and its calls
run in the service scope. `onDestroy` stops it — further requests are
refused and a call in flight is cancelled — before the CAN loop's channel
is shut down.

**Residual risk: unverified on this vehicle variant.** Until the on-device
test below passes, the following are not known for this head unit:

- **Whether the wake reaches the bus.** Earlier research notes on this
  head-unit family (`ola-s1-pro-gen1`, `research/unlock-mechanism.md` and
  `research/can-command-reference.md`) are inconsistent on gRPC-originated
  writes: they record `WriteCanFrame` returning success without the frame
  being bridged to the physical CAN bus, and head-unit commands being
  dropped while the vehicle is in standby. They also record that they
  found no head-unit CAN write that woke a standby vehicle. Axiom sends
  its own commands with `WriteCanStream`, not the unary `WriteCanFrame`
  used here.
- **Whether the vehicle acts on the frame.** The database defines
  `ALL_WAKEUP` in `VCU_Features` but not its direction or meaning; the
  frame name suggests the VCU itself transmits it, and an injected copy may
  simply be ignored.
- **How long a wake takes**, if it works at all.

The frame is sent only when no vehicle frame has arrived for the 15 s
freshness timeout, i. e. while the bus is asleep, so it should not collide
with the vehicle's own traffic. If the wake has no effect, the result is
the Phase-2 behaviour: the command is dispatched and, with no `0x144`
transition, reported as code 1 with `DISPATCHED_UNCONFIRMED`.

## Pending on-device checks

The binder path (bind + tx2 commander lookup) was verified on device by
the former probe, but nothing BLE has been exercised on the scooter head
unit yet, and transaction 5 has never been sent by this app. Before
trusting Phase-2 behaviour, first-actuation test (vehicle **parked,
stationary, locked, in sight**, toggles enabled, secret provisioned):

1. Capture logcat for tags `BinderUnlock` and `OlaBleUnlock` (and keep the
   read-only `CanCapture` running to record the `0x144` transition).
2. Make **one** authenticated connection-unlock request from the phone.
3. Expect: `BinderUnlock` logs the bind, commander lookup (tx2) and
   dispatch (tx5, ordinal 1); the vehicle unlocks; the phone gets result
   code **1** with `actuatorResult=CONFIRMED` in the BLE status (or
   `DISPATCHED_UNCONFIRMED` — still code 1 — if no `0x144` transition was
   observed within the 8 s fresh / 20 s stale confirmation window). A bind/lookup/command failure must instead give code
   **7** with the reason in `lastError`, and the vehicle must stay locked.
4. Only then repeat (re-lock with the OEM app/fob between attempts) and
   exercise the proximity path.

Other pending checks on the real head unit:

- [ ] **Phase-2b wake** (vehicle parked, stationary, locked and asleep —
      CAN stale for well over 15 s; read-only `CanCapture` running): make
      **one** authenticated unlock request and check, in order:
      1. `CanWake: wake frame result: … status=… accepted=…`. A status
         other than `RESP_SUCCESS` means the `wifican` service rejected or
         does not implement the write; stop here, nothing reached the bus.
      2. Vehicle frames resume (telemetry status back to `active`;
         `canFreshAfterDispatch=true` in the `BinderUnlock` log). If they
         do not, the frame was accepted but the bus stayed asleep: the
         wake is ineffective on this variant.
      3. The vehicle unlocks and the request ends `CONFIRMED`.
- [ ] Bluetooth adapter present/enabled; capabilities probe values
      (advertiser support, multiple advertisements, LE 2M/coded/extended).
- [ ] GATT server opens and the service advertises; a phone can connect,
      read the challenge, and write a proof (on a parked, locked,
      stationary vehicle expect result 1 per the first-actuation test
      above; denial codes otherwise).
- [ ] Simultaneous advertising (our GATT service) **and** scanning (phone
      proximity advertisements) on this chipset — some controllers/old
      stacks cannot do both reliably.
- [ ] Locked/parked power behaviour: does Bluetooth/GATT/scanning stay
      alive while the vehicle is parked/locked (the exact state unlock
      targets), or does the head unit sleep and kill it? What wakes it?
- [ ] Does the scooter receive proximity advertisements while "asleep" via
      CAN telemetry timeouts, and does the stale-CAN rule behave as
      expected in that state (`telemetryFresh() == false` with last-known
      locked + exactly 0.0 km/h + Parked/null state should *allow*
      actuation and wake the vehicle — with the 20 s confirmation window —
      while last-known unknown/non-zero/non-parked state still denies with
      `NOT_LOCKED_KNOWN` / `MOVING_OR_SPEED_UNKNOWN` /
      `VEHICLE_NOT_PARKED`, never `STALE_CAN`)?
- [ ] Runtime permissions on the head unit's Android version (API 29–30
      needs `ACCESS_FINE_LOCATION` for scanning; API 31+ needs
      scan/advertise/connect) and what the granting flow looks like there.
- [ ] MTU: the 33-byte command write must fit in one ATT write at the
      negotiated MTU (default 23 is **not** enough for 33 bytes with
      response — confirm the phone negotiates ≥ 36 or long-write handling;
      the scooter currently expects a single write).
- [ ] Duplicate scan callbacks for one physical advertisement (affects
      dwell counting and stale-token handling).
- [ ] Phone-side counter persistence across phone restarts/reinstalls,
      and the operator flow for reconciling counters after secret rotation.

## Known-answer test vectors

For interoperability testing against the phone implementation
(secret = bytes `0x00..0x1F`, nonce = bytes `0x20..0x3F`):

- Connection proof `HMAC(secret, "unlock-v1" ‖ nonce)` =
  `f71eaeb71328f047c87dc07b108a7c439e4bce809e49b1c785864e5f4d39dde1`
- Proximity token, counter 42 =
  `aa001407e9a36eb8ad5cb965` (first 12 bytes of
  `HMAC(secret, "prox-v1" ‖ be64(42))`)

These are pinned in `BleAuthTest`.
