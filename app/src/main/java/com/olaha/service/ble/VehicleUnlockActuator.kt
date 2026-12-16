package com.olaha.service.ble

/**
 * Result of asking the vehicle to unlock.
 *
 * Phase 2 (`BinderUnlockActuator`) returns [CONFIRMED],
 * [DISPATCHED_UNCONFIRMED] or [FAILED]. [ACCEPTED] and [NOT_IMPLEMENTED] are
 * retained for compatibility with earlier callers/implementations:
 * [ACCEPTED] was the Phase-1 name for a successful actuation and
 * [NOT_IMPLEMENTED] was returned by the removed log-only actuator.
 */
enum class UnlockActuatorResult {
    /** Command dispatched and the vehicle was observed unlocked afterwards. */
    CONFIRMED,

    /**
     * The Phase-2 command transaction completed without an exception, but
     * the locked field did not change to unlocked within the confirmation
     * window.
     */
    DISPATCHED_UNCONFIRMED,

    /** Legacy name for a successful actuation; retained for compatibility. */
    ACCEPTED,

    /** Actuation is not implemented by this actuator; nothing was dispatched. */
    NOT_IMPLEMENTED,

    /** Actuation was attempted (or required) and failed; nothing was confirmed. */
    FAILED
}

/**
 * Pure mapping from [UnlockActuatorResult] to the 1-byte BLE status/result
 * codes documented in `docs/BLE_UNLOCK_PROTOCOL.md`. Extracted from
 * `BleUnlockController` so the mapping is JVM-testable without Android.
 *
 * Exactly these codes are emitted by the controller for actuator outcomes:
 * - 1 ([ACCEPTED]): [UnlockActuatorResult.CONFIRMED],
 *   [UnlockActuatorResult.DISPATCHED_UNCONFIRMED] or the legacy
 *   [UnlockActuatorResult.ACCEPTED].
 * - 5 ([ACTUATOR_NOT_IMPLEMENTED]): [UnlockActuatorResult.NOT_IMPLEMENTED].
 *   The binder actuator never returns this; it is kept for compatibility.
 * - 7 ([VEHICLE_COMMAND_FAILED]):
 *   [UnlockActuatorResult.FAILED]. (Code 8 is deliberately not used.)
 */
object UnlockResultCodes {
    const val ACCEPTED = 1
    const val ACTUATOR_NOT_IMPLEMENTED = 5
    const val VEHICLE_COMMAND_FAILED = 7

    fun forActuatorResult(result: UnlockActuatorResult): Int = when (result) {
        UnlockActuatorResult.CONFIRMED,
        UnlockActuatorResult.DISPATCHED_UNCONFIRMED,
        UnlockActuatorResult.ACCEPTED -> ACCEPTED

        UnlockActuatorResult.NOT_IMPLEMENTED -> ACTUATOR_NOT_IMPLEMENTED
        UnlockActuatorResult.FAILED -> VEHICLE_COMMAND_FAILED
    }
}

/** Confirmation-poll timing used after a dispatched vehicle command. */
object UnlockConfirmationPoll {
    /**
     * How long to wait for the locked field to flip to unlocked when CAN
     * telemetry was fresh at dispatch.
     */
    const val TIMEOUT_MS = 8_000L

    /**
     * How long to wait when CAN telemetry was stale at dispatch: the
     * binder command must first wake the (asleep, parked) vehicle, then
     * execute, then produce a fresh `0x144` lock-state transition — so
     * the window is extended from [TIMEOUT_MS] to 20 s.
     */
    const val TIMEOUT_STALE_CAN_MS = 20_000L

    /** Interval between locked-state samples. */
    const val POLL_INTERVAL_MS = 250L

    /**
     * Confirmation deadline for a command dispatched while
     * [canFresh] (`StateStore.telemetryFresh()` sampled at dispatch):
     * [TIMEOUT_MS] when fresh, [TIMEOUT_STALE_CAN_MS] when stale.
     */
    fun timeoutMsFor(canFresh: Boolean): Long =
        if (canFresh) TIMEOUT_MS else TIMEOUT_STALE_CAN_MS
}

