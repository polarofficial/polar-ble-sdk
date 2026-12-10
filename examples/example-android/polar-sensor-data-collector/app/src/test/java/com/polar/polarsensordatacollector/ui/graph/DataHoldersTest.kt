package com.polar.polarsensordatacollector.ui.graph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DataHoldersTest {

    @Before
    fun setUp() {
        HrDataHolder.clear()
        EcgDataHolder.clear()
        AccDataHolder.clear()
    }

    @Test
    fun `hr update hr appends sample and sets current`() {
        // Act
        HrDataHolder.updateHr(60)
        HrDataHolder.updateHr(72)

        // Assert
        val state = HrDataHolder.hrState.value
        assertEquals(listOf(HrDataHolder.HrSample(60), HrDataHolder.HrSample(72)), state.hrSamples)
        assertEquals(72, state.currentHr)
    }

    @Test
    fun `hr clear resets state`() {
        // Arrange
        HrDataHolder.updateHr(60)

        // Act
        HrDataHolder.clear()

        // Assert
        assertEquals(HrDataHolder.HrState(), HrDataHolder.hrState.value)
    }

    @Test
    fun `ecg update ecg appends sample and sets current`() {
        // Act
        EcgDataHolder.updateEcg(10)
        EcgDataHolder.updateEcg(-20)

        // Assert
        val state = EcgDataHolder.ecgState.value
        assertEquals(listOf(10, -20), state.ecgSamples.map { it.voltage })
        assertEquals(-20, state.currentVoltage)
    }

    @Test
    fun `ecg update ecg drops oldest sample when buffer is full`() {
        // Act
        repeat(ECG_BUFFER_SIZE + 2) { EcgDataHolder.updateEcg(it) }

        // Assert
        val samples = EcgDataHolder.ecgState.value.ecgSamples
        assertEquals(ECG_BUFFER_SIZE, samples.size)
        assertEquals(2, samples.first().voltage)
        assertEquals(ECG_BUFFER_SIZE + 1, samples.last().voltage)
    }

    @Test
    fun `ecg clear resets state`() {
        // Arrange
        EcgDataHolder.updateEcg(5)

        // Act
        EcgDataHolder.clear()

        // Assert
        assertEquals(EcgDataHolder.EcgState(), EcgDataHolder.ecgState.value)
    }

    @Test
    fun `acc update acc appends sample and sets current`() {
        // Act
        AccDataHolder.updateAcc(1, 2, 3)
        AccDataHolder.updateAcc(4, 5, 6)

        // Assert
        val state = AccDataHolder.accState.value
        assertEquals(2, state.accSamples.size)
        assertEquals(AccDataHolder.AccSample(4, 5, 6), state.currentAcc)
    }

    @Test
    fun `acc clear resets state`() {
        // Arrange
        AccDataHolder.updateAcc(1, 2, 3)

        // Act
        AccDataHolder.clear()

        // Assert
        assertTrue(AccDataHolder.accState.value.accSamples.isEmpty())
        assertEquals(AccDataHolder.AccSample(0, 0, 0), AccDataHolder.accState.value.currentAcc)
    }

    @Test
    fun `ecg updates from many threads do not crash`() {
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val threads = List(4) {
            Thread {
                try {
                    repeat(20_000) { n ->
                        EcgDataHolder.updateEcg(n)
                        if (n % 5_000 == 0) EcgDataHolder.clear()
                    }
                } catch (e: Throwable) {
                    errors.add(e)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertTrue(errors.toString(), errors.isEmpty())
        assertTrue(EcgDataHolder.ecgState.value.ecgSamples.size <= ECG_BUFFER_SIZE)
    }

    @Test
    fun `acc updates from many threads do not crash`() {
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val threads = List(4) {
            Thread {
                try {
                    repeat(5_000) { n ->
                        AccDataHolder.updateAcc(n, n, n)
                        if (n % 1_000 == 0) AccDataHolder.clear()
                    }
                } catch (e: Throwable) {
                    errors.add(e)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test
    fun `hr updates from many threads do not crash`() {
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val threads = List(4) {
            Thread {
                try {
                    repeat(5_000) { n ->
                        HrDataHolder.updateHr(n)
                        if (n % 1_000 == 0) HrDataHolder.clear()
                    }
                } catch (e: Throwable) {
                    errors.add(e)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test
    fun `acc keeps only latest samples when buffer is full`() {
        repeat(ACC_BUFFER_SIZE + 2) { AccDataHolder.updateAcc(it, it, it) }

        val samples = AccDataHolder.accState.value.accSamples
        assertEquals(ACC_BUFFER_SIZE, samples.size)
        assertEquals(AccDataHolder.AccSample(2, 2, 2), samples.first())
        assertEquals(AccDataHolder.AccSample(ACC_BUFFER_SIZE + 1, ACC_BUFFER_SIZE + 1, ACC_BUFFER_SIZE + 1), samples.last())
    }

    @Test
    fun `hr keeps only latest samples when buffer is full`() {
        repeat(HR_BUFFER_SIZE + 2) { HrDataHolder.updateHr(it) }

        val samples = HrDataHolder.hrState.value.hrSamples
        assertEquals(HR_BUFFER_SIZE, samples.size)
        assertEquals(HrDataHolder.HrSample(2), samples.first())
        assertEquals(HrDataHolder.HrSample(HR_BUFFER_SIZE + 1), samples.last())
    }
}
