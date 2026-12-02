package com.longerlsx.storyapp.feature.reader.tts

import com.longerlsx.storyapp.core.model.ReaderTtsSettings

interface ReaderTtsEngine {
    suspend fun initialize(): Result<List<ReaderTtsVoiceOption>>

    fun applySettings(settings: ReaderTtsSettings)

    /** Read-only content check for bounded startup lookahead; never synthesizes or consumes. */
    fun hasSpeech(segment: ReaderTtsSegment): Boolean = true

    fun canReadShortReply(segment: ReaderTtsSegment): Boolean = true

    /** Rule edits may change the next paragraph before the current ending is written. */
    fun updateShortReplyPause(utteranceId: String, enabled: Boolean) = Unit

    fun speak(
        utteranceId: String,
        segment: ReaderTtsSegment,
    ): Boolean

    /** Initial/rebuilt playback may request one successor after measuring its first PCM. */
    fun speak(
        utteranceId: String,
        segment: ReaderTtsSegment,
        initialNextSegment: suspend () -> ReaderTtsSegment?,
    ): Boolean = speak(utteranceId, segment)

    /** Ensure this head is ready without discarding an already matching prepared tail. Never plays. */
    fun prepareNext(segment: ReaderTtsSegment) = Unit

    /** Supply ordered candidates. A partial chapter update can keep a matching prepared tail. */
    fun prepareUpcoming(segments: List<ReaderTtsSegment>, retainMatchingTail: Boolean = false) {
        segments.firstOrNull()?.let(::prepareNext)
    }

    /** Rule edits can restore recently removed PCM. A chapter prefix awaits its neighbor. */
    fun prepareAfterTextChange(segments: List<ReaderTtsSegment>, completeThroughChapter: Int? = null) =
        prepareUpcoming(segments, retainMatchingTail = completeThroughChapter != null)

    /** Retain current audio and bounded preparation while temporary audio focus is absent. */
    fun pauseForAudioFocus(): Boolean = false

    /** Continue the retained audio; false asks the service to rebuild from its saved boundary. */
    fun resumeAfterAudioFocus(): Boolean = false

    fun stop()

    /** Interrupt a now-hidden utterance; the replacement queue will reconcile future PCM. */
    fun interruptForTextChange() = stop()

    fun shutdown()

    interface Callback {
        fun onUtteranceStarted(utteranceId: String)

        fun onUtteranceRangeStart(
            utteranceId: String,
            start: Int,
            end: Int,
        )

        fun onUtteranceCompleted(utteranceId: String)

        /** An unreadable source unit was consumed; no audio started or completed. */
        fun onUtteranceSkipped(utteranceId: String) = onUtteranceCompleted(utteranceId)

        fun onUtteranceError(
            utteranceId: String,
            message: String,
        )
    }
}
