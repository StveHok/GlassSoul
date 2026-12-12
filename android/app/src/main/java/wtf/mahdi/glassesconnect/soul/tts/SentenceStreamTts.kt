package wtf.mahdi.glassesconnect.soul.tts

import wtf.mahdi.glassesconnect.soul.llm.cleanTextForVoice
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private val VISIBLE_CLEAN_RE = Regex("[\\s，。！？、,.!?；;：:“”\"'‘’（）()【】\\[\\]《》<>…—\\-~～`]+")
private val STRONG_PUNCT = setOf('。', '！', '？', '!', '?', '；', ';', '\n')
private val SOFT_PUNCT = setOf('，', ',', '、', '：', ':')
private val CLOSING_TRAILING = setOf('”', '’', '"', '\'', '）', ')', '】', '》')

private fun visibleCharCount(text: String): Int {
    if (text.isEmpty()) return 0
    return VISIBLE_CLEAN_RE.replace(text, "").length
}

/**
 * Chinese/English spoken-text sentence splitter for low-latency pipelined TTS.
 *
 * - Strong boundaries: `。！？!?；;\n` and ASCII `.` when not part of a decimal (`3.14`),
 *   ellipsis (`...`), or domain/version (`example.com`, `v2.0`), requiring >= [minVisibleChars].
 * - Optional soft split ([enableSoftSplit] = true): splits long clauses exceeding [softSplitThreshold]
 *   at pause punctuation (`，,、：:`, excluding numeric `1,000`) once prefix reaches [softMinChars].
 */
class SentenceBuffer(
    minVisibleChars: Int = 2,
    private val enableSoftSplit: Boolean = true,
    softSplitThreshold: Int = 35,
    softMinChars: Int = 16,
) {
    private val minVisible = minVisibleChars.coerceAtLeast(1)
    private val softThreshold = softSplitThreshold.coerceAtLeast(10)
    private val softMin = softMinChars.coerceAtLeast(4)
    private var buf = ""

    fun push(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buf += delta
        val emitted = mutableListOf<String>()

        while (buf.isNotEmpty()) {
            var splitIdx = findStrongSplit(buf)
            if (splitIdx == null && enableSoftSplit) {
                splitIdx = findSoftSplit(buf)
            }
            if (splitIdx == null) break

            val piece = buf.substring(0, splitIdx)
            buf = buf.substring(splitIdx).trimStart(' ', '\t')
            val cleaned = cleanSentence(piece)
            if (cleaned.isNotEmpty()) {
                emitted.add(cleaned)
            }
        }
        return emitted
    }

    fun flush(): List<String> {
        if (buf.isEmpty()) return emptyList()
        val piece = buf
        buf = ""
        val cleaned = cleanSentence(piece)
        return if (cleaned.isNotEmpty()) listOf(cleaned) else emptyList()
    }

    fun reset() {
        buf = ""
    }

    private fun isDecimalOrNonSentenceDot(text: String, idx: Int): Boolean {
        val prev = if (idx > 0) text[idx - 1] else '\u0000'
        val next = if (idx + 1 < text.length) text[idx + 1] else '\u0000'

        if (prev == '.' || next == '.') return true
        if (prev.isDigit() && (next == '\u0000' || next.isDigit())) return true
        if (next != '\u0000' && next.code < 128 && (next.isLetterOrDigit() || next == '_' || next == '-')) {
            return true
        }
        return false
    }

    private fun findStrongSplit(text: String): Int? {
        val n = text.length
        var i = 0
        while (i < n) {
            val ch = text[i]
            val isBoundary = ch in STRONG_PUNCT || (ch == '.' && !isDecimalOrNonSentenceDot(text, i))
            if (isBoundary) {
                var end = i + 1
                while (end < n && text[end] in STRONG_PUNCT) end++
                while (end < n && text[end] in CLOSING_TRAILING) end++
                val candidate = text.substring(0, end)
                if (visibleCharCount(candidate) >= minVisible) {
                    return end
                }
                i = end
                continue
            }
            i++
        }
        return null
    }

    private fun findSoftSplit(text: String): Int? {
        val stripped = text.trimStart()
        val leadWs = text.length - stripped.length
        if (stripped.length <= softThreshold) return null

        val n = text.length
        for (i in leadWs until n) {
            val ch = text[i]
            if (ch !in SOFT_PUNCT) continue
            if (ch == ',' && i > 0 && i + 1 < n && text[i - 1].isDigit() && text[i + 1].isDigit()) {
                continue
            }
            val prefix = text.substring(leadWs, i + 1).trim()
            if (prefix.length >= softMin && visibleCharCount(prefix) >= minVisible) {
                return i + 1
            }
        }
        return null
    }

    private fun cleanSentence(raw: String): String {
        val cleaned = cleanTextForVoice(raw)
        return if (visibleCharCount(cleaned) == 0) "" else cleaned
    }
}

