// Copyright © 2026 Polar Electro Oy. All rights reserved.
package com.polar.sdk.impl

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import com.polar.androidcommunications.api.ble.BleDeviceListener
import com.polar.androidcommunications.api.ble.BleLogger
import com.polar.androidcommunications.api.ble.model.BleDeviceSession
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpClient
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpUtils
import com.polar.sdk.api.PolarAlarmApi
import com.polar.sdk.api.errors.PolarBleSdkInternalException
import com.polar.sdk.api.errors.PolarDeviceDisconnected
import com.polar.sdk.api.errors.PolarInvalidArgument
import com.polar.sdk.api.errors.PolarOperationNotSupported
import com.polar.sdk.api.errors.PolarServiceNotAvailable
import com.polar.sdk.api.errors.PolarTimeoutException
import com.polar.sdk.api.model.alarm.PolarAlarm
import com.polar.sdk.api.model.alarm.PolarAlarmConfig
import com.polar.sdk.api.model.restapi.PolarDeviceRestApiServices
import com.polar.sdk.impl.utils.PolarAlarmUtils
import com.polar.sdk.impl.utils.PolarFileUtils
import com.polar.sdk.impl.utils.PolarFileUtils.pFtpWriteOperation
import com.polar.sdk.impl.utils.PolarServiceClientUtils
import com.polar.sdk.impl.utils.receiveRestApiEvents
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import protocol.PftpError.PbPFtpError
import java.util.concurrent.ConcurrentHashMap

/**
 * Implementation of [PolarAlarmApi].
 *
 * Requires feature [PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ALARM].
 */
