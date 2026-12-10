package com.polar.androidcommunications.api.ble.model.gatt.client

import androidx.annotation.VisibleForTesting
import com.polar.androidcommunications.api.ble.BleLogger
import com.polar.androidcommunications.api.ble.exceptions.BleAttributeError
import com.polar.androidcommunications.api.ble.exceptions.BleDisconnected
import com.polar.androidcommunications.api.ble.model.gatt.BleGattBase
import com.polar.androidcommunications.api.ble.model.gatt.BleGattTxInterface
import com.polar.androidcommunications.api.ble.model.gatt.BleConnectionScopedGattTx
import com.polar.androidcommunications.common.ble.AtomicSet
import com.polar.androidcommunications.common.ble.ChannelUtils
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt

/**
 * The `BleHrClient` class implements BLE Heart Rate client for receiving heart rate data from BLE Heart Rate service.
 *
 * This class implements the BLE Heart Rate client, which conforms to version 1.0 of the Heart Rate Service specification
 * defined by the Bluetooth Special Interest Group (SIG) at https://www.bluetooth.com/specifications/specs/heart-rate-service-1-0/
 *
 * The client receives RR-Interval data in 1/1024 milliseconds units. The RR-Interval data unit is defined in chapter 3.113.2 of
 * the GATT Specification Supplement v8
 *
 * @property txInterface The BLE GATT transmitter interface used to send and receive GATT requests and responses.
 */
class BleHrClient(txInterface: BleGattTxInterface) : BleGattBase(txInterface, HR_SERVICE) {
    companion object {
        private const val TAG = "BleHrClient"
        val BODY_SENSOR_LOCATION: UUID = UUID.fromString("00002a38-0000-1000-8000-00805f9b34fb")
        val HR_MEASUREMENT: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
        val HR_SERVICE: UUID = UUID.fromString("0000180D-0000-1000-8000-00805f9b34fb")
        const val HR_SERVICE_16BIT_UUID = "180D"

        private fun mapRr1024ToRrMs(rrsRaw: Int): Int {
            return (rrsRaw.toFloat() / 1024.0 * 1000.0).roundToInt()
        }
    }

    /**
     * Heart rate data received from BLE Heart Rate Service.
     *
     * @property hrValue heart rate in BPM (beats per minute)
     * @property sensorContact true if the sensor has contact (with a measurable surface e.g. skin)
     * @property energy the accumulated energy expended in kilo Joules since the last time it was reset.
     * @property rrs  list of RR-intervals represented by 1/1024 second as unit. The interval with index 0 is older then the interval with index 1.
     * @property rrsMs list of RRs in milliseconds. The interval with index 0 is older then the interval with index 1.
     * @property sensorContactSupported true if the sensor supports [sensorContact]
     * @property rrPresent: true if RR data is available in this sample
     */
    data class HrNotificationData(
        val hrValue: Int,
        val sensorContact: Boolean,
        val energy: Int,
        val rrs: List<Int>,
        val rrsMs: List<Int>,
        val sensorContactSupported: Boolean,
        val rrPresent: Boolean
    )

    private data class HrDescriptorState(
        val pendingRequest: Boolean? = null,
        val pendingIdentity: Any? = null,
        val pendingGeneration: Int = 0,
        val pendingConnectionToken: Long = 0L,
        val pendingAbandoned: Boolean = false,
        val allowLateCleanup: Boolean = true,
        val confirmedEnabled: Boolean? = null,
        val descriptorStatus: Int? = null,
        val descriptorActive: Boolean = false,
        val changed: CompletableDeferred<Unit> = CompletableDeferred()
    )

    private val hrObserverAtomicList = AtomicSet<Channel<HrNotificationData>>()
    private val onDemandMutex = Mutex()
    private val onDemandObservers = mutableMapOf<Channel<HrNotificationData>, Int>()
    private val connectionGeneration = AtomicInteger()
    private val hrDescriptorLock = Any()
    private var hrDescriptorState = HrDescriptorState()
    private val hrRecoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @VisibleForTesting
    internal var hrRecoveryDispatcher: CoroutineDispatcher = Dispatchers.IO
    @VisibleForTesting
    internal var onDemandNotificationTimeoutMs = NOTIFICATION_ENABLE_TIMEOUT_MS

    init {
        addCharacteristicRead(BODY_SENSOR_LOCATION)
    }

    override fun reset() {
        connectionGeneration.incrementAndGet()
        synchronized(hrDescriptorLock) {
            hrDescriptorState = HrDescriptorState(changed = hrDescriptorState.changed)
            signalHrStateChangedLocked()
        }
        super.reset()
        try {
            ChannelUtils.postDisconnectedAndClearList(hrObserverAtomicList)
        } catch (e: Exception) {
            BleLogger.d(TAG, "Failed to post disconnected to hr observers. Reason $e")
        }
    }