/**
 * Single ordered output item produced by [OrderedStreamingTts].
 */
data class OrderedTtsChunk(
    val seq: Int,
    val text: String,
    val audio: TtsAudio,
)

/**
 * Concurrent sentence-level TTS synthesis pool (default 2 workers) that overlaps synthesis
 * of upcoming sentences while delivering [OrderedTtsChunk] strictly in ascending sequence order
 * for gapless `AudioClipPlayer.enqueue()`.
 */
class OrderedStreamingTts(
    private val provider: TtsProvider,
    private val toneHint: String = "",
    maxConcurrency: Int = 2,
) : AutoCloseable {
    private sealed interface QueueItem {
        data class Task(val seq: Int, val text: String, val future: Future<TtsAudio>) : QueueItem
        data object Sentinel : QueueItem
    }

    private val workerCounter = AtomicInteger(1)
    private val executor: ExecutorService = Executors.newFixedThreadPool(
        maxConcurrency.coerceAtLeast(1),
        ThreadFactory { runnable ->
            Thread(runnable, "glasssoul-tts-worker-${workerCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        },
    )

    private val queue = LinkedBlockingQueue<QueueItem>()
    private val futures = CopyOnWriteArrayList<Future<TtsAudio>>()
    private val nextSeq = AtomicInteger(0)
    private val finished = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val submitLock = Any()

    val submittedCount: Int
        get() = nextSeq.get()

    /**
     * Enqueues a sentence for immediate concurrent synthesis. Returns its sequence number,
     * or `null` if blank or the stream has already been finished/cancelled.
     */
    fun submit(sentence: String): Int? {
        val cleaned = sentence.trim()
        if (cleaned.isEmpty()) return null
        synchronized(submitLock) {
            if (finished.get() || cancelled.get()) return null
            val seq = nextSeq.getAndIncrement()
            val future = executor.submit(Callable {
                provider.synthesize(cleaned, toneHint)
            })
            futures.add(future)
            queue.put(QueueItem.Task(seq, cleaned, future))
            return seq
        }
    }

    /**
     * Signals that no more sentences will be submitted so [drainOrdered] finishes cleanly.
     */
    fun finish() {
        synchronized(submitLock) {
            if (finished.compareAndSet(false, true)) {
                queue.put(QueueItem.Sentinel)
            }
        }
    }

    /**
     * Cancels all in-flight synthesis tasks and unblocks any waiting consumer.
     */
    fun cancel() {
        cancelled.set(true)
        (provider as? StreamingPcmTtsProvider)?.cancelActive()
        finish()
        for (f in futures) {
            f.cancel(true)
        }
        futures.clear()
        executor.shutdownNow()
    }

    /**
     * Blocks until [finish] (or [cancel]) and delivers every synthesized clip strictly in `seq` order.
     * If [onError] is provided, individual sentence errors are reported there without aborting later sentences;
     * otherwise the underlying exception is rethrown after cancelling pending tasks.
     */
    fun drainOrdered(
        onAudio: (OrderedTtsChunk) -> Unit,
        onError: ((seq: Int, text: String, error: Throwable) -> Unit)? = null,
    ) {
        try {
            while (!cancelled.get()) {
                val item = queue.take()
                if (item is QueueItem.Sentinel) break
                val task = item as QueueItem.Task
                try {
                    val audio = task.future.get()
                    if (!cancelled.get()) {
                        onAudio.invoke(OrderedTtsChunk(task.seq, task.text, audio))
                    }
                } catch (_: CancellationException) {
                    if (cancelled.get()) break
                } catch (e: ExecutionException) {
                    val cause = e.cause ?: e
                    if (onError != null) {
                        onError.invoke(task.seq, task.text, cause)
                    } else {
                        cancel()
                        throw cause
                    }
                }
            }
        } catch (t: Throwable) {
            cancel()
            throw t
        } finally {
            executor.shutdown()
        }
    }

    /**
     * Convenience helper that calls [finish] and collects all synthesized audio clips in strict order.
     */
    fun collectAll(): List<OrderedTtsChunk> {
        finish()
        val out = mutableListOf<OrderedTtsChunk>()
        drainOrdered(onAudio = { out.add(it) })
        return out
    }

    override fun close() {
        finish()
        executor.shutdown()
    }
}

/**
 * Ordered true-streaming PCM16 orchestrator for [StreamingPcmTtsProvider] (e.g. MiMo-V2.5-TTS).
 *
 * - Sentence #0 streams live PCM16 chunks directly to [drainOrdered]'s `onPcmChunk` callback with
 *   zero whole-sentence wait (~403ms TTFA).
 * - Sentences #1+ prefetch concurrently on background workers into per-sentence FIFO queues and
 *   begin emitting seamlessly the instant the preceding sentence completes — guaranteeing strict
 *   sentence ordering with zero overlap or cross-talk.
 */
class OrderedStreamingPcmTts(
    private val provider: StreamingPcmTtsProvider,
    private val toneHint: String = "",
    maxConcurrency: Int = 2,
    externalCancelSignal: AtomicBoolean? = null,
) : AutoCloseable {
    private sealed interface ChunkEvent {
        class Data(val bytes: ByteArray) : ChunkEvent
        class End(val summary: TtsStreamSummary?, val error: Throwable?) : ChunkEvent
    }

    private sealed interface QueueEntry {
        class SentenceStream(
            val seq: Int,
            val text: String,
            val chunks: LinkedBlockingQueue<ChunkEvent> = LinkedBlockingQueue(),
        ) : QueueEntry

        data object Sentinel : QueueEntry
    }

    private val workerCounter = AtomicInteger(1)
    private val executor: ExecutorService = Executors.newFixedThreadPool(
        maxConcurrency.coerceAtLeast(1),
        ThreadFactory { runnable ->
            Thread(runnable, "glasssoul-pcm-tts-worker-${workerCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        },
    )

    private val sentenceQueue = LinkedBlockingQueue<QueueEntry>()
    private val activeStreams = CopyOnWriteArrayList<QueueEntry.SentenceStream>()
    private val futures = CopyOnWriteArrayList<Future<*>>()
    private val nextSeq = AtomicInteger(0)
    private val finished = AtomicBoolean(false)
    private val cancelSignal = externalCancelSignal ?: AtomicBoolean(false)
    private val submitLock = Any()

    val submittedCount: Int
        get() = nextSeq.get()

    fun submit(sentence: String): Int? {
        val cleaned = sentence.trim()
        if (cleaned.isEmpty()) return null
        synchronized(submitLock) {
            if (finished.get() || cancelSignal.get()) return null
            val seq = nextSeq.getAndIncrement()
            val stream = QueueEntry.SentenceStream(seq = seq, text = cleaned)
            activeStreams.add(stream)
            sentenceQueue.put(stream)
            val future = executor.submit {
                var summary: TtsStreamSummary? = null
                var err: Throwable? = null
                try {
                    if (!cancelSignal.get()) {
                        summary = provider.synthesizePcmStream(
                            text = cleaned,
                            toneHint = toneHint,
                            onPcmChunk = { chunk ->
                                if (!cancelSignal.get() && chunk.isNotEmpty()) {
                                    stream.chunks.put(ChunkEvent.Data(chunk))
                                }
                            },
                            cancelSignal = cancelSignal,
                        )
                    }
                } catch (t: Throwable) {
                    if (!cancelSignal.get()) {
                        err = t
                    }
                } finally {
                    stream.chunks.put(ChunkEvent.End(summary, err))
                }
            }
            futures.add(future)
            return seq
        }
    }

    fun finish() {
        synchronized(submitLock) {
            if (finished.compareAndSet(false, true)) {
                sentenceQueue.put(QueueEntry.Sentinel)
            }
        }
    }

    fun cancel() {
        cancelSignal.set(true)
        provider.cancelActive()
        finish()
        for (stream in activeStreams) {
            stream.chunks.offer(ChunkEvent.End(null, null))
        }
        for (f in futures) {
            f.cancel(true)
        }
        futures.clear()
        executor.shutdownNow()
    }

    fun drainOrdered(
        onPcmChunk: (sampleRateHz: Int, pcmBytes: ByteArray) -> Unit,
        onSentenceDone: ((seq: Int, text: String, summary: TtsStreamSummary) -> Unit)? = null,
        onError: ((seq: Int, text: String, error: Throwable) -> Unit)? = null,
    ) {
        try {
            while (!cancelSignal.get()) {
                val entry = sentenceQueue.take()
                if (entry is QueueEntry.Sentinel) break
                val stream = entry as QueueEntry.SentenceStream
                try {
                    while (!cancelSignal.get()) {
                        val ev = stream.chunks.take()
                        when (ev) {
                            is ChunkEvent.Data -> {
                                if (!cancelSignal.get()) {
                                    onPcmChunk(provider.pcmSampleRateHz, ev.bytes)
                                }
                            }
                            is ChunkEvent.End -> {
                                val err = ev.error
                                if (err != null && !cancelSignal.get()) {
                                    if (onError != null) {
                                        onError(stream.seq, stream.text, err)
                                    } else {
                                        cancel()
                                        throw err
                                    }
                                } else if (ev.summary != null && !cancelSignal.get()) {
                                    onSentenceDone?.invoke(stream.seq, stream.text, ev.summary)
                                }
                                break
                            }
                        }
                    }
                } finally {
                    activeStreams.remove(stream)
                }
            }
        } catch (t: Throwable) {
            cancel()
            throw t
        } finally {
            executor.shutdown()
        }
    }

    override fun close() {
        finish()
        executor.shutdown()
    }
}
