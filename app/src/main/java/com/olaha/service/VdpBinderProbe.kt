package com.olaha.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * TEMPORARY DEBUG — VDP binder probe. Remove after the Phase-2 binder work.
 *
 * Tests whether this sideloaded app may bind the stock vehicle-data
 * services and obtain the commander binder from them. For each candidate
 * it binds, attempts only the commander-binder lookup transaction, then
 * unbinds.
 *
 * SAFETY: this probe never sends the commander command transaction and
 * never sends any lock/unlock (or any other) command. The commander
 * binder obtained here is only inspected through its
 * `interfaceDescriptor` and discarded. Nothing here writes CAN frames,
 * and every outcome is logged under the [LOG_TAG] tag instead of being
 * thrown, so a failed probe can never affect telemetry.
 */
object VdpBinderProbe {
    const val LOG_TAG = "VdpProbe"

    private const val TIMEOUT_MS = 5_000L

    /** IVehicleService descriptor, as verified from the stock services. */
    private const val IVEHICLE_SERVICE_DESCRIPTOR =
        "com.olaelectric.vehicleinterface.IVehicleService"

    /** The only transaction this probe ever sends. */
    private const val TRANSACTION_GET_COMMANDER_SERVICE_BINDER = 2

    private data class Candidate(val label: String, val component: ComponentName)

    private val CANDIDATES = listOf(
        Candidate(
            label = "A",
            component = ComponentName(
                "com.olaelectric.vehicledataservice",
                "com.olaelectric.vehicledataservice.VehicleDataService"
            )
        ),
        Candidate(
            label = "B",
            component = ComponentName(
                "com.olaelectric.vehicleparser",
                "com.olaelectric.vehicleparser.services.VehicleParserService"
            )
        )
    )

