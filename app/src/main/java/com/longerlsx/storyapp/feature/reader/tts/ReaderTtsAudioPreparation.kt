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

internal sealed interface ReaderPreparedAudio
internal data class ReaderSpeechAudio(val samples: FloatArray, val sampleRate: Int) : ReaderPreparedAudio
/** Content was consumed without asking the synthesizer to manufacture an empty waveform. */
internal data object ReaderSkippedAudio : ReaderPreparedAudio

internal class ReaderTtsAudioPreparation(
    private val scope: CoroutineScope,
    private val isSilent: (ReaderTtsSegment) -> Boolean = { false },
    private val generate: suspend (ReaderTtsSegment, ReaderTtsSettings) -> ReaderPreparedAudio,
) {
    private val lock = Any()
    private var pending = emptyList<PendingAudio>()

    fun prepareUpcoming(segments: List<ReaderTtsSegment>, settings: ReaderTtsSettings) {
        prepareWindow(segments, settings, retainMatchingTail = false)
    }

    private fun prepareWindow(
        segments: List<ReaderTtsSegment>,
        settings: ReaderTtsSettings,
        retainMatchingTail: Boolean,
    ) {
        val requested = segments.asSequence().filterNot(isSilent).take(2).toList()
        val keys = requested.map { synthesisKey(it, settings) }
        val (replaced, added) = synchronized(lock) {
            // A known head may arrive before next-chapter IO. Do not discard a
            // matching ready tail merely because that partial update knows less.
            if (retainMatchingTail && keys.size == 1 && pending.firstOrNull()?.key == keys[0]) return
            var retained = 0
            while (retained < pending.size && retained < keys.size && pending[retained].key == keys[retained]) {
                retained++
            }
            val next = pending.take(retained).toMutableList()
            val replaced = pending.drop(retained)
            for (index in retained until requested.size) {
                val segment = requested[index]
                // A successor needs only completion, never its predecessor's PCM.
                // LAZY retains its coroutine captures even after completion, so
                // linking audio Deferreds here would keep every consumed buffer.
                val preceding = next.lastOrNull()?.finished
                val finished = CompletableDeferred<Unit>()
                // LAZY prevents even an immediate dispatcher from generating under the lock.
                val audio = scope.async(start = CoroutineStart.LAZY) {
                    // Finish the first unit before generating the second, without waiting for playback.
                    preceding?.await()
                    currentCoroutineContext().ensureActive()
                    try {
                        Result.success(generate(segment, settings))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        // Preparing a later sentence must not fail the currently playing one.
                        Result.failure(failure)
                    }
                }
                // Also release the sequencing gate on failure or cancellation
                // before a LAZY body starts. The signal has no audio/job parent.
                audio.invokeOnCompletion { finished.complete(Unit) }
                next += PendingAudio(keys[index], audio, finished)
            }
            pending = next
            replaced to next.drop(retained)
        }
        replaced.forEach { it.audio.cancel() }
        added.forEach { it.audio.start() }
    }

    fun prepareNext(segment: ReaderTtsSegment, settings: ReaderTtsSettings) {
        if (isSilent(segment)) return
        prepareWindow(listOf(segment), settings, retainMatchingTail = true)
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
                // Preserve an already matching two-unit window, including its second unit.
                if (matching() == null) prepareNext(next, settings)
                // Joining does not consume the PCM or report a future synthesis failure early.
                // stop() invalidates/cancels the consumer before clearing preparation.
                matching()?.audio?.join()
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
        obsolete.forEach { it.audio.cancel() }
        if (prepared == null) {
            // Current-sentence generation belongs to the caller and inherits its cancellation.
            return generate(segment, settings)
        }
        return try {
            prepared.audio.await().getOrThrow()
        } catch (cancelled: CancellationException) {
            // Ownership passed to this consumer; clear() must not cancel audio already taken.
            prepared.audio.cancel()
            throw cancelled
        }
    }

    fun clear() {
        val previous = synchronized(lock) { pending.also { pending = emptyList() } }
        previous.forEach { it.audio.cancel() }
    }

    private fun synthesisKey(segment: ReaderTtsSegment, settings: ReaderTtsSettings) = SynthesisKey(
        spokenText = segment.spokenText,
        numberReadingHints = segment.numberReadingHints,
        endBoundary = segment.endBoundary,
        decorationAlreadyClassified = segment.decorationAlreadyClassified,
        voiceName = settings.voiceName,
        speechRate = settings.speechRate,
    )

    private data class SynthesisKey(
        val spokenText: String,
        val numberReadingHints: List<ReaderTtsNumberReadingHint>,
        val endBoundary: ReaderTtsEndBoundary,
        val decorationAlreadyClassified: Boolean,
        val voiceName: String?,
        val speechRate: Float,
    )
    private data class PendingAudio(
        val key: SynthesisKey,
        val audio: Deferred<Result<ReaderPreparedAudio>>,
        val finished: CompletableDeferred<Unit>,
    )
}
