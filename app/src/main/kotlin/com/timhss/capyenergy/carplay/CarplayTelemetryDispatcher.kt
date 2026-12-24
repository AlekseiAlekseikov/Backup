package com.timhss.capyenergy.carplay

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal enum class CarplayTelemetryLevel(val wire: String) {
    INFO("INFO"),
    WARN("WARN"),
    ERROR("ERROR"),
}

/** Result returned by the real app-log adapter after both file tiers were attempted. */
internal data class CarplayTelemetryWriteResult(
    val mainWritten: Boolean,
    val verboseWritten: Boolean,
    val bufferedBeforeInit: Boolean = false,
    val reason: String = "",
) {
    val persistedBoth: Boolean get() = mainWritten && verboseWritten
    val acceptedByAppLog: Boolean get() = persistedBoth || bufferedBeforeInit

    companion object {
        /** Convert the real AppLog legacy + dated main + dated verbose receipt without Android dependencies. */
        fun fromAppLog(
            datedMainWritten: Boolean,
            datedMainReason: String,
            legacyMainWritten: Boolean?,
            verboseWritten: Boolean,
            verboseReason: String,
            bufferedBeforeInit: Boolean,
        ): CarplayTelemetryWriteResult {
            val reasons = buildList {
                if (!datedMainWritten) add("dated_main=$datedMainReason")
                if (legacyMainWritten != true) {
                    add("legacy_main=${if (legacyMainWritten == false) "write_failed" else "not_confirmed"}")
                }
                if (!verboseWritten) add("verbose=$verboseReason")
            }.joinToString(";")
            return CarplayTelemetryWriteResult(
                mainWritten = datedMainWritten && legacyMainWritten == true,
                verboseWritten = verboseWritten,
                bufferedBeforeInit = bufferedBeforeInit,
                reason = reasons,
            )
        }
    }
}

/** One source event; the writer adds a monotonic file-order id and queue timing. */
internal data class CarplayTelemetryEvent(
    val level: CarplayTelemetryLevel,
    val tag: String,
    val message: String,
    val sourceThread: String,
    val enqueuedAtNanos: Long,
)

internal fun interface CarplayTelemetrySink {
    fun write(event: CarplayTelemetryEvent): CarplayTelemetryWriteResult
}

/**
 * Bounded, single-writer bridge from platform callbacks to the synchronous AppLog file sinks.
 * Producers only format their event and perform a non-blocking queue offer; file I/O and fsync
 * never run on the Activity, TextureView, or FrameMetrics callback thread.
 */
