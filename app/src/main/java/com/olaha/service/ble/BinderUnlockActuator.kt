package com.olaha.service.ble

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.util.Log
import com.olaha.service.UnlockWakePolicy
import com.olaha.service.VehicleWake
import com.olaha.service.wakeVehicleBeforeUnlock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase-2 actuator: sends the vehicle-unlock command to the stock VDP
 * commander service over binder, replicating the parcel format of the
 * known-good client exactly (verified on device; do not add writes):
 *
 * ```
 * data.writeInterfaceToken("com.olaelectric.vehicleinterface.ICommanderService")
 * data.writeInt(1)                          // meaning unknown; replicated verbatim
 * data.writeInt(commandOrdinal)             // 1 = unlock, 2 = lock
 * commanderBinder.transact(5, data, reply, 0)
 * reply.readException()
 * ```
 *
 * Binding path (also verified on device by the removed `VdpBinderProbe`):
 * bind [VEHICLE_PARSER_COMPONENT] (`IVehicleService` descriptor), then
 * transaction 2 on that binder with the `IVehicleService` interface token
 * returns the commander binder (`ICommanderService` descriptor).
 *
 * Confirmation: after a successful transaction 5, [lockedProvider] is
 * polled (see [awaitUnlockConfirmation]) for the `0x144` lock-state
 * transition (`locked == false` via `StateStore`). Observed unlock is
 * [UnlockActuatorResult.CONFIRMED]; no transition within the window is
 * [UnlockActuatorResult.DISPATCHED_UNCONFIRMED]. Any bind/lookup/transact
 * failure is [UnlockActuatorResult.FAILED] and recorded in [lastError]
 * (exception type/message only, never parcel contents).
 *
 * The confirmation window is selected from [canFreshProvider]
 * (`StateStore.telemetryFresh()`), sampled once per request before any
 * binder work: 8 s
 * ([UnlockConfirmationPoll.TIMEOUT_MS]) when CAN was fresh, 20 s
 * ([UnlockConfirmationPoll.TIMEOUT_STALE_CAN_MS]) when it was stale —
 * the normal parked/asleep state — because the command must first wake
 * the vehicle, then execute, before a fresh `0x144` transition can be
 * observed. The actuator computes the deadline
 * (`UnlockConfirmationPoll.timeoutMsFor`) and passes it as `timeoutMs`
 * into the pure [awaitUnlockConfirmation] helper; the immediate check
 * and 250 ms polling are unchanged.
 *
 * Threading: [requestUnlock] BLOCKS the calling thread — first, with stale
 * CAN and a [vehicleWake], on the wake step (up to
 * [UnlockWakePolicy.MAX_ATTEMPTS] requests, 150 ms apart, each holding
 * `keyon` for the stock 200 ms), then on a bind
 * latch (up to [CONNECT_TIMEOUT_MS], allowing for a cold vehicle-parser
 * service), then for up to the confirmation window above (8 s fresh /
 * 20 s stale) polling
 * lock state. It must therefore never be called on the Android main
 * thread; `BleUnlockController` calls it from its dedicated handler
 * thread, which is acceptable. `bindService` itself is posted to the main
 * looper via [mainHandler] (service-connection callbacks are delivered
 * there), while the latch wait happens on the calling (handler) thread,
 * following the proven probe pattern.
 *
 * [requestUnlock] sends the unlock ordinal (1); [requestLock] sends the lock
 * ordinal (2) and confirms the opposite `0x144` transition. Both share the
 * same bind/commander/parcel path; the ordinal is the only difference.
 *
 * Phase 2b — vehicle wake. The stock unlock command is ignored while the
 * vehicle is asleep, so when [canFreshProvider] is false at dispatch and a
 * [vehicleWake] is configured, [wakeVehicleBeforeUnlock] runs the stock SOM
 * wake sequence (`keyon` → 200 ms → `standby` on the `som-status` node; see
 * `SomWake`) before the vehicle service is bound (tx2) and the command is
 * sent (tx5). The command is dispatched whether or not the wake was
 * accepted; the wake outcome is logged only. Without a [vehicleWake] this
 * class is binder-only, through the stock commander service, and writes
 * nothing.
 */