    /**
     * Launches the probe once on [scope]: candidates are tried
     * sequentially, each with its own bind, [TIMEOUT_MS] latch wait and
     * unbind. Binding is requested on the main dispatcher (where service
     * connection callbacks are delivered); the latch wait and the
     * commander-binder lookup run on [scope]'s dispatcher. Never throws.
     */
    fun probe(context: Context, scope: CoroutineScope) {
        try {
            scope.launch {
                try {
                    Log.i(
                        LOG_TAG,
                        "TEMPORARY DEBUG probe starting candidates=" +
                            CANDIDATES.joinToString(",") { it.label } +
                            "; bind + commander-binder lookup only, then unbind each"
                    )
                    // Bind through the application context so the probe
                    // never retains the short-lived service instance.
                    val appContext = context.applicationContext
                    for (candidate in CANDIDATES) {
                        probeCandidate(appContext, candidate)
                    }
                    Log.i(LOG_TAG, "TEMPORARY DEBUG probe finished")
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    Log.w(LOG_TAG, "TEMPORARY DEBUG probe failed; telemetry continues", error)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            // Logging itself is guarded: nothing here may throw onward.
            try {
                Log.w(LOG_TAG, "TEMPORARY DEBUG probe failed to start; telemetry continues", error)
            } catch (_: Throwable) {
                // Nothing sensible left to do; the probe must never throw.
            }
        }
    }

    private suspend fun probeCandidate(context: Context, candidate: Candidate) {
        val label = candidate.label
        val componentName = candidate.component.flattenToString()
        val latch = CountDownLatch(1)
        val connectedBinder = AtomicReference<IBinder?>(null)
        val terminalReason = AtomicReference<String?>(null)

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                Log.i(
                    LOG_TAG,
                    "[$label] onServiceConnected component=${name?.flattenToString()} " +
                        "binderNonNull=${binder != null} " +
                        "interfaceDescriptor=${safeInterfaceDescriptor(binder)}"
                )
                connectedBinder.set(binder)
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                Log.w(
                    LOG_TAG,
                    "[$label] onServiceDisconnected component=${name?.flattenToString()}"
                )
                if (terminalReason.compareAndSet(null, "onServiceDisconnected")) {
                    latch.countDown()
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                Log.w(
                    LOG_TAG,
                    "[$label] onBindingDied component=${name?.flattenToString()}"
                )
                if (terminalReason.compareAndSet(null, "onBindingDied")) {
                    latch.countDown()
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                Log.w(
                    LOG_TAG,
                    "[$label] onNullBinding component=${name?.flattenToString()}"
                )
                if (terminalReason.compareAndSet(null, "onNullBinding")) {
                    latch.countDown()
                }
            }
        }

        var bindAccepted = false
        try {
            val intent = Intent().setComponent(candidate.component)
            bindAccepted = withContext(Dispatchers.Main) {
                val result = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                Log.i(
                    LOG_TAG,
                    "[$label] bindService result=$result component=$componentName"
                )
                result
            }
            if (!bindAccepted) {
                Log.w(
                    LOG_TAG,
                    "[$label] bindService returned false for $componentName; skipping lookup"
                )
                return
            }

            val connectedInTime = latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!connectedInTime) {
                Log.w(
                    LOG_TAG,
                    "[$label] timeout after ${TIMEOUT_MS}ms waiting for connection to " +
                        "$componentName (terminal=${terminalReason.get()})"
                )
                return
            }

            val failure = terminalReason.get()
            val binder = connectedBinder.get()
            if (failure != null || binder == null) {
                Log.w(
                    LOG_TAG,
                    "[$label] no usable binder for $componentName " +
                        "(failure=$failure binderNonNull=${binder != null}); skipping lookup"
                )
                return
            }

            attemptGetCommanderBinder(label, binder)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Log.w(
                LOG_TAG,
                "[$label] probe failed for $componentName " +
                    "type=${error.javaClass.name} message=${error.message}",
                error
            )
        } finally {
            if (bindAccepted) {
                try {
                    context.unbindService(connection)
                    Log.i(LOG_TAG, "[$label] unbindService done for $componentName")
                } catch (error: Throwable) {
                    Log.w(
                        LOG_TAG,
                        "[$label] unbindService failed for $componentName " +
                            "type=${error.javaClass.name} message=${error.message}",
                        error
                    )
                }
            }
        }
    }

    /**
     * The probe's only binder transaction: the commander-binder lookup on
     * the vehicle-service binder. The returned commander binder is only
     * described and discarded; no command is ever sent over it.
     */
    private fun attemptGetCommanderBinder(label: String, binder: IBinder) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(IVEHICLE_SERVICE_DESCRIPTOR)
            val transactResult =
                binder.transact(TRANSACTION_GET_COMMANDER_SERVICE_BINDER, data, reply, 0)
            reply.readException()
            val commander = reply.readStrongBinder()
            Log.i(
                LOG_TAG,
                "[$label] getCommanderServiceBinder tx=$TRANSACTION_GET_COMMANDER_SERVICE_BINDER " +
                    "transactResult=$transactResult commanderBinderNonNull=${commander != null} " +
                    "commanderInterfaceDescriptor=${safeInterfaceDescriptor(commander)}"
            )
        } catch (error: Throwable) {
            Log.w(
                LOG_TAG,
                "[$label] getCommanderServiceBinder tx=$TRANSACTION_GET_COMMANDER_SERVICE_BINDER " +
                    "failed type=${error.javaClass.name} message=${error.message}",
                error
            )
        } finally {
            try {
                data.recycle()
            } catch (_: Throwable) {
                // Already reporting the lookup outcome; recycling must not throw.
            }
            try {
                reply.recycle()
            } catch (_: Throwable) {
                // Already reporting the lookup outcome; recycling must not throw.
            }
        }
    }

    private fun safeInterfaceDescriptor(binder: IBinder?): String {
        if (binder == null) return "<null-binder>"
        return try {
            binder.interfaceDescriptor ?: "<null>"
        } catch (error: Throwable) {
            "<error ${error.javaClass.name}: ${error.message}>"
        }
    }
}
