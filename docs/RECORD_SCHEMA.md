# Companion record schema

**Status: v2 implemented in `scooter-service`; v1 still decodes.** This
document describes the on-scooter record format produced by the companion
sampler and stored in the durable queue. It is deliberately independent of
transport: a future encrypted batch envelope (`docs/SECURITY_CONTRACT.md`)
wraps these exact bytes, and the phone-side interpretation of them is future
work.

## Goals

- **Versioned.** A version byte is the first byte of every record body, so the
  layout can evolve while old phones keep ignoring what they do not know. The
  decoder accepts every supported version (`1..2` today); the encoder writes
  the newest.
- **Compact.** A sample encodes only changed signals (deltas), not the full
  `/api/v1/state` JSON response. At a 5 s cadence an idle scooter costs roughly
  60 bytes per record.
- **Timestamped and sequenced.** Every record carries both a wall-clock time
  (for rides and human display) and a monotonic time (for ordering within a
  boot), plus a per-scooter sequence number assigned by the durable queue.
- **Extensible.** Unknown field ids are preserved and skipped; unknown field
  types and unknown versions are rejected rather than misread.

## Encoding conventions

- All integers are unsigned big-endian, matching the `OLATLV1` convention in
  `SECURITY_CONTRACT.md`.
- `u8/u16/u32/u64` are unsigned; `[N]` is a fixed N-byte array.
- Floating point values are IEEE-754 binary64 (`f64`) stored as their raw
  big-endian bit pattern.
- Payloads are length-delimited, so a decoder can always skip a payload it does
  not understand.

## Frame layout

Records are stored one after another. Each frame is:

| Offset | Field        | Type   | Notes |
|-------:|--------------|--------|-------|
| 0      | `bodyLength` | `u32`  | Must be in `1..1048576`; anything else ends recovery. |
| 4      | `crc32`      | `u32`  | CRC-32 (ISO-HDLC, as `java.util.zip.CRC32`) of `body`. |
| 8      | `body`       | `[bodyLength]` | Record body below. |

The length + checksum prefix is what makes restart recovery safe: a torn write
(power loss, full disk) leaves an incomplete or checksum-mismatched tail, which
the queue truncates. A frame is never partially trusted.

## Body layout (versions 1 and 2)

The body layout is identical in v1 and v2. v2 only extends the sample field-id
registry; it adds no header or payload bytes.

| Offset | Field           | Type     | Notes |
|-------:|-----------------|----------|-------|
| 0      | `version`       | `u8`     | `1` = legacy, `2` = current. Decoder accepts `1..2`; `0` and `3+` are rejected. |
| 1      | `kind`          | `u8`     | `1` = sample, `2` = gap. |
| 2      | `flags`         | `u8`     | Reserved; must be `0`. |
| 3      | `scooter_id`    | `[16]`   | Random per-installation id, separate from HA credentials. |
| 19     | `sequence`      | `u64`    | `>= 1`; `0` is reserved and means "nothing". |
| 27     | `monotonic_ns`  | `u64`    | Device monotonic clock (`System.nanoTime`), ordering within a boot. |
| 35     | `wall_ms`       | `u64`    | Unix epoch milliseconds, for ride time and display. |
| 43     | `payloadLength` | `u16`    | Length of `payload`. |
| 45     | `payload`       | `[payloadLength]` | Kind-specific, see below. |

`monotonic_ns` and `wall_ms` are independent on purpose: the wall clock can jump
(NTP, timezone, user changes) and the monotonic clock resets on reboot. Ordering
is defined by `sequence`; the timestamps are descriptive. A phone must not use
`wall_ms` alone to order records.

## Sample payload (kind = 1)

```
u8  payload_version   1
u8  field_count
repeat field_count times:
    u8  field_id
    u8  field_type
    ... value
```

Field types:

| Code | Type   | Value encoding |
|-----:|--------|----------------|
| 0    | NULL   | none - clears a previously sent field |
| 1    | F64    | 8 bytes IEEE-754 binary64 |
| 2    | I64    | 8 bytes signed |
| 3    | BOOL   | 1 byte, `0` or `1` |
| 4    | ENUM   | 1 byte code from the registry below |
| 5    | STRING | `u8` length + UTF-8 bytes (max 255) |