class BinderUnlockActuator(
    context: Context,
    private val lockedProvider: () -> Boolean?,
    /**
     * Whether CAN telemetry is fresh (`StateStore.telemetryFresh()`),
     * sampled once per request to select the wake step (stale only) and
     * the confirmation window: fresh → 8 s, stale → 20 s (vehicle wake +
     * execute). Defaults to fresh (`{ true }`) for callers/tests that do
     * not supply live telemetry.
     */
    private val canFreshProvider: () -> Boolean = { true },
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    /**
     * Phase 2b vehicle wake source, used when CAN is stale at dispatch.
     * Null (the default) sends no wake: the actuator is then binder-only.
     */
    private val vehicleWake: VehicleWake? = null
) : VehicleUnlockActuator {

    private val appContext: Context = context.applicationContext

    /** Serializes whole unlock/lock requests (bind + dispatch + confirmation). */
    private val requestMutex = Any()

    /** Guards short binding-state mutations only; never held across waits. */
    private val stateLock = Any()

    @Volatile private var commanderBinder: IBinder? = null
    @Volatile private var vehicleBinder: IBinder? = null
    @Volatile private var boundConnection: ServiceConnection? = null
    @Volatile private var lastErrorValue: String? = null

    /**
     * Binder-death recipients. They only clear volatile cached binders (no
     * lock acquisition), so they are safe to run on binder threads while a
     * request is in flight; the next request lazily rebinds.
     */
    private val commanderDeathRecipient = IBinder.DeathRecipient {
        commanderBinder = null
        Log.w(TAG, "commander binder died; cache cleared, next request will rebind")
    }

    private val vehicleDeathRecipient = IBinder.DeathRecipient {
        vehicleBinder = null
        commanderBinder = null
        Log.w(TAG, "vehicle service binder died; cache cleared, next request will rebind")
    }

    override fun lastError(): String? = lastErrorValue

    override fun requestUnlock(source: UnlockSource, nowMs: Long): UnlockActuatorResult =
        requestCommand(source, nowMs, COMMAND_ORDINAL_UNLOCK, expectedLocked = false)

    override fun requestLock(source: UnlockSource, nowMs: Long): UnlockActuatorResult =
        requestCommand(source, nowMs, COMMAND_ORDINAL_LOCK, expectedLocked = true)

    private fun requestCommand(
        source: UnlockSource,
        nowMs: Long,
        ordinal: Int,
        expectedLocked: Boolean
    ): UnlockActuatorResult {
        // Defensive guard: the latch wait below needs the main looper free to
        // deliver the bind, and blocking the main thread would ANR. The
        // controller calls us from its dedicated handler thread.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            recordError(
                "BinderUnlockActuator.requestCommand called on the main thread; " +
                    "refusing blocking bind wait"
            )
            return UnlockActuatorResult.FAILED
        }
        val result = try {
            synchronized(requestMutex) {
                // CAN freshness is sampled once per request, before any
                // binder work. Stale CAN (parked/asleep vehicle) runs the
                // Phase-2b wake step first; the same sample selects the
                // confirmation deadline below (8 s fresh, 20 s stale).
                val canFreshAtDispatch = canFreshProvider()
                wakeBeforeUnlock(canFreshAtDispatch)
                val commander = ensureConnected()
                if (commander == null) {
                    UnlockActuatorResult.FAILED
                } else if (!dispatchCommand(commander, source, ordinal)) {
                    UnlockActuatorResult.FAILED
                } else {
                    // Successful transact: clear any stale failure, then poll
                    // lock state outside all binder locks.
                    lastErrorValue = null
                    try {
                        val confirmationTimeoutMs =
                            UnlockConfirmationPoll.timeoutMsFor(canFreshAtDispatch)
                        Log.i(
                            TAG,
                            "awaiting confirmation: expectedLocked=$expectedLocked " +
                                "canFreshAtDispatch=$canFreshAtDispatch " +
                                "timeoutMs=$confirmationTimeoutMs " +
                                "canFreshAfterDispatch=${canFreshProvider()}"
                        )
                        awaitUnlockConfirmation(
                            lockedProvider,
                            timeoutMs = confirmationTimeoutMs,
                            expectedLocked = expectedLocked
                        )
                    } catch (error: Exception) {
                        // Confirmation sampling failed after a successful
                        // dispatch; the command may still take effect.
                        Log.w(
                            TAG,
                            "lock-state confirmation sampling failed " +
                                "type=${error.javaClass.name} message=${error.message}"
                        )
                        UnlockActuatorResult.DISPATCHED_UNCONFIRMED
                    }
                }
            }
        } catch (error: Exception) {
            // Last-resort guard (e.g. Parcel.obtain): any exception -> FAILED.
            // The controller also catches, but the actuator contract is to
            // report, never throw, binder failures.
            recordError(
                "unlock request failed type=${error.javaClass.name} " +
                    "message=${error.message}"
            )
            UnlockActuatorResult.FAILED
        }
        // awaitUnlockConfirmation restores the interrupt flag on interrupt;
        // consume it here so the caller's looper thread is not left
        // permanently interrupted.
        if (Thread.currentThread().isInterrupted) {
            Thread.interrupted()
            Log.w(TAG, "unlock confirmation polling was interrupted; flag cleared")
        }
        Log.i(
            TAG,
            "BLE unlock actuator result: source=$source result=$result atMs=$nowMs"
        )
        return result
    }

    /**
     * Phase 2b: with stale CAN at dispatch, runs the SOM wake sequence
     * through [vehicleWake] before the vehicle service is bound (up to
     * [UnlockWakePolicy.MAX_ATTEMPTS] requests, [UnlockWakePolicy.RETRY_DELAY_MS]
     * apart). Nothing is sent when CAN is fresh or no wake source is
     * configured. The outcome is logged only; the unlock command follows
     * either way.
     */
    private fun wakeBeforeUnlock(canFreshAtDispatch: Boolean) {
        val outcome = wakeVehicleBeforeUnlock(vehicleWake, canFreshAtDispatch)
        if (!outcome.attempted) {
            Log.i(
                TAG,
                "vehicle wake step skipped: canFreshAtDispatch=$canFreshAtDispatch " +
                    "wakeSourceConfigured=${vehicleWake != null}"
            )
            return
        }
        // Informational for the on-device test: sampled immediately after
        // the wake request, so false does not prove the bus stayed asleep
        // (frames may not have arrived yet).
        val canFreshAfterWake = try {
            canFreshProvider()
        } catch (error: Exception) {
            Log.w(
                TAG,
                "CAN freshness check after wake failed type=${error.javaClass.name} " +
                    "message=${error.message}"
            )
            null
        }
        Log.i(
            TAG,
            "vehicle wake step: attempts=${outcome.attempts} " +
                "accepted=${outcome.accepted} canFreshAtDispatch=$canFreshAtDispatch " +
                "canFreshAfterWake=$canFreshAfterWake"
        )
    }

    /**
     * Unbinds the vehicle-parser service (guarded; never throws). Safe to
     * call while a request is in flight — the in-flight request notices its
     * connection is no longer current and fails cleanly. The next request
     * lazily rebinds, so controller stop/start cycles keep working.
     */
    override fun close() {
        val connection: ServiceConnection?
        val vehicle: IBinder?
        val commander: IBinder?
        synchronized(stateLock) {
            connection = boundConnection
            vehicle = vehicleBinder
            commander = commanderBinder
            boundConnection = null
            vehicleBinder = null
            commanderBinder = null
        }
        safeUnlinkToDeath(commander, commanderDeathRecipient)
        safeUnlinkToDeath(vehicle, vehicleDeathRecipient)
        unbindConnection(connection)
        Log.i(TAG, "BinderUnlockActuator closed (unbound); next request will rebind")
    }

    /**
     * Returns a live commander binder, binding (and looking the commander
     * up via transaction 2) if necessary. Waits on the calling thread for
     * the main-delivered connection callback. Returns null on any failure
     * (recorded in [lastErrorValue]); never throws for binder failures.
     */
    private fun ensureConnected(timeoutMs: Long = CONNECT_TIMEOUT_MS): IBinder? {
        // Fast path: cached commander still alive.
        var staleConnection: ServiceConnection? = null
        var staleVehicle: IBinder? = null
        var staleCommander: IBinder? = null
        synchronized(stateLock) {
            val cached = commanderBinder
            if (cached != null && cached.isBinderAlive) {
                lastErrorValue = null
                return cached
            }
            // Dead/absent cache: capture any stale binding for cleanup.
            staleCommander = cached
            staleVehicle = vehicleBinder
            staleConnection = boundConnection
            commanderBinder = null
            vehicleBinder = null
            boundConnection = null
        }
        if (staleConnection != null) {
            safeUnlinkToDeath(staleCommander, commanderDeathRecipient)
            safeUnlinkToDeath(staleVehicle, vehicleDeathRecipient)
            unbindConnection(staleConnection)
        }

        val pending = PendingBind()
        pending.connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                Log.i(
                    TAG,
                    "onServiceConnected component=${name?.flattenToString()} " +
                        "binderNonNull=${binder != null} " +
                        "interfaceDescriptor=${safeInterfaceDescriptor(binder)}"
                )
                if (binder == null) {
                    pending.failure.compareAndSet(null, "onServiceConnected with null binder")
                } else {
                    pending.vehicleBinder.set(binder)
                    // Only publish to the shared cache if this connection is
                    // still the current one (a close() may have raced us).
                    if (boundConnection === pending.connection) {
                        vehicleBinder = binder
                    }
                }
                pending.latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                Log.w(TAG, "onServiceDisconnected component=${name?.flattenToString()}")
                pending.failure.compareAndSet(null, "onServiceDisconnected")
                if (boundConnection === pending.connection) {
                    commanderBinder = null
                    vehicleBinder = null
                }
                pending.latch.countDown()
            }

            override fun onBindingDied(name: ComponentName?) {
                Log.w(TAG, "onBindingDied component=${name?.flattenToString()}")
                pending.failure.compareAndSet(null, "onBindingDied")
                if (boundConnection === pending.connection) {
                    commanderBinder = null
                    vehicleBinder = null
                }
                pending.latch.countDown()
            }

            override fun onNullBinding(name: ComponentName?) {
                Log.w(TAG, "onNullBinding component=${name?.flattenToString()}")
                pending.failure.compareAndSet(null, "onNullBinding")
                if (boundConnection === pending.connection) {
                    commanderBinder = null
                    vehicleBinder = null
                }
                pending.latch.countDown()
            }
        }
        synchronized(stateLock) {
            boundConnection = pending.connection
        }

        // Bind on the main looper (callbacks are delivered there); the latch
        // wait below blocks this (non-main) calling thread.
        var posted = false
        try {
            posted = mainHandler.post {
                val accepted = try {
                    appContext.bindService(
                        Intent().setComponent(VEHICLE_PARSER_COMPONENT),
                        pending.connection,
                        Context.BIND_AUTO_CREATE
                    )
                } catch (error: Exception) {
                    pending.failure.compareAndSet(
                        null,
                        "bindService threw type=${error.javaClass.name} message=${error.message}"
                    )
                    pending.latch.countDown()
                    false
                }
                Log.i(TAG, "bindService result=$accepted")
                if (!accepted && pending.vehicleBinder.get() == null) {
                    pending.failure.compareAndSet(null, "bindService returned false")
                    pending.latch.countDown()
                }
            }
        } catch (error: Exception) {
            pending.failure.compareAndSet(
                null,
                "posting bindService threw type=${error.javaClass.name} message=${error.message}"
            )
            pending.latch.countDown()
        }
        if (!posted) {
            pending.failure.compareAndSet(null, "could not post bindService to main looper")
            pending.latch.countDown()
        }

        val connectedInTime = try {
            pending.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            recordError(
                "interrupted while waiting for vehicle service bind " +
                    "(timeoutMs=$timeoutMs)"
            )
            cleanupBinding(pending.connection, pending.vehicleBinder.get(), null)
            return null
        }
        if (!connectedInTime) {
            recordError(
                "timeout after ${timeoutMs}ms waiting for vehicle service bind " +
                    "(failure=${pending.failure.get()})"
            )
            cleanupBinding(pending.connection, pending.vehicleBinder.get(), null)
            return null
        }

        val failure = pending.failure.get()
        val vehicle = pending.vehicleBinder.get()
        if (failure != null || vehicle == null) {
            recordError(
                "vehicle service bind failed (failure=$failure " +
                    "binderNonNull=${vehicle != null})"
            )
            cleanupBinding(pending.connection, vehicle, null)
            return null
        }
        if (!isStillCurrent(pending.connection)) {
            recordError("vehicle service binding closed while connecting")
            cleanupBinding(pending.connection, vehicle, null)
            return null
        }

        try {
            vehicle.linkToDeath(vehicleDeathRecipient, 0)
        } catch (error: Exception) {
            recordError(
                "linkToDeath(vehicle) failed type=${error.javaClass.name} " +
                    "message=${error.message}"
            )
            cleanupBinding(pending.connection, vehicle, null)
            return null
        }

        val commander = lookupCommanderBinder(vehicle)
        if (commander == null) {
            // lookupCommanderBinder already recorded the reason.
            cleanupBinding(pending.connection, vehicle, null)
            return null
        }

        try {
            commander.linkToDeath(commanderDeathRecipient, 0)
        } catch (error: Exception) {
            recordError(
                "linkToDeath(commander) failed type=${error.javaClass.name} " +
                    "message=${error.message}"
            )
            cleanupBinding(pending.connection, vehicle, commander)
            return null
        }

        val stored = synchronized(stateLock) {
            if (boundConnection === pending.connection) {
                commanderBinder = commander
                lastErrorValue = null
                true
            } else {
                false
            }
        }
        if (!stored) {
            recordError("vehicle service binding closed during commander lookup")
            cleanupBinding(pending.connection, vehicle, commander)
            return null
        }

        Log.i(
            TAG,
            "commander binder ready: interfaceDescriptor=${safeInterfaceDescriptor(commander)}"
        )
        return commander
    }

    /**
     * Transaction 2 on the vehicle-service binder: returns the commander
     * binder. Parcel format mirrors the proven probe exactly. Returns null
     * (with [lastErrorValue] set) on any failure; never throws.
     */
    private fun lookupCommanderBinder(vehicleBinder: IBinder): IBinder? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(IVEHICLE_SERVICE_DESCRIPTOR)
            val transactResult = vehicleBinder.transact(
                TRANSACTION_GET_COMMANDER_SERVICE_BINDER, data, reply, 0
            )
            if (!transactResult) {
                recordError("commander lookup failed: transact(tx2) returned false")
                return null
            }
            reply.readException()
            val commander = reply.readStrongBinder()
            if (commander == null) {
                recordError("commander lookup failed: tx2 returned a null commander binder")
                return null
            }
            Log.i(
                TAG,
                "getCommanderServiceBinder tx=$TRANSACTION_GET_COMMANDER_SERVICE_BINDER " +
                    "commanderInterfaceDescriptor=${safeInterfaceDescriptor(commander)}"
            )
            return commander
        } catch (error: Exception) {
            recordError(
                "commander lookup failed type=${error.javaClass.name} " +
                    "message=${error.message}"
            )
            return null
        } finally {
            recycleQuietly(data)
            recycleQuietly(reply)
        }
    }

    /**
     * Transaction 5 (`sendCloudCommandToScooter`) on the commander binder
     * with the unlock ordinal. Parcel format replicates the known-good
     * client verbatim — no extra writes. Returns false (with
     * [lastErrorValue] set) on any failure; never throws.
     */
    private fun dispatchCommand(
        commanderBinder: IBinder,
        source: UnlockSource,
        ordinal: Int
    ): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ICOMMANDER_SERVICE_DESCRIPTOR)
            data.writeInt(FIRST_WRITE_INT)
            data.writeInt(ordinal)
            val transactResult = commanderBinder.transact(
                TRANSACTION_SEND_CLOUD_COMMAND_TO_SCOOTER, data, reply, 0
            )
            if (!transactResult) {
                recordError("vehicle command failed: transact(tx5) returned false ordinal=$ordinal")
                return false
            }
            reply.readException()
            Log.i(
                TAG,
                "vehicle command dispatched via tx$TRANSACTION_SEND_CLOUD_COMMAND_TO_SCOOTER " +
                    "ordinal=$ordinal source=$source (awaiting confirmation)"
            )
            return true
        } catch (error: Exception) {
            recordError(
                "vehicle command failed type=${error.javaClass.name} " +
                    "ordinal=$ordinal message=${error.message}"
            )
            return false
        } finally {
            recycleQuietly(data)
            recycleQuietly(reply)
        }
    }

    private fun isStillCurrent(connection: ServiceConnection): Boolean =
        synchronized(stateLock) { boundConnection === connection }

    /**
     * Clears [connection] (if still current) plus the given binders, unlinks
     * their death recipients and unbinds. Guarded throughout; never throws.
     */
    private fun cleanupBinding(
        connection: ServiceConnection,
        vehicle: IBinder?,
        commander: IBinder?
    ) {
        synchronized(stateLock) {
            if (boundConnection === connection) boundConnection = null
            if (commanderBinder === commander) commanderBinder = null
            if (vehicleBinder === vehicle) vehicleBinder = null
        }
        safeUnlinkToDeath(commander, commanderDeathRecipient)
        safeUnlinkToDeath(vehicle, vehicleDeathRecipient)
        unbindConnection(connection)
    }

    private fun unbindConnection(connection: ServiceConnection?) {
        if (connection == null) return
        try {
            appContext.unbindService(connection)
        } catch (error: Exception) {
            // IllegalArgumentException when not registered (e.g. close()
            // racing a not-yet-posted bind) is expected and harmless.
            Log.w(
                TAG,
                "unbindService failed type=${error.javaClass.name} message=${error.message}"
            )
        }
    }

    private fun safeUnlinkToDeath(binder: IBinder?, recipient: IBinder.DeathRecipient) {
        if (binder == null) return
        try {
            binder.unlinkToDeath(recipient, 0)
        } catch (error: Exception) {
            Log.w(
                TAG,
                "unlinkToDeath failed type=${error.javaClass.name} message=${error.message}"
            )
        }
    }

    private fun safeInterfaceDescriptor(binder: IBinder?): String {
        if (binder == null) return "<null-binder>"
        return try {
            binder.interfaceDescriptor ?: "<null>"
        } catch (error: Exception) {
            "<error ${error.javaClass.name}: ${error.message}>"
        }
    }

    private fun recycleQuietly(parcel: Parcel) {
        try {
            parcel.recycle()
        } catch (_: Exception) {
            // Already reporting the binder outcome; recycling must not throw.
        }
    }

    private fun recordError(message: String) {
        lastErrorValue = message
        Log.w(TAG, message)
    }

    /** One in-flight bind attempt: latch plus callback outcomes. */
    private class PendingBind {
        val latch = CountDownLatch(1)
        val vehicleBinder = AtomicReference<IBinder?>(null)
        val failure = AtomicReference<String?>(null)
        lateinit var connection: ServiceConnection
    }

    companion object {
        const val TAG = "BinderUnlock"

        /** Stock vehicle-parser service (HVDP) component, verified on device. */
        val VEHICLE_PARSER_COMPONENT: ComponentName = ComponentName(
            "com.olaelectric.vehicleparser",
            "com.olaelectric.vehicleparser.services.VehicleParserService"
        )

        /** `IVehicleService` descriptor (vehicle-service binder + tx2 token). */
        const val IVEHICLE_SERVICE_DESCRIPTOR =
            "com.olaelectric.vehicleinterface.IVehicleService"

        /** `ICommanderService` descriptor (commander binder + tx5 token). */
        const val ICOMMANDER_SERVICE_DESCRIPTOR =
            "com.olaelectric.vehicleinterface.ICommanderService"

        /** `getCommanderServiceBinder` transaction on `IVehicleService`. */
        const val TRANSACTION_GET_COMMANDER_SERVICE_BINDER = 2

        /** `sendCloudCommandToScooter` transaction on `ICommanderService`. */
        const val TRANSACTION_SEND_CLOUD_COMMAND_TO_SCOOTER = 5

        /**
         * First `writeInt` of the commander command parcel. Its meaning is
         * unknown; replicated verbatim from the known-good client. Do not
         * change without on-device evidence.
         */
        const val FIRST_WRITE_INT = 1

        /** Command ordinals (second `writeInt`): unlock. */
        const val COMMAND_ORDINAL_UNLOCK = 1

        /** Command ordinals (second `writeInt`): lock. */
        const val COMMAND_ORDINAL_LOCK = 2

        /**
         * Bind wait on first (re)connect. Generous because the first bind
         * may cold-start the vehicle-parser service.
         */
        const val CONNECT_TIMEOUT_MS = 15_000L
    }
}