    override fun processServiceData(
        characteristic: UUID,
        data: ByteArray,
        status: Int,
        notifying: Boolean
    ) {
        if (data.isNotEmpty()) {
            BleLogger.d(TAG, "Processing service data. Status: " + status + ".  Data length: " + data.size)
            if (status == ATT_SUCCESS && characteristic == HR_MEASUREMENT) {
                val hrFormat = data[0].toInt() and 0x01
                val sensorContact = data[0].toInt() and 0x06 shr 1 == 0x03
                val contactSupported = data[0].toInt() and 0x04 != 0
                val energyExpended = data[0].toInt() and 0x08 shr 3
                val rrPresent = data[0].toInt() and 0x10 shr 4
                val hrValue: Int = (if (hrFormat == 1) (data[1].toInt() and 0xFF) + (data[2].toInt() shl 8) else data[1]).toInt() and if (hrFormat == 1) 0x0000FFFF else 0x000000FF
                var offset = hrFormat + 2
                var energy = 0
                if (energyExpended == 1) {
                    energy = (data[offset].toInt() and 0xFF) + (data[offset + 1].toInt() and 0xFF shl 8)
                    offset += 2
                }
                val rrs = mutableListOf<Int>()
                val rrsMs = mutableListOf<Int>()
                if (rrPresent == 1) {
                    val len = data.size
                    while (offset < len) {
                        val rrValue = (data[offset].toInt() and 0xFF) + (data[offset + 1].toInt() and 0xFF shl 8)
                        offset += 2
                        val rrMs = mapRr1024ToRrMs(rrValue)
                        rrs.add(rrValue)
                        rrsMs.add(rrMs)
                    }
                }
                val finalEnergy = energy

                ChannelUtils.emitNext(hrObserverAtomicList) { observer ->
                    observer.trySend(
                        HrNotificationData(
                            hrValue,
                            sensorContact,
                            finalEnergy,
                            rrs,
                            rrsMs,
                            contactSupported,
                            rrPresent == 1
                        )
                    )
                }
            }
        }
    }

    override fun processServiceDataWritten(characteristic: UUID, status: Int) {
        BleLogger.d(TAG, "Service data written not processed in BleHrClient")
    }

    override fun descriptorWritten(characteristic: UUID, active: Boolean, status: Int) {
        super.descriptorWritten(characteristic, active, status)
        if (characteristic != HR_MEASUREMENT) return
        var cleanup: Pair<Int, Long>? = null
        synchronized(hrDescriptorLock) {
            val state = hrDescriptorState
            val requested = state.pendingRequest
            if (requested != null && state.pendingGeneration == connectionGeneration.get()) {
                if (status == ATT_INSUFFICIENT_AUTHENTICATION || status == ATT_INSUFFICIENT_ENCRYPTION) {
                    hrDescriptorState = state.copy(
                        pendingAbandoned = true,
                        descriptorStatus = status,
                        descriptorActive = active
                    )
                } else {
                    val confirmedEnabled = if (status == ATT_SUCCESS && active == requested) active else null
                    if (state.pendingAbandoned && state.allowLateCleanup && confirmedEnabled != false) {
                        cleanup = Pair(state.pendingGeneration, state.pendingConnectionToken)
                    }
                    hrDescriptorState = state.copy(
                        pendingRequest = null,
                        pendingIdentity = null,
                        pendingAbandoned = false,
                        confirmedEnabled = confirmedEnabled,
                        descriptorStatus = status,
                        descriptorActive = active
                    )
                }
                signalHrStateChangedLocked()
            }
        }
        cleanup?.let { (generation, token) ->
            hrRecoveryScope.launch(hrRecoveryDispatcher) {
                onDemandMutex.withLock {
                    if (generation == connectionGeneration.get() &&
                        onDemandObservers.values.none { it == generation } && txInterface.isConnected()
                    ) {
                        try {
                            setHrNotificationEnabled(false, token, retriesRemaining = 0, allowLateCleanup = false)
                        } catch (error: Exception) {
                            BleLogger.e(TAG, "Failed to disable HR notifications after a late callback: $error")
                        }
                    }
                }
            }
        }
    }

    override fun toString(): String {
        // and so on
        return "HR gatt client"
    }

