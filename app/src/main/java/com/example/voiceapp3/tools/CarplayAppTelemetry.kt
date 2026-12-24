package com.example.voiceapp3.tools

import com.timhss.capyenergy.carplay.CarplayTelemetryDispatcher
import com.timhss.capyenergy.carplay.CarplayTelemetryEvent
import com.timhss.capyenergy.carplay.CarplayTelemetryLevel
import com.timhss.capyenergy.carplay.CarplayTelemetrySink
import com.timhss.capyenergy.carplay.CarplayTelemetryWriteResult

/**
 * CarPlay's non-blocking adapter to the built-in AppLog files. The dispatcher owns a bounded
 * single-writer queue; AppLog's synchronous main/verbose file writes therefore never run on
 * Activity, TextureView, or FrameMetrics callback threads.
 */
internal object CarplayAppTelemetry {
    private const val MAX_SAFE_MESSAGE_CHARS = 12_000

    private val dispatcher = CarplayTelemetryDispatcher(
        sink = CarplayTelemetrySink(::writeToAppLog),
    )

    fun i(tag: String, message: String): Boolean =
        submit(CarplayTelemetryLevel.INFO, tag, message, null)

    fun w(tag: String, message: String, error: Throwable? = null): Boolean =
        submit(CarplayTelemetryLevel.WARN, tag, message, error)

    fun e(tag: String, message: String, error: Throwable? = null): Boolean =
        submit(CarplayTelemetryLevel.ERROR, tag, message, error)

    private fun submit(
        level: CarplayTelemetryLevel,
        tag: String,
        message: String,
        error: Throwable?,
    ): Boolean {
        val safeFailure = error?.let { " exception_class=${it.javaClass.simpleName}" }.orEmpty()
        return dispatcher.submit(
            level = level,
            tag = tag,
            message = message + safeFailure,
            sourceThread = Thread.currentThread().name,
        )
    }

    private fun writeToAppLog(event: CarplayTelemetryEvent): CarplayTelemetryWriteResult {
        // Redact on the file-writer thread (not the UI/event producer thread).
        val safeMessage = LogRedact.text(event.message, maxLen = MAX_SAFE_MESSAGE_CHARS)
        val result = AppLog.logAndVerbose(event.level.wire, event.tag, safeMessage)
        return CarplayTelemetryWriteResult.fromAppLog(
            datedMainWritten = result.main.written,
            datedMainReason = result.main.reason,
            legacyMainWritten = result.legacyMainWritten,
            verboseWritten = result.verbose.written,
            verboseReason = result.verbose.reason,
            bufferedBeforeInit = result.bufferedBeforeInit,
        )
    }
}
