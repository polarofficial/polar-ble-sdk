package com.polar.polarsensordatacollector.di

import android.content.Context
import android.util.Log
import androidx.preference.PreferenceManager
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarBleApiDefaultImpl
import com.polar.sdk.api.PolarBleSdkOptions
import com.polar.sdk.impl.BDBleApiImpl
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@InstallIn(SingletonComponent::class)
@Module
object PolarBleSdkModule {
    const val AUTOMATIC_HR_KEY = "automatic_hr_notifications"

    @Volatile
    private var activeAutomaticHr: Boolean? = null

    fun activeAutomaticHr(appContext: Context): Boolean {
        return activeAutomaticHr ?: synchronized(this) {
            activeAutomaticHr ?: PreferenceManager.getDefaultSharedPreferences(appContext.applicationContext)
                .getBoolean(AUTOMATIC_HR_KEY, true).also { activeAutomaticHr = it }
        }
    }

    @Provides
    @Singleton
    fun providePolarBleSdkApi(@ApplicationContext appContext: Context): BDBleApiImpl {

        val polarSdkApi = PolarBleApiDefaultImpl.defaultImplementation(
            context = appContext,
            features = setOf(
                PolarBleApi.PolarBleSdkFeature.FEATURE_BATTERY_INFO,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_OFFLINE_RECORDING,
                PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_TIME_SETUP,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SDK_MODE,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FIRMWARE_UPDATE,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FEATURES_CONFIGURATION_SERVICE,
                PolarBleApi.PolarBleSdkFeature.FEATURE_WATCH_FACES_CONFIGURATION,
                PolarBleApi.PolarBleSdkFeature.FEATURE_TELEMETRY,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ALARM,
                PolarBleApi.PolarBleSdkFeature.FEATURE_COMPANION_DEVICE_MANAGEMENT
            ),
            options = PolarBleSdkOptions().apply {
                automaticallySubscribeToHrNotifications = activeAutomaticHr(appContext)
            }
        )

        polarSdkApi.setApiLogger { s: String -> Log.d("API_LOGGER", s) }
        return polarSdkApi
    }
}