/**
 * Polls [lockedProvider] until the vehicle reports [expectedLocked]
 * (`false` = unlocked, the default; `true` = locked for a lock command), i.e.
 * the `0x144` lock-state transition observed via `StateStore.locked`, then
 * returns [UnlockActuatorResult.CONFIRMED].
 *
 * The provider is checked immediately, then every [pollIntervalMs] (the
 * final sleep is truncated at the deadline) until [timeoutMs] has elapsed.
 * Callers select [timeoutMs] for the CAN freshness at dispatch via
 * [UnlockConfirmationPoll.timeoutMsFor] (8 s fresh; 20 s stale, allowing
 * the vehicle to wake and execute the command).
 * A state other than [expectedLocked] (including unknown `null`) at the
 * deadline returns [UnlockActuatorResult.DISPATCHED_UNCONFIRMED]: the command
 * was already dispatched successfully, so this is not a
 * [UnlockActuatorResult.FAILED].
 *
 * This is a blocking poll on the calling thread; callers must not invoke it
 * on the Android main thread. [monotonicMs] and [sleepMs] are injectable so
 * the loop is deterministic under JVM test. On interruption the interrupt
 * flag is restored and [UnlockActuatorResult.DISPATCHED_UNCONFIRMED] is
 * returned (the command may still take effect; confirmation is unknown).
 */
fun awaitUnlockConfirmation(
    lockedProvider: () -> Boolean?,
    timeoutMs: Long = UnlockConfirmationPoll.TIMEOUT_MS,
    pollIntervalMs: Long = UnlockConfirmationPoll.POLL_INTERVAL_MS,
    monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    sleepMs: (Long) -> Unit = { Thread.sleep(it) },
    expectedLocked: Boolean = false
): UnlockActuatorResult {
    if (lockedProvider() == expectedLocked) return UnlockActuatorResult.CONFIRMED
    val startMs = monotonicMs()
    while (true) {
        val elapsedMs = monotonicMs() - startMs
        if (elapsedMs >= timeoutMs) return UnlockActuatorResult.DISPATCHED_UNCONFIRMED
        val sleepForMs = minOf(pollIntervalMs, timeoutMs - elapsedMs)
        try {
            sleepMs(sleepForMs)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            return UnlockActuatorResult.DISPATCHED_UNCONFIRMED
        }
        if (lockedProvider() == expectedLocked) return UnlockActuatorResult.CONFIRMED
    }
}

/**
 * The last step of a BLE unlock request: actually actuating the vehicle.
 *
 * Implementations must only ever be called by the controller after
 * authentication succeeded *and* [UnlockGate] allowed the request. The
 * actuator itself performs no interlock checks.
 *
 * [requestUnlock] may block (the binder implementation waits on a bind
 * latch and then polls lock state); implementations must document their
 * threading requirements and must not be called on the Android main thread.
 */
interface VehicleUnlockActuator {
    fun requestUnlock(source: UnlockSource, nowMs: Long): UnlockActuatorResult

    /**
     * Lock counterpart of [requestUnlock]: same threading contract and the
     * same result semantics ([UnlockActuatorResult.CONFIRMED] only when the
     * vehicle was observed locked afterwards).
     */
    fun requestLock(source: UnlockSource, nowMs: Long): UnlockActuatorResult

    /**
     * Releases any held resources (for the binder actuator: unbinds the
     * vehicle-parser service). Default no-op for stateless implementations.
     * After `close()`, a subsequent [requestUnlock] may lazily re-acquire
     * resources (the binder actuator rebinds on demand), so a controller
     * stop/start cycle remains safe.
     */
    fun close() {}

    /**
     * The most recent failure reason recorded by this actuator, or null if
     * none. Used by the controller to surface bind/lookup/command failures
     * in its status (`lastError`) instead of crashing. Must never contain
     * secrets; exception type/message only.
     */
    fun lastError(): String? = null
}