internal class PolarAlarmApiImpl(
    private val listener: BleDeviceListener,
    private val apiCallGuard: PolarApiCallGuard = PolarApiCallGuard()
) : PolarAlarmApi {

    companion object {
        private const val TAG = "PolarAlarmApiImpl"
        private const val SERVICES_PATH = "/REST/SERVICE.API"
        private const val ALARM_SERVICE_NAME = "ALARM.API"
    }

    private val checkedSessions = ConcurrentHashMap<String, BleDeviceSession>()

    override suspend fun getAlarms(identifier: String, timeoutMs: Long): List<PolarAlarm> =
        apiCallGuard.guardSuspend("getAlarms", identifier, allowConcurrent = true) {
            withTimeoutOrNull(timeoutMs) {
                val (session, client) = alarmClient(identifier)
                alarmsFlow(client, identifier).failOnDisconnect(session).first()
            } ?: throw PolarTimeoutException("getAlarms timed out after ${timeoutMs}ms")
        }

    override fun observeAlarms(identifier: String): Flow<List<PolarAlarm>> =
        apiCallGuard.guardFlow("observeAlarms", identifier, allowConcurrent = true) {
            val (session, client) = alarmClient(identifier)
            // The same list again is possible when another getAlarms call subscribes with resend.
            emitAll(alarmsFlow(client, identifier).distinctUntilChanged().failOnDisconnect(session))
        }

    override suspend fun addAlarm(identifier: String, alarm: PolarAlarmConfig) {
        apiCallGuard.guardSuspend("addAlarm", identifier) {
            post(identifier, PolarAlarmUtils.addAlarmPath(alarm))
        }
    }

    override suspend fun editAlarm(identifier: String, id: Int, alarm: PolarAlarmConfig) {
        apiCallGuard.guardSuspend("editAlarm", identifier) {
            post(identifier, PolarAlarmUtils.editAlarmPath(id, alarm))
        }
    }

    override suspend fun removeAlarm(identifier: String, id: Int) {
        apiCallGuard.guardSuspend("removeAlarm", identifier) {
            post(identifier, PolarAlarmUtils.removeAlarmPath(id))
        }
    }

    private suspend fun post(identifier: String, path: String) {
        requireAlarmApi(identifier, PolarServiceClientUtils.sessionPsFtpClientReady(identifier, listener))
        try {
            pFtpWriteOperation(
                identifier = identifier,
                listener = listener,
                data = "{}".toByteArray(),
                path = path,
                tag = TAG
            )
        } catch (error: BlePsFtpUtils.PftpResponseError) {
            if (error.errorCode == PbPFtpError.INVALID_PARAMETER) {
                throw PolarInvalidArgument("Device rejected the alarm request: ${error.message}")
            }
            throw error
        }
    }

    private suspend fun alarmClient(identifier: String): Pair<BleDeviceSession, BlePsFtpClient> {
        val session = PolarServiceClientUtils.sessionPsFtpClientReady(identifier, listener)
        requireAlarmApi(identifier, session)
        val client = session.fetchClient(BlePsFtpUtils.RFC77_PFTP_SERVICE) as BlePsFtpClient?
            ?: throw PolarServiceNotAvailable()
        return Pair(session, client)
    }

    // The notification flow of a disconnected client never completes, so the end of the connection
    // must be detected from the session state.
    private fun <T> Flow<T>.failOnDisconnect(session: BleDeviceSession): Flow<T> = channelFlow {
        val watcher = launch {
            listener.monitorDeviceSessionState()
                .first { it.first === session && it.second != BleDeviceSession.DeviceSessionState.SESSION_OPEN }
            throw PolarDeviceDisconnected()
        }
        collect { send(it) }
        watcher.cancel()
    }

    // Some devices send no current alarms on subscribe when they have none, unless they have been
    // unsubscribed first. A device that rejects the unsubscribe is still subscribed to normally.
    private suspend fun unsubscribeBeforeResubscribe(identifier: String) {
        try {
            pFtpWriteOperation(
                identifier = identifier,
                listener = listener,
                data = "{}".toByteArray(),
                path = PolarAlarmUtils.UNSUBSCRIBE_PATH,
                tag = TAG
            )
        } catch (error: BlePsFtpUtils.PftpResponseError) {
            BleLogger.w(TAG, "Alarm unsubscribe rejected: ${error.message}")
        }
    }

    // The subscribe is sent from onSubscribed, after the event collector is registered, so no event
    // can be lost between the subscribe and the first notification. All callers use the same
    // subscribe request, because the device keeps only one subscription for the event.
    private fun alarmsFlow(client: BlePsFtpClient, identifier: String): Flow<List<PolarAlarm>> =
        client.receiveRestApiEvents(
            identifier,
            onSubscribed = {
                unsubscribeBeforeResubscribe(identifier)
                pFtpWriteOperation(
                    identifier = identifier,
                    listener = listener,
                    data = "{}".toByteArray(),
                    path = PolarAlarmUtils.SUBSCRIBE_PATH,
                    tag = TAG
                )
            },
            eventKey = PolarAlarmUtils.ALARMS_CHANGED_EVENT
        ).mapNotNull { events ->
            events.mapNotNull { json ->
                PolarAlarmUtils.parseAlarmsChanged(json).also {
                    if (it == null) BleLogger.w(TAG, "Ignored invalid alarms_changed event: $json")
                }
            }.lastOrNull()
        }

    // Support is checked once per session. A new session is checked again, because the device
    // may have been updated or replaced after reconnecting.
    private suspend fun requireAlarmApi(identifier: String, session: BleDeviceSession) {
        if (checkedSessions[identifier] === session) return
        val services = readServices(identifier)
        if (services.servicePaths.none { it.substringAfterLast('/') == ALARM_SERVICE_NAME }) {
            throw PolarOperationNotSupported()
        }
        checkedSessions[identifier] = session
    }

    private suspend fun readServices(identifier: String): PolarDeviceRestApiServices {
        val bytes = PolarFileUtils.getFile(identifier, SERVICES_PATH, listener, TAG)
        val map: Map<String, Any> = try {
            Gson().fromJson(bytes.toString(Charsets.UTF_8), object : TypeToken<Map<String, Any>>() {}.type)
        } catch (e: JsonParseException) {
            throw PolarBleSdkInternalException("Invalid $SERVICES_PATH content: ${e.message}")
        } ?: throw PolarBleSdkInternalException("Empty $SERVICES_PATH content")
        return PolarDeviceRestApiServices(map)
    }
}