    /**
     * @return Flow stream
     * Produces: onNext, for every hr notification event
     * onError, if client is not initially connected or ble disconnects
     */
    fun observeHrNotifications(checkConnection: Boolean): Flow<HrNotificationData> {
        return ChannelUtils.monitorNotifications(hrObserverAtomicList, txInterface, checkConnection)
            .onStart {
                BleLogger.d(TAG, "Start observing HR")
                addCharacteristicNotification(HR_MEASUREMENT)
                txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true)
            }
            .onCompletion {
                BleLogger.d(TAG, "Stop observing HR")
                removeCharacteristicNotification(HR_MEASUREMENT)
                try {
                    txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false)
                } catch (e: Exception) {
                    // this may happen if connection is already closed, no need sent the exception to downstream
                    BleLogger.d(TAG, "HR client is not able to set characteristic notify to false. Reason $e")
                }
            }
    }

    internal fun observeHrNotificationsOnDemand(): Flow<HrNotificationData> = callbackFlow {
        val observer = Channel<HrNotificationData>(Channel.BUFFERED)
        val token = connectionScopedTransport().connectionToken()
        var registered = false
        try {
            onDemandMutex.withLock {
                if (!txInterface.isConnected()) throw BleDisconnected()
                requireConnectionToken(token)
                val generation = connectionGeneration.get()
                onDemandObservers.entries.removeAll { it.value != generation }
                if (onDemandObservers.isEmpty()) {
                    try {
                        setHrNotificationEnabled(true, token)
                        currentCoroutineContext().ensureActive()
                    } catch (error: Exception) {
                        withContext(NonCancellable) {
                            if (generation == connectionGeneration.get() &&
                                txInterface.isConnected() && !hasPendingHrRequest()
                            ) {
                                try {
                                    setHrNotificationEnabled(false, token)
                                } catch (cleanupError: Exception) {
                                    error.addSuppressed(cleanupError)
                                }
                            }
                        }
                        throw error
                    }
                }
                onDemandObservers[observer] = generation
                hrObserverAtomicList.add(observer)
                registered = true
            }
            val forwarder = launch {
                try {
                    for (data in observer) send(data)
                    close()
                } catch (error: Exception) {
                    // Includes CancellationException from a cancelled observer channel.
                    close(error)
                }
            }
            awaitClose { forwarder.cancel() }
        } finally {
            if (registered) withContext(NonCancellable) {
                onDemandMutex.withLock {
                    val generation = onDemandObservers.remove(observer)
                    hrObserverAtomicList.remove(observer)
                    observer.close()
                    if (generation == connectionGeneration.get() &&
                        onDemandObservers.values.none { it == generation } &&
                        txInterface.isConnected()
                    ) {
                        try {
                            setHrNotificationEnabled(false, token)
                        } catch (error: Exception) {
                            BleLogger.e(TAG, "Failed to disable HR notifications: $error")
                        }
                    }
                }
            }
        }
    }

    internal suspend fun disableHrNotificationsIfIdle() {
        val token = connectionScopedTransport().connectionToken()
        onDemandMutex.withLock {
            requireConnectionToken(token)
            val generation = connectionGeneration.get()
            onDemandObservers.entries.removeAll { it.value != generation }
            if (onDemandObservers.isEmpty()) setHrNotificationEnabled(false, token)
        }
    }

    internal suspend fun stopHrNotificationsOnDemand() {
        val token = connectionScopedTransport().connectionToken()
        onDemandMutex.withLock {
            requireConnectionToken(token)
            val generation = connectionGeneration.get()
            val observers = onDemandObservers.filterValues { it == generation }.keys.toList()
            observers.forEach {
                onDemandObservers.remove(it)
                hrObserverAtomicList.remove(it)
                it.close()
            }
            if (observers.isNotEmpty() || synchronized(hrDescriptorLock) { hrDescriptorState.confirmedEnabled != false }) {
                setHrNotificationEnabled(false, token)
            }
        }
    }

    private fun hasPendingHrRequest(): Boolean = synchronized(hrDescriptorLock) {
        hrDescriptorState.pendingRequest != null
    }

    private suspend fun setHrNotificationEnabled(
        enabled: Boolean,
        token: Long,
        retriesRemaining: Int = 1,
        allowLateCleanup: Boolean = true
    ) {
        val caller = currentCoroutineContext()
        withContext(NonCancellable) {
            var remaining = retriesRemaining
            while (true) {
                try {
                    if (enabled) {
                        withRetryCancellationSignal(caller) { retrySignal ->
                            writeHrNotification(true, token, allowLateCleanup, retrySignal)
                        }
                    } else {
                        writeHrNotification(false, token, allowLateCleanup, null)
                    }
                    return@withContext
                } catch (error: BleAttributeError) {
                    if (enabled && !caller.isActive) throw CancellationException("HR stream was cancelled", error)
                    if (remaining == 0 || hasPendingHrRequest() || !txInterface.isConnected()) throw error
                    BleLogger.e(TAG, "Failed to set HR notifications to $enabled, retrying: $error")
                    remaining--
                }
            }
        }
    }

    /**
     * Runs [block] with a standalone [Job] that is cancelled when the caller starts cancelling or completes.
     * The transport observes the signal to abandon a pending authentication retry. A child watcher detects
     * cancelling while [block] runs; after that, the caller's completion handler is sufficient.
     */
    private suspend fun withRetryCancellationSignal(caller: CoroutineContext, block: suspend (Job) -> Unit) {
        val signal = Job()
        caller[Job]?.invokeOnCompletion { signal.cancel() }
        val blockFinished = AtomicBoolean(false)
        val watcher = CoroutineScope(caller).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!blockFinished.get()) signal.cancel()
            }
        }
        try {
            block(signal)
        } finally {
            blockFinished.set(true)
            watcher.cancel()
        }
    }

    private fun connectionScopedTransport(): BleConnectionScopedGattTx =
        txInterface as? BleConnectionScopedGattTx
            ?: throw IllegalStateException("HR on-demand notifications require a connection-scoped transport")

    private fun requireConnectionToken(token: Long) {
        if (connectionScopedTransport().connectionToken() != token) throw BleDisconnected()
    }

    private fun authenticationRetryCancelled(identity: Any) {
        synchronized(hrDescriptorLock) {
            val state = hrDescriptorState
            if (state.pendingRequest == true && state.pendingAbandoned && state.pendingIdentity === identity) {
                hrDescriptorState = state.copy(
                    pendingRequest = null,
                    pendingIdentity = null,
                    pendingAbandoned = false
                )
                signalHrStateChangedLocked()
            }
        }
    }

    private suspend fun writeHrNotification(enabled: Boolean, token: Long, allowLateCleanup: Boolean, retryJob: Job?) {
        addOnDemandCharacteristicNotification(HR_MEASUREMENT)
        val generation = connectionGeneration.get()
        val identity = Any()
        synchronized(hrDescriptorLock) {
            val state = hrDescriptorState
            if (state.pendingRequest != null) {
                throw BleAttributeError("HR notification request is still pending", -1)
            }
            hrDescriptorState = state.copy(
                pendingRequest = enabled,
                pendingIdentity = identity,
                pendingGeneration = generation,
                pendingConnectionToken = token,
                pendingAbandoned = false,
                allowLateCleanup = allowLateCleanup,
                confirmedEnabled = null,
                descriptorStatus = null
            )
        }
        try {
            val retryDiscarded = if (retryJob != null) {
                { authenticationRetryCancelled(identity) }
            } else {
                null
            }
            connectionScopedTransport().setCharacteristicNotify(
                HR_SERVICE, HR_MEASUREMENT, enabled, token, retryJob, retryDiscarded
            )
        } catch (error: Exception) {
            synchronized(hrDescriptorLock) {
                val state = hrDescriptorState
                if (state.pendingIdentity === identity) {
                    hrDescriptorState = state.copy(pendingRequest = null, pendingIdentity = null)
                    signalHrStateChangedLocked()
                }
            }
            throw error
        }
        withTimeoutOrNull(onDemandNotificationTimeoutMs) {
            while (true) {
                val changed = synchronized(hrDescriptorLock) {
                    val state = hrDescriptorState
                    if (state.descriptorStatus != null || !txInterface.isConnected() ||
                        generation != connectionGeneration.get()
                    ) null else state.changed
                } ?: break
                changed.await()
            }
        }
        synchronized(hrDescriptorLock) {
            if (!txInterface.isConnected() || generation != connectionGeneration.get()) throw BleDisconnected()
            val state = hrDescriptorState
            val status = state.descriptorStatus ?: run {
                hrDescriptorState = state.copy(pendingAbandoned = true)
                throw BleAttributeError("HR notification request timed out", -1)
            }
            if (status != ATT_SUCCESS) {
                throw BleAttributeError("Failed to set HR notifications", status)
            }
            if (state.descriptorActive != enabled) {
                throw BleAttributeError("Unexpected HR notification state", -1)
            }
        }
        if (!enabled) removeCharacteristicNotification(HR_MEASUREMENT)
    }

    private fun signalHrStateChangedLocked() {
        val state = hrDescriptorState
        state.changed.complete(Unit)
        hrDescriptorState = state.copy(changed = CompletableDeferred())
    }

    /**
     * @return Result<Unit>
     * failure if removing HR_MEASUREMENT notification fails
     */
    fun stopObserveHrNotifications(checkConnection: Boolean): Result<Unit> {
        BleLogger.d(TAG, "Stop observing HR")
        removeCharacteristicNotification(HR_MEASUREMENT)
        return try {
            txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false)
            Result.success(Unit)
        } catch (e: Exception) {
            // this may happen if connection is already closed, no need sent the exception to downstream
            BleLogger.d(TAG, "HR client is not able to set characteristic notify to false. Reason $e")
            Result.failure(e)
        }
    }
}