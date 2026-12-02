package com.longerlsx.storyapp.feature.reader.tts

import kotlin.math.abs
import kotlin.math.roundToInt

/** Boundary-only PCM preparation; internal samples are never searched or edited. */
internal object ReaderTtsProsody {
    private const val QUIET_AMPLITUDE = 0.005f
    // Held-out Piper speech contains weak consonant energy about 72 ms before
    // the louder vowel. Keep a margin around both edges instead of cutting it.
    private const val EDGE_GUARD_MILLIS = 100

    fun prepare(audio: ReaderSpeechAudio, endBoundary: ReaderTtsEndBoundary): ReaderSpeechAudio {
        require(audio.sampleRate > 0)
        val samples = audio.samples
        var firstVoice = 0
        while (firstVoice < samples.size && abs(samples[firstVoice]) <= QUIET_AMPLITUDE) firstVoice++
        // A quiet waveform is not evidence of NoSpeech. Preserve it for the caller;
        // deleting it could erase a low-level voice or hide a synthesis problem.
        if (firstVoice == samples.size) return audio
        var voiceEnd = samples.size
        while (voiceEnd > firstVoice && abs(samples[voiceEnd - 1]) <= QUIET_AMPLITUDE) voiceEnd--

        fun frames(milliseconds: Int) = (audio.sampleRate.toDouble() * milliseconds / 1_000).roundToInt()
        val guard = frames(EDGE_GUARD_MILLIS)
        val keptLeading = minOf(firstVoice, guard)
        val existingTrailing = samples.size - voiceEnd
        val pauseMillis = when (endBoundary) {
            ReaderTtsEndBoundary.NONE -> 0
            ReaderTtsEndBoundary.WEAK -> 280
            ReaderTtsEndBoundary.CLAUSE -> 400
            ReaderTtsEndBoundary.SENTENCE -> 550
            ReaderTtsEndBoundary.PARAGRAPH -> 750
        }
        val keptTrailing = if (endBoundary == ReaderTtsEndBoundary.NONE) {
            minOf(existingTrailing, guard)
        } else {
            // The total budget includes silence already kept at this unit's start.
            // Adjacent units retain at most one guard of leading silence; no sleeps
            // or another fixed pause are added by this helper.
            maxOf(frames(pauseMillis) - keptLeading, minOf(existingTrailing, guard))
        }
        val from = firstVoice - keptLeading
        val size = voiceEnd - from + keptTrailing
        val shortReplyFrames = if (endBoundary == ReaderTtsEndBoundary.PARAGRAPH) {
            voiceEnd - from + maxOf(frames(450) - keptLeading, minOf(existingTrailing, guard))
        } else size
        if (from == 0 && keptTrailing == existingTrailing) return audio.copy(shortReplyFrames = shortReplyFrames)
        val retainedEnd = voiceEnd + minOf(existingTrailing, keptTrailing)
        val output = FloatArray(size)
        // Copy the full voiced interior, including any long silence or quiet
        // consonants inside it. Only the consecutive outer edges may be shortened.
        samples.copyInto(output, destinationOffset = 0, startIndex = from, endIndex = retainedEnd)
        return ReaderSpeechAudio(output, audio.sampleRate, shortReplyFrames)
    }
}
