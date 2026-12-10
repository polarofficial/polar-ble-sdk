package com.polar.androidcommunications.enpoints.ble.bluedroid.host

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import com.polar.androidcommunications.api.ble.BleLogger

/**
 * Buffers GATT callbacks that arrive before `connectGatt` returns and the session registers the GATT.
 *
 * [registered] drains those callbacks in arrival order. Later callbacks are forwarded directly.
 * Characteristic values are copied before a callback is buffered because Android may reuse them.
 */
internal class PendingGattCallback(private val delegate: GattCallback) : BluetoothGattCallback() {
    private val lock = Any()
    private val pending = ArrayDeque<() -> Unit>()
    private var registered = false
    private var draining = false
    private var live = false

    fun registered() {
        val start = synchronized(lock) {
            registered = true
            if (pending.isEmpty() && !draining) live = true
            startDraining()
        }
        if (start) drain()
    }

    private fun enqueue(event: () -> Unit) {
        var direct = false
        val start = synchronized(lock) {
            if (live) {
                direct = true
                false
            } else {
                pending.addLast(event)
                startDraining()
            }
        }
        if (direct) event() else if (start) drain()
    }

    private fun startDraining(): Boolean {
        if (!registered || draining || pending.isEmpty()) return false
        draining = true
        return true
    }

    private fun drain() {
        while (true) {
            val event = synchronized(lock) {
                if (pending.isEmpty()) {
                    draining = false
                    live = true
                    return
                }
                pending.removeFirst()
            }
            try {
                event()
            } catch (error: Exception) {
                synchronized(lock) { draining = false }
                throw error
            }
        }
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) =
        enqueue { delegate.onConnectionStateChange(gatt, status, newState) }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) =
        enqueue { delegate.onServicesDiscovered(gatt, status) }

    @Suppress("DEPRECATION")
    override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        val value = characteristic.value?.copyOf()
        val result = if (value == null && status == BluetoothGatt.GATT_SUCCESS) {
            BleLogger.e("PendingGattCallback", "Successful characteristic read has no value: ${characteristic.uuid}")
            BluetoothGatt.GATT_FAILURE
        } else {
            status
        }
        enqueue { delegate.onCharacteristicRead(gatt, characteristic, value ?: byteArrayOf(), result) }
    }

    override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        val snapshot = value.copyOf()
        enqueue { delegate.onCharacteristicRead(gatt, characteristic, snapshot, status) }
    }

    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
        enqueue { delegate.onCharacteristicWrite(gatt, characteristic, status) }

    @Suppress("DEPRECATION")
    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        val value = characteristic.value.copyOf()
        enqueue { delegate.onCharacteristicChanged(gatt, characteristic, value) }
    }

    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        val snapshot = value.copyOf()
        enqueue { delegate.onCharacteristicChanged(gatt, characteristic, snapshot) }
    }

    @Suppress("DEPRECATION")
    override fun onDescriptorRead(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
        enqueue { delegate.onDescriptorRead(gatt, descriptor, status) }

    override fun onDescriptorRead(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int, value: ByteArray) {
        val snapshot = value.copyOf()
        enqueue { delegate.onDescriptorRead(gatt, descriptor, status, snapshot) }
    }

    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
        enqueue { delegate.onDescriptorWrite(gatt, descriptor, status) }

    override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) =
        enqueue { delegate.onReadRemoteRssi(gatt, rssi, status) }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) =
        enqueue { delegate.onMtuChanged(gatt, mtu, status) }

    override fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) =
        enqueue { delegate.onPhyUpdate(gatt, txPhy, rxPhy, status) }

    override fun onPhyRead(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) =
        enqueue { delegate.onPhyRead(gatt, txPhy, rxPhy, status) }

    override fun onServiceChanged(gatt: BluetoothGatt) = enqueue { delegate.onServiceChanged(gatt) }
}
