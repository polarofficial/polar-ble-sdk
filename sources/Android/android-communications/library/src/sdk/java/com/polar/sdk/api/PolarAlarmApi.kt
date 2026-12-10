// Copyright © 2026 Polar Electro Oy. All rights reserved.
package com.polar.sdk.api

import com.polar.sdk.api.errors.PolarDeviceDisconnected
import com.polar.sdk.api.errors.PolarInvalidArgument
import com.polar.sdk.api.errors.PolarOperationNotSupported
import com.polar.sdk.api.errors.PolarServiceNotAvailable
import com.polar.sdk.api.errors.PolarTimeoutException
import com.polar.sdk.api.model.alarm.PolarAlarm
import com.polar.sdk.api.model.alarm.PolarAlarmConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Polar alarm API. Lets a client read and change the alarms of a Polar device.
 *
 * The device is the master of the alarms and it can store up to
 * [com.polar.sdk.api.model.alarm.POLAR_ALARM_MAX_COUNT] of them. The SDK does not keep a copy: the
 * alarms can be read only while the device is connected. A once-alarm is removed by the device
 * after it has occurred, and the device can also change the alarms by itself, for example when the
 * user edits them on the device. Use [observeAlarms] to follow all changes.
 *
 * The API is available only on devices that list the alarm service (ALARM.API) in their REST API
 * services. Each call throws [PolarOperationNotSupported] if the device does not.
 *
 * Requires feature [PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ALARM]
 */
interface PolarAlarmApi {

    /**
     * Get the alarms that are stored in the device, in id order.
     *
     * @param identifier The Polar device ID or BT address
     * @param timeoutMs maximum time in milliseconds for the whole call, including the check that the device supports
     * the alarm API. Default is 30000ms.
     * @return the alarms, or an empty list if the device has none
     * @throws [PolarOperationNotSupported] if the device does not support the alarm API
     * @throws [PolarServiceNotAvailable] if the file transfer service of the device is not available
     * @throws [PolarDeviceDisconnected] if the connection is lost while waiting
     * @throws [PolarTimeoutException] if no response is received within [timeoutMs] milliseconds
     * @throws Throwable if the operation fails
     */
    suspend fun getAlarms(identifier: String, timeoutMs: Long = 30_000L): List<PolarAlarm> = throw PolarOperationNotSupported()

    /**
     * Observe the alarms of the device. The flow emits the current alarms first and then the whole
     * list again every time the alarms change in the device, whoever changed them. Collect the
     * flow again after a reconnection to get the alarms of the connected device. The flow fails with
     * [PolarDeviceDisconnected] when the connection is lost.
     *
     * @param identifier The Polar device ID or BT address
     * @return [Flow] of the alarms in id order
     * @throws [PolarOperationNotSupported] if the device does not support the alarm API
     * @throws [PolarServiceNotAvailable] if the file transfer service of the device is not available
     * @throws [PolarDeviceDisconnected] if the connection is lost while observing
     */
    fun observeAlarms(identifier: String): Flow<List<PolarAlarm>> = flow { throw PolarOperationNotSupported() }

    /**
     * Add an alarm. The device gives the alarm the lowest free id. The device does not answer with
     * the id: use [observeAlarms] or [getAlarms] to see the stored alarms.
     *
     * Do not call this when the device already stores
     * [com.polar.sdk.api.model.alarm.POLAR_ALARM_MAX_COUNT] alarms: the request fails until an alarm
     * is removed. The SDK does not check this, because it keeps no copy of the alarms.
     *
     * @param identifier The Polar device ID or BT address
     * @param alarm settings of the new alarm
     * @throws [PolarInvalidArgument] if [alarm] is not valid, or the device rejects it, for example
     * because it already stores the maximum number of alarms
     * @throws [PolarOperationNotSupported] if the device does not support the alarm API
     * @throws [PolarServiceNotAvailable] if the file transfer service of the device is not available
     * @throws Throwable if the operation fails
     */
    suspend fun addAlarm(identifier: String, alarm: PolarAlarmConfig): Unit = throw PolarOperationNotSupported()

    /**
     * Edit an alarm.
     *
     * @param identifier The Polar device ID or BT address
     * @param id id of the alarm to edit
     * @param alarm new settings of the alarm
     * @throws [PolarInvalidArgument] if [id] (0 to 99) or [alarm] is not valid, or the device rejects them,
     * for example because the alarm no longer exists
     * @throws [PolarOperationNotSupported] if the device does not support the alarm API
     * @throws [PolarServiceNotAvailable] if the file transfer service of the device is not available
     * @throws Throwable if the operation fails
     */
    suspend fun editAlarm(identifier: String, id: Int, alarm: PolarAlarmConfig): Unit = throw PolarOperationNotSupported()

    /**
     * Remove an alarm.
     *
     * @param identifier The Polar device ID or BT address
     * @param id id of the alarm to remove
     * @throws [PolarInvalidArgument] if [id] (0 to 99) is not valid, or the device rejects it, for example
     * because the alarm no longer exists
     * @throws [PolarOperationNotSupported] if the device does not support the alarm API
     * @throws [PolarServiceNotAvailable] if the file transfer service of the device is not available
     * @throws Throwable if the operation fails
     */
    suspend fun removeAlarm(identifier: String, id: Int): Unit = throw PolarOperationNotSupported()
}
