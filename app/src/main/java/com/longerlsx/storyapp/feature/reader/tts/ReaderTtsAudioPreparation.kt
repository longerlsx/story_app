package com.longerlsx.storyapp.feature.reader.tts

import com.longerlsx.storyapp.core.model.ReaderTtsSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class ReaderSpeechAudio(
    val samples: FloatArray,
    val sampleRate: Int,
    val shortReplyFrames: Int = samples.size,
)

internal data class ReaderAudioChunk(val audio: ReaderSpeechAudio, val isLast: Boolean) {
    fun frames(shortReplyPause: Boolean): Int =
        if (isLast && shortReplyPause) audio.shortReplyFrames else audio.samples.size
}

/** Generate exactly one native subclause. Null is reserved for an entirely silent sentence. */
internal fun interface ReaderAudioChunkSource {
    suspend fun next(): ReaderAudioChunk?
}

internal interface ReaderAudioStream {
    /** Null while the next block is cooking. A failed block throws its original error. */
    fun peek(): ReaderAudioChunk?
    /** The audio track accepted every effective frame of the block returned by peek. */
    fun releaseChunk()
    fun close()
}

internal class ReaderTtsAudioPreparation(
    private val scope: CoroutineScope,
    private val isSilent: (ReaderTtsSegment) -> Boolean = { false },
    private val onBufferChanged: (readyBytes: Long, largestReadySegmentBytes: Long) -> Unit = { _, _ -> },
    private val openSource: suspend (ReaderTtsSegment, ReaderTtsSettings) -> ReaderAudioChunkSource,
) {
    private val lock = Any()
    private var pending = emptyList<Entry>()
    private var current: Entry? = null
    private var worker: Job? = null
    private var generating: Entry? = null
    private var playbackRate = 1f
    private var undoAudio: Entry? = null
    private var undoExpiry: Job? = null

    fun prepareUpcoming(
        segments: List<ReaderTtsSegment>,
        settings: ReaderTtsSettings,
        retainMatchingTail: Boolean = false,
        completeThroughChapter: Int? = null,
        afterRuleEdit: Boolean = false,
    ) {
        val requested = segments.asSequence().filterNot(isSilent).take(MAX_FUTURE_SEGMENTS).toList()
        val keys = requested.map { synthesisKey(it, settings) }
        synchronized(lock) {
            playbackRate = settings.speechRate.coerceIn(0.5f, 2f)
            if (undoAudio?.key?.voiceName != settings.voiceName) discardUndoLocked()
            if (retainMatchingTail && keys.size <= pending.size && keys.indices.all { pending[it].key == keys[it] }) {
                requested.forEachIndexed { index, segment -> pending[index].segment = segment }
            } else {
                val unused = pending.toMutableList()
                val updated = keys.mapIndexedTo(mutableListOf()) { index, key ->
                    val found = unused.indexOfFirst { it.key == key }
                    val entry = if (found >= 0) unused.removeAt(found) else
                        restoreUndoLocked(key) ?: Entry(key, requested[index], settings)
                    // Same natural PCM can acquire a different neighbor after editing text.
                    entry.segment = requested[index]
                    entry
                }
                if (completeThroughChapter != null) {
                    val remaining = unused.iterator()
                    while (remaining.hasNext() && updated.size < MAX_FUTURE_SEGMENTS) {
                        val entry = remaining.next()
                        if (entry.segment.chapterIndex > completeThroughChapter && entry.started &&
                            entry.failure == null && entry.key.voiceName == settings.voiceName) {
                            updated += entry
                            remaining.remove()
                        }
                    }
                }
                pending = updated
                if (afterRuleEdit && undoAudio == null) {
                    val removed = unused.firstOrNull {
                        it.finished && it.bytes > 0 && it.key.voiceName == settings.voiceName
                    }
                    if (removed != null) {
                        unused.remove(removed)
                        undoAudio = removed
                        undoExpiry = scope.launch {
                            delay(5_000)
                            synchronized(lock) {
                                if (undoAudio === removed) {
                                    discardUndoLocked()
                                    reportBufferLocked()
                                }
                            }
                            refill()
                        }
                    }
                }
                unused.forEach(::discardLocked)
                trimUndoLocked()
            }
            reportBufferLocked()
        }
        refill()
    }

    fun prepareNext(segment: ReaderTtsSegment, settings: ReaderTtsSettings) =
        prepareUpcoming(listOf(segment), settings, retainMatchingTail = true)

    suspend fun openForPlayback(
        segment: ReaderTtsSegment,
        settings: ReaderTtsSettings,
        playbackRate: Float,
        initialNextSegment: (suspend () -> ReaderTtsSegment?)? = null,
    ): ReaderAudioStream? {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        if (isSilent(segment)) {
            clearUndo()
            return null
        }
        val key = synthesisKey(segment, settings)
        val entry = synchronized(lock) {
            caller.ensureActive()
            val head = pending.firstOrNull()
            val restored = restoreUndoLocked(key)
            discardUndoLocked()
            current?.let(::discardLocked)
            val claimed = when {
                head?.key == key -> {
                    restored?.let(::discardLocked)
                    pending = pending.drop(1)
                    head
                }
                restored != null -> restored
                else -> {
                    val obsolete = pending
                    pending = emptyList()
                    obsolete.forEach(::discardLocked)
                    Entry(key, segment, settings)
                }
            }
            claimed.segment = segment
            current = claimed
            reportBufferLocked()
            claimed
        }
        val stream = Stream(entry)
        try {
            refill()
            entry.firstReady.await()
            val first = stream.peek()
            if (first == null) {
                stream.close()
                return null
            }
            val actualRate = playbackRate.coerceIn(0.5f, 2f)
            val playableSeconds = first.frames(segment.shortReplyPause) / first.audio.sampleRate.toDouble() / actualRate
            if (initialNextSegment != null && playableSeconds < 2.0) {
                if (first.isLast) {
                    val next = initialNextSegment()
                    if (next != null && next.spokenText.codePointCount(0, next.spokenText.length) >
                        segment.spokenText.codePointCount(0, segment.spokenText.length) * 2) {
                        waitForFirstFutureChunk(entry, next, settings)
                    }
                } else if (actualRate == 2f) {
                    waitForSecondChunk(entry)
                }
            }
            return stream
        } catch (failure: Throwable) {
            stream.close()
            throw failure
        }
    }

    /** A fast cold/rebuilt start can spend its tiny first block before the second native call returns. */
    private suspend fun waitForSecondChunk(entry: Entry) {
        val ready = synchronized(lock) {
            entry.checkUsable()
            // Only the writer can free the first block. Return it immediately if it owns the whole budget.
            if (entry.chunks.size >= 2 || entry.bytes >= SOFT_READY_BYTES) return
            CompletableDeferred<Unit>().also { entry.waitingForSecond = it }
        }
        ready.await()
        synchronized(lock) { entry.checkUsable() }
    }

    private suspend fun waitForFirstFutureChunk(owner: Entry, segment: ReaderTtsSegment, settings: ReaderTtsSettings) {
        val caller = currentCoroutineContext()
        val key = synthesisKey(segment, settings)
        val ready = synchronized(lock) {
            caller.ensureActive()
            if (current !== owner) return
            if (pending.firstOrNull()?.key != key) prepareNext(segment, settings)
            val target = pending.firstOrNull()?.takeIf { it.key == key } ?: return
            // This sealed, one-block head cannot grow. An old native call may still
            // occupy the worker, but every byte beyond the head and target is evictable.
            target.firstReady.takeIf { target.started || owner.bytes < SOFT_READY_BYTES }
        }
        ready?.await()
    }

    /** At most one producer runs. Select the owner again at every native-call boundary. */
    private fun refill() {
        val work = synchronized(lock) {
            if (worker != null || !scope.isActive) return
            val entry = nextEntryLocked() ?: return
            entry.started = true
            generating = entry
            scope.launch(start = CoroutineStart.LAZY) { generateOne(entry) }.also { worker = it }
        }
        work.invokeOnCompletion {
            synchronized(lock) {
                if (worker === work) {
                    worker = null
                    generating = null
                }
            }
            refill()
        }
        work.start()
    }

    private fun nextEntryLocked(): Entry? {
        val active = current
        if (active?.failure != null) return null
        if (active != null && !active.finished && !active.discarded) {
            return active.takeIf { hasSpaceLocked(firstEvictable = 0) }
        }

        var readySeconds = 0.0
        for ((index, entry) in pending.withIndex()) {
            if (entry.failure != null || entry.discarded) return null
            readySeconds += entry.readySeconds()
            if (readySeconds >= TARGET_PLAYABLE_SECONDS * playbackRate) return null
            if (!entry.finished) {
                trimUndoLocked(admitting = true)
                return entry.takeIf { hasSpaceLocked(firstEvictable = index + 1) }
            }
        }
        return null
    }

    /** Only audio beyond the missing block is replaceable. Never evict a usable prefix. */
    private fun hasSpaceLocked(firstEvictable: Int): Boolean {
        if (residentBytesLocked() < SOFT_READY_BYTES) return true
        discardUndoLocked()
        val retained = residentBytesLocked()
        if (retained < SOFT_READY_BYTES) return true
        val suffix = pending.subList(firstEvictable, pending.size)
        if (retained - suffix.sumOf { it.bytes } >= SOFT_READY_BYTES) return false
        // A restored sentence may split a full but now discontinuous cache.
        // Generate the near gap while the listener can still hear the current sentence.
        val updated = pending.toMutableList()
        var bytes = retained
        for (index in updated.lastIndex downTo firstEvictable) {
            if (bytes < SOFT_READY_BYTES) break
            val far = updated[index]
            if (far.bytes == 0L) continue
            updated[index] = Entry(far.key, far.segment, far.settings)
            bytes -= far.bytes
            discardLocked(far)
        }
        pending = updated
        reportBufferLocked()
        return true
    }

    private suspend fun generateOne(entry: Entry) {
        try {
            val (previous, segment) = synchronized(lock) { entry.source to entry.segment }
            val source = previous ?: openSource(segment, entry.settings.copy(speechRate = 1f))
            val chunk = source.next()
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                if (entry.discarded) return
                check(chunk != null || previous == null) { "离线声音未生成最后一个音块，请重试" }
                if (chunk != null) {
                    entry.chunks.addLast(chunk)
                    entry.bytes += chunk.audio.samples.size.toLong() * Float.SIZE_BYTES
                }
                entry.finished = chunk?.isLast != false
                entry.source = source.takeUnless { entry.finished }
                trimUndoLocked()
                reportBufferLocked()
                entry.signalChange()
            }
        } catch (failure: Exception) {
            synchronized(lock) {
                if (!entry.discarded) {
                    entry.failure = failure
                    entry.source = null
                    entry.signalChange()
                }
            }
        }
    }

    private inner class Stream(private val entry: Entry) : ReaderAudioStream {
        override fun peek(): ReaderAudioChunk? = synchronized(lock) {
            entry.checkUsable()
            entry.chunks.firstOrNull()
        }

        override fun releaseChunk() {
            synchronized(lock) {
                if (entry.discarded) return
                val chunk = entry.chunks.removeFirst()
                entry.bytes -= chunk.audio.samples.size.toLong() * Float.SIZE_BYTES
                reportBufferLocked()
            }
            refill()
        }

        override fun close() {
            synchronized(lock) {
                if (current === entry) current = null
                discardLocked(entry)
                reportBufferLocked()
            }
            refill()
        }
    }

    fun clear() {
        synchronized(lock) {
            discardUndoLocked()
            val previous = pending
            pending = emptyList()
            previous.forEach(::discardLocked)
            reportBufferLocked()
        }
    }

    fun clearUndo() {
        synchronized(lock) {
            discardUndoLocked()
            reportBufferLocked()
        }
        refill()
    }

    private fun restoreUndoLocked(key: SynthesisKey): Entry? =
        undoAudio?.takeIf { it.key == key }?.also { detachUndoLocked() }

    private fun detachUndoLocked() {
        undoAudio = null
        undoExpiry?.cancel()
        undoExpiry = null
    }

    private fun discardUndoLocked() {
        val undo = undoAudio ?: return
        detachUndoLocked()
        discardLocked(undo)
    }

    private fun trimUndoLocked(admitting: Boolean = false) {
        if (undoAudio == null) return
        val ready = pending.count { it.bytes > 0 } + if (admitting) 1 else 0
        if (ready >= MAX_FUTURE_SEGMENTS || residentBytesLocked() >= SOFT_READY_BYTES) discardUndoLocked()
    }

    private fun discardLocked(entry: Entry) {
        entry.discarded = true
        entry.chunks.clear()
        entry.source = null
        entry.bytes = 0L
        entry.signalChange()
        if (generating === entry) worker?.cancel()
    }

    private fun residentBytesLocked() = pending.sumOf { it.bytes } + (current?.bytes ?: 0L) + (undoAudio?.bytes ?: 0L)

    private var lastBytes = 0L
    private var lastLargest = 0L
    private fun reportBufferLocked() {
        val total = residentBytesLocked()
        val largest = maxOf(pending.maxOfOrNull { it.bytes } ?: 0L, current?.bytes ?: 0L, undoAudio?.bytes ?: 0L)
        if (lastBytes == total && lastLargest == largest) return
        lastBytes = total
        lastLargest = largest
        onBufferChanged(total, largest)
    }

    private class Entry(val key: SynthesisKey, var segment: ReaderTtsSegment, val settings: ReaderTtsSettings) {
        val chunks = ArrayDeque<ReaderAudioChunk>()
        val firstReady = CompletableDeferred<Unit>()
        var waitingForSecond: CompletableDeferred<Unit>? = null
        var source: ReaderAudioChunkSource? = null
        var bytes = 0L
        var started = false
        var finished = false
        var discarded = false
        var failure: Exception? = null

        fun signalChange() {
            val waiting = waitingForSecond
            waitingForSecond = null
            waiting?.complete(Unit)
            firstReady.complete(Unit)
        }

        fun checkUsable() {
            if (discarded) throw CancellationException("Superseded speech")
            failure?.let { throw it }
        }

        fun readySeconds() = chunks.sumOf { it.frames(segment.shortReplyPause).toDouble() / it.audio.sampleRate }
    }

    private fun synthesisKey(segment: ReaderTtsSegment, settings: ReaderTtsSettings) = SynthesisKey(
        segment.spokenText, segment.numberReadingHints, segment.endBoundary, segment.decorationAlreadyClassified, settings.voiceName,
    )

    private data class SynthesisKey(
        val spokenText: String,
        val numberReadingHints: List<ReaderTtsNumberReadingHint>,
        val endBoundary: ReaderTtsEndBoundary,
        val decorationAlreadyClassified: Boolean,
        val voiceName: String?,
    )

    companion object {
        const val MAX_FUTURE_SEGMENTS = 24
        private const val TARGET_PLAYABLE_SECONDS = 12.0
        private const val SOFT_READY_BYTES = 8L * 1024 * 1024
    }
}
