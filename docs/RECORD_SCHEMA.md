# Companion record schema

**Status: v1 implemented in `scooter-service`.** This document describes the
on-scooter record format produced by the companion sampler and stored in the
durable queue. It is deliberately independent of transport: a future encrypted
batch envelope (`docs/SECURITY_CONTRACT.md`) wraps these exact bytes, and the
phone-side interpretation of them is future work.

## Goals

- **Versioned.** A version byte is the first byte of every record body, so the
  layout can evolve while old phones keep ignoring what they do not know.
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

## Body layout (version 1)

| Offset | Field           | Type     | Notes |
|-------:|-----------------|----------|-------|
| 0      | `version`       | `u8`     | `1`. Any other value is rejected. |
| 1      | `kind`          | `u8`     | `1` = sample, `2` = gap. |
| 2      | `flags`         | `u8`     | Reserved; must be `0` in v1. |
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
| 8  | `pack_voltage` | F64 |
| 9  | `battery_current` | F64 |
| 10 | `charging` | BOOL |
| 11 | `charging_power_w` | F64 |
| 12 | `charging_rate_percent` | F64 |
| 13 | `charger_plugged_in` | BOOL |
| 14 | `locked` | BOOL |
| 15 | `side_stand_up` | BOOL |
| 16 | `vehicle_mode` | ENUM |
| 17 | `motor_temperature_c` | F64 |
| 18 | `controller_temperature_c` | F64 |
| 19 | `pack_temperature_c` | F64 |
| 20 | `pack_temperature_min_c` | F64 |
| 21 | `pack_temperature_max_c` | F64 |
| 22 | `pdu_temperature_c` | F64 |
| 23 | `cell_voltage_delta_mv` | F64 |
| 24 | `frames_per_second` | I64 |
| 25 | `connected` | BOOL |
| 26 | `telemetry_status` | ENUM |

`enum` registries:

- `telemetry_status`: `0` unknown, `1` disconnected, `2` vehicle_asleep,
  `3` active.
- `vehicle_mode`: `0` unknown, `1` parked, `2` normal, `3` sport, `4` custom,
  `5` reverse, `6` eco, `7` hyper.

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