Field registry (ids are permanent; new signals get new ids):

| Id | Signal | Type |
|---:|--------|------|
| 1  | `battery_percent` | F64 |
| 2  | `battery_health_percent` | F64 |
| 3  | `speed_kmh` | F64 |
| 4  | `odometer_km` | F64 |
| 5  | `range_km` | F64 |
| 6  | `range_eco_km` | F64 |
| 7  | `range_sport_km` | F64 |
| 8  | `pack_voltage` (V) | F64 |
| 9  | `battery_current` (A, positive = charging) | F64 |
| 10 | `charging` | BOOL |
| 11 | `charging_power_w` | F64 |
| 12 | `charging_rate_percent` | F64 |
| 13 | `charger_plugged_in` | BOOL |
| 14 | `locked` | BOOL |
| 15 | `side_stand_up` | BOOL |
| 16 | `vehicle_mode` | ENUM |
| 17 | `motor_temperature_c` | F64 |
| 18 | `controller_temperature_c` | F64 |
| 19 | `pack_temperature_c` (C) | F64 |
| 20 | `pack_temperature_min_c` | F64 |
| 21 | `pack_temperature_max_c` | F64 |
| 22 | `pdu_temperature_c` | F64 |
| 23 | `cell_voltage_delta_mv` | F64 |
| 24 | `frames_per_second` | I64 |
| 25 | `connected` | BOOL |
| 26 | `telemetry_status` | ENUM |
| 27 | `charging_current_a` (A, >= 0) | F64 |
| 28 | `cell_voltage_min_v` (V) | F64 |
| 29 | `cell_voltage_max_v` (V) | F64 |
| 30 | `charging_voltage_v` (V) | F64 |
| 31 | `latitude_deg` (decimal degrees, WGS-84) | F64 |
| 32 | `longitude_deg` (decimal degrees, WGS-84) | F64 |
| 33 | `location_accuracy_m` (m, horizontal radius) | F64 |
| 34 | `location_altitude_m` (m) | F64 |
| 35 | `location_bearing_deg` (degrees clockwise from north) | F64 |

Ids are permanent: a signal keeps its id and its unit forever. Ids 9 and 19
already carried battery current and pack temperature in v1, so v2 did **not**
duplicate them under new numbers; `charging_current_a` and the cell/charger
voltages were the genuinely missing health signals. The head unit stores SI
values (`StateStore` normalizes CAN frames to A, V and C), so the sampler does
no scaling - the recorded number is the same one `/api/v1/state` exposes.

The location ids (31-35) come from the head unit's Android `LocationManager`
(`gps` provider), captured read-only by `LocationSampler`. Values are recorded
exactly as the platform reports them: the platform applies its own constant
coordinate offset, and the node deliberately does not try to "correct" it.
Location speed is not a separate id - the sampler reuses `speed_kmh` (id 3),
preferring the CAN speed and falling back to the GPS speed when the vehicle
has not reported one. Fix age and provider are exposed in `/api/v1/state`
only; they change too often (age) or carry no ride value (provider) to be
worth a permanent record id.

`enum` registries:

- `telemetry_status`: `0` unknown, `1` disconnected, `2` vehicle_asleep,
  `3` active.
- `vehicle_mode`: `0` unknown, `1` parked, `2` normal, `3` sport, `4` custom,
  `5` reverse, `6` eco, `7` hyper.

## Versioning and compatibility

- The version byte is per record, not per file or batch. A queue can hold a mix
  of v1 and v2 records; each frame is decoded independently.
- v1 and v2 share the body and payload layout. v2 only adds field ids 27-35
  (charging/cell health, then location). Adding ids is not a wire change, so
  there is no v3: the body layout is untouched and the encoder still writes v2.
- The decoder accepts `1..2` and rejects `0` and `3+` with
  `UnsupportedRecordVersionException`. Rejection is per record: the queue stops
  at an unreadable frame instead of misreading it.
- Field ids are append-only and are never renumbered or reused. Unknown ids
  decode as ordinary `(id, value)` pairs and survive a decode/re-encode, so a
  receiver that predates a signal simply ignores it. Unknown field *types* are
  still rejected because their length cannot be known.
