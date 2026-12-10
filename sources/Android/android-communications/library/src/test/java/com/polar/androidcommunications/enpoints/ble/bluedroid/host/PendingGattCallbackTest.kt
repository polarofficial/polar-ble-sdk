package com.polar.androidcommunications.enpoints.ble.bluedroid.host

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PendingGattCallbackTest {

    private val delegate = mockk<GattCallback>(relaxed = true)
    private val gatt = mockk<BluetoothGatt>()
    private val characteristic = mockk<BluetoothGattCharacteristic>()
    private val descriptor = mockk<BluetoothGattDescriptor>()

    @Suppress("DEPRECATION")
    @Test
    fun `onCharacteristicRead forwards failure without cached value`() {
        // Arrange
        val sut = PendingGattCallback(delegate)
        every { characteristic.value } returns null

        // Act
        sut.onCharacteristicRead(gatt, characteristic, BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION)
        sut.registered()

        // Assert
        verify(exactly = 1) {
            delegate.onCharacteristicRead(
                gatt, characteristic, match<ByteArray> { it.isEmpty() }, BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
            )
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun `onCharacteristicRead reports failure when successful read has no value`() {
        // Arrange
        val sut = PendingGattCallback(delegate)
        every { characteristic.value } returns null
        every { characteristic.uuid } returns java.util.UUID.randomUUID()
        sut.registered()

        // Act
        sut.onCharacteristicRead(gatt, characteristic, BluetoothGatt.GATT_SUCCESS)

        // Assert
        verify(exactly = 1) {
            delegate.onCharacteristicRead(gatt, characteristic, match<ByteArray> { it.isEmpty() }, BluetoothGatt.GATT_FAILURE)
        }
    }

    @Test
    fun onCharacteristicChanged_forwardsSnapshot_whenValueChangesAfterCallback() {
        // Arrange
        val sut = PendingGattCallback(delegate)
        val value = byteArrayOf(1, 2)
        sut.onCharacteristicChanged(gatt, characteristic, value)

        // Act
        value[0] = 9
        sut.registered()

        // Assert
        verify(exactly = 1) {
            delegate.onCharacteristicChanged(gatt, characteristic, match<ByteArray> { it.contentEquals(byteArrayOf(1, 2)) })
        }
    }

    @Test
    fun registered_keepsLaterEventsQueued_whenBufferedEventThrows() {
        // Arrange
        val sut = PendingGattCallback(delegate)
        every { delegate.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS) } throws IllegalStateException("failed")
        sut.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        sut.onReadRemoteRssi(gatt, -60, BluetoothGatt.GATT_SUCCESS)

        // Act
        assertThrows(IllegalStateException::class.java) { sut.registered() }
        sut.onPhyRead(gatt, 2, 2, BluetoothGatt.GATT_SUCCESS)

        // Assert
        verifyOrder {
            delegate.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
            delegate.onReadRemoteRssi(gatt, -60, BluetoothGatt.GATT_SUCCESS)
            delegate.onPhyRead(gatt, 2, 2, BluetoothGatt.GATT_SUCCESS)
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun callbacks_areForwardedDirectly_whenRegistered() {
        // Arrange
        val sut = PendingGattCallback(delegate)
        sut.registered()
        every { characteristic.value } returns byteArrayOf(3)
        every { descriptor.value } returns byteArrayOf(4)
        val reads = mutableListOf<ByteArray>()
        every { delegate.onCharacteristicRead(gatt, characteristic, capture(reads), any()) } returns Unit

        // Act
        sut.onCharacteristicRead(gatt, characteristic, BluetoothGatt.GATT_SUCCESS)
        sut.onCharacteristicRead(gatt, characteristic, byteArrayOf(5), BluetoothGatt.GATT_SUCCESS)
        sut.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_SUCCESS)
        sut.onCharacteristicChanged(gatt, characteristic)
        sut.onDescriptorRead(gatt, descriptor, BluetoothGatt.GATT_SUCCESS)
        sut.onDescriptorRead(gatt, descriptor, BluetoothGatt.GATT_SUCCESS, byteArrayOf(6))
        sut.onDescriptorWrite(gatt, descriptor, BluetoothGatt.GATT_SUCCESS)
        sut.onReadRemoteRssi(gatt, -50, BluetoothGatt.GATT_SUCCESS)
        sut.onMtuChanged(gatt, 185, BluetoothGatt.GATT_SUCCESS)
        sut.onPhyUpdate(gatt, 1, 2, BluetoothGatt.GATT_SUCCESS)
        sut.onPhyRead(gatt, 2, 1, BluetoothGatt.GATT_SUCCESS)
        sut.onServiceChanged(gatt)

        // Assert
        assertArrayEquals(byteArrayOf(3), reads[0])
        assertArrayEquals(byteArrayOf(5), reads[1])
        verify(exactly = 1) { delegate.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_SUCCESS) }
        verify(exactly = 1) {
            delegate.onCharacteristicChanged(gatt, characteristic, match<ByteArray> { it.contentEquals(byteArrayOf(3)) })
        }
        verify(exactly = 1) { delegate.onDescriptorRead(gatt, descriptor, BluetoothGatt.GATT_SUCCESS) }
        verify(exactly = 1) {
            delegate.onDescriptorRead(gatt, descriptor, BluetoothGatt.GATT_SUCCESS, match<ByteArray> { it.contentEquals(byteArrayOf(6)) })
        }
        verify(exactly = 1) { delegate.onDescriptorWrite(gatt, descriptor, BluetoothGatt.GATT_SUCCESS) }
        verify(exactly = 1) { delegate.onReadRemoteRssi(gatt, -50, BluetoothGatt.GATT_SUCCESS) }
        verify(exactly = 1) { delegate.onMtuChanged(gatt, 185, BluetoothGatt.GATT_SUCCESS) }
        verify(exactly = 1) { delegate.onPhyUpdate(gatt, 1, 2, BluetoothGatt.GATT_SUCCESS) }
        verify(exactly = 1) { delegate.onPhyRead(gatt, 2, 1, BluetoothGatt.GATT_SUCCESS) }
        verify(exactly = 1) { delegate.onServiceChanged(gatt) }
    }
}
