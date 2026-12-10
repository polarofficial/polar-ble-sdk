package com.polar.androidcommunications.api.ble.model.gatt

import io.mockk.MockKAnnotations
import com.polar.androidcommunications.api.ble.exceptions.BleDisconnected
import io.mockk.every
import io.mockk.impl.annotations.MockK
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.*

private val SOME_BLE_SERVICE_UUID: UUID = UUID.fromString("12345678-1234-1234-1234-aabbccddeeff")

class BleGattBaseTest {

    @MockK
    lateinit var mockGattTxInterface: BleGattTxInterface

    class ConcreteImplBleGattBase(txInterface: BleGattTxInterface) :
        BleGattBase(txInterface, SOME_BLE_SERVICE_UUID) {
        override fun processServiceData(
            characteristic: UUID,
            data: ByteArray,
            status: Int,
            notifying: Boolean
        ) {
        }

        override fun processServiceDataWritten(characteristic: UUID, status: Int) {}
    }

    private lateinit var bleGattBase: ConcreteImplBleGattBase

    @Before
    fun setUp() {
        MockKAnnotations.init(this)
        bleGattBase = ConcreteImplBleGattBase(mockGattTxInterface)
    }

    @Test
    fun `add notification characteristic`() {
        //Arrange
        val someBleCharacteristicsUUID: UUID =
            UUID.fromString("ffffffff-1234-1234-1234-1234567890ab")

        // Act
        bleGattBase.addCharacteristicNotification(someBleCharacteristicsUUID)

        //Assert
        assertTrue(bleGattBase.containsNotifyCharacteristic(someBleCharacteristicsUUID))
        assertEquals(-1, bleGattBase.getNotificationAtomicInteger(someBleCharacteristicsUUID)?.get())

        assertTrue(bleGattBase.containsCharacteristic(someBleCharacteristicsUUID))

        assertFalse(bleGattBase.containsCharacteristicRead(someBleCharacteristicsUUID))
    }

    @Test
    fun `remove notification characteristic`() {
        //Arrange
        val someBleCharacteristicsToRemoveUUID: UUID =
            UUID.fromString("ffffffff-1234-1234-1234-1234567890ab")
        val someBleCharacteristicToKeepUUID: UUID =
            UUID.fromString("eeeeeeee-1234-1234-1234-1234567890ab")
        val someBleCharacteristicToRemoveWhichNotFoundUUID: UUID =
            UUID.fromString("bbbbbbbb-1234-1234-1234-1234567890ab")

        // Act
        bleGattBase.addCharacteristicNotification(someBleCharacteristicToKeepUUID)
        bleGattBase.addCharacteristicNotification(someBleCharacteristicsToRemoveUUID)
        bleGattBase.removeCharacteristicNotification(someBleCharacteristicsToRemoveUUID)
        bleGattBase.removeCharacteristicNotification(someBleCharacteristicToRemoveWhichNotFoundUUID)

        //Assert
        assertFalse(bleGattBase.containsNotifyCharacteristic(someBleCharacteristicsToRemoveUUID))
        assertFalse(bleGattBase.containsCharacteristic(someBleCharacteristicsToRemoveUUID))
        assertFalse(bleGattBase.containsCharacteristicRead(someBleCharacteristicsToRemoveUUID))

        assertTrue(bleGattBase.containsNotifyCharacteristic(someBleCharacteristicToKeepUUID))
        assertTrue(bleGattBase.containsCharacteristic(someBleCharacteristicToKeepUUID))
    }

    @Test
    fun waitServiceDiscovered_returns_whenServiceAlreadyDiscovered() = runBlocking {
        // Arrange
        every { mockGattTxInterface.isConnected() } returns true
        bleGattBase.setServiceDiscovered(true)

        // Act & Assert
        withTimeout(5_000) { bleGattBase.waitServiceDiscovered(true) }
    }

    @Test
    fun waitServiceDiscovered_returns_whenServiceDiscoveredWhileWaiting() = runBlocking {
        // Arrange
        val waiting = CompletableDeferred<Unit>()
        every { mockGattTxInterface.isConnected() } answers {
            waiting.complete(Unit)
            true
        }

        // Act
        val result = async(Dispatchers.Default) { bleGattBase.waitServiceDiscovered(true) }
        waiting.await()
        bleGattBase.setServiceDiscovered(true)

        // Assert
        withTimeout(5_000) { result.await() }
    }

    @Test(expected = BleDisconnected::class)
    fun waitServiceDiscovered_throwsDisconnected_whenNotConnected() = runBlocking {
        // Arrange
        every { mockGattTxInterface.isConnected() } returns false

        // Act
        bleGattBase.waitServiceDiscovered(true)
    }

    @Test(expected = BleDisconnected::class)
    fun waitServiceDiscovered_throwsDisconnected_whenResetWhileWaiting() = runBlocking {
        // Arrange
        every { mockGattTxInterface.isConnected() } returns true
        val insideMonitor = CompletableDeferred<Unit>()
        var calls = 0
        every { mockGattTxInterface.isConnected() } answers {
            // The second call happens inside the monitor, right before the wait starts.
            if (++calls == 2) insideMonitor.complete(Unit)
            true
        }
        val result = async(Dispatchers.Default) { bleGattBase.waitServiceDiscovered(true, 0) }
        insideMonitor.await()

        // Act
        bleGattBase.reset()

        // Assert
        withTimeout(5_000) { result.await() }
    }

    @Test(expected = BleDisconnected::class)
    fun waitServiceDiscovered_throwsDisconnected_whenTimeoutExpires() = runBlocking {
        // Arrange
        every { mockGattTxInterface.isConnected() } returns true

        // Act
        bleGattBase.waitServiceDiscovered(true, 50)
    }
}