- A record queued by a v1 build recovers after an upgrade: restart recovery
  scans and decodes it with the same codec, and the sequence counter continues
  after the newest stored record. Old records are shipped exactly as written;
  the queue never rewrites them.
- New ids (27+) can only appear in v2 records. A v1 record containing one would
  be malformed by definition.

### Delta encoding

The sampler keeps the last successfully stored field set.

- **Delta sample:** only fields whose value changed are sent, plus `NULL` for
  fields that disappeared. An unchanged record is still written as a heartbeat
  (`field_count = 0`) so liveness is visible at a fixed cadence.
- **Full refresh:** every `full_snapshot_every` samples (configurable, `0`
  disables) the whole field set is sent with explicit `NULL`s for cleared
  fields, so a phone that missed records can resync.
- The delta baseline advances only when the record is actually stored. A
  dropped or failed append repeats the changes next time.

## Gap payload (kind = 2)

```
u8  payload_version      1
u8  reason
u64 first_missing_sequence
u64 last_missing_sequence
```

Reasons (`reason`):

| Code | Reason | Meaning |
|-----:|--------|---------|
| 1 | `queue_eviction` | The bounded queue evicted the oldest records at its cap. |
| 2 | `retention_expired` | The retention window (default 7 days, configurable) evicted the records. |
| 3 | `operator_reset` | Reserved for an operator/factory reset. |
| 4 | `backpressure_drop` | The queue was full with eviction disabled; the sample was dropped. |
| 5 | `recovery_truncated` | A corrupt/truncated tail was discarded on restart; those sequences are gone. |

Rules:

- `first_missing_sequence >= 1` and `last_missing_sequence >= first_missing_sequence`.
- A gap record is a normal queue entry with its own sequence, and the range it
  describes is always strictly below that sequence.
- A gap record is retained like any other record until acknowledged. When a
  segment containing gap records is evicted, the eviction gap covers the same
  range, so the loss statement survives in re-expressed form.
- Unknown reasons must be treated as generic permanent loss by a receiver.
- Gap records are never produced by the phone and never by a relay.

### Sequence semantics

There is one sequence space per scooter, shared by sample and gap records. The
queue assigns the number at append time and persists the counter before deleting
anything, so a sequence is never reused for a different record, even across
restarts. A dropped sample is accounted for by a gap record occupying the same
sequence: the phone learns that sequence carries no telemetry.

The exact phone-side cursor rules (contiguous acknowledgement, gaps advancing a
cursor) are specified in `docs/CONTRACT_SPEC.md` §6; how a phone applies them to
these records is part of the phone-side schema work.

## Durable queue interaction

`scooter-service` stores frames in `companion/queue/seg-NNNNNN.log` with
metadata in `queue.meta` (see `RecordQueue`):

- Append-only, segmented, checksummed; fsync-on-append is configurable.
- On restart, a partial tail frame is truncated and the sequence counter is
  recovered as `max(persisted counter, last stored sequence + 1)`.
- Acknowledgement deletes whole segments at or below the acknowledged sequence.
- The default cap is 500 MB. At the cap the oldest whole segments are evicted
  and a `queue_eviction` gap record is appended. With eviction disabled the
  sample is dropped and a `backpressure_drop` gap is appended (or remembered
  until space permits); the queue never crashes on a full disk.
- Retention (default 7 days, configurable) evicts whole segments whose newest
  record is older than the window, with a `retention_expired` gap record. Byte
  cap and retention share one eviction path; neither ever removes a record
  without leaving a gap that accounts for its sequence.
- Caching is independent of connectivity: the sampler runs whenever the
  companion pipeline is enabled, whether or not relay sync is configured or a
  phone is reachable. Records are synced later, when one is.

## What is deliberately not here yet

- **Transport encryption.** The batch envelope (`OLATLV1` + ChaCha20-Poly1305)
  wraps this frame; nothing in the frame is plaintext-dependent beyond the
  payload itself.
- **Phone-side schema.** How records are materialized into ride history,
  deduplicated by `(scooter_id, sequence)`, and how gaps advance the phone
  cursor.
- **Batching.** `EncryptedBatch.first_sequence/last_sequence` grouping and the
  gap-batch mapping.
- **Faults and richer diagnostics.** `StateStore.faults` is a list of strings;
  it has no stable numeric schema yet.
