// Copyright © 2019 Polar Electro Oy. All rights reserved.
package com.polar.sdk.api

import android.content.Context
import com.polar.sdk.impl.BDBleApiImpl

/**
 * Simply returns a new default implementation of the API.
 */
object PolarBleApiDefaultImpl {
    /**
     * Default implementation constructor for the API. Uses default [PolarBleSdkOptions].
     *
     * The Android SDK has one instance per process. A later call returns the same instance.
     *
     * @param context  where API implementation callbacks are run
     * @param features @see polar.com.sdk.api.PolarBleApi feature flags
     * @return default Polar API implementation
     * @throws com.polar.sdk.api.errors.PolarBleSdkInstanceException if an SDK instance already exists
     * with different features or options. Shut down the existing instance before you request different
     * features or options.
     */
    @JvmStatic
    fun defaultImplementation(context: Context, features: Set<PolarBleApi.PolarBleSdkFeature>): BDBleApiImpl {
        return BDBleApiImpl.getInstance(context, features)
    }

    /**
     * Creates the SDK with the supplied options. Options are copied at creation.
     *
     * The Android SDK has one instance per process. A later call returns the same instance. This is
     * different from iOS, where each call creates a new instance.
     *
     * @param context where API implementation callbacks are run
     * @param features SDK features to enable
     * @param options SDK configuration
     * @return default Polar API implementation
     * @throws com.polar.sdk.api.errors.PolarBleSdkInstanceException if an SDK instance already exists
     * with different features or options. Shut down the existing instance before you request different
     * features or options.
     */
    @JvmStatic
    fun defaultImplementation(
        context: Context,
        features: Set<PolarBleApi.PolarBleSdkFeature>,
        options: PolarBleSdkOptions
    ): BDBleApiImpl {
        return BDBleApiImpl.getInstance(context, features, options)
    }

    /**
     * @return SDK version number in format major.minor.patch
     */
    @JvmStatic
    fun versionInfo(): String {
        return "9.1.0"
    }
}
