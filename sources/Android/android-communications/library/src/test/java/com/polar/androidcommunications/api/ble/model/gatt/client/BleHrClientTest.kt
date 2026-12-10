package com.polar.androidcommunications.api.ble.model.gatt.client

import com.polar.androidcommunications.api.ble.model.gatt.BleConnectionScopedGattTx
import com.polar.androidcommunications.api.ble.exceptions.BleAttributeError
import com.polar.androidcommunications.api.ble.exceptions.BleDisconnected
import com.polar.androidcommunications.api.ble.model.gatt.client.BleHrClient.Companion.HR_MEASUREMENT
import com.polar.androidcommunications.api.ble.model.gatt.client.BleHrClient.Companion.HR_SERVICE
import io.mockk.MockKAnnotations
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.*

class BleHrClientTest {

    @MockK
    private lateinit var txInterface: BleConnectionScopedGattTx

    private lateinit var bleHrClient: BleHrClient

    @Before
    fun setUp() {
        MockKAnnotations.init(this)
        bleHrClient = BleHrClient(txInterface)
        every { txInterface.isConnected() } returns true
        every { txInterface.setCharacteristicNotify(any(), any(), any()) } returns Unit
        every { txInterface.connectionToken() } returns 1L
        every { txInterface.setCharacteristicNotify(any(), any(), any(), any(), any(), any()) } answers {
            txInterface.setCharacteristicNotify(firstArg(), secondArg(), thirdArg())
        }
    }