internal class CarplayTelemetryDispatcher(
    private val sink: CarplayTelemetrySink,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    threadName: String = DEFAULT_THREAD_NAME,
) : AutoCloseable {
    private sealed interface QueueItem
    private data class EventItem(val event: CarplayTelemetryEvent) : QueueItem
    private data class BarrierItem(val completed: CountDownLatch) : QueueItem
    private data class StopItem(val completed: CountDownLatch) : QueueItem

    private val queue = ArrayBlockingQueue<QueueItem>(queueCapacity)
    private val reservedImportantSlots = if (queueCapacity >= 8) {
        minOf(MAX_IMPORTANT_RESERVE, queueCapacity / 8)
    } else 0
    private val fileSequence = AtomicLong(0L)
    private val priorityReserveDrops = AtomicLong(0L)
    private val fullQueueDrops = AtomicLong(0L)
    private val failedWrites = AtomicLong(0L)
    private val lastFailureReason = AtomicReference("")
    private val closed = AtomicBoolean(false)
    private val worker: Thread

    init {
        require(queueCapacity > 0) { "queueCapacity must be positive" }
        worker = Thread(::runWorker, threadName).apply {
            isDaemon = true
            start()
        }
    }

    /** Non-blocking submission. Active dispatchers publish a later file marker for queue/reserve losses. */
    fun submit(
        level: CarplayTelemetryLevel,
        tag: String,
        message: String,
        sourceThread: String = Thread.currentThread().name,
    ): Boolean {
        if (closed.get()) return false
        val bounded = if (message.length <= MAX_MESSAGE_CHARS) message else
            message.take(MAX_MESSAGE_CHARS) + " log_message_truncated=true original_chars=${message.length}"
        val item = EventItem(
            CarplayTelemetryEvent(
                level = level,
                tag = tag,
                message = bounded,
                sourceThread = sourceThread,
                enqueuedAtNanos = System.nanoTime(),
            ),
        )
        val important = isImportant(item.event)
        // Low-priority samples cannot consume the bounded reserve for lifecycle, recovery, and terminal results.
        if (!important && queue.remainingCapacity() <= reservedImportantSlots) {
            priorityReserveDrops.incrementAndGet()
            return false
        }
        if (queue.offer(item)) return true

        fullQueueDrops.incrementAndGet()
        return false
    }

    /** Test/shutdown barrier; never used by production callbacks. */
    fun awaitIdle(timeoutMs: Long = DEFAULT_WAIT_MS): Boolean {
        if (Thread.currentThread() === worker) return queue.isEmpty()
        val barrier = BarrierItem(CountDownLatch(1))
        if (!offerControl(barrier, timeoutMs)) return false
        return barrier.completed.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val stop = StopItem(CountDownLatch(1))
        if (!offerControl(stop, DEFAULT_WAIT_MS)) {
            worker.interrupt()
            return
        }
        if (!stop.completed.await(DEFAULT_WAIT_MS, TimeUnit.MILLISECONDS)) worker.interrupt()
        worker.join(DEFAULT_WAIT_MS)
    }

    private fun offerControl(item: QueueItem, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        do {
            if (queue.offer(item)) return true
            if (timeoutMs <= 0L) return false
            Thread.yield()
        } while (System.nanoTime() < deadline)
        return false
    }

    private fun runWorker() {
        try {
            while (true) {
                when (val item = queue.take()) {
                    is EventItem -> {
                        publishPendingLoss()
                        writeRecord(item.event)
                        publishPendingLoss()
                    }
                    is BarrierItem -> {
                        publishPendingLoss()
                        item.completed.countDown()
                    }
                    is StopItem -> {
                        publishPendingLoss()
                        item.completed.countDown()
                        return
                    }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Losses are coalesced into one explicit status event, not one message per dropped sample. */
    private fun publishPendingLoss() {
        val reserveDropped = priorityReserveDrops.getAndSet(0L)
        val queueFullDropped = fullQueueDrops.getAndSet(0L)
        val dropped = reserveDropped + queueFullDropped
        val failed = failedWrites.getAndSet(0L)
        val failureReason = lastFailureReason.getAndSet("")
        if (dropped == 0L && failed == 0L) return

        val reasons = buildList {
            if (queueFullDropped > 0L) add("queue_full")
            if (reserveDropped > 0L) add("priority_reserve")
            if (failed > 0L) add("file_sink_failure")
        }.joinToString("+")
        val event = CarplayTelemetryEvent(
            level = if (failed > 0L) CarplayTelemetryLevel.ERROR else CarplayTelemetryLevel.WARN,
            tag = "CarplayTelemetry",
            message = "CARPLAY_TELEMETRY state=degraded result=partial dropped_events=$dropped " +
                "queue_full_drops=$queueFullDropped priority_reserve_drops=$reserveDropped " +
                "sink_failures=$failed reason=$reasons " +
                (if (failureReason.isBlank()) "" else "last_sink_reason=$failureReason"),
            sourceThread = Thread.currentThread().name,
            enqueuedAtNanos = System.nanoTime(),
        )
        if (!writeRecord(event)) {
            // Keep the old loss report pending, plus the failed attempt; retry before a later event/barrier.
            priorityReserveDrops.addAndGet(reserveDropped)
            fullQueueDrops.addAndGet(queueFullDropped)
            failedWrites.addAndGet(failed)
            if (failureReason.isNotBlank()) lastFailureReason.compareAndSet("", failureReason)
        }
    }

    private fun writeRecord(event: CarplayTelemetryEvent): Boolean {
        val nowNanos = System.nanoTime()
        val id = fileSequence.incrementAndGet()
        val sourceThread = event.sourceThread.filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
            .ifEmpty { "unknown" }
        val delayMs = ((nowNanos - event.enqueuedAtNanos).coerceAtLeast(0L) / 1_000_000L)
        val line = event.message.trimEnd() +
            " carplay_event_id=$id source=voiceapp3.carplay " +
            "queue_enqueued_monotonic_ns=${event.enqueuedAtNanos} " +
            "dispatch_monotonic_ns=$nowNanos source_thread=$sourceThread " +
            "log_queue_delay_ms=$delayMs log_queue_depth=${queue.size}"
        val enriched = event.copy(message = line)
        val result = runCatching { sink.write(enriched) }.getOrElse { error ->
            CarplayTelemetryWriteResult(
                mainWritten = false,
                verboseWritten = false,
                reason = "sink_exception:${error.javaClass.simpleName}",
            )
        }
        if (!result.acceptedByAppLog) {
            failedWrites.incrementAndGet()
            lastFailureReason.set(result.reason.ifBlank {
                "main=${if (result.mainWritten) "written" else "not_written"};" +
                    "verbose=${if (result.verboseWritten) "written" else "not_written"}"
            }.take(MAX_FAILURE_REASON_CHARS))
        }
        return result.acceptedByAppLog
    }

    private fun isImportant(event: CarplayTelemetryEvent): Boolean {
        if (event.level != CarplayTelemetryLevel.INFO) return true
        val m = event.message
        return m.contains(" result=") ||
            m.contains("phase=rpc_end") ||
            m.contains("phase=frame_recovery") ||
            m.contains("reason=frame_stall") ||
            m.contains("CARPLAY_ERROR") ||
            m.contains("CARPLAY_TIMEOUT") ||
            m.contains("CARPLAY_DISCONNECT") ||
            m.startsWith("CARPLAY_ATTACH ") ||
            m.startsWith("CARPLAY_CALLBACK ") ||
            m.startsWith("CARPLAY_CONNECT ") ||
            m.startsWith("CARPLAY_LIFECYCLE ") ||
            m.startsWith("CARPLAY_SESSION ") ||
            m.startsWith("CARPLAY_SURFACE ") ||
            m.startsWith("CARPLAY_TRANSITION ") ||
            m.contains("state=frame_resumed") ||
            m.contains("event=first_texture_frame") ||
            m.contains("event=activate_processed") ||
            m.contains("event=deactivate_processed") ||
            m.contains("state=activity_paused") ||
            m.contains("state=bridge_paused") ||
            m.contains("state=reconnect_scheduled") ||
            m.contains("state=connected") ||
            m.contains("state=disconnected") ||
            m.contains("state=unknown")
    }

    companion object {
        const val DEFAULT_QUEUE_CAPACITY = 512
        const val DEFAULT_THREAD_NAME = "CarplayAppLog"
        const val DEFAULT_WAIT_MS = 2_000L
        const val MAX_IMPORTANT_RESERVE = 64
        const val MAX_MESSAGE_CHARS = 8_192
        const val MAX_FAILURE_REASON_CHARS = 160
    }
}
