package com.polar.polarsensordatacollector.di

import android.app.Application
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.polar.sdk.api.PolarBleApiDefaultImpl
import com.polar.sdk.api.PolarBleSdkOptions
import com.polar.sdk.impl.BDBleApiImpl
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PolarBleSdkModuleTest {
    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `providePolarBleSdkApi keeps startup options across repeated calls`() {
        // Arrange
        val context = ApplicationProvider.getApplicationContext<Application>()
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        preferences.edit().putBoolean(PolarBleSdkModule.AUTOMATIC_HR_KEY, false).commit()
        val options = mutableListOf<PolarBleSdkOptions>()
        mockkStatic(PolarBleApiDefaultImpl::class)
        val api = mockk<BDBleApiImpl>(relaxed = true)
        every { PolarBleApiDefaultImpl.defaultImplementation(any(), any(), capture(options)) } returns api

        // Act
        PolarBleSdkModule.providePolarBleSdkApi(context)
        preferences.edit().putBoolean(PolarBleSdkModule.AUTOMATIC_HR_KEY, true).commit()
        PolarBleSdkModule.providePolarBleSdkApi(context)

        // Assert
        assertEquals(listOf(false, false), options.map { it.automaticallySubscribeToHrNotifications })
    }
}
