package com.longerlsx.storyapp.feature.reader.tts

import com.longerlsx.storyapp.core.model.ReaderTtsSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal sealed interface ReaderPreparedAudio
internal data class ReaderSpeechAudio(val samples: FloatArray, val sampleRate: Int) : ReaderPreparedAudio
/** Content was consumed without asking the synthesizer to manufacture an empty waveform. */
internal data object ReaderSkippedAudio : ReaderPreparedAudio

internal class ReaderTtsAudioPreparation(
    private val scope: CoroutineScope,
    private val isSilent: (ReaderTtsSegment) -> Boolean = { false },
    private val onBufferChanged: (readyBytes: Long, largestReadySegmentBytes: Long) -> Unit = { _, _ -> },
    private val generate: suspend (ReaderTtsSegment, ReaderTtsSettings) -> ReaderPreparedAudio,
) {
    private val lock = Any()
    private val synthesisMutex = Mutex()
    private var pending = emptyList<PendingAudio>()
    private var generating: PendingAudio? = null
    private var playbackRate = 1f

    fun prepareUpcoming(
        segments: List<ReaderTtsSegment>,
        settings: ReaderTtsSettings,
        retainMatchingTail: Boolean = false,
    ) {
        val requested = segments.asSequence().filterNot(isSilent).take(MAX_FUTURE_SEGMENTS).toList()
        val keys = requested.map { synthesisKey(it, settings) }
        val replaced = synchronized(lock) {
            playbackRate = settings.speechRate.coerceIn(0.5f, 2f)
            var retained = 0
            while (retained < pending.size && retained < keys.size && pending[retained].key == keys[retained]) {
                retained++
            }
            if (retainMatchingTail && retained == keys.size) {
                emptyList()
            } else {
                val obsolete = pending.drop(retained)
                pending = pending.take(retained) + (retained until requested.size).map { index ->
                    PendingAudio(keys[index], requested[index], settings)
                }
                obsolete
            }
        }
        replaced.forEach { it.discard() }
        refill()
    }

    private fun refill() {
        val (entry, work) = synchronized(lock) {
            if (generating != null || !scope.isActive || pending.any { it.failed }) return
            // The last completed segment may cross either threshold. Keep it intact and
            // admit no further work until consumption or a rate change creates a deficit.
            if (pending.sumOf { it.naturalSeconds } >= TARGET_PLAYABLE_SECONDS * playbackRate ||
                pending.sumOf { it.bytes } >= SOFT_READY_BYTES) return
            val entry = pending.firstOrNull { it.audio == null } ?: return
            val work = scope.async(start = CoroutineStart.LAZY) { prepare(entry) }
            entry.audio = work
            generating = entry
            entry to work
        }
        // No later entry captures this Deferred or its PCM. A taken in-flight entry
        // retains generation ownership, even if its old window is replaced or cleared.
        work.invokeOnCompletion {
            synchronized(lock) { generating = null }
            entry.finished.complete(Unit)
            refill()
        }
        work.start()
    }

    private suspend fun prepare(entry: PendingAudio): Result<ReaderPreparedAudio> {
        val audio = try {
            synthesize(entry.segment, entry.settings)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Report the failure only to this segment's consumer. Later PCM would
            // not extend the contiguous reserve while this failure is pending.
            synchronized(lock) { entry.failed = true }
            return Result.failure(failure)
        }
        if (audio is ReaderSpeechAudio) {
            val snapshot = synchronized(lock) {
                if (entry !in pending) return Result.success(audio)
                entry.naturalSeconds = audio.samples.size.toDouble() / audio.sampleRate
                entry.bytes = audio.samples.size.toLong() * Float.SIZE_BYTES
                pending.sumOf { it.bytes } to pending.maxOf { it.bytes }
            }
            onBufferChanged(snapshot.first, snapshot.second)
        }
        return Result.success(audio)
    }

    fun prepareNext(segment: ReaderTtsSegment, settings: ReaderTtsSettings) {
        if (isSilent(segment)) return
        prepareUpcoming(listOf(segment), settings, retainMatchingTail = true)
    }

    suspend fun takeForPlayback(
        segment: ReaderTtsSegment,
        settings: ReaderTtsSettings,
        playbackRate: Float,
        initialNextSegment: (suspend () -> ReaderTtsSegment?)? = null,
    ): ReaderPreparedAudio {
        val current = take(segment, settings)
        if (current !is ReaderSpeechAudio) return current
        val playbackMillis = current.samples.size * 1_000.0 / current.sampleRate / playbackRate.coerceIn(0.5f, 2f)
        // A conservative startup rule for tiny heads, not a prediction of device throughput.
        // Ordinary starts and previews never request the extra chapter IO or await another PCM.
        if (initialNextSegment != null && playbackMillis < 2_000) {
            val next = initialNextSegment()
            if (next != null && next.spokenText.codePointCount(0, next.spokenText.length) >
                segment.spokenText.codePointCount(0, segment.spokenText.length) * 2
            ) {
                val key = synthesisKey(next, settings)
                fun matching() = synchronized(lock) { pending.firstOrNull()?.takeIf { it.key == key } }
                // Preserve any already matching successors while waiting for this head.
                if (matching() == null) prepareNext(next, settings)
                // Joining does not consume the PCM or report a future synthesis failure early.
                // stop() invalidates/cancels the consumer before clearing preparation.
                matching()?.finished?.join()
                currentCoroutineContext().ensureActive()
            }
        }
        return current
    }

    suspend fun take(segment: ReaderTtsSegment, settings: ReaderTtsSettings): ReaderPreparedAudio {
        // A source-only unit must not evict the audible successor prepared past it.
        if (isSilent(segment)) return ReaderSkippedAudio
        val key = synthesisKey(segment, settings)
        val (prepared, obsolete) = synchronized(lock) {
            val first = pending.firstOrNull()
            if (first?.key == key) {
                pending = pending.drop(1)
                first to emptyList()
            } else {
                val obsolete = pending
                pending = emptyList()
                null to obsolete
            }
        }
        obsolete.forEach { it.discard() }
        val work = prepared?.audio
        return try {
            work?.await()?.getOrThrow() ?: synthesize(segment, settings)
        } catch (cancelled: CancellationException) {
            // Ownership passed to this consumer; clear() must not cancel audio already taken.
            work?.cancel()
            throw cancelled
        } finally {
            if (work == null) prepared?.finished?.complete(Unit)
            refill()
        }
    }

    fun clear() {
        val previous = synchronized(lock) { pending.also { pending = emptyList() } }
        previous.forEach { it.discard() }
    }

    private suspend fun synthesize(segment: ReaderTtsSegment, settings: ReaderTtsSettings): ReaderPreparedAudio =
        synthesisMutex.withLock { generate(segment, settings.copy(speechRate = 1f)) }

    private fun synthesisKey(segment: ReaderTtsSegment, settings: ReaderTtsSettings) = SynthesisKey(
        spokenText = segment.spokenText,
        numberReadingHints = segment.numberReadingHints,
        endBoundary = segment.endBoundary,
        decorationAlreadyClassified = segment.decorationAlreadyClassified,
        voiceName = settings.voiceName,
    )

    private data class SynthesisKey(
        val spokenText: String,
        val numberReadingHints: List<ReaderTtsNumberReadingHint>,
        val endBoundary: ReaderTtsEndBoundary,
        val decorationAlreadyClassified: Boolean,
        val voiceName: String?,
    )

    private class PendingAudio(
        val key: SynthesisKey,
        val segment: ReaderTtsSegment,
        val settings: ReaderTtsSettings,
    ) {
        var audio: Deferred<Result<ReaderPreparedAudio>>? = null
        val finished = CompletableDeferred<Unit>()
        var bytes = 0L
        var naturalSeconds = 0.0
        var failed = false

        fun discard() {
            audio?.cancel()
            finished.complete(Unit)
        }
    }

    companion object {
        const val MAX_FUTURE_SEGMENTS = 8
        private const val TARGET_PLAYABLE_SECONDS = 12.0
        private const val SOFT_READY_BYTES = 8L * 1024 * 1024
    }
}