    @Test
    fun `observeHrNotificationsOnDemand keeps notifications on until last observer ends`() = hrTest {
        // Arrange
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, any()) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, thirdArg(), 0)
        }

        val firstReceived = CompletableDeferred<Unit>()
        val secondReceived = CompletableDeferred<Unit>()

        // Act
        val first = launch {
            bleHrClient.observeHrNotificationsOnDemand().collect { firstReceived.complete(Unit) }
        }
        sendUntilReceived(firstReceived)
        val second = launch {
            bleHrClient.observeHrNotificationsOnDemand().collect { secondReceived.complete(Unit) }
        }
        sendUntilReceived(secondReceived)
        bleHrClient.disableHrNotificationsIfIdle()
        first.cancelAndJoin()

        // Assert
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) }
        verify(exactly = 0) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }

        second.cancelAndJoin()
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `stopHrNotificationsOnDemand rejects a stop queued before reconnect`() = hrTest {
        // Arrange
        var token = 1L
        every { txInterface.connectionToken() } answers { token }
        val enableRequested = CompletableDeferred<Unit>()
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) } answers {
            enableRequested.complete(Unit)
        }
        val observer = launch {
            runCatching { bleHrClient.observeHrNotificationsOnDemand().collect {} }
        }
        withTimeout(5_000) { enableRequested.await() }
        val stop = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { bleHrClient.stopHrNotificationsOnDemand() }
        }

        // Act
        token = 2L
        bleHrClient.reset()

        // Assert
        assertTrue(withTimeout(5_000) { stop.await() }.exceptionOrNull() is BleDisconnected)
        withTimeout(5_000) { observer.join() }
        verify(exactly = 0) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `stopHrNotificationsOnDemand ends all observers and permits restart`() = hrTest {
        // Arrange
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, any()) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, thirdArg(), 0)
        }
        val received = CompletableDeferred<Unit>()
        val observer = launch {
            bleHrClient.observeHrNotificationsOnDemand().collect { received.complete(Unit) }
        }
        sendUntilReceived(received)
        val secondReceived = CompletableDeferred<Unit>()
        val secondObserver = launch {
            bleHrClient.observeHrNotificationsOnDemand().collect { secondReceived.complete(Unit) }
        }
        sendUntilReceived(secondReceived)

        // Act
        bleHrClient.stopHrNotificationsOnDemand()
        withTimeout(5_000) { observer.join() }
        withTimeout(5_000) { secondObserver.join() }
        val restartedReceived = CompletableDeferred<Unit>()
        val restarted = launch {
            bleHrClient.observeHrNotificationsOnDemand().collect { restartedReceived.complete(Unit) }
        }
        sendUntilReceived(restartedReceived)
        restarted.cancelAndJoin()

        // Assert
        verify(exactly = 2) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) }
        verify(exactly = 2) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `disableHrNotificationsIfIdle reports descriptor failure`() = hrTest {
        // Arrange
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 5)
        }

        // Act and Assert
        assertSuspendThrows<BleAttributeError> { bleHrClient.disableHrNotificationsIfIdle() }
    }

    @Test
    fun `cancelled authentication retry releases only its own pending enable`() = hrTest {
        // Arrange
        val retries = mutableListOf<() -> Unit>()
        var failEnable = true
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true, any(), any(), any()) } answers {
            retries.add(arg(5))
            bleHrClient.descriptorWritten(HR_MEASUREMENT, !failEnable, if (failEnable) 5 else 0)
        }
        assertSuspendThrows<BleAttributeError> { bleHrClient.observeHrNotificationsOnDemand().collect {} }
        bleHrClient.reset()
        assertSuspendThrows<BleAttributeError> { bleHrClient.observeHrNotificationsOnDemand().collect {} }

        // Act
        retries[0]()
        assertSuspendThrows<BleAttributeError> { bleHrClient.observeHrNotificationsOnDemand().collect {} }
        retries[1]()
        failEnable = false
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, any()) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, thirdArg(), 0)
        }
        val received = CompletableDeferred<Unit>()
        val observer = launch {
            bleHrClient.observeHrNotificationsOnDemand().collect { received.complete(Unit) }
        }
        sendUntilReceived(received)
        observer.cancelAndJoin()

        // Assert
        assertEquals(3, retries.size)
    }

    @Test
    fun `disableHrNotificationsIfIdle reports failure matching off state value`() = hrTest {
        // Arrange
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 0xff)
        }

        // Act and Assert
        assertSuspendThrows<BleAttributeError> { bleHrClient.disableHrNotificationsIfIdle() }
    }

    @Test
    fun `observeHrNotificationsOnDemand reports enable failure and disables notifications`() = hrTest {
        // Arrange
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, any()) } answers {
            val enabled = thirdArg<Boolean>()
            bleHrClient.descriptorWritten(HR_MEASUREMENT, enabled, if (enabled) 133 else 0)
        }

        // Act
        assertSuspendThrows<BleAttributeError> { bleHrClient.observeHrNotificationsOnDemand().collect {} }

        // Assert
        verify(exactly = 2) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) }
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `observeHrNotificationsOnDemand does not retry enable after cancellation`() = hrTest {
        // Arrange
        val enableRequested = CompletableDeferred<Unit>()
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, any()) } answers {
            if (thirdArg<Boolean>()) {
                enableRequested.complete(Unit)
            } else {
                bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 0)
            }
        }
        val observer = launch { bleHrClient.observeHrNotificationsOnDemand().collect {} }
        withTimeout(5_000) { enableRequested.await() }

        // Act
        observer.cancel()
        bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 133)
        withTimeout(5_000) { observer.join() }

        // Assert
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) }
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `disableHrNotificationsIfIdle retries one completed failure`() = hrTest {
        // Arrange
        var attempts = 0
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } answers {
            attempts++
            bleHrClient.descriptorWritten(HR_MEASUREMENT, false, if (attempts == 1) 133 else 0)
        }

        // Act
        bleHrClient.disableHrNotificationsIfIdle()

        // Assert
        verify(exactly = 2) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `stopHrNotificationsOnDemand retries after previous disable failed`() = hrTest {
        // Arrange
        var attempts = 0
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } answers {
            attempts++
            bleHrClient.descriptorWritten(HR_MEASUREMENT, false, if (attempts <= 2) 133 else 0)
        }
        assertSuspendThrows<BleAttributeError> { bleHrClient.disableHrNotificationsIfIdle() }

        // Act
        bleHrClient.stopHrNotificationsOnDemand()

        // Assert
        verify(exactly = 3) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `observeHrNotificationsOnDemand waits for late enable before cleanup`() = hrTest {
        // Arrange
        bleHrClient.onDemandNotificationTimeoutMs = 50
        val disabled = CompletableDeferred<Unit>()
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, any()) } answers {
            if (!thirdArg<Boolean>()) {
                bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 0)
                disabled.complete(Unit)
            }
        }

        // Act
        assertSuspendThrows<BleAttributeError> { bleHrClient.observeHrNotificationsOnDemand().collect {} }
        assertSuspendThrows<BleAttributeError> { bleHrClient.stopHrNotificationsOnDemand() }
        verify(exactly = 0) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
        bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        withTimeout(5_000) { disabled.await() }

        // Assert
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `observeHrNotificationsOnDemand waits for authentication retry before cleanup`() = hrTest {
        // Arrange
        val disabled = CompletableDeferred<Unit>()
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, any()) } answers {
            if (thirdArg<Boolean>()) {
                bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 5)
            } else {
                bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 0)
                disabled.complete(Unit)
            }
        }

        // Act
        assertSuspendThrows<BleAttributeError> { bleHrClient.observeHrNotificationsOnDemand().collect {} }
        assertSuspendThrows<BleAttributeError> { bleHrClient.stopHrNotificationsOnDemand() }
        verify(exactly = 0) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
        bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        withTimeout(5_000) { disabled.await() }

        // Assert
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) }
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `observeHrNotificationsOnDemand disables after cancellation during enable`() = hrTest {
        // Arrange
        val enableRequested = CompletableDeferred<Unit>()
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, any()) } answers {
            if (thirdArg<Boolean>()) {
                enableRequested.complete(Unit)
            } else {
                bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 0)
            }
        }
        val observer = launch { bleHrClient.observeHrNotificationsOnDemand().collect {} }
        withTimeout(5_000) { enableRequested.await() }

        // Act
        observer.cancel()
        verify(exactly = 0) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
        bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        withTimeout(5_000) { observer.cancelAndJoin() }

        // Assert
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `observeHrNotificationsOnDemand ends on disconnect and starts after reconnect`() = hrTest {
        // Arrange
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, any()) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, thirdArg(), 0)
        }
        val received = CompletableDeferred<Unit>()
        val observer = launch {
            bleHrClient.observeHrNotificationsOnDemand().collect { received.complete(Unit) }
        }
        sendUntilReceived(received)

        // Act
        bleHrClient.reset()
        withTimeout(5_000) { observer.join() }
        assertFalse(bleHrClient.isAutomatic(HR_MEASUREMENT))
        val nextReceived = CompletableDeferred<Unit>()
        val next = launch {
            bleHrClient.observeHrNotificationsOnDemand().collect { nextReceived.complete(Unit) }
        }
        sendUntilReceived(nextReceived)
        next.cancelAndJoin()

        // Assert
        verify(exactly = 2) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) }
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `descriptorWritten ignores late cleanup from a disconnected connection`() = hrTest {
        // Arrange
        bleHrClient.onDemandNotificationTimeoutMs = 50
        var enables = 0
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, any()) } answers {
            val enabled = thirdArg<Boolean>()
            if (!enabled || ++enables > 1) {
                bleHrClient.descriptorWritten(HR_MEASUREMENT, enabled, 0)
            }
        }
        assertSuspendThrows<BleAttributeError> { bleHrClient.observeHrNotificationsOnDemand().collect {} }

        // Act
        bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        bleHrClient.reset()
        runCurrent()
        verify(exactly = 0) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
        val received = CompletableDeferred<Unit>()
        val restarted = launch {
            bleHrClient.observeHrNotificationsOnDemand().collect { received.complete(Unit) }
        }
        sendUntilReceived(received)
        // Assert
        verify(exactly = 2) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) }
        verify(exactly = 0) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
        restarted.cancelAndJoin()
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `observeHrNotificationsOnDemand does not clean up an interrupted enable on a new connection`() = hrTest {
        // Arrange
        val enableRequested = CompletableDeferred<Unit>()
        var enables = 0
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, any()) } answers {
            val enabled = thirdArg<Boolean>()
            if (enabled && ++enables == 1) {
                enableRequested.complete(Unit)
            } else {
                bleHrClient.descriptorWritten(HR_MEASUREMENT, enabled, 0)
            }
        }
        val disconnected = CompletableDeferred<Unit>()
        val old = launch {
            try {
                bleHrClient.observeHrNotificationsOnDemand().collect {}
            } catch (error: BleDisconnected) {
                disconnected.complete(Unit)
            }
        }
        withTimeout(5_000) { enableRequested.await() }

        // Act
        bleHrClient.reset()
        withTimeout(5_000) { disconnected.await(); old.join() }

        // Assert
        verify(exactly = 0) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
        val received = CompletableDeferred<Unit>()
        val restarted = launch {
            bleHrClient.observeHrNotificationsOnDemand().collect { received.complete(Unit) }
        }
        sendUntilReceived(received)
        restarted.cancelAndJoin()
        verify(exactly = 2) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) }
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `stopHrNotificationsOnDemand orders restart after disable on reconnected session`() = hrTest {
        // Arrange
        val requests = Channel<Boolean>(Channel.UNLIMITED)
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, any()) } answers {
            check(requests.trySend(thirdArg<Boolean>()).isSuccess)
        }
        val disconnected = CompletableDeferred<Unit>()
        val old = launch {
            try {
                bleHrClient.observeHrNotificationsOnDemand().collect {}
            } catch (_: BleDisconnected) {
                disconnected.complete(Unit)
            }
        }
        assertTrue(withTimeout(5_000) { requests.receive() })
        bleHrClient.reset()
        withTimeout(5_000) { disconnected.await(); old.join() }

        // Act
        val first = launch { bleHrClient.observeHrNotificationsOnDemand().collect {} }
        assertTrue(withTimeout(5_000) { requests.receive() })
        val stop = launch(start = CoroutineStart.UNDISPATCHED) { bleHrClient.stopHrNotificationsOnDemand() }
        val received = CompletableDeferred<Unit>()
        val replacement = launch(start = CoroutineStart.UNDISPATCHED) {
            bleHrClient.observeHrNotificationsOnDemand().collect { received.complete(Unit) }
        }
        bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        assertFalse(withTimeout(5_000) { requests.receive() })
        bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 0)
        assertTrue(withTimeout(5_000) { requests.receive() })
        bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        sendUntilReceived(received)
        withTimeout(5_000) { stop.join(); first.join() }

        // Assert
        verify(exactly = 3) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) }
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
        replacement.cancel()
        assertFalse(withTimeout(5_000) { requests.receive() })
        bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 0)
        withTimeout(5_000) { replacement.join() }
    }

    @Test
    fun `observeHrNotificationsOnDemand cancels retry signal while cancelled enable is pending`() = hrTest {
        // Arrange
        val retrySignal = CompletableDeferred<Job>()
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true, any(), any(), any()) } answers {
            retrySignal.complete(arg(4))
        }
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 0)
        }
        val observer = launch { bleHrClient.observeHrNotificationsOnDemand().collect {} }
        val signal = withTimeout(5_000) { retrySignal.await() }

        // Act
        observer.cancel()
        runCurrent()

        // Assert
        assertFalse(observer.isCompleted)
        assertTrue(signal.isCancelled)
        bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        withTimeout(5_000) { observer.join() }
    }

    @Test
    fun `observeHrNotificationsOnDemand cancels retry signal when enable fails`() = hrTest {
        // Arrange
        val retrySignal = CompletableDeferred<Job>()
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true, any(), any(), any()) } answers {
            retrySignal.complete(arg(4))
            bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 5)
        }

        // Act
        assertSuspendThrows<BleAttributeError> { bleHrClient.observeHrNotificationsOnDemand().collect {} }

        // Assert
        assertTrue(retrySignal.await().isCancelled)
    }

    @Test
    fun `observeHrNotificationsOnDemand keeps retry signal active while stream is collected`() = hrTest {
        // Arrange
        val retrySignal = CompletableDeferred<Job>()
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true, any(), any(), any()) } answers {
            retrySignal.complete(arg(4))
            bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        }
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 0)
        }
        val received = CompletableDeferred<Unit>()

        // Act
        val observer = launch { bleHrClient.observeHrNotificationsOnDemand().collect { received.complete(Unit) } }
        sendUntilReceived(received)

        // Assert
        assertTrue(retrySignal.await().isActive)
        observer.cancelAndJoin()
        assertTrue(retrySignal.await().isCancelled)
    }

    @Test
    fun `disableHrNotificationsIfIdle reports transport failure and permits a later request`() = hrTest {
        // Arrange
        var failTransport = true
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } answers {
            if (failTransport) throw BleDisconnected()
            bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 0)
        }
        assertSuspendThrows<BleDisconnected> { bleHrClient.disableHrNotificationsIfIdle() }

        // Act
        failTransport = false
        bleHrClient.disableHrNotificationsIfIdle()

        // Assert
        verify(exactly = 2) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `disableHrNotificationsIfIdle reports unexpected notification state`() = hrTest {
        // Arrange
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        }

        // Act and Assert
        assertSuspendThrows<BleAttributeError> { bleHrClient.disableHrNotificationsIfIdle() }
        verify(exactly = 2) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `stopHrNotificationsOnDemand ends observer while disable is pending`() = hrTest {
        // Arrange
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        }
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } returns Unit
        val received = CompletableDeferred<Unit>()
        val observer = launch { bleHrClient.observeHrNotificationsOnDemand().collect { received.complete(Unit) } }
        sendUntilReceived(received)

        // Act
        val stop = launch(start = CoroutineStart.UNDISPATCHED) { bleHrClient.stopHrNotificationsOnDemand() }
        runCurrent()
        val completedBeforeDisable = observer.isCompleted
        bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 0)
        withTimeout(5_000) { stop.join(); observer.join() }

        // Assert
        assertFalse(completedBeforeDisable)
        assertFalse(observer.isCancelled)
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `stopHrNotificationsOnDemand ends a cancelled observer while disable is pending`() = hrTest {
        // Arrange
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        }
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } returns Unit
        val received = CompletableDeferred<Unit>()
        val observer = launch { bleHrClient.observeHrNotificationsOnDemand().collect { received.complete(Unit) } }
        sendUntilReceived(received)

        // Act
        val stop = launch(start = CoroutineStart.UNDISPATCHED) { bleHrClient.stopHrNotificationsOnDemand() }
        observer.cancel()
        runCurrent()
        val completedBeforeDisable = observer.isCompleted
        bleHrClient.descriptorWritten(HR_MEASUREMENT, false, 0)
        withTimeout(5_000) { stop.join(); observer.join() }

        // Assert
        assertFalse(completedBeforeDisable)
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    @Test
    fun `late cleanup failure permits a later stream`() = hrTest {
        // Arrange
        bleHrClient.onDemandNotificationTimeoutMs = 50
        var enableAnswers = false
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) } answers {
            if (enableAnswers) bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        }
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } throws BleDisconnected()
        assertSuspendThrows<BleAttributeError> { bleHrClient.observeHrNotificationsOnDemand().collect {} }

        // Act
        bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        runCurrent()
        enableAnswers = true
        val received = CompletableDeferred<Unit>()
        val restarted = launch { bleHrClient.observeHrNotificationsOnDemand().collect { received.complete(Unit) } }
        sendUntilReceived(received)

        // Assert
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
        verify(exactly = 2) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) }
        restarted.cancelAndJoin()
    }

    @Test
    fun `observeHrNotificationsOnDemand keeps cleanup failure as suppressed error`() = hrTest {
        // Arrange
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 133)
        }
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } throws BleDisconnected()

        // Act
        val error = runCatching { bleHrClient.observeHrNotificationsOnDemand().collect {} }.exceptionOrNull()

        // Assert
        assertTrue(error is BleAttributeError)
        assertTrue(error!!.suppressed.single() is BleDisconnected)
    }

    @Test
    fun `observeHrNotificationsOnDemand completes cancellation when disable fails`() = hrTest {
        // Arrange
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, true) } answers {
            bleHrClient.descriptorWritten(HR_MEASUREMENT, true, 0)
        }
        every { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) } throws BleDisconnected()
        val received = CompletableDeferred<Unit>()
        val observer = launch { bleHrClient.observeHrNotificationsOnDemand().collect { received.complete(Unit) } }
        sendUntilReceived(received)

        // Act
        observer.cancelAndJoin()

        // Assert
        assertTrue(observer.isCancelled)
        verify(exactly = 1) { txInterface.setCharacteristicNotify(HR_SERVICE, HR_MEASUREMENT, false) }
    }

    private fun hrTest(body: suspend TestScope.() -> Unit) = runTest {
        bleHrClient.hrRecoveryDispatcher = StandardTestDispatcher(testScheduler)
        body()
    }

    private suspend inline fun <reified T : Throwable> assertSuspendThrows(crossinline block: suspend () -> Unit) {
        val error = try {
            block()
            null
        } catch (thrown: Throwable) {
            thrown
        }
        assertTrue("Expected ${T::class.java.simpleName} but got $error", error is T)
    }

    private suspend fun sendUntilReceived(received: CompletableDeferred<Unit>) {
        withTimeout(5_000) {
            while (!received.isCompleted) {
                bleHrClient.processServiceData(HR_MEASUREMENT, byteArrayOf(0, 60), 0, true)
                delay(5)
            }
        }
    }

    @Test
    fun `hr format uint8`() = runTest {
        //Arrange
        val characteristic: UUID = HR_MEASUREMENT
        val status = 0
        val notifying = true

        // HEX: 00 FF
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x00
        // Heart rate value format bit:     0 (uint8)
        // 1:       Heart Rate Measurement Value field      size 1:     0xFF
        val expectedHeartRate1 = 255
        val measurementFrame1 = byteArrayOf(0x00.toByte(), 0xFF.toByte())
        // HEX: 00 7F
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x00
        // Heart rate value format bit:     0 (uint8)
        // 1:       Heart Rate Measurement Value field      size 1:     0x7F
        val expectedHeartRate2 = 127
        val measurementFrame2 = byteArrayOf(0x00.toByte(), 0x7F.toByte())

        //Act
        val values = mutableListOf<BleHrClient.HrNotificationData>()
        val job = launch { bleHrClient.observeHrNotifications(true).collect { values.add(it) } }
        testScheduler.advanceUntilIdle()
        bleHrClient.processServiceData(characteristic, measurementFrame1, status, notifying)
        bleHrClient.processServiceData(characteristic, measurementFrame2, status, notifying)
        testScheduler.advanceUntilIdle()
        job.cancel()

        //Assert
        assertEquals(2, values.size)
        assertEquals(expectedHeartRate1, values[0].hrValue)
        assertEquals(expectedHeartRate2, values[1].hrValue)
    }

    @Test
    fun `hr format uint16`() = runTest {
        //Arrange
        val characteristic: UUID = HR_MEASUREMENT
        val status = 0
        val notifying = true
        // HEX: 01 80 80
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x01
        // Heart rate value format bit      1 (uint16)
        // 1..2:    Heart Rate Measurement Value field      size 2:     0x80 0x80 (32896)
        val expectedHeartRate1 = 32896
        val measurementFrame1 = byteArrayOf(0x01.toByte(), 0x80.toByte(), 0x80.toByte())
        // HEX: 01 7F 7F
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x01
        // Heart rate value format bit      1 (uint16)
        // 1..2:    Heart Rate Measurement Value field      size 2:     0x7F 0x7F
        val expectedHeartRate2 = 32639
        val measurementFrame2 = byteArrayOf(0x01.toByte(), 0x7F.toByte(), 0x7F.toByte())

        //Act
        val values = mutableListOf<BleHrClient.HrNotificationData>()
        val job = launch { bleHrClient.observeHrNotifications(true).collect { values.add(it) } }
        testScheduler.advanceUntilIdle()
        bleHrClient.processServiceData(characteristic, measurementFrame1, status, notifying)
        bleHrClient.processServiceData(characteristic, measurementFrame2, status, notifying)
        testScheduler.advanceUntilIdle()
        job.cancel()

        //Assert
        assertEquals(2, values.size)
        assertEquals(expectedHeartRate1, values[0].hrValue)
        assertEquals(expectedHeartRate2, values[1].hrValue)
    }

    @Test
    fun `sensor contact supported`() = runTest {
        //Arrange
        val characteristic: UUID = HR_MEASUREMENT
        val status = 0
        val notifying = true
        // HEX: 06 00
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x06
        // Sensor Contact Status bit        1
        // Sensor Contact Support bit       1 (Supported)
        val measurementFrame0 = byteArrayOf(0x06.toByte(), 0x00.toByte())
        // HEX: 04 00
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x04
        // Sensor Contact Status bit        0
        // Sensor Contact Support bit       1 (Supported)
        val measurementFrame1 = byteArrayOf(0x04.toByte(), 0x00.toByte())

        //Act
        val values = mutableListOf<BleHrClient.HrNotificationData>()
        val job = launch { bleHrClient.observeHrNotifications(true).collect { values.add(it) } }
        testScheduler.advanceUntilIdle()
        bleHrClient.processServiceData(characteristic, measurementFrame0, status, notifying)
        bleHrClient.processServiceData(characteristic, measurementFrame1, status, notifying)
        testScheduler.advanceUntilIdle()
        job.cancel()

        //Assert
        assertEquals(2, values.size)
        assertTrue(values[0].sensorContact)
        assertTrue(values[0].sensorContactSupported)
        assertFalse(values[1].sensorContact)
        assertTrue(values[1].sensorContactSupported)
    }

    @Test
    fun `sensor contact not supported`() = runTest {
        //Arrange
        val characteristic: UUID = HR_MEASUREMENT
        val status = 0
        val notifying = true

        // HEX: 02 00
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x02
        // Sensor Contact Status bit        1
        // Sensor Contact Support bit       0 (Not supported)
        val measurementFrame1 = byteArrayOf(0x02.toByte(), 0x00.toByte())

        // HEX: 00 00
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x00
        // Sensor Contact Status bit        0
        // Sensor Contact Support bit       0 (Not supported)
        val measurementFrame2 = byteArrayOf(0x00.toByte(), 0x00.toByte())

        //Act
        val values = mutableListOf<BleHrClient.HrNotificationData>()
        val job = launch { bleHrClient.observeHrNotifications(true).collect { values.add(it) } }
        testScheduler.advanceUntilIdle()
        bleHrClient.processServiceData(characteristic, measurementFrame1, status, notifying)
        bleHrClient.processServiceData(characteristic, measurementFrame2, status, notifying)
        testScheduler.advanceUntilIdle()
        job.cancel()

        //Assert
        assertEquals(2, values.size)
        assertFalse(values[0].sensorContactSupported)
        assertFalse(values[1].sensorContactSupported)
    }

    @Test
    fun `energy expended`() = runTest {
        //Arrange
        val characteristic: UUID = HR_MEASUREMENT
        val status = 0
        val notifying = true

        // HEX: 09 00 00 FF FF
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x09
        // Heart rate value format bit      1 (uint16)
        // Energy Expended Status bit       1 (Energy Expended field is present)
        // 1..2:    Heart Rate Measurement Value field      size 2:     0x00 0x00
        // 3..4:    Energy Expended field                   size 2:     0xFF 0xFF
        val expectedHeartRate1 = 0
        val energyExpended1 = 65535
        val measurementFrame1 =
            byteArrayOf(0x09.toByte(), 0x00.toByte(), 0x00.toByte(), 0xFF.toByte(), 0xFF.toByte())
        // HEX: 08 00 7F 80
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x08
        // Heart rate value format bit      0 (uint8)
        // Energy Expended Status bit       1 (Energy Expended field is present)
        // 1:       Heart Rate Measurement Value field      size 1:     0x00
        // 2..3:    Energy Expended field                   size 2:     0x7F 0x80
        val expectedHeartRate2 = 0
        val energyExpended2 = 32895
        val measurementFrame2 =
            byteArrayOf(0x08.toByte(), 0x00.toByte(), 0x7F.toByte(), 0x80.toByte())

        //Act
        val values = mutableListOf<BleHrClient.HrNotificationData>()
        val job = launch { bleHrClient.observeHrNotifications(true).collect { values.add(it) } }
        testScheduler.advanceUntilIdle()
        bleHrClient.processServiceData(characteristic, measurementFrame1, status, notifying)
        bleHrClient.processServiceData(characteristic, measurementFrame2, status, notifying)
        testScheduler.advanceUntilIdle()
        job.cancel()

        //Assert
        assertEquals(2, values.size)
        assertEquals(expectedHeartRate1, values[0].hrValue)
        assertEquals(energyExpended1, values[0].energy)
        assertEquals(expectedHeartRate2, values[1].hrValue)
        assertEquals(energyExpended2, values[1].energy)
    }

    @Test
    fun `rr interval`() = runTest {
        //Arrange
        val characteristic: UUID = HR_MEASUREMENT
        val status = 0
        val notifying = true
        // HEX: 10 00 FF FF
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x10
        // Heart rate value format bit      0 (uint8)
        // RR-interval bit                  1 (RR-Interval values are present)
        // 1:       Heart Rate Measurement Value field      size 1:     0x00
        // 2..3:    RR-Interval Field                       size 2:     0xFF 0xFF
        val expectedHeartRate1 = 0
        val sample1ExpectedRRin1024Unit = 65535
        val sample1ExpectedRRinMsUnit = 63999
        val measurementFrame1 =
            byteArrayOf(0x10.toByte(), 0x00.toByte(), 0xFF.toByte(), 0xFF.toByte())
        // HEX: 11 00 00 FF FF 7F 80
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x11
        // Heart rate value format bit      1 (uint16)
        // RR-interval bit                  1 (RR-Interval values are present)
        // 1..2:    Heart Rate Measurement Value field      size 1:     0x00 0x00
        // 3..4:    RR-Interval Field                       size 2:     0xFF 0xFF
        // 5..6:    RR-Interval Field                       size 2:     0x7F 0x80
        val expectedHeartRate2 = 0
        val sample2ExpectedRRin1024Unit = 65535
        val sample2ExpectedRRinMsUnit = 63999
        val sample3ExpectedRRin1024Unit = 32895
        val sample3ExpectedRRinMsUnit = 32124
        val measurementFrame2 = byteArrayOf(
            0x11.toByte(),
            0x00.toByte(),
            0x00.toByte(),
            0xFF.toByte(),
            0xFF.toByte(),
            0x7F.toByte(),
            0x80.toByte()
        )

        // HEX: 10 00 00 00
        // index    type                                                data:
        // 0:       Flags field                             size 1:     0x10
        // Heart rate value format bit      0 (uint8)
        // RR-interval bit                  1 (RR-Interval values are present)
        // 1:       Heart Rate Measurement Value field      size 1:     0x00
        // 2..3:    RR-Interval Field                       size 2:     0x00 0x00
        val expectedHeartRate3 = 0
        val sample4ExpectedRRin1024Unit = 0
        val sample4ExpectedRRinMsUnit = 0
        val measurementFrame3 = byteArrayOf(
            0x11.toByte(),
            0x00.toByte(),
            0x00.toByte(),
            0x00.toByte(),
            0x00.toByte()
        )

        //Act
        val values = mutableListOf<BleHrClient.HrNotificationData>()
        val job = launch { bleHrClient.observeHrNotifications(true).collect { values.add(it) } }
        testScheduler.advanceUntilIdle()
        bleHrClient.processServiceData(characteristic, measurementFrame1, status, notifying)
        bleHrClient.processServiceData(characteristic, measurementFrame2, status, notifying)
        bleHrClient.processServiceData(characteristic, measurementFrame3, status, notifying)
        testScheduler.advanceUntilIdle()
        job.cancel()

        //Assert
        assertEquals(3, values.size)

        val hrData1 = values[0]
        assertEquals(expectedHeartRate1, hrData1.hrValue)
        assertEquals(1, hrData1.rrs.size)
        assertEquals(1, hrData1.rrsMs.size)
        assertTrue(hrData1.rrPresent)
        assertEquals(sample1ExpectedRRin1024Unit, hrData1.rrs[0])
        assertEquals(sample1ExpectedRRinMsUnit, hrData1.rrsMs[0])

        val hrData2 = values[1]
        assertEquals(expectedHeartRate2, hrData2.hrValue)
        assertEquals(2, hrData2.rrs.size)
        assertEquals(2, hrData2.rrsMs.size)
        assertTrue(hrData2.rrPresent)
        assertEquals(sample2ExpectedRRin1024Unit, hrData2.rrs[0])
        assertEquals(sample2ExpectedRRinMsUnit, hrData2.rrsMs[0])

        assertEquals(sample3ExpectedRRin1024Unit, hrData2.rrs[1])
        assertEquals(sample3ExpectedRRinMsUnit, hrData2.rrsMs[1])

        val hrData3 = values[2]
        assertEquals(expectedHeartRate3, hrData3.hrValue)
        assertEquals(1, hrData3.rrs.size)
        assertEquals(1, hrData3.rrsMs.size)
        assertTrue(hrData3.rrPresent)
        assertEquals(sample4ExpectedRRin1024Unit, hrData3.rrs[0])
        assertEquals(sample4ExpectedRRinMsUnit, hrData3.rrsMs[0])
    }
}