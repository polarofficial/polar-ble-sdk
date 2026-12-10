package com.polar.androidcommunications.enpoints.ble.bluedroid.host

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.polar.androidcommunications.api.ble.model.BleDeviceSession.DeviceSessionState
import com.polar.androidcommunications.api.ble.model.BleDeviceSession
import com.polar.androidcommunications.api.ble.exceptions.BleDisconnected
import com.polar.androidcommunications.api.ble.model.gatt.BleGattBase
import com.polar.androidcommunications.api.ble.model.gatt.BleGattFactory
import com.polar.androidcommunications.common.ble.AndroidBuildUtils
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class BDDeviceSessionImplTest {

    private lateinit var context: Context
    private lateinit var bluetoothDevice: BluetoothDevice
    private lateinit var bleScanCallback: BDScanCallback
    private lateinit var bondingManager: BDBondingListener
    private lateinit var factory: BleGattFactory
    private lateinit var looper: Looper
    private lateinit var handler: Handler

    @Before
    fun setUp() {
        looper = mockk(relaxed = true)
        handler = mockk(relaxed = true)
        context = mockk(relaxed = true)
        bluetoothDevice = mockk(relaxed = true)
        bleScanCallback = mockk(relaxed = true)
        bondingManager = mockk(relaxed = true)
        factory = mockk(relaxed = true)

        every { context.mainLooper } returns looper
        every { factory.getRemoteServices(any()) } returns emptySet()
        every { bluetoothDevice.address } returns "00:11:22:33:44:55"
    }

    private fun createSut(): BDDeviceSessionImpl =
        BDDeviceSessionImpl(context, bluetoothDevice, bleScanCallback, bondingManager, factory)

    @Test
    fun `connection scoped notification rejects a disconnected generation after reconnect`() {
        // Arrange
        val sut = createSut()
        val oldGatt = mockk<BluetoothGatt>(relaxed = true)
        val newGatt = mockk<BluetoothGatt>(relaxed = true)
        sut.gatt = oldGatt
        val oldToken = sut.connectionToken()

        // Act
        assertTrue(sut.invalidateGatt(oldGatt))
        sut.gatt = newGatt

        // Assert
        assertThrows(BleDisconnected::class.java) {
            sut.setCharacteristicNotify(UUID.randomUUID(), UUID.randomUUID(), true, oldToken, null, null)
        }
        verify(exactly = 0) { newGatt.setCharacteristicNotification(any(), any()) }
        assertFalse(sut.invalidateGatt(oldGatt))
        assertTrue(sut.isGattActive(newGatt))
    }

    @Test
    fun `finishServiceDiscovery does not cancel the replacement GATT discovery`() {
        // Arrange
        val sut = createSut()
        val oldGatt = mockk<BluetoothGatt>(relaxed = true)
        val newGatt = mockk<BluetoothGatt>(relaxed = true)
        sut.gatt = oldGatt
        sut.gatt = newGatt
        val discovery = Job()
        sut.serviceDiscovery = discovery

        // Act
        assertFalse(sut.finishServiceDiscovery(oldGatt))

        // Assert
        assertTrue(discovery.isActive)
        assertTrue(sut.finishServiceDiscovery(newGatt))
        assertTrue(discovery.isCancelled)
    }

    @Test
    fun `descriptor callback for another characteristic leaves the operation pending`() {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { AndroidBuildUtils.getBuildVersion() } returns 33
            every { AndroidBuildUtils.getBrand() } returns "Samsung"
            val serviceUuid = UUID.randomUUID()
            val characteristicUuid = UUID.randomUUID()
            val characteristic = mockk<BluetoothGattCharacteristic>(relaxed = true)
            val other = mockk<BluetoothGattCharacteristic>(relaxed = true)
            val otherDescriptor = mockk<BluetoothGattDescriptor>(relaxed = true)
            val service = mockk<BluetoothGattService>(relaxed = true)
            val gatt = mockk<BluetoothGatt>(relaxed = true)
            every { service.uuid } returns serviceUuid
            every { service.characteristics } returns listOf(characteristic)
            every { characteristic.uuid } returns characteristicUuid
            every { characteristic.properties } returns BluetoothGattCharacteristic.PROPERTY_NOTIFY
            every { characteristic.getDescriptor(any()) } returns mockk(relaxed = true)
            every { otherDescriptor.characteristic } returns other
            every { gatt.services } returns listOf(service)
            val sut = createSut()
            sut.gatt = gatt
            sut.setCharacteristicNotify(serviceUuid, characteristicUuid, true)

            // Act
            sut.handleDescriptorWrite(gatt, otherDescriptor, BleGattBase.ATT_SUCCESS)

            // Assert
            assertEquals(1, sut.transportQueueSize())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun `descriptor completion requires the submitted GATT and descriptor`() {
            // Arrange
            mockkObject(AndroidBuildUtils)
            try {
                every { AndroidBuildUtils.getBuildVersion() } returns 33
                every { AndroidBuildUtils.getBrand() } returns "Samsung"
                val serviceUuid = UUID.randomUUID()
                val characteristicUuid = UUID.randomUUID()
                val client = mockk<BleGattBase>(relaxed = true)
                every { client.serviceBelongsToClient(serviceUuid) } returns true
                every { client.containsCharacteristic(characteristicUuid) } returns true
                every { factory.getRemoteServices(any()) } returns setOf(client)
                val characteristic = mockk<BluetoothGattCharacteristic>(relaxed = true)
                val service = mockk<BluetoothGattService>(relaxed = true)
                val descriptor = mockk<BluetoothGattDescriptor>(relaxed = true)
                val otherDescriptor = mockk<BluetoothGattDescriptor>(relaxed = true)
                val oldGatt = mockk<BluetoothGatt>(relaxed = true)
                val gatt = mockk<BluetoothGatt>(relaxed = true)
                every { service.uuid } returns serviceUuid
                every { service.characteristics } returns listOf(characteristic)
                every { characteristic.uuid } returns characteristicUuid
                every { characteristic.service } returns service
                every { characteristic.properties } returns BluetoothGattCharacteristic.PROPERTY_NOTIFY
                every { characteristic.getDescriptor(any()) } returns descriptor
                every { descriptor.characteristic } returns characteristic
                every { otherDescriptor.characteristic } returns characteristic
                every { gatt.services } returns listOf(service)
                val sut = createSut()
                sut.gatt = gatt
                sut.setCharacteristicNotify(serviceUuid, characteristicUuid, true)

                // Act
                sut.handleDescriptorWrite(oldGatt, descriptor, BleGattBase.ATT_SUCCESS)
                sut.handleDescriptorWrite(gatt, otherDescriptor, BleGattBase.ATT_SUCCESS)

                // Assert
                assertEquals(1, sut.transportQueueSize())
                verify(exactly = 0) { client.descriptorWritten(any(), any(), any()) }
                sut.handleDescriptorWrite(gatt, descriptor, BleGattBase.ATT_SUCCESS)
                assertEquals(0, sut.transportQueueSize())
                verify(exactly = 1) { client.descriptorWritten(characteristicUuid, true, BleGattBase.ATT_SUCCESS) }
            } finally {
                unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun `disconnect waits for committed client delivery before activating the next GATT`() {
        // Arrange
        mockkObject(AndroidBuildUtils)
        val release = CountDownLatch(1)
        var delivery: Thread? = null
        try {
            every { AndroidBuildUtils.getBuildVersion() } returns 33
            every { AndroidBuildUtils.getBrand() } returns "Samsung"
            val serviceUuid = UUID.randomUUID()
            val characteristicUuid = UUID.randomUUID()
            val client = mockk<BleGattBase>(relaxed = true)
            every { client.serviceBelongsToClient(serviceUuid) } returns true
            every { client.containsCharacteristic(characteristicUuid) } returns true
            every { factory.getRemoteServices(any()) } returns setOf(client)
            val characteristic = mockk<BluetoothGattCharacteristic>(relaxed = true)
            val service = mockk<BluetoothGattService>(relaxed = true)
            val descriptor = mockk<BluetoothGattDescriptor>(relaxed = true)
            val oldGatt = mockk<BluetoothGatt>(relaxed = true)
            val newGatt = mockk<BluetoothGatt>(relaxed = true)
            every { service.uuid } returns serviceUuid
            every { service.characteristics } returns listOf(characteristic)
            every { characteristic.uuid } returns characteristicUuid
            every { characteristic.service } returns service
            every { characteristic.properties } returns BluetoothGattCharacteristic.PROPERTY_NOTIFY
            every { characteristic.getDescriptor(any()) } returns descriptor
            every { descriptor.characteristic } returns characteristic
            every { oldGatt.services } returns listOf(service)
            val entered = CountDownLatch(1)
            every { client.descriptorWritten(characteristicUuid, true, BleGattBase.ATT_SUCCESS) } answers {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            val sut = createSut()
            sut.gatt = oldGatt
            sut.setCharacteristicNotify(serviceUuid, characteristicUuid, true)
            delivery = thread { sut.handleDescriptorWrite(oldGatt, descriptor, BleGattBase.ATT_SUCCESS) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            // Act
            assertTrue(sut.invalidateGatt(oldGatt))
            sut.handleDisconnection()
            sut.gatt = newGatt

            // Assert
            assertThrows(BleDisconnected::class.java) { sut.connectionToken() }
            verify(exactly = 0) { client.reset() }
            release.countDown()
            delivery.join(5_000)
            assertFalse(delivery.isAlive)
            verify(exactly = 1) { client.reset() }
            assertTrue(sut.isGattActive(newGatt))
        } finally {
            release.countDown()
            delivery?.join(5_000)
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun `disconnect invalidates a GATT waiting for client delivery to finish`() {
        // Arrange
        val sut = createSut()
        val oldGatt = mockk<BluetoothGatt>(relaxed = true)
        val newGatt = mockk<BluetoothGatt>(relaxed = true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        sut.gatt = oldGatt
        val delivery = thread {
            sut.dispatchGattEvent(oldGatt) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            sut.gatt = newGatt

            // Act
            assertTrue(sut.invalidateGatt(newGatt))
            release.countDown()
            delivery.join(5_000)

            // Assert
            assertFalse(delivery.isAlive)
            assertFalse(sut.isGattActive(newGatt))
        } finally {
            release.countDown()
            delivery.join(5_000)
        }
    }

    @Test
    fun `synchronous GATT callback is delivered after submission releases the transport lock`() {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { AndroidBuildUtils.getBuildVersion() } returns 33
            every { AndroidBuildUtils.getBrand() } returns "Samsung"
            val serviceUuid = UUID.randomUUID()
            val characteristicUuid = UUID.randomUUID()
            val client = mockk<BleGattBase>(relaxed = true)
            every { client.serviceBelongsToClient(serviceUuid) } returns true
            every { client.containsCharacteristic(characteristicUuid) } returns true
            every { factory.getRemoteServices(any()) } returns setOf(client)
            val characteristic = mockk<BluetoothGattCharacteristic>(relaxed = true)
            val service = mockk<BluetoothGattService>(relaxed = true)
            val descriptor = mockk<BluetoothGattDescriptor>(relaxed = true)
            val gatt = mockk<BluetoothGatt>(relaxed = true)
            every { service.uuid } returns serviceUuid
            every { service.characteristics } returns listOf(characteristic)
            every { characteristic.uuid } returns characteristicUuid
            every { characteristic.service } returns service
            every { characteristic.properties } returns BluetoothGattCharacteristic.PROPERTY_NOTIFY
            every { characteristic.getDescriptor(any()) } returns descriptor
            every { descriptor.characteristic } returns characteristic
            every { gatt.services } returns listOf(service)
            val delivered = CountDownLatch(1)
            val sut = createSut()
            sut.gatt = gatt
            every { client.descriptorWritten(characteristicUuid, true, BleGattBase.ATT_SUCCESS) } answers {
                assertFalse(Thread.holdsLock(sut.gattMutex))
                delivered.countDown()
            }
            every { gatt.writeDescriptor(descriptor, any()) } answers {
                sut.handleDescriptorWrite(gatt, descriptor, BleGattBase.ATT_SUCCESS)
                BluetoothStatusCodes.SUCCESS
            }

            // Act
            sut.setCharacteristicNotify(serviceUuid, characteristicUuid, true)

            // Assert
            assertTrue(delivered.await(5, TimeUnit.SECONDS))
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `authentication completion ignores replaced GATT and cancelled enable`() = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { AndroidBuildUtils.getBuildVersion() } returns 33
            every { AndroidBuildUtils.getBrand() } returns "Samsung"
            every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_BONDED
            val serviceUuid = UUID.randomUUID()
            val characteristicUuid = UUID.randomUUID()
            val characteristic = mockk<BluetoothGattCharacteristic>(relaxed = true)
            val service = mockk<BluetoothGattService>(relaxed = true)
            val descriptor = mockk<BluetoothGattDescriptor>(relaxed = true)
            val oldGatt = mockk<BluetoothGatt>(relaxed = true)
            val newGatt = mockk<BluetoothGatt>(relaxed = true)
            every { service.uuid } returns serviceUuid
            every { service.characteristics } returns listOf(characteristic)
            every { characteristic.uuid } returns characteristicUuid
            every { characteristic.service } returns service
            every { characteristic.properties } returns BluetoothGattCharacteristic.PROPERTY_NOTIFY
            every { characteristic.getDescriptor(any()) } returns descriptor
            every { descriptor.characteristic } returns characteristic
            every { oldGatt.services } returns listOf(service)
            every { newGatt.services } returns listOf(service)
            val posted = mutableListOf<Runnable>()
            every { handler.post(any()) } answers { posted.add(firstArg()); true }
            val sut = createSut()
            BDDeviceSessionImpl::class.java.getDeclaredField("scope").apply {
                isAccessible = true
                set(sut, CoroutineScope(StandardTestDispatcher(testScheduler)))
            }
            BDDeviceSessionImpl::class.java.getDeclaredField("handler").apply {
                isAccessible = true
                set(sut, handler)
            }
            sut.sessionState = DeviceSessionState.SESSION_OPEN
            sut.gatt = oldGatt
            sut.setCharacteristicNotify(serviceUuid, characteristicUuid, true, sut.connectionToken(), Job()) {}
            sut.handleDescriptorWrite(oldGatt, descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)
            advanceUntilIdle()
            assertEquals(1, posted.size)

            // Act
            sut.invalidateGatt(oldGatt)
            sut.gatt = newGatt
            sut.markBondedAtConnection(true)
            val newJob = Job()
            sut.setCharacteristicNotify(serviceUuid, characteristicUuid, true, sut.connectionToken(), newJob) {}
            posted.removeAt(0).run()

            // Assert
            assertEquals(1, sut.transportQueueSize())
            verify(exactly = 1) { newGatt.writeDescriptor(descriptor, any()) }
            sut.handleDescriptorWrite(newGatt, descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)
            advanceUntilIdle()
            assertEquals(1, posted.size)
            newJob.cancel()
            posted.removeAt(0).run()
            assertEquals(0, sut.transportQueueSize())
            verify(exactly = 1) { newGatt.writeDescriptor(descriptor, any()) }
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    private data class AuthenticationFixture(
        val session: BDDeviceSessionImpl,
        val gatt: BluetoothGatt,
        val descriptor: BluetoothGattDescriptor,
        val serviceUuid: UUID,
        val characteristicUuid: UUID,
        val job: CompletableJob,
        val posted: MutableList<Runnable>,
        val discarded: MutableList<Unit>
    )

    private fun authenticationFixture(scheduler: TestCoroutineScheduler): AuthenticationFixture {
        every { AndroidBuildUtils.getBuildVersion() } returns 33
        every { AndroidBuildUtils.getBrand() } returns "Samsung"
        val serviceUuid = UUID.randomUUID()
        val characteristicUuid = UUID.randomUUID()
        val characteristic = mockk<BluetoothGattCharacteristic>(relaxed = true)
        val service = mockk<BluetoothGattService>(relaxed = true)
        val descriptor = mockk<BluetoothGattDescriptor>(relaxed = true)
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        every { service.uuid } returns serviceUuid
        every { service.characteristics } returns listOf(characteristic)
        every { characteristic.uuid } returns characteristicUuid
        every { characteristic.service } returns service
        every { characteristic.properties } returns BluetoothGattCharacteristic.PROPERTY_NOTIFY
        every { characteristic.getDescriptor(any()) } returns descriptor
        every { descriptor.characteristic } returns characteristic
        every { gatt.services } returns listOf(service)
        every { gatt.writeDescriptor(descriptor, any()) } returns BluetoothStatusCodes.SUCCESS
        val posted = mutableListOf<Runnable>()
        every { handler.post(any()) } answers { posted.add(firstArg()); true }
        val session = createSut()
        for (field in listOf("scope", "clientEventScope")) {
            BDDeviceSessionImpl::class.java.getDeclaredField(field).apply {
                isAccessible = true
                set(session, CoroutineScope(StandardTestDispatcher(scheduler)))
            }
        }
        BDDeviceSessionImpl::class.java.getDeclaredField("handler").apply {
            isAccessible = true
            set(session, handler)
        }
        session.sessionState = DeviceSessionState.SESSION_OPEN
        session.gatt = gatt
        val job = Job()
        val discarded = mutableListOf<Unit>()
        session.setCharacteristicNotify(serviceUuid, characteristicUuid, true, session.connectionToken(), job) {
            discarded.add(Unit)
        }
        return AuthenticationFixture(session, gatt, descriptor, serviceUuid, characteristicUuid, job, posted, discarded)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `authentication discards a cancelled enable before starting bonding`() = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_NONE
            val fixture = authenticationFixture(testScheduler)
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)

            // Act
            fixture.job.cancel()
            advanceUntilIdle()

            // Assert
            verify(exactly = 0) { bluetoothDevice.createBond() }
            verify(exactly = 1) { fixture.gatt.writeDescriptor(fixture.descriptor, any()) }
            assertEquals(1, fixture.discarded.size)
            assertEquals(0, fixture.session.transportQueueSize())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `authentication does not start bonding after GATT replacement`() = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_NONE
            val fixture = authenticationFixture(testScheduler)
            val replacement = mockk<BluetoothGatt>(relaxed = true)
            every { bondingManager.addObserver(any()) } answers {
                fixture.session.invalidateGatt(fixture.gatt)
                fixture.session.gatt = replacement
            }
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)

            // Act
            advanceUntilIdle()
            fixture.posted.single().run()

            // Assert
            verify(exactly = 0) { bluetoothDevice.createBond() }
            verify(exactly = 0) { replacement.disconnect() }
            assertTrue(fixture.session.isGattActive(replacement))
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `authentication ignores bonding completion after GATT replacement`() = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_NONE
            every { bluetoothDevice.createBond() } returns true
            val observer = slot<BDBondingListener.BondingObserver>()
            every { bondingManager.addObserver(capture(observer)) } returns Unit
            val fixture = authenticationFixture(testScheduler)
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)
            advanceUntilIdle()
            verify(exactly = 1) { bluetoothDevice.createBond() }
            val replacement = mockk<BluetoothGatt>(relaxed = true)

            // Act
            fixture.session.invalidateGatt(fixture.gatt)
            fixture.session.gatt = replacement
            observer.captured.bonded()
            advanceUntilIdle()
            fixture.posted.single().run()

            // Assert
            assertFalse(fixture.session.hasEstablishedBond)
            verify(exactly = 0) { replacement.disconnect() }
            verify(exactly = 1) { bondingManager.removeObserver(observer.captured) }
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `authentication discards a pending retry when its caller cancels during bonding`() = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_NONE
            every { bluetoothDevice.createBond() } returns true
            val observer = slot<BDBondingListener.BondingObserver>()
            every { bondingManager.addObserver(capture(observer)) } returns Unit
            val fixture = authenticationFixture(testScheduler)
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)
            advanceUntilIdle()

            // Act
            fixture.job.cancel()
            advanceUntilIdle()
            observer.captured.bondNone()
            advanceUntilIdle()

            // Assert
            verify(exactly = 0) { fixture.gatt.disconnect() }
            verify(exactly = 1) { bondingManager.removeObserver(observer.captured) }
            assertEquals(1, fixture.discarded.size)
            assertEquals(0, fixture.session.transportQueueSize())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `authentication discards a pending retry when its caller completes during bonding`() = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_NONE
            every { bluetoothDevice.createBond() } returns true
            val observer = slot<BDBondingListener.BondingObserver>()
            every { bondingManager.addObserver(capture(observer)) } returns Unit
            val fixture = authenticationFixture(testScheduler)
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)
            advanceUntilIdle()

            // Act
            fixture.job.complete()
            advanceUntilIdle()

            // Assert
            verify(exactly = 1) { bondingManager.removeObserver(observer.captured) }
            assertEquals(1, fixture.discarded.size)
            assertEquals(0, fixture.session.transportQueueSize())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `authentication waits for a retry committed before cancellation`() = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var delivery: Thread? = null
        try {
            every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_BONDED
            val fixture = authenticationFixture(testScheduler)
            var writes = 0
            every { fixture.gatt.writeDescriptor(fixture.descriptor, any()) } answers {
                writes++
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                BluetoothStatusCodes.SUCCESS
            }
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)
            advanceUntilIdle()
            delivery = thread { fixture.posted.single().run() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            // Act
            fixture.job.cancel()
            release.countDown()
            delivery.join(5_000)

            // Assert
            assertFalse(delivery.isAlive)
            assertEquals(0, fixture.discarded.size)
            assertEquals(1, fixture.session.transportQueueSize())
            fixture.session.setCharacteristicNotify(fixture.serviceUuid, fixture.characteristicUuid, false)
            assertEquals(1, writes)
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_SUCCESS)
            assertEquals(2, writes)
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_SUCCESS)
            assertEquals(0, fixture.session.transportQueueSize())
        } finally {
            release.countDown()
            delivery?.join(5_000)
            unmockkObject(AndroidBuildUtils)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `authentication discards a retry rejected by GATT`() = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_BONDED
            val fixture = authenticationFixture(testScheduler)
            every { fixture.gatt.writeDescriptor(fixture.descriptor, any()) } returns BluetoothStatusCodes.ERROR_UNKNOWN
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)
            advanceUntilIdle()

            // Act
            fixture.posted.single().run()

            // Assert
            assertEquals(1, fixture.discarded.size)
            assertEquals(0, fixture.session.transportQueueSize())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun `characteristic read completion rejects a different GATT type or characteristic`() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val characteristicUuid = UUID.randomUUID()
        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns true
        every { client.containsCharacteristic(characteristicUuid) } returns true
        every { factory.getRemoteServices(any()) } returns setOf(client)
        val service = mockk<BluetoothGattService>(relaxed = true)
        val characteristic = mockk<BluetoothGattCharacteristic>(relaxed = true)
        val other = mockk<BluetoothGattCharacteristic>(relaxed = true)
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        val oldGatt = mockk<BluetoothGatt>(relaxed = true)
        every { service.uuid } returns serviceUuid
        every { service.characteristics } returns listOf(characteristic)
        every { characteristic.uuid } returns characteristicUuid
        every { characteristic.service } returns service
        every { gatt.services } returns listOf(service)
        every { gatt.readCharacteristic(characteristic) } returns true
        val sut = createSut()
        sut.gatt = gatt
        sut.readValue(serviceUuid, characteristicUuid)
        val value = byteArrayOf(1)

        // Act
        sut.handleCharacteristicWrite(gatt, characteristic, BleGattBase.ATT_SUCCESS)
        sut.handleCharacteristicRead(gatt, other, value, BleGattBase.ATT_SUCCESS)
        sut.handleCharacteristicRead(oldGatt, characteristic, value, BleGattBase.ATT_SUCCESS)
        sut.handleDescriptorRead(null, null, BleGattBase.ATT_SUCCESS)

        // Assert
        assertEquals(1, sut.transportQueueSize())
        verify(exactly = 0) { client.processServiceData(any(), any(), any(), any()) }
        sut.handleCharacteristicRead(gatt, characteristic, value, BleGattBase.ATT_SUCCESS)
        assertEquals(0, sut.transportQueueSize())
        verify(exactly = 1) { client.processServiceData(characteristicUuid, value, BleGattBase.ATT_SUCCESS, false) }
    }

    @Test
    fun address_returnsBluetoothDeviceAddress() {
        // Arrange
        val sut = createSut()

        // Act
        val result = sut.address

        // Assert
        assertEquals("00:11:22:33:44:55", result)
    }

    @Test
    fun isConnected_whenSessionOpen_returnsTrue() {
        // Arrange
        val sut = createSut()
        sut.sessionState = DeviceSessionState.SESSION_OPEN

        // Act & Assert
        assertTrue(sut.isConnected())
    }

    @Test
    fun isConnected_whenSessionClosed_returnsFalse() {
        // Arrange
        val sut = createSut()
        sut.sessionState = DeviceSessionState.SESSION_CLOSED

        // Act & Assert
        assertFalse(sut.isConnected())
    }

    @Test
    fun isConnected_whenSessionOpening_returnsFalse() {
        // Arrange
        val sut = createSut()
        sut.sessionState = DeviceSessionState.SESSION_OPENING

        // Act & Assert
        assertFalse(sut.isConnected())
    }

    @Test
    fun securityRecovery_isExhaustedAfterTwoAttemptsAndResetsOnConnection() {
        val sut = createSut()

        assertFalse(sut.recordSecurityRecoveryAttempt())
        assertTrue(sut.recordSecurityRecoveryAttempt())
        assertTrue(sut.securityRecoveryExhausted)

        sut.markBondedAtConnection(true)

        assertEquals(0, sut.securityRecoveryAttempts)
        assertFalse(sut.securityRecoveryExhausted)
    }

    @Test
    fun intentionalDisconnect_isMarkedAsConnectionLost() {
        val sut = createSut()

        sut.markIntentionalDisconnect()

        assertTrue(sut.isIntentionalDisconnect)
        assertEquals(BleDeviceSession.DisconnectReason.CONNECTION_LOST, sut.disconnectReason)
        assertEquals(null, sut.disconnectStatus)
    }

    @Test
    fun expectedDeviceCommandDisconnect_keepsFirstValidCommandAndExpires() {
        val sut = createSut()

        sut.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.RESTART)
        sut.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.FACTORY_RESET)

        assertEquals(BleDeviceSession.DeviceCommand.RESTART, sut.pendingDeviceCommand)
        assertTrue(sut.isExpectedDeviceCommandDisconnectStillValid())

        sut.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.HIBERNATE, validForMs = -1)

        assertEquals(BleDeviceSession.DeviceCommand.RESTART, sut.pendingDeviceCommand)
    }

    @Test
    fun expectedDeviceCommandDisconnect_afterDeadlineIsNoLongerValidAndCanBeReplaced() {
        val sut = createSut()

        sut.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.RESTART, validForMs = -1)

        assertFalse(sut.isExpectedDeviceCommandDisconnectStillValid())

        sut.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.HIBERNATE)

        assertEquals(BleDeviceSession.DeviceCommand.HIBERNATE, sut.pendingDeviceCommand)
        assertTrue(sut.isExpectedDeviceCommandDisconnectStillValid())
    }

    @Test
    fun clearDisconnectReason_clearsExpectedDeviceCommandDisconnect() {
        val sut = createSut()
        sut.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.TURN_OFF)

        sut.clearDisconnectReason()

        assertEquals(BleDeviceSession.DisconnectReason.NONE, sut.disconnectReason)
        assertEquals(0L, sut.deviceCommandDisconnectDeadlineMs)
        assertEquals(null, sut.pendingDeviceCommand)
    }

    @Test
    fun bondRecordedAfterGattConnection_isRememberedForLaterBondRemoval() {
        val sut = createSut()

        sut.markBondedAtConnection(false)
        sut.markBondedAtConnection(true)

        assertTrue(sut.wasBondedAtConnection)
        assertTrue(sut.hasEstablishedBond)
    }

    @Test
    fun transportQueueSize_whenNoOperations_returnsZero() {
        // Arrange
        val sut = createSut()

        // Act & Assert
        assertEquals(0, sut.transportQueueSize())
    }

    @Test
    fun resetGatt_whenGattIsNull_doesNothing() {
        // Arrange
        val sut = createSut()
        sut.gatt = null

        // Act & Assert - should not throw
        sut.resetGatt()
        assertEquals(null, sut.gatt)
    }

    @Test
    fun resetGatt_whenGattIsNotNull_closesAndNullsGatt() {
        // Arrange
        val sut = createSut()
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        sut.gatt = gatt

        // Act
        sut.resetGatt()

        // Assert
        verify(exactly = 1) { gatt.close() }
        assertEquals(null, sut.gatt)
    }

    @Test
    fun reset_callsResetGatt() {
        // Arrange
        val sut = createSut()
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        sut.gatt = gatt

        // Act
        sut.reset()

        // Assert
        verify(exactly = 1) { gatt.close() }
        assertEquals(null, sut.gatt)
    }

    @Test
    fun handleMtuChanged_whenStatusSuccess_setsMtuOnAllClients() {
        // Arrange
        val client1 = mockk<BleGattBase>(relaxed = true)
        val client2 = mockk<BleGattBase>(relaxed = true)
        every { factory.getRemoteServices(any()) } returns setOf(client1, client2)
        val sut = createSut()

        // Act
        sut.handleMtuChanged(512, BleGattBase.ATT_SUCCESS)

        // Assert
        verify(exactly = 1) { client1.setMtuSize(512) }
        verify(exactly = 1) { client2.setMtuSize(512) }
    }

    @Test
    fun handleMtuChanged_whenStatusFailure_doesNotSetMtuOnClients() {
        // Arrange
        val client = mockk<BleGattBase>(relaxed = true)
        every { factory.getRemoteServices(any()) } returns setOf(client)
        val sut = createSut()

        // Act
        sut.handleMtuChanged(512, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)

        // Assert
        verify(exactly = 0) { client.setMtuSize(any()) }
    }

    @Test
    fun handleDescriptorRead_doesNotThrow() {
        // Arrange
        val sut = createSut()
        val descriptor = mockk<BluetoothGattDescriptor>(relaxed = true)

        // Act & Assert - only calls processNextAttributeOperation, no queue so it's a no-op
        sut.handleDescriptorRead(descriptor, byteArrayOf(0x01), BleGattBase.ATT_SUCCESS)
    }

    @Test
    fun handleDescriptorRead_withNullDescriptorAndValue_doesNotThrow() {
        // Arrange
        val sut = createSut()

        // Act & Assert
        sut.handleDescriptorRead(null, null, BleGattBase.ATT_SUCCESS)
    }

    @Test
    fun handleCharacteristicValueUpdated_whenClientFound_processesServiceData() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val characteristicUuid = UUID.randomUUID()
        val value = byteArrayOf(0x01, 0x02)

        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns true
        every { client.containsCharacteristic(characteristicUuid) } returns true
        every { factory.getRemoteServices(any()) } returns setOf(client)

        val sut = createSut()
        val service = mockk<BluetoothGattService>()
        val characteristic = mockk<BluetoothGattCharacteristic>()
        every { service.uuid } returns serviceUuid
        every { characteristic.uuid } returns characteristicUuid

        // Act
        sut.handleCharacteristicValueUpdated(service, characteristic, value)

        // Assert
        verify(exactly = 1) {
            client.processServiceData(characteristicUuid, value, BleGattBase.ATT_SUCCESS, true)
        }
    }

    @Test
    fun handleCharacteristicValueUpdated_whenClientNotFound_doesNotProcessServiceData() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val characteristicUuid = UUID.randomUUID()

        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns false
        every { factory.getRemoteServices(any()) } returns setOf(client)

        val sut = createSut()
        val service = mockk<BluetoothGattService>()
        val characteristic = mockk<BluetoothGattCharacteristic>()
        every { service.uuid } returns serviceUuid
        every { characteristic.uuid } returns characteristicUuid

        // Act
        sut.handleCharacteristicValueUpdated(service, characteristic, byteArrayOf())

        // Assert
        verify(exactly = 0) { client.processServiceData(any(), any(), any(), any()) }
    }

    private fun pendingCharacteristic(
        serviceUuid: UUID,
        characteristicUuid: UUID,
        write: Boolean
    ): Triple<BDDeviceSessionImpl, BluetoothGatt, BluetoothGattCharacteristic> {
        val service = mockk<BluetoothGattService>(relaxed = true)
        val characteristic = mockk<BluetoothGattCharacteristic>(relaxed = true)
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        every { service.uuid } returns serviceUuid
        every { service.characteristics } returns listOf(characteristic)
        every { characteristic.uuid } returns characteristicUuid
        every { characteristic.service } returns service
        every { characteristic.properties } returns BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        every { gatt.services } returns listOf(service)
        val sut = createSut()
        sut.gatt = gatt
        if (write) {
            mockkObject(AndroidBuildUtils)
            every { AndroidBuildUtils.getBuildVersion() } returns 33
            every { gatt.writeCharacteristic(any(), any(), any()) } returns BluetoothStatusCodes.SUCCESS
            sut.transmitMessage(serviceUuid, characteristicUuid, byteArrayOf(1), false)
        } else {
            every { gatt.readCharacteristic(characteristic) } returns true
            sut.readValue(serviceUuid, characteristicUuid)
        }
        return Triple(sut, gatt, characteristic)
    }

    @Test
    fun handleCharacteristicWrite_whenStatusSuccessAndClientFound_processesServiceDataWritten() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val characteristicUuid = UUID.randomUUID()

        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns true
        every { client.containsCharacteristic(characteristicUuid) } returns true
        every { factory.getRemoteServices(any()) } returns setOf(client)

        val (sut, gatt, characteristic) = pendingCharacteristic(serviceUuid, characteristicUuid, true)
        try {
            // Act
            sut.handleCharacteristicWrite(gatt, characteristic, BleGattBase.ATT_SUCCESS)

            // Assert
            verify(exactly = 1) { client.processServiceDataWritten(characteristicUuid, BleGattBase.ATT_SUCCESS) }
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun handleCharacteristicWrite_whenClientNotFound_doesNotProcessServiceData() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val characteristicUuid = UUID.randomUUID()

        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns false
        every { factory.getRemoteServices(any()) } returns setOf(client)

        val (sut, gatt, characteristic) = pendingCharacteristic(serviceUuid, characteristicUuid, true)
        try {
            // Act
            sut.handleCharacteristicWrite(gatt, characteristic, BleGattBase.ATT_SUCCESS)

            // Assert
            verify(exactly = 0) { client.processServiceDataWritten(any(), any()) }
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun handleCharacteristicRead_whenStatusSuccessAndClientFound_processesServiceData() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val characteristicUuid = UUID.randomUUID()
        val value = byteArrayOf(0x01, 0x02)

        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns true
        every { client.containsCharacteristic(characteristicUuid) } returns true
        every { factory.getRemoteServices(any()) } returns setOf(client)

        val (sut, gatt, characteristic) = pendingCharacteristic(serviceUuid, characteristicUuid, false)

        // Act
        sut.handleCharacteristicRead(gatt, characteristic, value, BleGattBase.ATT_SUCCESS)

        // Assert
        verify(exactly = 1) {
            client.processServiceData(characteristicUuid, value, BleGattBase.ATT_SUCCESS, false)
        }
    }

    @Test
    fun handleCharacteristicRead_whenClientNotFound_doesNotProcessServiceData() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val characteristicUuid = UUID.randomUUID()

        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns false
        every { factory.getRemoteServices(any()) } returns setOf(client)

        val (sut, gatt, characteristic) = pendingCharacteristic(serviceUuid, characteristicUuid, false)

        // Act
        sut.handleCharacteristicRead(gatt, characteristic, byteArrayOf(), BleGattBase.ATT_SUCCESS)

        // Assert
        verify(exactly = 0) { client.processServiceData(any(), any(), any(), any()) }
    }

    @Test
    fun `handleDescriptorWrite ignores a success without a pending operation`() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val characteristicUuid = UUID.randomUUID()

        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns true
        every { client.containsCharacteristic(characteristicUuid) } returns true
        every { factory.getRemoteServices(any()) } returns setOf(client)

        val sut = createSut()
        val service = mockk<BluetoothGattService>()
        val characteristic = mockk<BluetoothGattCharacteristic>()
        val descriptor = mockk<BluetoothGattDescriptor>()
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        every { service.uuid } returns serviceUuid
        every { characteristic.uuid } returns characteristicUuid
        every { descriptor.characteristic } returns characteristic
        sut.gatt = gatt

        // Act
        sut.handleDescriptorWrite(gatt, descriptor, BleGattBase.ATT_SUCCESS)

        // Assert
        verify(exactly = 0) { client.descriptorWritten(any(), any(), any()) }
    }

    @Test
    fun `handleDescriptorWrite ignores a disable without a pending operation`() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val characteristicUuid = UUID.randomUUID()

        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns true
        every { client.containsCharacteristic(characteristicUuid) } returns true
        every { factory.getRemoteServices(any()) } returns setOf(client)

        val sut = createSut()
        val service = mockk<BluetoothGattService>()
        val characteristic = mockk<BluetoothGattCharacteristic>()
        val descriptor = mockk<BluetoothGattDescriptor>()
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        every { service.uuid } returns serviceUuid
        every { characteristic.uuid } returns characteristicUuid
        every { descriptor.characteristic } returns characteristic
        sut.gatt = gatt

        // Act
        sut.handleDescriptorWrite(gatt, descriptor, BleGattBase.ATT_SUCCESS)

        // Assert
        verify(exactly = 0) { client.descriptorWritten(any(), any(), any()) }
    }

    @Test
    fun `descriptor callbacks use queued state instead of stale descriptor value`() {
        mockkObject(AndroidBuildUtils)
        try {
            every { AndroidBuildUtils.getBuildVersion() } returns 33
            every { AndroidBuildUtils.getBrand() } returns "Samsung"
            val serviceUuid = UUID.randomUUID()
            val characteristicUuid = UUID.randomUUID()
            val client = mockk<BleGattBase>(relaxed = true)
            every { client.serviceBelongsToClient(serviceUuid) } returns true
            every { client.containsCharacteristic(characteristicUuid) } returns true
            every { factory.getRemoteServices(any()) } returns setOf(client)
            val characteristic = mockk<BluetoothGattCharacteristic>(relaxed = true)
            val service = mockk<BluetoothGattService>(relaxed = true)
            val descriptor = mockk<BluetoothGattDescriptor>(relaxed = true)
            val gatt = mockk<BluetoothGatt>(relaxed = true)
            every { service.uuid } returns serviceUuid
            every { service.characteristics } returns listOf(characteristic)
            every { characteristic.uuid } returns characteristicUuid
            every { characteristic.service } returns service
            every { characteristic.properties } returns BluetoothGattCharacteristic.PROPERTY_NOTIFY
            every { characteristic.getDescriptor(any()) } returns descriptor
            every { descriptor.characteristic } returns characteristic
            every { descriptor.value } returns byteArrayOf(1, 0)
            every { gatt.services } returns listOf(service)
            val sut = createSut()
            sut.gatt = gatt

            sut.setCharacteristicNotify(serviceUuid, characteristicUuid, true)
            sut.setCharacteristicNotify(serviceUuid, characteristicUuid, false)
            sut.setCharacteristicNotify(serviceUuid, characteristicUuid, true)
            assertEquals(3, sut.transportQueueSize())

            sut.handleDescriptorWrite(gatt, descriptor, BleGattBase.ATT_SUCCESS)
            sut.handleDescriptorWrite(gatt, descriptor, BleGattBase.ATT_SUCCESS)
            sut.handleDescriptorWrite(gatt, descriptor, BleGattBase.ATT_SUCCESS)
            sut.setCharacteristicNotify(serviceUuid, characteristicUuid, false)
            sut.handleDescriptorWrite(gatt, descriptor, 133)

            io.mockk.verifyOrder {
                client.descriptorWritten(characteristicUuid, true, BleGattBase.ATT_SUCCESS)
                client.descriptorWritten(characteristicUuid, false, BleGattBase.ATT_SUCCESS)
                client.descriptorWritten(characteristicUuid, true, BleGattBase.ATT_SUCCESS)
                client.descriptorWritten(characteristicUuid, false, 133)
            }
            io.mockk.verifyOrder {
                gatt.setCharacteristicNotification(characteristic, true)
                gatt.setCharacteristicNotification(characteristic, false)
                gatt.setCharacteristicNotification(characteristic, true)
                gatt.setCharacteristicNotification(characteristic, false)
            }
            assertEquals(0, sut.transportQueueSize())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun `handleDescriptorWrite ignores a failure without a pending operation`() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val characteristicUuid = UUID.randomUUID()
        val errorStatus = 0x02 // non-success status that doesn't trigger special auth handling

        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns true
        every { client.containsCharacteristic(characteristicUuid) } returns true
        every { factory.getRemoteServices(any()) } returns setOf(client)

        val sut = createSut()
        val service = mockk<BluetoothGattService>()
        val characteristic = mockk<BluetoothGattCharacteristic>()
        val descriptor = mockk<BluetoothGattDescriptor>()
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        every { service.uuid } returns serviceUuid
        every { characteristic.uuid } returns characteristicUuid
        every { descriptor.characteristic } returns characteristic
        sut.gatt = gatt

        // Act
        sut.handleDescriptorWrite(gatt, descriptor, errorStatus)

        // Assert
        verify(exactly = 0) { client.descriptorWritten(any(), any(), any()) }
    }

    @Test
    fun handleDisconnection_resetsAllClientsAndClearsObservers() {
        // Arrange
        val client = mockk<BleGattBase>(relaxed = true)
        every { factory.getRemoteServices(any()) } returns setOf(client)
        val sut = createSut()

        // Act
        sut.handleDisconnection()

        // Assert
        verify(exactly = 1) { client.reset() }
    }

    @Test
    fun handleDisconnection_disposesServiceDiscovery_whenNotNull() {
        // Arrange
        val sut = createSut()
        val discovery = mockk<Job>()
        every { discovery.cancel() } returns Unit
        sut.serviceDiscovery = discovery

        // Act
        sut.handleDisconnection()

        // Assert
        verify(exactly = 1) { discovery.cancel() }
        assertEquals(null, sut.serviceDiscovery)
    }

    @Test
    fun handleDisconnection_whenServiceDiscoveryIsNull_doesNotThrow() {
        // Arrange
        val sut = createSut()
        sut.serviceDiscovery = null

        // Act & Assert
        sut.handleDisconnection()
    }

    @Test
    fun processNextAttributeOperation_whenQueueIsEmpty_doesNothing() {
        // Arrange
        val sut = createSut()

        // Act & Assert - empty queue is a no-op
        sut.processNextAttributeOperation(false)
        assertEquals(0, sut.transportQueueSize())
    }

    @Test
    fun isAuthenticationNeeded_whenClientRequiresEncryptionAndGattHasService_returnsTrue() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns true
        every { client.isEncryptionRequired } returns true
        every { factory.getRemoteServices(any()) } returns setOf(client)

        val sut = createSut()
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        val service = mockk<BluetoothGattService>()
        every { service.uuid } returns serviceUuid
        every { gatt.services } returns listOf(service)
        sut.gatt = gatt

        // Act & Assert
        assertTrue(sut.isAuthenticationNeeded)
    }

    @Test
    fun isAuthenticationNeeded_whenNoClientRequiresEncryption_returnsFalse() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns true
        every { client.isEncryptionRequired } returns false
        every { factory.getRemoteServices(any()) } returns setOf(client)

        val sut = createSut()
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        val service = mockk<BluetoothGattService>()
        every { service.uuid } returns serviceUuid
        every { gatt.services } returns listOf(service)
        sut.gatt = gatt

        // Act & Assert
        assertFalse(sut.isAuthenticationNeeded)
    }

    @Test
    fun isAuthenticationNeeded_whenGattIsNull_returnsFalse() {
        // Arrange
        val sut = createSut()
        sut.gatt = null

        // Act & Assert
        assertFalse(sut.isAuthenticationNeeded)
    }

    private val writeServiceUuid = UUID.randomUUID()
    private val writeCharacteristicUuid = UUID.randomUUID()

    private fun sessionWithWritableCharacteristic(sdk: Int, gatt: BluetoothGatt): BDDeviceSessionImpl {
        mockkObject(AndroidBuildUtils)
        every { AndroidBuildUtils.getBuildVersion() } returns sdk
        val characteristic = mockk<BluetoothGattCharacteristic>(relaxed = true)
        every { characteristic.uuid } returns writeCharacteristicUuid
        every { characteristic.properties } returns BluetoothGattCharacteristic.PROPERTY_WRITE
        val service = mockk<BluetoothGattService>()
        every { service.uuid } returns writeServiceUuid
        every { service.characteristics } returns listOf(characteristic)
        every { characteristic.service } returns service
        every { gatt.services } returns listOf(service)
        val sut = createSut()
        sut.gatt = gatt
        return sut
    }

    @Test
    fun transmitMessage_marksWriteInFlight_whenWriteAcceptedOnTiramisu() {
        try {
            // Arrange
            val gatt = mockk<BluetoothGatt>(relaxed = true)
            val sut = sessionWithWritableCharacteristic(Build.VERSION_CODES.TIRAMISU, gatt)
            every { gatt.writeCharacteristic(any(), any(), any()) } returns BluetoothStatusCodes.SUCCESS

            // Act
            sut.transmitMessage(writeServiceUuid, writeCharacteristicUuid, byteArrayOf(1), true)

            // Assert
            assertTrue(sut.isCharacteristicWriteInFlight())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun transmitMessage_doesNotMarkWriteInFlight_whenWriteRejectedOnTiramisu() {
        try {
            // Arrange
            val gatt = mockk<BluetoothGatt>(relaxed = true)
            val sut = sessionWithWritableCharacteristic(Build.VERSION_CODES.TIRAMISU, gatt)
            every { gatt.writeCharacteristic(any(), any(), any()) } returns BluetoothStatusCodes.ERROR_UNKNOWN

            // Act
            sut.transmitMessage(writeServiceUuid, writeCharacteristicUuid, byteArrayOf(1), true)

            // Assert
            assertFalse(sut.isCharacteristicWriteInFlight())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun `transmitMessage clears in-flight state when GATT throws`() {
        try {
            // Arrange
            val gatt = mockk<BluetoothGatt>(relaxed = true)
            val sut = sessionWithWritableCharacteristic(Build.VERSION_CODES.TIRAMISU, gatt)
            every { gatt.writeCharacteristic(any(), any(), any()) } throws SecurityException("permission revoked")

            // Act
            sut.transmitMessage(writeServiceUuid, writeCharacteristicUuid, byteArrayOf(1), true)

            // Assert
            assertFalse(sut.isCharacteristicWriteInFlight())
            assertEquals(0, sut.transportQueueSize())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun transmitMessage_marksWriteInFlight_whenWriteIssuedBeforeTiramisu() {
        try {
            // Arrange
            val gatt = mockk<BluetoothGatt>(relaxed = true)
            val sut = sessionWithWritableCharacteristic(Build.VERSION_CODES.S, gatt)
            every { gatt.writeCharacteristic(any<BluetoothGattCharacteristic>()) } returns true

            // Act
            sut.transmitMessage(writeServiceUuid, writeCharacteristicUuid, byteArrayOf(1), true)

            // Assert
            assertTrue(sut.isCharacteristicWriteInFlight())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun transmitMessage_doesNotMarkWriteInFlight_whenWriteNotIssuedBeforeTiramisu() {
        try {
            // Arrange
            val gatt = mockk<BluetoothGatt>(relaxed = true)
            val sut = sessionWithWritableCharacteristic(Build.VERSION_CODES.S, gatt)
            every { gatt.writeCharacteristic(any<BluetoothGattCharacteristic>()) } returns false

            // Act
            sut.transmitMessage(writeServiceUuid, writeCharacteristicUuid, byteArrayOf(1), true)

            // Assert
            assertFalse(sut.isCharacteristicWriteInFlight())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    private fun issuePendingWrite(gatt: BluetoothGatt): BDDeviceSessionImpl {
        val sut = sessionWithWritableCharacteristic(Build.VERSION_CODES.S, gatt)
        every { gatt.writeCharacteristic(any<BluetoothGattCharacteristic>()) } returns true
        sut.transmitMessage(writeServiceUuid, writeCharacteristicUuid, byteArrayOf(1), true)
        assertTrue(sut.isCharacteristicWriteInFlight())
        return sut
    }

    @Test
    fun handleCharacteristicWrite_clearsWriteInFlight_whenStatusSuccess() {
        try {
            // Arrange
            val gatt = mockk<BluetoothGatt>(relaxed = true)
            val sut = issuePendingWrite(gatt)
            val characteristic = gatt.services.single().characteristics.single()

            // Act
            sut.handleCharacteristicWrite(gatt, characteristic, BleGattBase.ATT_SUCCESS)

            // Assert
            assertFalse(sut.isCharacteristicWriteInFlight())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun handleCharacteristicWrite_clearsWriteInFlight_whenInsufficientAuthentication() {
        try {
            // Arrange
            val gatt = mockk<BluetoothGatt>(relaxed = true)
            val sut = issuePendingWrite(gatt)
            val characteristic = gatt.services.single().characteristics.single()

            // Act
            sut.handleCharacteristicWrite(gatt, characteristic, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)

            // Assert
            assertFalse(sut.isCharacteristicWriteInFlight())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun handleDisconnection_clearsWriteInFlight_whenWriteIsPending() {
        try {
            // Arrange
            val sut = issuePendingWrite(mockk(relaxed = true))

            // Act
            sut.handleDisconnection()

            // Assert
            assertFalse(sut.isCharacteristicWriteInFlight())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun `authenticate fails with BleDisconnected without an active GATT`() = runTest {
        // Arrange
        val sut = createSut()

        // Act
        val error = runCatching { sut.authenticate() }.exceptionOrNull()

        // Assert
        assertTrue(error is BleDisconnected)
    }

    @Test
    fun `authenticate completes without bonding when the device is bonded`() = runTest {
        // Arrange
        every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_BONDED
        val sut = createSut()
        sut.gatt = mockk(relaxed = true)
        sut.sessionState = DeviceSessionState.SESSION_OPEN

        // Act
        sut.authenticate()

        // Assert
        verify(exactly = 0) { bluetoothDevice.createBond() }
        verify(exactly = 1) { bondingManager.removeObserver(any()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `authentication retries enable when bonding started by the device completes`() = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_BONDING
            val observer = slot<BDBondingListener.BondingObserver>()
            every { bondingManager.addObserver(capture(observer)) } returns Unit
            val fixture = authenticationFixture(testScheduler)
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)
            advanceUntilIdle()

            // Act
            observer.captured.bonding()
            advanceUntilIdle()
            val postedWhileBonding = fixture.posted.size
            observer.captured.bonded()
            advanceUntilIdle()
            fixture.posted.single().run()

            // Assert
            assertEquals(0, postedWhileBonding)
            verify(exactly = 0) { bluetoothDevice.createBond() }
            assertTrue(fixture.session.hasEstablishedBond)
            verify(exactly = 2) { fixture.gatt.writeDescriptor(fixture.descriptor, any()) }
            assertEquals(0, fixture.discarded.size)
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun `authentication disconnects when bonding fails`() =
        assertAuthenticationFailureDisconnects(BluetoothDevice.BOND_NONE, createBondStarted = true, bondingFails = true)

    @Test
    fun `authentication disconnects when bonding cannot start`() =
        assertAuthenticationFailureDisconnects(BluetoothDevice.BOND_NONE, createBondStarted = false, bondingFails = false)

    @Test
    fun `authentication disconnects for an unknown bond state`() =
        assertAuthenticationFailureDisconnects(UNKNOWN_BOND_STATE, createBondStarted = false, bondingFails = false)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun assertAuthenticationFailureDisconnects(
        bondState: Int,
        createBondStarted: Boolean,
        bondingFails: Boolean
    ) = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            val client = mockk<BleGattBase>(relaxed = true)
            every { factory.getRemoteServices(any()) } returns setOf(client)
            every { bluetoothDevice.bondState } returns bondState
            every { bluetoothDevice.createBond() } returns createBondStarted
            val observer = slot<BDBondingListener.BondingObserver>()
            every { bondingManager.addObserver(capture(observer)) } returns Unit
            val fixture = authenticationFixture(testScheduler)
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)
            advanceUntilIdle()

            // Act
            if (bondingFails) {
                observer.captured.bondNone()
                advanceUntilIdle()
            }
            fixture.posted.single().run()

            // Assert
            verify(exactly = 1) { fixture.gatt.disconnect() }
            assertEquals(BleDeviceSession.DisconnectReason.PAIRING_NEGOTIATION_FAILED, fixture.session.disconnectReason)
            verify(exactly = 1) { client.authenticationFailed(any()) }
            verify(exactly = 0) { client.authenticationCompleted() }
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `authentication skips bonding when enable is cancelled before bonding starts`() = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_NONE
            val fixture = authenticationFixture(testScheduler)
            // Holds the cancellation handler, so authentication itself observes the cancelled enable.
            BDDeviceSessionImpl::class.java.getDeclaredField("clientEventScope").apply {
                isAccessible = true
                set(fixture.session, CoroutineScope(StandardTestDispatcher(TestCoroutineScheduler())))
            }
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)

            // Act
            fixture.job.cancel()
            advanceUntilIdle()
            fixture.posted.single().run()

            // Assert
            verify(exactly = 0) { bluetoothDevice.createBond() }
            assertEquals(1, fixture.discarded.size)
            assertEquals(0, fixture.session.transportQueueSize())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `security error disconnects when pairing information was removed`() = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_NONE
            val fixture = authenticationFixture(testScheduler)
            fixture.session.markBondedAtConnection(true)

            // Act
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_INSUFFICIENT_AUTHENTICATION)
            advanceUntilIdle()

            // Assert
            verify(exactly = 1) { fixture.gatt.disconnect() }
            assertEquals(BleDeviceSession.DisconnectReason.PAIRING_INFORMATION_REMOVED, fixture.session.disconnectReason)
            verify(exactly = 0) { bluetoothDevice.createBond() }
            assertTrue(fixture.posted.isEmpty())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `security error disconnects when recovery attempts are exhausted`() = runTest {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { bluetoothDevice.bondState } returns BluetoothDevice.BOND_BONDED
            val fixture = authenticationFixture(testScheduler)
            fixture.session.recordSecurityRecoveryAttempt()

            // Act
            fixture.session.handleDescriptorWrite(fixture.gatt, fixture.descriptor, BleGattBase.ATT_INSUFFICIENT_ENCRYPTION)
            advanceUntilIdle()

            // Assert
            verify(exactly = 1) { fixture.gatt.disconnect() }
            assertEquals(BleDeviceSession.DisconnectReason.PAIRING_NEGOTIATION_FAILED, fixture.session.disconnectReason)
            assertTrue(fixture.posted.isEmpty())
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun `handleServicesDiscovered rejects a replaced GATT`() {
        // Arrange
        val sut = createSut()
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        sut.gatt = gatt

        // Act
        val handled = sut.handleServicesDiscovered(mockk(relaxed = true))

        // Assert
        assertFalse(handled)
        verify(exactly = 0) { gatt.services }
    }

    @Test
    fun handleCharacteristicWrite_deliversWriteResponse_whenWriteHasResponse() {
        try {
            // Arrange
            val client = mockk<BleGattBase>(relaxed = true)
            every { client.serviceBelongsToClient(writeServiceUuid) } returns true
            every { client.containsCharacteristic(writeCharacteristicUuid) } returns true
            every { factory.getRemoteServices(any()) } returns setOf(client)
            val gatt = mockk<BluetoothGatt>(relaxed = true)
            val sut = issuePendingWrite(gatt)
            val characteristic = gatt.services.single().characteristics.single()

            // Act
            sut.handleCharacteristicWrite(gatt, characteristic, BleGattBase.ATT_SUCCESS)

            // Assert
            verify(exactly = 1) { client.processServiceDataWrittenWithResponse(writeCharacteristicUuid, BleGattBase.ATT_SUCCESS) }
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun `failed client event does not stop later client events`() {
        // Arrange
        val sut = createSut()
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        sut.gatt = gatt
        var delivered = false

        // Act
        sut.dispatchGattEvent(gatt) { throw IllegalStateException("client failed") }
        sut.dispatchGattEvent(gatt) { delivered = true }

        // Assert
        assertTrue(delivered)
    }

    @Test
    fun `descriptor write rejected before Android 13 leaves later callbacks unmatched`() {
        // Arrange
        mockkObject(AndroidBuildUtils)
        try {
            every { AndroidBuildUtils.getBuildVersion() } returns Build.VERSION_CODES.S
            val serviceUuid = UUID.randomUUID()
            val characteristicUuid = UUID.randomUUID()
            val client = mockk<BleGattBase>(relaxed = true)
            every { client.serviceBelongsToClient(serviceUuid) } returns true
            every { client.containsCharacteristic(characteristicUuid) } returns true
            every { factory.getRemoteServices(any()) } returns setOf(client)
            val characteristic = mockk<BluetoothGattCharacteristic>(relaxed = true)
            val service = mockk<BluetoothGattService>(relaxed = true)
            val descriptor = mockk<BluetoothGattDescriptor>(relaxed = true)
            val gatt = mockk<BluetoothGatt>(relaxed = true)
            every { service.uuid } returns serviceUuid
            every { service.characteristics } returns listOf(characteristic)
            every { characteristic.uuid } returns characteristicUuid
            every { characteristic.service } returns service
            every { characteristic.properties } returns BluetoothGattCharacteristic.PROPERTY_NOTIFY
            every { characteristic.getDescriptor(any()) } returns descriptor
            every { descriptor.characteristic } returns characteristic
            every { gatt.services } returns listOf(service)
            @Suppress("DEPRECATION")
            every { gatt.writeDescriptor(descriptor) } returns false
            val sut = createSut()
            sut.gatt = gatt
            sut.setCharacteristicNotify(serviceUuid, characteristicUuid, true)

            // Act
            sut.handleDescriptorWrite(gatt, descriptor, BleGattBase.ATT_SUCCESS)

            // Assert
            @Suppress("DEPRECATION")
            verify(exactly = 1) { gatt.writeDescriptor(descriptor) }
            assertEquals(1, sut.transportQueueSize())
            verify(exactly = 0) { client.descriptorWritten(any(), any(), any()) }
        } finally {
            unmockkObject(AndroidBuildUtils)
        }
    }

    @Test
    fun handleServicesDiscovered_marksServiceDiscovered_afterCharacteristicsRegistered() {
        // Arrange
        val serviceUuid = UUID.randomUUID()
        val characteristicUuid = UUID.randomUUID()
        val client = mockk<BleGattBase>(relaxed = true)
        every { client.serviceBelongsToClient(serviceUuid) } returns true
        every { factory.getRemoteServices(any()) } returns setOf(client)
        val characteristic = mockk<BluetoothGattCharacteristic>(relaxed = true)
        every { characteristic.uuid } returns characteristicUuid
        every { characteristic.properties } returns 0
        val service = mockk<BluetoothGattService>(relaxed = true)
        every { service.uuid } returns serviceUuid
        every { service.characteristics } returns listOf(characteristic)
        every { service.includedServices } returns emptyList()
        val gatt = mockk<BluetoothGatt>(relaxed = true)
        every { gatt.services } returns listOf(service)
        val sut = createSut()
        sut.gatt = gatt

        // Act
        sut.handleServicesDiscovered(gatt)

        // Assert
        verifyOrder {
            client.processCharacteristicDiscovered(characteristicUuid, 0)
            client.setServiceDiscovered(true)
        }
    }

    private companion object {
        const val UNKNOWN_BOND_STATE = -1
    }
}
