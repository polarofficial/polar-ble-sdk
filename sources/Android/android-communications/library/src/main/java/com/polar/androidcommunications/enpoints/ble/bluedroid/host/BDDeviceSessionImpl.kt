package com.polar.androidcommunications.enpoints.ble.bluedroid.host

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import androidx.annotation.RequiresPermission
import com.polar.androidcommunications.BuildConfig
import com.polar.androidcommunications.api.ble.BleLogger.Companion.d
import com.polar.androidcommunications.api.ble.BleLogger.Companion.e
import com.polar.androidcommunications.api.ble.BleLogger.Companion.w
import com.polar.androidcommunications.api.ble.exceptions.BleCharacteristicNotFound
import com.polar.androidcommunications.api.ble.exceptions.BleDisconnected
import com.polar.androidcommunications.api.ble.exceptions.BleGattNotInitialized
import com.polar.androidcommunications.api.ble.exceptions.BleNotSupported
import com.polar.androidcommunications.api.ble.exceptions.BleServiceNotFound
import com.polar.androidcommunications.api.ble.model.BleDeviceSession
import com.polar.androidcommunications.api.ble.model.gatt.BleGattBase
import com.polar.androidcommunications.api.ble.model.gatt.BleConnectionScopedGattTx
import com.polar.androidcommunications.api.ble.model.gatt.BleGattFactory
import com.polar.androidcommunications.common.ble.AndroidBuildUtils.Companion.getBrand
import com.polar.androidcommunications.common.ble.AndroidBuildUtils.Companion.getBuildVersion
import com.polar.androidcommunications.common.ble.AtomicSet
import com.polar.androidcommunications.common.ble.ChannelUtils
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.AttributeOperation.AttributeOperationCommand
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.BDBondingListener.BondingObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Objects
import java.util.UUID
import java.util.concurrent.LinkedBlockingDeque
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class BDDeviceSessionImpl internal constructor(
    private val context: Context,
    bluetoothDeviceParam: BluetoothDevice,
    private val bleScanCallback: BDScanCallback,
    private val bondingManager: BDBondingListener,
    factory: BleGattFactory
) : BleDeviceSession(), BleConnectionScopedGattTx {
    override var bluetoothDevice: BluetoothDevice = bluetoothDeviceParam
        set(value) {
            field = value
            resetGatt()
        }
    // gatt is the only shared object between threads
    val gattMutex: Any = Any()
    var serviceDiscovery: Job? = null

    private val attOperations = LinkedBlockingDeque<AttributeOperation>()
    private val clientEvents = ArrayDeque<() -> Unit>()
    private var clientEventsRunning = false
    private val clientEventScope = CoroutineScope(Dispatchers.IO)
    private var gattGeneration = 0L
    private var gattActive = false
    private var gattValid = false

    // True from the moment a characteristic write is issued to the GATT stack until its callback has
    // been delivered to the clients; unlike the queue, clearing attOperations does not reset it.
    @Volatile private var characteristicWriteInFlight = false

    var gatt: BluetoothGatt? = null
        get() {
            synchronized(gattMutex) {
                return field
            }
        }
        set(value) {
            synchronized(gattMutex) {
                if (field !== value) {
                    gattGeneration++
                    gattValid = value != null
                    gattActive = value != null && !clientEventsRunning
                    attOperations.clear()
                    characteristicWriteInFlight = false
                    if (value != null && clientEventsRunning) {
                        val generation = gattGeneration
                        clientEvents.addLast {
                            synchronized(gattMutex) {
                                if (gatt === value && gattValid && gattGeneration == generation) gattActive = true
                            }
                        }
                    }
                }
                field = value
            }
        }

    private fun enqueueClientEvent(event: () -> Unit) {
        val start = synchronized(gattMutex) {
            clientEvents.addLast(event)
            if (clientEventsRunning) false else {
                clientEventsRunning = true
                true
            }
        }
        if (start) {
            if (Thread.holdsLock(gattMutex)) {
                clientEventScope.launch { drainClientEvents() }
            } else {
                drainClientEvents()
            }
        }
    }

    internal fun dispatchGattEvent(expected: BluetoothGatt, action: Runnable) = enqueueClientEvent {
        if (isGattActive(expected)) action.run()
    }

    private fun drainClientEvents() {
        while (true) {
            val event = synchronized(gattMutex) {
                if (clientEvents.isEmpty()) {
                    clientEventsRunning = false
                    return
                }
                clientEvents.removeFirst()
            }
            try {
                event()
            } catch (error: Exception) {
                e(TAG, "Client event failed: $error")
            }
        }
    }

    internal fun invalidateGatt(expected: BluetoothGatt): Boolean = synchronized(gattMutex) {
        if (gatt !== expected || !gattValid) return@synchronized false
        gattValid = false
        gattActive = false
        gattGeneration++
        attOperations.clear()
        characteristicWriteInFlight = false
        true
    }

    internal fun isGattActive(expected: BluetoothGatt): Boolean = synchronized(gattMutex) {
        gattActive && gatt === expected
    }

    internal fun clearDisconnectReasonIfCurrent(expected: BluetoothGatt): Boolean = synchronized(gattMutex) {
        if (!gattActive || gatt !== expected) return@synchronized false
        clearDisconnectReason()
        true
    }

    override fun connectionToken(): Long = synchronized(gattMutex) {
        if (!gattActive) throw BleDisconnected()
        gattGeneration
    }
    private val servicesSubscriberAtomicList = AtomicSet<Channel<List<UUID>>>()
    val rssiObservers: AtomicSet<Channel<Int>> = AtomicSet()
    private var scope = CoroutineScope(Dispatchers.IO)
    private var indicatesPairingProblem: Pair<Boolean, Int> = Pair(false, -1)
    private val handler = Handler(context.mainLooper)
    private val bondStateObserver = object : BDBondingListener.BondStateObserver {
        override val device: BluetoothDevice
            get() = bluetoothDevice

        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        override fun bondStateChanged(state: Int, wasPreviouslyBonded: Boolean, pairingWasAttempted: Boolean) {
            when (state) {
                BluetoothDevice.BOND_BONDED -> markBondedAtConnection(true)
                BluetoothDevice.BOND_NONE -> {
                    if (hasEstablishedBond || wasPreviouslyBonded) {
                        hasEstablishedBond = true
                        markDisconnect(DisconnectReason.PAIRING_INFORMATION_REMOVED)
                        gatt?.disconnect()
                    } else if (pairingWasAttempted) {
                        markDisconnect(DisconnectReason.PAIRING_NEGOTIATION_FAILED)
                        gatt?.disconnect()
                    }
                }
            }
        }
    }

    private val brandsNotImplementingAndroid13Api: List<String> =
        mutableListOf("OnePlus", "Oppo", "Realme")

    init {
        indicatesPairingProblem = Pair(false, -1)
        this.clients = factory.getRemoteServices(this)
        bondingManager.addBondStateObserver(bondStateObserver)
    }

    @SuppressLint("MissingPermission")
    fun resetGatt() {
        synchronized(gattMutex) {
            if (gatt != null) {
                try {
                    //gatt.disconnect();
                    if (getBuildVersion() > 34) {
                        clearGattCache()
                    }
                    gatt?.close()
                } catch (e: Exception) {
                    e(TAG, "gatt error: $e")
                }
                gatt = null
            }
        }
    }

    /**
     * Internal use only
     *
     * @param sessionState @see BleDeviceSession.DeviceSessionState
     */
    fun setSessionStates(sessionState: DeviceSessionState) {
        this.previousState = this.sessionState
        this.sessionState = sessionState
    }

    fun reset() {
        d(TAG, "reset")
        resetGatt()
    }

    override val isNonConnectableAdvertisement: Boolean
        get() = advertisementContent.isNonConnectableAdvertisement

    override val address: String
        get() = bluetoothDevice.address

    @SuppressLint("MissingPermission")
    override suspend fun authenticate() = authenticate(null)

    @SuppressLint("MissingPermission")
    private suspend fun authenticate(completion: AttributeCompletion?) {
        val device = bluetoothDevice
        val token = connectionToken()
        var observer: BondingObserver? = null
        try {
            suspendCancellableCoroutine { continuation ->
                fun finish(bonded: Boolean) {
                    clientEventScope.launch {
                        synchronized(gattMutex) {
                            if (!continuation.isActive) return@synchronized
                            if (!gattActive || gattGeneration != token || bluetoothDevice !== device ||
                                (completion != null && !isCurrent(completion))
                            ) {
                                continuation.resumeWithException(BleDisconnected())
                            } else if (bonded) {
                                markBondedAtConnection(true)
                                continuation.resume(Unit)
                            } else {
                                continuation.resumeWithException(Exception("Bluetooth bonding failed"))
                            }
                        }
                    }
                }
                observer = object : BondingObserver(device) {
                    override fun bonding() {}
                    override fun bonded() = finish(true)
                    override fun bondNone() = finish(false)
                }
                bondingManager.addObserver(observer!!)
                synchronized(gattMutex) {
                    if (!continuation.isActive) return@synchronized
                    if (!gattActive || gattGeneration != token || bluetoothDevice !== device ||
                        sessionState != DeviceSessionState.SESSION_OPEN ||
                        (completion != null && !isCurrent(completion))
                    ) {
                        continuation.resumeWithException(BleDisconnected())
                        return@synchronized
                    }
                    if (completion?.operation?.retryJob?.isActive == false) {
                        continuation.resume(Unit)
                        return@synchronized
                    }
                    when (device.bondState) {
                        BluetoothDevice.BOND_NONE -> {
                            if (!device.createBond()) {
                                continuation.resumeWithException(Exception("BD bonding start failed"))
                            }
                        }
                        BluetoothDevice.BOND_BONDING -> Unit
                        BluetoothDevice.BOND_BONDED -> continuation.resume(Unit)
                        else -> continuation.resumeWithException(Exception("Unknown Bluetooth bond state"))
                    }
                }
            }
        } finally {
            observer?.let { bondingManager.removeObserver(it) }
        }
    }

    @get:SuppressLint("MissingPermission")
    override val isAuthenticated: Boolean
        get() = bluetoothDevice.bondState == BluetoothDevice.BOND_BONDED

    override fun clearGattCache(): Boolean {
        var result = false
        synchronized(gattMutex) {
            if (gatt != null) {
                try {
                    val localMethod = gatt!!.javaClass.getMethod("refresh")
                    result = (localMethod.invoke(gatt, *arrayOfNulls(0)) as Boolean)
                } catch (localException: Exception) {
                    e(TAG, "An exception occurred while refreshing device")
                }
            }
        }
        return result
    }

    @SuppressLint("MissingPermission")
    override fun readRssiValue(): kotlinx.coroutines.Deferred<Int> {
        val deferred = kotlinx.coroutines.CompletableDeferred<Int>()
        val channel = Channel<Int>(1)
        rssiObservers.add(channel)
        if (sessionState == DeviceSessionState.SESSION_OPEN) {
            synchronized(gattMutex) {
                if (gatt != null) {
                    if (!gatt!!.readRemoteRssi()) {
                        rssiObservers.remove(channel)
                        channel.close(Throwable("Failed to read rssi"))
                        deferred.completeExceptionally(Throwable("Failed to read rssi"))
                        return deferred
                    }
                } else {
                    rssiObservers.remove(channel)
                    channel.close(Throwable("Gatt not initialized"))
                    deferred.completeExceptionally(Throwable("Gatt not initialized"))
                    return deferred
                }
            }
        } else {
            rssiObservers.remove(channel)
            channel.close(BleDisconnected())
            deferred.completeExceptionally(BleDisconnected())
            return deferred
        }
        scope.launch {
            try {
                val result = withTimeoutOrNull(10_000L) { channel.receive() }
                if (result != null) {
                    deferred.complete(result)
                } else {
                    deferred.completeExceptionally(Throwable("RSSI read timed out"))
                }
            } catch (e: Exception) {
                deferred.completeExceptionally(e)
            } finally {
                rssiObservers.remove(channel)
            }
        }
        return deferred
    }

    override fun getIndicatesPairingProblem(): Triple<Boolean, Int, Boolean> {
        return if (disconnectReason == BleDeviceSession.DisconnectReason.PAIRING_INFORMATION_REMOVED) {
            Triple(true, disconnectStatus ?: -1, pendingDeviceCommandPreservesPairing)
        } else {
            Triple(false, -1, false)
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    internal fun pairingInformationWasRemoved(): Boolean {
        return bluetoothDevice.bondState == BluetoothDevice.BOND_NONE &&
            (hasEstablishedBond || bondingManager.hasPairingBeenRemoved(bluetoothDevice))
    }

    @SuppressLint("NewApi", "MissingPermission")
    @Throws(Throwable::class)
    private fun sendNextAttributeOperation(operation: AttributeOperation): Boolean {
        val characteristic = operation.characteristic
        synchronized(gattMutex) {
            if (gatt != null && gattActive) {
                if (operation.awaitingCallback || operation.completionInProgress) return true
                when (operation.attributeOperation) {
                    AttributeOperationCommand.CHARACTERISTIC_READ -> {
                        operation.awaitingCallback = true
                        val issued = gatt!!.readCharacteristic(characteristic)
                        if (!issued) operation.awaitingCallback = false
                        return issued
                    }
                    AttributeOperationCommand.CHARACTERISTIC_WRITE -> {
                        val writeType: Int =
                            if (operation.isWithResponse && (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
                                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            } else if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                            } else {
                                e(TAG, "Undefined state. BluetoothGattCharacteristic write type cannot be defined.")
                                return false
                            }
                        operation.awaitingCallback = true
                        characteristicWriteInFlight = true
                        if (getBuildVersion() >= Build.VERSION_CODES.TIRAMISU) {
                            val status = gatt!!.writeCharacteristic(characteristic, operation.getData()!!, writeType)
                            if (status == BluetoothStatusCodes.SUCCESS) return true
                            operation.awaitingCallback = false
                            characteristicWriteInFlight = false
                            e(TAG, "Error: characteristic write failed. Reason: $status")
                            return false
                        } else {
                            characteristic.writeType = writeType
                            @Suppress("DEPRECATION")
                            characteristic.setValue(operation.getData())
                            @Suppress("DEPRECATION")
                            val issued = gatt!!.writeCharacteristic(characteristic)
                            if (!issued) {
                                operation.awaitingCallback = false
                                characteristicWriteInFlight = false
                            }
                            return issued
                        }
                    }
                    AttributeOperationCommand.DESCRIPTOR_WRITE -> {
                        val descriptor = operation.characteristic.getDescriptor(DESCRIPTOR_CCC)
                        operation.descriptor = descriptor
                        val value =
                            if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) > 0) {
                                if (operation.isEnable) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                            } else if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) > 0) {
                                if (operation.isEnable) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                            } else {
                                return false
                            }
                        gatt!!.setCharacteristicNotification(characteristic, operation.isEnable)

                        //Note, some manufacturers, e.g. OnePlus haven't properly implemented the new API.
                        //Ignore with third party devices.
                        val isThirdPartyDevice = polarDeviceType.isEmpty()
                        operation.awaitingCallback = true
                        if (getBuildVersion() >= Build.VERSION_CODES.TIRAMISU
                            && (isBrandImplementingAndroid13Api(getBrand()) || isThirdPartyDevice)
                        ) {
                            val status = gatt!!.writeDescriptor(descriptor, value)
                            if (status == BluetoothStatusCodes.SUCCESS) return true
                            operation.awaitingCallback = false
                            e(TAG, "Error: descriptor write failed. Reason: $status")
                            indicatesPairingProblem = Pair(true, status)
                            return false
                        } else {
                            d(TAG, "using deprecated descriptor write")
                            @Suppress("DEPRECATION")
                            descriptor.setValue(value)
                            @Suppress("DEPRECATION")
                            val issued = gatt!!.writeDescriptor(descriptor)
                            if (!issued) operation.awaitingCallback = false
                            return issued
                        }
                    }
                    else -> throw BleNotSupported("not supported")
                }
            } else {
                throw BleGattNotInitialized("Attribute operation tried while gatt is uninitialized")
            }
        }
    }

    private fun isBrandImplementingAndroid13Api(brandName: String): Boolean {
        return brandsNotImplementingAndroid13Api.stream()
            .noneMatch { name: String -> name.equals(brandName, ignoreCase = true) }
    }

    override fun gattClientRequestStopScanning() {
        d(TAG, "GATT client request stop scanning")
        handler.post { bleScanCallback.stopScan() }
    }

    override fun gattClientResumeScanning() {
        d(TAG, "GATT client request continue scanning")
        handler.post { bleScanCallback.startScan() }
    }

    override fun transportQueueSize(): Int {
        return attOperations.size
    }

    override fun isCharacteristicWriteInFlight(): Boolean = characteristicWriteInFlight

    internal fun handleDisconnection() = enqueueClientEvent {
        d(TAG, "disconnected")
        advertisementContent.resetAdvertisementData()
        attOperations.clear()
        characteristicWriteInFlight = false
        for (gattClient in clients) {
            gattClient.reset()
        }
        ChannelUtils.postDisconnectedAndClearList(servicesSubscriberAtomicList)
        ChannelUtils.postDisconnectedAndClearList(rssiObservers)
        scope.cancel()
        scope = CoroutineScope(Dispatchers.IO)
        serviceDiscovery?.cancel()
        serviceDiscovery = null
    }

    // GATT
    @Throws(Exception::class)
    override fun transmitMessages(serviceUuid: UUID, characteristicUuid: UUID, packets: List<ByteArray>, withResponse: Boolean) {
        // note most likely this comes from a different thread
        if (packets != null) {
            for (packet in packets) {
                transmitMessage(serviceUuid, characteristicUuid, packet, withResponse)
            }
        }
    }

    @Throws(Exception::class)
    override fun transmitMessage(serviceUuid: UUID, characteristicUuid: UUID, packet: ByteArray, withResponse: Boolean) {
        // note most likely this comes from a different thread
        synchronized(gattMutex) {
            if (gatt != null && gattActive && packet != null) {
                for (service in gatt!!.services) {
                    if (service.uuid == serviceUuid) {
                        for (characteristic in service.characteristics) {
                            if (characteristic.uuid == characteristicUuid) {
                                attOperations.add(AttributeOperation(AttributeOperationCommand.CHARACTERISTIC_WRITE, packet, characteristic, withResponse))
                                if (attOperations.size == 1) processNextAttributeOperation(false)
                                return
                            }
                        }
                        throw BleCharacteristicNotFound()
                    }
                }
                throw BleServiceNotFound()
            }
            throw BleGattNotInitialized()
        }
    }

    @Throws(Exception::class)
    override fun readValue(serviceUuid: UUID, characteristicUuid: UUID) {
        synchronized(gattMutex) {
            if (gatt != null && gattActive) {
                for (service in gatt!!.services) {
                    if (service.uuid == serviceUuid) {
                        for (characteristic in service.characteristics) {
                            if (characteristic.uuid == characteristicUuid) {
                                attOperations.add(AttributeOperation(AttributeOperationCommand.CHARACTERISTIC_READ, characteristic))
                                if (attOperations.size == 1) processNextAttributeOperation(false)
                                return
                            }
                        }
                        throw BleCharacteristicNotFound()
                    }
                }
                throw BleServiceNotFound()
            }
            throw BleGattNotInitialized()
        }
    }

    @Throws(BleCharacteristicNotFound::class, BleServiceNotFound::class, BleGattNotInitialized::class)
    override fun setCharacteristicNotify(serviceUuid: UUID, characteristicUuid: UUID, enable: Boolean) {
        enqueueCharacteristicNotify(serviceUuid, characteristicUuid, enable, null, null)
    }

    private fun enqueueCharacteristicNotify(
        serviceUuid: UUID, characteristicUuid: UUID, enable: Boolean,
        retryJob: Job?, retryDiscarded: (() -> Unit)?
    ) {
        synchronized(gattMutex) {
            if (gatt != null && gattActive) {
                for (service in gatt!!.services) {
                    if (service.uuid == serviceUuid) {
                        for (characteristic in service.characteristics) {
                            if (characteristic.uuid == characteristicUuid) {
                                if ((characteristic.properties and BleGattBase.PROPERTY_NOTIFY) > 0
                                    || (characteristic.properties and BleGattBase.PROPERTY_INDICATE) > 0
                                ) {
                                    val operation = AttributeOperation(AttributeOperationCommand.DESCRIPTOR_WRITE, characteristic, enable)
                                    operation.retryJob = retryJob
                                    operation.retryDiscarded = retryDiscarded
                                    attOperations.add(operation)
                                    if (attOperations.size == 1) processNextAttributeOperation(false)
                                }

                                return
                            }
                        }
                        throw BleCharacteristicNotFound()
                    }
                }
                throw BleServiceNotFound()
            }
            throw BleGattNotInitialized()
        }
    }

    override fun setCharacteristicNotify(
        serviceUuid: UUID,
        characteristicUuid: UUID,
        enable: Boolean,
        connectionToken: Long,
        retryJob: Job?,
        retryDiscarded: (() -> Unit)?
    ) {
        synchronized(gattMutex) {
            if (!gattActive || connectionToken != gattGeneration) throw BleDisconnected()
            enqueueCharacteristicNotify(serviceUuid, characteristicUuid, enable, retryJob, retryDiscarded)
        }
    }

    /**
     * Monitor services discovered — suspends until services are discovered or disconnection occurs.
     */
    override fun monitorServicesDiscovered(checkConnection: Boolean): kotlinx.coroutines.Deferred<List<UUID>> {
        val deferred = kotlinx.coroutines.CompletableDeferred<List<UUID>>()
        if (checkConnection && sessionState != DeviceSessionState.SESSION_OPEN) {
            deferred.completeExceptionally(BleDisconnected())
            return deferred
        }
        val channel = Channel<List<UUID>>(1)
        servicesSubscriberAtomicList.add(channel)
        synchronized(gattMutex) {
            if (gatt != null && gatt!!.services.isNotEmpty()) {
                val uuids = gatt!!.services.map { it.uuid }
                channel.trySend(uuids)
            }
        }
        scope.launch {
            try {
                val result = withTimeoutOrNull(30_000L) { channel.receive() }
                if (result != null) {
                    indicatesPairingProblem = Pair(false, -1)
                    deferred.complete(result)
                } else {
                    indicatesPairingProblem = Pair(true, BluetoothGatt.STATE_DISCONNECTED)
                    deferred.completeExceptionally(Throwable("Service discovery timed out"))
                }
            } catch (e: Exception) {
                deferred.completeExceptionally(e)
            } finally {
                servicesSubscriberAtomicList.remove(channel)
            }
        }
        return deferred
    }

    override fun isConnected(): Boolean {
        return sessionState == DeviceSessionState.SESSION_OPEN
    }

    val isAuthenticationNeeded: Boolean
        get() {
            synchronized(gattMutex) {
                if (gatt != null && gattActive) {
                    for (service in gatt!!.services) {
                        val client = fetchClient(service.uuid)
                        if (client != null && client.isEncryptionRequired) return true
                    }
                }
            }
            return false
        }

    internal fun finishServiceDiscovery(expected: BluetoothGatt): Boolean = synchronized(gattMutex) {
        if (!gattActive || gatt !== expected) return@synchronized false
        serviceDiscovery?.cancel()
        serviceDiscovery = null
        true
    }

    internal fun handleServicesDiscovered(expected: BluetoothGatt): Boolean {
        val operations: MutableList<AttributeOperation> = ArrayList()
        val serviceUuids: MutableList<UUID> = ArrayList()
        synchronized(gattMutex) {
            if (gatt === expected && gattActive) {
                for (service in gatt!!.services) {
                    serviceUuids.add(service.uuid)
                    handleServiceDiscovered(operations, service)
                    for (includedService in service.includedServices) {
                        d(TAG, " INCLUDED SERVICE: " + includedService.uuid)
                        serviceUuids.add(includedService.uuid)
                        handleServiceDiscovered(operations, includedService)
                    }
                }
                operations.sort()
                attOperations.clear()
                attOperations.addAll(operations)
            } else {
                return false
            }
        }
        val uuidList: List<UUID> = ArrayList(serviceUuids)
        ChannelUtils.emitNext(servicesSubscriberAtomicList) { channel ->
            channel.trySend(uuidList)
        }
        return true
    }

    private fun handleServiceDiscovered(operations: MutableList<AttributeOperation>, service: BluetoothGattService) {
        val client = fetchClient(service.uuid)
        d(TAG, " SERVICE: " + service.uuid.toString())
        if (client != null) {
            for (characteristic in service.characteristics) {
                d(TAG, "     CHARACTERISTIC: " + characteristic.uuid.toString() + " PROPERTIES: " + characteristic.properties)
                client.processCharacteristicDiscovered(characteristic.uuid, characteristic.properties)
                if (client.containsNotifyCharacteristic(characteristic.uuid)
                    && ((characteristic.properties and BleGattBase.PROPERTY_NOTIFY) != 0 || (characteristic.properties and BleGattBase.PROPERTY_INDICATE) != 0)
                    && client.isAutomatic(characteristic.uuid)
                ) {
                    val operation = AttributeOperation(AttributeOperationCommand.DESCRIPTOR_WRITE, characteristic, true)
                    operation.isPartOfPrimaryService = client.isPrimaryService
                    operations.add(operation)
                }
                if (client.containsCharacteristicRead(characteristic.uuid)
                    && (characteristic.properties and BleGattBase.PROPERTY_READ) != 0
                    && client.isAutomaticRead(characteristic.uuid)
                ) {
                    val operation = AttributeOperation(AttributeOperationCommand.CHARACTERISTIC_READ, characteristic)
                    operation.isPartOfPrimaryService = client.isPrimaryService
                    operations.add(operation)
                }
            }
            // Mark the service as discovered only after all characteristics are registered.
            client.setServiceDiscovered(true)
        } else {
            d(TAG, "No client found for SERVICE: " + service.uuid.toString() + " chrs: " + service.characteristics.size)
        }
    }

    internal fun handleCharacteristicValueUpdated(service: BluetoothGattService, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        val client = fetchClient(service.uuid)
        if (client != null && client.containsCharacteristic(characteristic.uuid)) {
            client.processServiceData(characteristic.uuid, value, BleGattBase.ATT_SUCCESS, true)
        } else {
            e(TAG, "Unhandled notification received")
        }
    }

    internal fun handleDescriptorRead(descriptor: BluetoothGattDescriptor?, value: ByteArray?, status: Int) {
        d(TAG, "onDescriptorRead status: $status")
    }

    private data class AttributeCompletion(
        val gatt: BluetoothGatt,
        val generation: Long,
        val operation: AttributeOperation
    )

    private fun beginAttributeCompletion(
        callbackGatt: BluetoothGatt,
        command: AttributeOperationCommand,
        characteristic: BluetoothGattCharacteristic,
        descriptor: BluetoothGattDescriptor? = null
    ): AttributeCompletion? = synchronized(gattMutex) {
        val operation = attOperations.peek()
        if (!gattActive || gatt !== callbackGatt ||
            operation == null || !operation.awaitingCallback ||
            operation.attributeOperation != command ||
            operation.characteristic !== characteristic ||
            (command == AttributeOperationCommand.DESCRIPTOR_WRITE && operation.descriptor !== descriptor)
        ) {
            w(TAG, "Ignoring unmatched attribute callback")
            return@synchronized null
        }
        operation.awaitingCallback = false
        operation.completionInProgress = true
        AttributeCompletion(callbackGatt, gattGeneration, operation)
    }

    private fun isCurrent(completion: AttributeCompletion): Boolean =
        gattActive && gatt === completion.gatt &&
            gattGeneration == completion.generation && attOperations.peek() === completion.operation

    private fun finishAttributeCompletion(completion: AttributeCompletion) {
        synchronized(gattMutex) {
            if (!isCurrent(completion)) return
            completion.operation.completionInProgress = false
            processNextAttributeOperation(true)
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun deliverAttributeCompletion(
        completion: AttributeCompletion,
        status: Int,
        deliver: () -> Unit
    ) {
        val isSecurityError = status == BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION ||
            status == BleGattBase.ATT_INSUFFICIENT_ENCRYPTION
        val shouldAuthenticate = if (isSecurityError) {
            synchronized(gattMutex) {
                if (!isCurrent(completion)) return
                markDisconnect(
                    if (status == BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION) {
                        DisconnectReason.INSUFFICIENT_AUTHENTICATION
                    } else {
                        DisconnectReason.INSUFFICIENT_ENCRYPTION
                    },
                    status
                )
                if (pairingInformationWasRemoved()) {
                    markDisconnect(DisconnectReason.PAIRING_INFORMATION_REMOVED, status)
                    completion.gatt.disconnect()
                    false
                } else if (recordSecurityRecoveryAttempt()) {
                    markDisconnect(DisconnectReason.PAIRING_NEGOTIATION_FAILED, status)
                    completion.gatt.disconnect()
                    false
                } else {
                    true
                }
            }
        } else {
            false
        }
        try {
            if (synchronized(gattMutex) { isCurrent(completion) }) deliver()
        } finally {
            synchronized(gattMutex) {
                if (isCurrent(completion) &&
                    completion.operation.attributeOperation == AttributeOperationCommand.CHARACTERISTIC_WRITE
                ) characteristicWriteInFlight = false
            }
            if (isSecurityError) {
                if (shouldAuthenticate) startAuthentication(completion)
            } else {
                finishAttributeCompletion(completion)
            }
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    internal fun handleDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = enqueueClientEvent {
        val characteristic = descriptor.characteristic
        val completion = beginAttributeCompletion(
            gatt, AttributeOperationCommand.DESCRIPTOR_WRITE, characteristic, descriptor
        ) ?: return@enqueueClientEvent
        deliverAttributeCompletion(completion, status) {
            val client = fetchClient(characteristic.service.uuid)
            if (client != null && client.containsCharacteristic(characteristic.uuid)) {
                client.descriptorWritten(
                    characteristic.uuid, status == BleGattBase.ATT_SUCCESS && completion.operation.isEnable, status
                )
            }
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    internal fun handleCharacteristicRead(
        gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int
    ) {
        val snapshot = value.copyOf()
        enqueueClientEvent {
            val completion = beginAttributeCompletion(
                gatt, AttributeOperationCommand.CHARACTERISTIC_READ, characteristic
            ) ?: return@enqueueClientEvent
            deliverAttributeCompletion(completion, status) {
                val client = fetchClient(characteristic.service.uuid)
                if (client != null && client.containsCharacteristic(characteristic.uuid)) {
                    client.processServiceData(characteristic.uuid, snapshot, status, false)
                }
            }
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    internal fun handleCharacteristicWrite(
        gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int
    ) = enqueueClientEvent {
        val completion = beginAttributeCompletion(
            gatt, AttributeOperationCommand.CHARACTERISTIC_WRITE, characteristic
        ) ?: return@enqueueClientEvent
        deliverAttributeCompletion(completion, status) {
            val client = fetchClient(characteristic.service.uuid)
            if (client != null && client.containsCharacteristic(characteristic.uuid)) {
                if (completion.operation.isWithResponse) {
                    client.processServiceDataWrittenWithResponse(characteristic.uuid, status)
                } else {
                    client.processServiceDataWritten(characteristic.uuid, status)
                }
            }
        }
    }

    internal fun handleMtuChanged(mtu: Int, status: Int) {
        d(TAG, "handleMtuChanged status: $status mtu: $mtu")
        if (status == BleGattBase.ATT_SUCCESS) {
            for (gattClient in clients) {
                gattClient.setMtuSize(mtu)
            }
        }
    }

    fun processNextAttributeOperation(remove: Boolean): Unit = synchronized(gattMutex) {
        if (!attOperations.isEmpty()) {
            try {
                if (remove) {
                    attOperations.poll()
                }
                if (!attOperations.isEmpty()) {
                    val operation = Objects.requireNonNull(attOperations.peek())
                    if (BuildConfig.DEBUG) {
                        d(TAG, "send next: " + operation.characteristic.uuid + " op: " + operation.attributeOperation.toString())
                    }
                    try {
                        if (!sendNextAttributeOperation(operation)) {
                            w(TAG, "Attribute operation still pending")
                            // pending operation still in progress, ok case basically
                        }
                    } catch (bleNotSupported: BleNotSupported) {
                        e(TAG, "attribute operation failed due to reason: " + bleNotSupported.localizedMessage)
                        processNextAttributeOperation(true)
                    } catch (gattNotInitialized: BleGattNotInitialized) {
                        e(TAG, "attribute operation failed due to reason gatt not initialized, ALL att operations will be removed")
                        attOperations.clear()
                    } catch (exception: Exception) {
                        e(TAG, "Attribute operation failed: $exception")
                        operation.awaitingCallback = false
                        characteristicWriteInFlight = false
                        attOperations.clear()
                    }
                }
            } catch (e: InterruptedException) {
                e.printStackTrace()
            }
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun startAuthentication(completion: AttributeCompletion) {
        var cancellationHandle: DisposableHandle? = null
        val authenticationJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                delay(500)
                if (!synchronized(gattMutex) { isCurrent(completion) }) return@launch
                authenticate(completion)
                handler.post { enqueueClientEvent { finishAuthentication(completion, null) } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                handler.post { enqueueClientEvent { finishAuthentication(completion, error) } }
            } finally {
                cancellationHandle?.dispose()
            }
        }
        val retryJob = completion.operation.retryJob
        // Bonding can remain pending indefinitely after the caller starts cancelling. The retry job is a
        // standalone signal, so it completes as soon as it is cancelled.
        cancellationHandle = retryJob?.invokeOnCompletion {
            clientEventScope.launch {
                enqueueClientEvent {
                    val waiting = synchronized(gattMutex) {
                        isCurrent(completion) && completion.operation.completionInProgress
                    }
                    if (waiting) {
                        authenticationJob.cancel()
                        finishAuthentication(completion, null)
                    }
                }
            }
        }
        authenticationJob.start()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun finishAuthentication(completion: AttributeCompletion, error: Exception?) {
        var abandoned = false
        synchronized(gattMutex) {
            if (!isCurrent(completion)) return
            // This check commits authentication recovery; later cancellation waits for its result.
            if (completion.operation.retryJob?.isActive == false) {
                completion.operation.completionInProgress = false
                processNextAttributeOperation(true)
                abandoned = true
            } else if (error != null) {
                markDisconnect(DisconnectReason.PAIRING_NEGOTIATION_FAILED, disconnectStatus)
                completion.gatt.disconnect()
            } else {
                completion.operation.completionInProgress = false
                processNextAttributeOperation(false)
                if (completion.operation.retryJob != null &&
                    !completion.operation.awaitingCallback
                ) {
                    if (attOperations.peek() === completion.operation) processNextAttributeOperation(true)
                    abandoned = true
                }
            }
        }
        if (abandoned) {
            completion.operation.retryDiscarded?.invoke()
            return
        }
        for (client in clients) {
            if (error == null) client.authenticationCompleted() else client.authenticationFailed(error)
        }
    }

    internal fun handleRssiRead(rssi: Int, status: Int) {
        if (status == BleGattBase.ATT_SUCCESS) {
            ChannelUtils.emitNext(rssiObservers) { channel -> channel.trySend(rssi) }
        } else {
            ChannelUtils.postError(rssiObservers, Throwable("RSSI read failed with status $status"))
        }
    }

    /**
     * When true, this session was opened via [connectToBondedDevice].
     * The library will retry the connection without waiting for an advertisement.
     */
    var directConnect: Boolean = false

    /**
     * Number of consecutive auto-reconnect attempts made after the session dropped
     * to SESSION_OPEN_PARK while [directConnect] is true.
     * Reset to 0 each time [connectToBondedDevice] is called.
     */
    var directConnectRetryCount: Int = 0

    fun resetDirectConnect() {
        directConnect = false
        directConnectRetryCount = 0
    }

    fun incrementDirectConnectRetryCount(): Int = ++directConnectRetryCount

    // -------------------------------------------------------------------------
    // No-callback / GATT-wedge tracking
    // -------------------------------------------------------------------------

    /**
     * Number of consecutive connects where the watchdog fired before
     * onConnectionStateChange arrived (i.e. no OS callback).
     */
    var consecutiveNoCallbackConnects: Int = 0

    /**
     * Earliest System.currentTimeMillis() for the next advertisement-triggered connect.
     * 0 means no limit.
     */
    var nextConnectAllowedTimeMs: Long = 0L

    /**
     * Set by the watchdog before calling disconnectDevice() so the handler can
     * count this as a no-callback failure and apply backoff.
     */
    @Volatile
    var pendingWatchdogCancel: Boolean = false

    companion object {
        private val DESCRIPTOR_CCC: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val TAG: String = BDDeviceSessionImpl::class.java.simpleName
    }
}