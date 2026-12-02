package com.longerlsx.storyapp.feature.reader.tts

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderTtsProsodyTest {
    @Test
    fun onePreparedWaveformSupportsBothParagraphEndingsWithoutCuttingTheVoice() {
        val source = ReaderSpeechAudio(FloatArray(130) + floatArrayOf(0.7f, -0.5f) + FloatArray(900), 1_000)
        val paragraph = ReaderTtsProsody.prepare(source, ReaderTtsEndBoundary.PARAGRAPH)
        assertEquals(752, paragraph.samples.size)
        assertEquals(452, paragraph.shortReplyFrames)
        assertArrayEquals(FloatArray(100) + floatArrayOf(0.7f, -0.5f) + FloatArray(350),
            paragraph.samples.copyOf(paragraph.shortReplyFrames), 0f)
        assertEquals(282, ReaderTtsProsody.prepare(source, ReaderTtsEndBoundary.WEAK).shortReplyFrames)
    }

    @Test
    fun boundaryBudgetsIncludeExistingLeadingAndTrailingSilenceInsteadOfAddingAnotherPause() {
        val voice = floatArrayOf(0.2f, -0.2f)
        val source = ReaderSpeechAudio(FloatArray(500) + voice + FloatArray(1_000), 1_000)
        for ((boundary, expectedPause) in listOf(
            ReaderTtsEndBoundary.WEAK to 280,
            ReaderTtsEndBoundary.CLAUSE to 400,
            ReaderTtsEndBoundary.SENTENCE to 550,
            ReaderTtsEndBoundary.PARAGRAPH to 750,
        )) {
            val actual = ReaderTtsProsody.prepare(source, boundary)
            assertEquals(boundary.name, expectedPause + 2, actual.samples.size)
            assertArrayEquals(FloatArray(100) + voice + FloatArray(expectedPause - 100), actual.samples, 0f)
            assertEquals(1_000, actual.sampleRate)
        }
    }

    @Test
    fun aShortExistingPauseIsPreservedAndOnlyItsMissingBudgetIsPadded() {
        val original = FloatArray(20) + floatArrayOf(0.1f, -0.1f) + FloatArray(10)
        val actual = ReaderTtsProsody.prepare(ReaderSpeechAudio(original, 1_000), ReaderTtsEndBoundary.WEAK)

        assertEquals(282, actual.samples.size)
        assertArrayEquals(original, actual.samples.copyOfRange(0, original.size), 0f)
        assertArrayEquals(FloatArray(250), actual.samples.copyOfRange(original.size, actual.samples.size), 0f)
    }

    @Test
    fun quietConsonantsInsideTheEdgeGuardsAndLongInternalSilenceRemainBitForBitIntact() {
        val quietOnset = FloatArray(20) { 0.003f }
        val quietEnding = FloatArray(20) { -0.004f }
        val middle = floatArrayOf(0.2f) + FloatArray(3_000) + floatArrayOf(-0.2f)
        val source = FloatArray(200) + quietOnset + middle + quietEnding + FloatArray(300)
        val actual = ReaderTtsProsody.prepare(ReaderSpeechAudio(source, 1_000), ReaderTtsEndBoundary.WEAK)

        assertArrayEquals(FloatArray(80) + quietOnset + middle + quietEnding + FloatArray(160), actual.samples, 0f)
    }

    @Test
    fun eightyMillisecondLowLevelConsonantsAtBothEdgesSurvivePausePreparation() {
        val quietOnset = FloatArray(80) { 0.003f }
        val quietEnding = FloatArray(80) { -0.004f }
        val voice = floatArrayOf(0.2f, -0.2f)
        val source = FloatArray(300) + quietOnset + voice + quietEnding + FloatArray(300)
        val actual = ReaderTtsProsody.prepare(ReaderSpeechAudio(source, 1_000), ReaderTtsEndBoundary.WEAK)

        val firstLoudSample = actual.samples.indexOfFirst { it == 0.2f }
        assertTrue("The quiet onset must remain before the vowel", firstLoudSample >= quietOnset.size)
        assertArrayEquals(quietOnset,
            actual.samples.copyOfRange(firstLoudSample - quietOnset.size, firstLoudSample), 0f)
        assertArrayEquals(quietEnding,
            actual.samples.copyOfRange(firstLoudSample + voice.size, firstLoudSample + voice.size + quietEnding.size), 0f)
        assertEquals("Preserved weak consonants must not add a second pause", 282, actual.samples.size)
    }

    @Test
    fun samplesWithoutSufficientQuietEdgesAreNeverCutAndNoneAddsNoSilence() {
        val source = FloatArray(7) { 0.002f } + floatArrayOf(0.2f, -0.2f) + FloatArray(9) { -0.003f }
        val actual = ReaderTtsProsody.prepare(ReaderSpeechAudio(source, 1_000), ReaderTtsEndBoundary.NONE)
        assertArrayEquals(source, actual.samples, 0f)

        val voiced = floatArrayOf(0.2f, -0.2f, 0.1f)
        val padded = ReaderTtsProsody.prepare(ReaderSpeechAudio(voiced, 1_000), ReaderTtsEndBoundary.WEAK)
        assertArrayEquals(voiced, padded.samples.copyOfRange(0, 3), 0f)
        assertEquals(283, padded.samples.size)
    }

    @Test
    fun noneOnlyRetainsExistingEdgeGuardsAndNeverInventsABoundaryPause() {
        val voice = floatArrayOf(0.2f, -0.2f)
        val actual = ReaderTtsProsody.prepare(
            ReaderSpeechAudio(FloatArray(1_000) + voice + FloatArray(1_000), 1_000),
            ReaderTtsEndBoundary.NONE,
        )
        assertArrayEquals(FloatArray(100) + voice + FloatArray(100), actual.samples, 0f)
    }

    @Test
    fun anEntirelyLowLevelWaveformIsPreservedAndNeverTurnedIntoAnEmptyUnit() {
        for (level in listOf(0f, 0.004f, -0.005f)) {
            val source = FloatArray(900) { level }
            val actual = ReaderTtsProsody.prepare(ReaderSpeechAudio(source, 1_000), ReaderTtsEndBoundary.WEAK)
            assertArrayEquals(source, actual.samples, 0f)
        }
    }

    @Test
    fun thePiperSampleRateKeepsTheBudgetInMillisecondsWithRoundingAtMostOneFrame() {
        val source = ReaderSpeechAudio(FloatArray(22_050) + floatArrayOf(0.1f) + FloatArray(22_050), 22_050)
        val actual = ReaderTtsProsody.prepare(source, ReaderTtsEndBoundary.WEAK)
        assertEquals(22_050, actual.sampleRate)
        assertEquals(6_175, actual.samples.size)
        assertEquals(0.1f, actual.samples[2_205], 0f)
    }
}
