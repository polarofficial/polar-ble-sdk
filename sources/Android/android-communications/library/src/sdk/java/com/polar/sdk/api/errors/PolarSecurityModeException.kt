package com.polar.sdk.api.errors

/**
 * A device response did not confirm the requested security mode change.
 *
 * @property reason The reason the response could not be accepted.
 * @property statusCode The unsigned device status, or `null` if the response header was invalid.
 */
class PolarSecurityModeException(
    val reason: Reason,
    val statusCode: Int? = null
) : Exception(reason.description + (statusCode?.let { " (status $it)" } ?: "")) {
    enum class Reason(internal val description: String) {
        UNEXPECTED_RESPONSE_CODE("Unexpected security mode response code"),
        UNEXPECTED_OPCODE("Response did not match the security mode command"),
        INVALID_PARAMETER("Device rejected the security mode parameter"),
        OPERATION_FAILED("Device failed to set the security mode"),
        NOT_ALLOWED("Device did not allow the security mode change"),
        UNKNOWN_STATUS("Unknown security mode response status")
    }
}

