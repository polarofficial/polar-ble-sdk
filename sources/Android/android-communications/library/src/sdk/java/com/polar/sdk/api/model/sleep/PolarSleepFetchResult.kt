package com.polar.sdk.api.model.sleep

import java.time.LocalDate

/** The outcome of fetching the primary sleep result for a requested device date. */
sealed class PolarSleepFetchResult {
    abstract val date: LocalDate

    /** The sleep result was read successfully. Optional skin temperature data may be absent. */
    data class Available(override val date: LocalDate, val result: PolarSleepAnalysisResult) : PolarSleepFetchResult()

    /** The result file or its directory was absent according to the device's read response or directory listing. */
    data class NotFound(override val date: LocalDate) : PolarSleepFetchResult()

    /** The sleep result could not be fetched or decoded. This does not establish that the file is absent. */
    data class Failure(override val date: LocalDate, val cause: Exception) : PolarSleepFetchResult()
}
