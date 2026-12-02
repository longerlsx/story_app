package com.longerlsx.storyapp.feature.reader.tts

import com.longerlsx.storyapp.core.model.ReaderTtsSettings
import com.longerlsx.storyapp.core.model.ReaderTtsTimerPreset
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderTtsAudioPreparationTest {
    private val ReaderSpeechAudio?.samples get() = requireNotNull(this).samples
    private val ReaderSpeechAudio?.sampleRate get() = requireNotNull(this).sampleRate
    private val next = ReaderTtsSegment(2, 40, 44, "下一句话")
    private val settings = ReaderTtsSettings(voiceName = "male-a", speechRate = 1f)

    private fun singleBlockPreparation(
        scope: CoroutineScope,
        isSilent: (ReaderTtsSegment) -> Boolean = { false },
        onBufferChanged: (Long, Long) -> Unit = { _, _ -> },
        generate: suspend (ReaderTtsSegment, ReaderTtsSettings) -> ReaderSpeechAudio?,
    ) = ReaderTtsAudioPreparation(scope, isSilent, onBufferChanged) { segment, selected ->
        ReaderAudioChunkSource { generate(segment, selected)?.let { ReaderAudioChunk(it, isLast = true) } }
    }

    private suspend fun ReaderTtsAudioPreparation.take(segment: ReaderTtsSegment, settings: ReaderTtsSettings) =
        takeForPlayback(segment, settings, settings.speechRate)

    private suspend fun ReaderTtsAudioPreparation.takeForPlayback(
        segment: ReaderTtsSegment,
        settings: ReaderTtsSettings,
        rate: Float,
        initialNextSegment: (suspend () -> ReaderTtsSegment?)? = null,
    ): ReaderSpeechAudio? {
        val stream = openForPlayback(segment, settings, rate, initialNextSegment) ?: return null
        return try {
            val chunk = requireNotNull(stream.peek())
            check(chunk.isLast)
            stream.releaseChunk()
            chunk.audio
        } finally {
            stream.close()
        }
    }

    @Test
    fun takingPartlyGeneratedSpeechKeepsItsProducerAndOrderedBlocks() = runTest {
        val nextReady = CompletableDeferred<Unit>()
        val following = next.copy(spokenText = "随后读这句话")
        val calls = mutableListOf<String>()
        val preparation = ReaderTtsAudioPreparation(backgroundScope) { segment, _ ->
            var number = 0
            ReaderAudioChunkSource {
                number++
                calls += "${segment.spokenText}/$number"
                if (segment == next && number == 2) nextReady.await()
                ReaderAudioChunk(ReaderSpeechAudio(floatArrayOf(number.toFloat()), 1_000), number == 3 || segment == following)
            }
        }
        preparation.prepareUpcoming(listOf(next, following), settings)
        runCurrent()
        val stream = requireNotNull(preparation.openForPlayback(next, settings, 1f))
        val heard = mutableListOf<Float>()
        heard += requireNotNull(stream.peek()).audio.samples.single()
        stream.releaseChunk()
        assertNull(stream.peek())
        nextReady.complete(Unit)
        runCurrent()
        repeat(2) {
            heard += requireNotNull(stream.peek()).audio.samples.single()
            stream.releaseChunk()
        }
        stream.close()
        assertEquals(listOf(1f, 2f, 3f), heard)
        assertEquals(listOf("下一句话/1", "下一句话/2", "下一句话/3", "随后读这句话/1"), calls)
    }

    @Test
    fun tinyHeadWaitsForItsNeighborEvenWhenObsoleteNativeWorkIsStillReturning() = runTest {
        val obsolete = next.copy(spokenText = "已被屏蔽的后句")
        val following = next.copy(spokenText = "现在应该朗读的下一句长正文。")
        val oldNativeReturn = CompletableDeferred<Unit>()
        val nextChunkReady = CompletableDeferred<Unit>()
        val calls = mutableListOf<ReaderTtsSegment>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            calls += segment
            if (segment == obsolete) withContext(NonCancellable) { oldNativeReturn.await() }
            if (segment == following) nextChunkReady.await()
            ReaderSpeechAudio(floatArrayOf(1f), 1_000)
        }
        preparation.prepareUpcoming(listOf(next, obsolete), settings)
        runCurrent()
        assertEquals(listOf(next, obsolete), calls)
        val startup = async { preparation.takeForPlayback(next, settings, 1f) { following } }
        runCurrent()
        val returnedBehindOldWorker = startup.isCompleted
        oldNativeReturn.complete(Unit)
        runCurrent()
        val returnedBeforeNewPcm = startup.isCompleted
        nextChunkReady.complete(Unit)
        assertEquals(1, startup.await().samples.size)
        assertFalse("The old inference is still occupying the producer", returnedBehindOldWorker)
        assertFalse("The admitted replacement has not supplied its first block", returnedBeforeNewPcm)
        assertEquals(listOf(next, obsolete, following), calls)
    }

    @Test
    fun tinyHeadWaitsOnlyForTheFirstFutureChunkAndAMultiblockHeadSkipsTheBarrier() = runTest {
        val future = next.copy(spokenText = "这是一句很长很长的后续正文。")
        val tail = CompletableDeferred<Unit>()
        val preparation = ReaderTtsAudioPreparation(backgroundScope) { segment, _ ->
            var first = true
            ReaderAudioChunkSource {
                val last = segment == next || !first
                if (!first) tail.await()
                first = false
                ReaderAudioChunk(ReaderSpeechAudio(floatArrayOf(1f), 1_000), last)
            }
        }
        val starting = async { requireNotNull(preparation.openForPlayback(next, settings, 1f) { future }) }
        runCurrent()
        assertTrue("The neighbor's second inference must not delay the first voice", starting.isCompleted)
        starting.await().close()
        val long = requireNotNull(preparation.openForPlayback(future, settings, 1f) {
            error("A multi-block head must start as soon as its own first block is ready")
        })
        assertFalse(requireNotNull(long.peek()).isLast)
        long.releaseChunk()
        tail.complete(Unit)
        runCurrent()
        assertTrue(requireNotNull(long.peek()).isLast)
        long.releaseChunk()
        long.close()
    }

    private fun threeBlockPreparation(
        scope: CoroutineScope,
        first: ReaderSpeechAudio = ReaderSpeechAudio(floatArrayOf(1f), 1_000),
        beforeBlock: suspend (ReaderTtsSegment, Int) -> Unit,
    ) = ReaderTtsAudioPreparation(scope) { segment, _ ->
        var number = 0
        ReaderAudioChunkSource {
            beforeBlock(segment, ++number)
            val audio = if (number == 1) first else ReaderSpeechAudio(floatArrayOf(number.toFloat()), 1_000)
            ReaderAudioChunk(audio, isLast = number == 3)
        }
    }

    @Test
    fun twoTimesInitialShortFirstBlockWaitsForSecondButNotThird() = runTest {
        val second = CompletableDeferred<Unit>()
        val third = CompletableDeferred<Unit>()
        val prep = threeBlockPreparation(backgroundScope) { _, number ->
            if (number == 2) second.await()
            if (number == 3) third.await()
        }
        val starting = async { requireNotNull(prep.openForPlayback(next, settings, 2f) {
            error("This guard needs audio from the current sentence only")
        }) }
        runCurrent()
        val returnedBeforeSecond = starting.isCompleted
        second.complete(Unit)
        runCurrent()
        assertTrue("The third call cannot hold up startup", starting.isCompleted)
        val stream = starting.await()
        assertEquals(1f, requireNotNull(stream.peek()).audio.samples.single(), 0f)
        stream.releaseChunk()
        assertEquals(2f, requireNotNull(stream.peek()).audio.samples.single(), 0f)
        stream.close()
        assertFalse("The short first block needs the next block buffered before playback", returnedBeforeSecond)
    }

    @Test
    fun naturalHandoffsSlowerStartsAndLongOrMemoryBoundFirstBlocksKeepImmediateStartup() = runTest {
        suspend fun checkStart(rate: Float, initial: Boolean, first: ReaderSpeechAudio) {
            val second = CompletableDeferred<Unit>()
            val prep = threeBlockPreparation(backgroundScope, first) { _, number -> if (number == 2) second.await() }
            val initialNext: (suspend () -> ReaderTtsSegment?)? = if (initial) ({ null }) else null
            val starting = async { requireNotNull(prep.openForPlayback(next, settings, rate, initialNext)) }
            runCurrent()
            assertTrue("initial=$initial rate=$rate frames=${first.samples.size}", starting.isCompleted)
            val stream = starting.await()
            stream.releaseChunk()
            second.complete(Unit)
            runCurrent()
            assertEquals(2f, requireNotNull(stream.peek()).audio.samples.single(), 0f)
            stream.close()
        }
        val tiny = ReaderSpeechAudio(floatArrayOf(1f), 1_000)
        checkStart(1.45f, true, tiny)
        checkStart(2f, false, tiny)
        checkStart(2f, true, ReaderSpeechAudio(FloatArray(4_000), 1_000)) // Exactly 2 s at playback speed.
        checkStart(2f, true, ReaderSpeechAudio(FloatArray(2_097_152), 2_000_000)) // Owns all 8 MiB.
    }

    @Test
    fun twoTimesStartupWaitingForSecondChunkExitsOnFailureReplacementAndCancellation() = runTest {
        val failNow = CompletableDeferred<Unit>()
        val prep = threeBlockPreparation(backgroundScope) { _, number ->
            if (number == 2) {
                failNow.await()
                error("second block failed")
            }
        }
        val failed = async { runCatching { prep.openForPlayback(next, settings, 2f) { null } } }
        runCurrent()
        failNow.complete(Unit)
        runCurrent()
        assertEquals("second block failed", failed.await().exceptionOrNull()?.message)

        val held = threeBlockPreparation(backgroundScope) { segment, number ->
            if (segment == next && number == 2) awaitCancellation()
        }
        val old = async { runCatching { held.openForPlayback(next, settings, 2f) { null } } }
        runCurrent()
        val replacement = next.copy(spokenText = "屏蔽后的当前正文。")
        requireNotNull(held.openForPlayback(replacement, settings, 2f) { null }).close()
        assertTrue(old.await().exceptionOrNull() is kotlinx.coroutines.CancellationException)
        var opened = false
        val stopped = launch {
            held.openForPlayback(next, settings, 2f) { null }
            opened = true
        }
        runCurrent()
        stopped.cancelAndJoin()
        assertFalse(opened)
    }

    @Test
    fun shorterEligibleTailRefillsTheTwelveSecondWindowFromTheSameCachedAudio() = runTest {
        val candidates = listOf("拿来。", "走吧。", "好。").map { next.copy(spokenText = it) }
        val generated = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            generated += segment.spokenText
            ReaderSpeechAudio(FloatArray(6_100), 1_000, shortReplyFrames = 5_800)
        }
        preparation.prepareUpcoming(candidates, settings)
        runCurrent()
        assertEquals(listOf("拿来。", "走吧。"), generated)
        preparation.prepareUpcoming(candidates.mapIndexed { i, segment -> segment.copy(shortReplyPause = i == 1) },
            settings, retainMatchingTail = true)
        runCurrent()
        assertEquals("12.2 s becomes 11.9 s so the third reply is admitted", listOf("拿来。", "走吧。", "好。"), generated)
    }

    @Test
    fun currentSentenceLargerThanTheByteLimitReleasesConsumedChunksAndFinishes() = runTest {
        val snapshots = mutableListOf<Long>()
        var generated = 0
        val preparation = ReaderTtsAudioPreparation(backgroundScope,
            onBufferChanged = { bytes, _ -> snapshots += bytes }) { _, _ ->
            ReaderAudioChunkSource {
                generated++
                ReaderAudioChunk(ReaderSpeechAudio(FloatArray(786_432), 1_000_000), isLast = generated == 4)
            }
        }
        val stream = requireNotNull(preparation.openForPlayback(next, settings, 1f))
        runCurrent()
        assertEquals("Only the third 3 MiB block crosses the 8 MiB limit", 3, generated)
        assertEquals(9L * 1024 * 1024, snapshots.last())
        repeat(4) { index ->
            assertEquals(index == 3, requireNotNull(stream.peek()).isLast)
            stream.releaseChunk()
            runCurrent()
        }
        assertEquals(4, generated)
        assertEquals(9L * 1024 * 1024, snapshots.max())
        assertEquals(0L, snapshots.last())
        stream.close()
    }

    @Test
    fun currentFailureAfterFirstChunkCancelsTheTailAndExplicitRetryGeneratesFromTheBeginning() = runTest {
        val failNow = CompletableDeferred<Unit>()
        var attempts = 0
        val calls = mutableListOf<Pair<Int, Int>>()
        val preparation = ReaderTtsAudioPreparation(backgroundScope) { _, _ ->
            val attempt = ++attempts
            var number = 0
            ReaderAudioChunkSource {
                calls += attempt to ++number
                if (attempt == 1 && number == 2) {
                    failNow.await()
                    error("second block failed")
                }
                ReaderAudioChunk(ReaderSpeechAudio(floatArrayOf(number.toFloat()), 1_000), number == 3)
            }
        }
        val failed = requireNotNull(preparation.openForPlayback(next, settings, 1f))
        assertEquals(1f, requireNotNull(failed.peek()).audio.samples.single(), 0f)
        failed.releaseChunk()
        failNow.complete(Unit)
        runCurrent()
        assertEquals("second block failed", runCatching { failed.peek() }.exceptionOrNull()?.message)
        failed.close()
        val retry = requireNotNull(preparation.openForPlayback(next, settings, 1f))
        runCurrent()
        repeat(3) { index ->
            assertEquals(index + 1f, requireNotNull(retry.peek()).audio.samples.single(), 0f)
            retry.releaseChunk()
        }
        retry.close()
        assertEquals(listOf(1 to 1, 1 to 2, 2 to 1, 2 to 2, 2 to 3), calls)
    }

    @Test
    fun undoWhileTheSameSentencePlaysReusesBothTheReadyAdAndTheFollowingPcm() = runTest {
        val ad = next.copy(spokenText = "广告。")
        val story = next.copy(spokenText = "乙句。")
        val generated = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            generated += segment.spokenText
            ReaderSpeechAudio(floatArrayOf(0.5f), 22_050)
        }
        preparation.prepareUpcoming(listOf(ad, story), settings)
        runCurrent()
        preparation.prepareUpcoming(listOf(story), settings, afterRuleEdit = true)
        runCurrent()
        preparation.prepareUpcoming(listOf(ad, story), settings, afterRuleEdit = true)
        runCurrent()
        preparation.take(ad, settings)
        preparation.take(story, settings)
        assertEquals(listOf("广告。", "乙句。"), generated)
    }

    @Test
    fun removingLongReadyAudioDoesNotCountItTowardsTheNewPlayableWindow() = runTest {
        val ad = next.copy(spokenText = "广告。")
        val story = next.copy(spokenText = "乙句。")
        val generated = mutableListOf<String>()
        val adPcm = ReaderSpeechAudio(FloatArray(14_000), 1_000)
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            generated += segment.spokenText
            if (segment == ad) adPcm else ReaderSpeechAudio(FloatArray(100), 1_000)
        }
        preparation.prepareUpcoming(listOf(ad, story), settings)
        runCurrent()
        assertEquals(listOf("广告。"), generated)
        preparation.prepareUpcoming(listOf(story), settings, afterRuleEdit = true)
        runCurrent()
        assertEquals(listOf("广告。", "乙句。"), generated)
        // At a tight handoff, the service may request the restored head before
        // the refreshed preparation window has reached the engine.
        assertSame(adPcm, preparation.take(ad, settings))
        preparation.take(story, settings)
        assertEquals(listOf("广告。", "乙句。"), generated)
    }

    @Test
    fun expiredUndoAndAnAdvancedPlaybackHeadCannotRestoreOldAudio() = runTest {
        val ad = next.copy(spokenText = "广告。")
        val story = next.copy(spokenText = "乙句。")
        var generatedAds = 0
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            if (segment == ad) generatedAds++
            ReaderSpeechAudio(FloatArray(100), 1_000)
        }
        fun prepareBoth() = preparation.prepareUpcoming(listOf(ad, story), settings, afterRuleEdit = true)
        fun hide() = preparation.prepareUpcoming(listOf(story), settings, afterRuleEdit = true)
        prepareBoth()
        runCurrent()
        hide()
        advanceTimeBy(5_001)
        prepareBoth()
        runCurrent()
        assertEquals(2, generatedAds)
        hide()
        preparation.take(story, settings)
        prepareBoth()
        runCurrent()
        assertEquals(3, generatedAds)
    }

    @Test
    fun validUpcomingAudioEvictsUndoPcmUnderBytePressure() = runTest {
        val ad = next.copy(spokenText = "广告。")
        val story = next.copy(spokenText = "乙句。")
        val continuation = next.copy(spokenText = "后文。")
        val generated = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            generated += segment.spokenText
            val samples = when (segment) {
                ad -> 1_000_000
                continuation -> 1_600_000
                else -> 200_000
            }
            ReaderSpeechAudio(FloatArray(samples), 1_000_000)
        }
        preparation.prepareUpcoming(listOf(ad, story), settings)
        runCurrent()
        preparation.prepareUpcoming(listOf(story, continuation), settings, afterRuleEdit = true)
        runCurrent()
        assertEquals(listOf("广告。", "乙句。", "后文。"), generated)
        preparation.prepareUpcoming(listOf(ad, story, continuation), settings, afterRuleEdit = true)
        runCurrent()
        assertEquals(listOf("广告。", "乙句。", "后文。", "广告。"), generated)
    }

    @Test
    fun ordinaryWindowReplacementStopAndVoiceChangeCannotReviveRemovedPcm() = runTest {
        val generated = mutableListOf<String?>()
        val preparation = singleBlockPreparation(backgroundScope) { _, selected ->
            generated += selected.voiceName
            ReaderSpeechAudio(floatArrayOf(1f), 1_000)
        }
        fun prepare() = preparation.prepareUpcoming(listOf(next), settings, afterRuleEdit = true)
        fun remove(ruleEdit: Boolean) = preparation.prepareUpcoming(emptyList(), settings, afterRuleEdit = ruleEdit)
        prepare()
        runCurrent()
        remove(ruleEdit = false)
        prepare()
        runCurrent()
        remove(ruleEdit = true)
        preparation.clear()
        prepare()
        runCurrent()
        remove(ruleEdit = true)
        preparation.prepareUpcoming(emptyList(), settings.copy(voiceName = "male-b"))
        prepare()
        runCurrent()
        assertEquals(listOf("male-a", "male-a", "male-a", "male-a"), generated)
    }

    @Test
    fun fullDistantSuffixMakesRoomForRestoredNearSpeechBeforeCurrentPlaybackEnds() = runTest {
        val current = next.copy(spokenText = "正文甲")
        val near = next.copy(spokenText = "撤销后恢复的正文乙")
        val far = next.copy(spokenText = "很远的丙句")
        val calls = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            calls += segment.spokenText
            ReaderSpeechAudio(FloatArray(if (segment == far) 2_097_153 else 100), 1_000_000)
        }
        preparation.prepareUpcoming(listOf(current, far), settings)
        runCurrent()
        val playing = requireNotNull(preparation.openForPlayback(current, settings, 1f))
        preparation.prepareUpcoming(listOf(near, far), settings, afterRuleEdit = true)
        runCurrent()
        assertTrue("The distant reserve cannot supply the newly restored earlier line", near.spokenText in calls)
        playing.releaseChunk()
        playing.close()
        assertEquals(100, preparation.take(near, settings).samples.size)
        assertEquals(2_097_153, preparation.take(far, settings).samples.size)
    }

    @Test
    fun tinyHeadThatOwnsTheEntireByteBudgetCanStartBeforeItsNeighbor() = runTest {
        val following = next.copy(spokenText = "这是一句远长于开头的后续段落。")
        var followingCalls = 0
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            if (segment == next) ReaderSpeechAudio(FloatArray(2_097_153), 2_000_000) else {
                followingCalls++
                ReaderSpeechAudio(floatArrayOf(1f), 1_000)
            }
        }
        val starting = async { requireNotNull(preparation.openForPlayback(next, settings, 1f) { following }) }
        runCurrent()
        assertTrue("The neighbor cannot be admitted until these frames are written", starting.isCompleted)
        assertEquals(0, followingCalls)
        val head = starting.await()
        head.releaseChunk()
        runCurrent()
        assertEquals(1, followingCalls)
        head.close()
    }

    @Test
    fun aRestoredMissingHeadAheadOfAFullCacheCannotDeadlockStartupLookahead() = runTest {
        val head = next.copy(spokenText = "甲。")
        val restored = next.copy(spokenText = "这是撤销后重新出现的一句话。")
        val tail = next.copy(spokenText = "乙。")
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            ReaderSpeechAudio(FloatArray(if (segment == tail) 2_097_153 else 100), 22_050)
        }
        preparation.prepareUpcoming(listOf(head, tail), settings)
        runCurrent()
        val first = async {
            preparation.takeForPlayback(head, settings, 1f) {
                preparation.prepareUpcoming(listOf(restored, tail), settings)
                restored
            }
        }
        runCurrent()
        assertTrue("Restore cannot make the current PCM wait for a blocked prefetch", first.isCompleted)
        assertEquals(100, preparation.take(restored, settings).samples.size)
        assertEquals(2_097_153, preparation.take(tail, settings).samples.size)
    }

    @Test
    fun thirteenReadySecondsRefillAtOnePointFourFiveWithoutRegeneratingTheReadyAudio() = runTest {
        val following = next.copy(spokenText = "第二段")
        val later = next.copy(spokenText = "第三段")
        val candidates = listOf(next, following, later)
        val generated = mutableListOf<Pair<String, Float>>()
        val firstPcm = ReaderSpeechAudio(FloatArray(13_000), 1_000)
        val preparation = singleBlockPreparation(backgroundScope) { segment, chosen ->
            generated += segment.spokenText to chosen.speechRate
            if (segment == next) firstPcm else ReaderSpeechAudio(FloatArray(5_000), 1_000)
        }
        preparation.prepareUpcoming(candidates, settings)
        runCurrent()
        assertEquals(listOf(next.spokenText to 1f), generated)

        // 13 / 1.45 ≈ 8.97 playable seconds. The same ready PCM now needs a successor.
        val faster = settings.copy(speechRate = 1.45f)
        preparation.prepareUpcoming(candidates, faster)
        runCurrent()
        assertEquals(listOf(next.spokenText to 1f, following.spokenText to 1f), generated)
        assertSame(firstPcm, preparation.take(next, faster))
    }

    @Test
    fun twoShortQuestionsDoNotBlockPreparationOfTheLongAnswer() = runTest {
        val questionsAndAnswer = listOf("怎么样？", "还能入口吗？", "很微妙的感觉。").map { next.copy(spokenText = it) }
        val generated = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            generated += segment.spokenText
            ReaderSpeechAudio(FloatArray(if (segment == questionsAndAnswer.last()) 11_015 else 1_000), 1_000)
        }
        preparation.prepareUpcoming(questionsAndAnswer, settings.copy(speechRate = 1.45f))
        runCurrent()
        assertEquals(questionsAndAnswer.map { it.spokenText }, generated)
    }

    @Test
    fun slidingPreparationWindowReleasesConsumedPcmWhileKeepingReadySuccessors() = runTest {
        val segments = List(66) { index -> next.copy(spokenText = "第${index}句正文") }
        val generated = mutableListOf<WeakReference<FloatArray>>()
        val preparation = singleBlockPreparation(backgroundScope) { _, _ ->
            val samples = FloatArray(16_384).also { it[0] = generated.size.toFloat() }
            generated += WeakReference(samples)
            ReaderSpeechAudio(samples, 22_050)
        }
        preparation.prepareUpcoming(segments.take(2), settings)
        runCurrent()
        repeat(64) { index ->
            assertEquals(index.toFloat(), preparation.take(segments[index], settings).samples[0], 0f)
            preparation.prepareUpcoming(segments.subList(index + 1, index + 3), settings)
            runCurrent()
        }
        assertEquals("Each advancing window generates only its new tail", 66, generated.size)

        // Keep the preparation and its two ready successors alive. Only weak
        // references remain in this test to old PCM; do not clear the product
        // cache or cancel its scope to make reclamation artificially succeed.
        val consumed = generated.take(32)
        val deadline = System.nanoTime() + 2_000_000_000L
        while (consumed.any { it.get() != null } && System.nanoTime() < deadline) {
            System.gc()
            Thread.sleep(25)
        }
        assertEquals("A sliding two-unit window must not retain a chain of previously consumed PCM",
            0, consumed.count { it.get() != null })
        assertEquals(64f, preparation.take(segments[64], settings).samples[0], 0f)
        assertEquals(65f, preparation.take(segments[65], settings).samples[0], 0f)
        assertEquals("Reclaiming old PCM must leave both ready successors cached", 66, generated.size)
    }

    @Test
    fun preparingTheKnownHeadWhileLoadingAChapterKeepsItsAlreadyReadyTail() = runTest {
        val tail = next.copy(spokenText = "邻章正文。")
        val generated = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            generated += segment.spokenText
            ReaderSpeechAudio(floatArrayOf(0.5f), 22_050)
        }
        preparation.prepareUpcoming(listOf(next, tail), settings)
        runCurrent()
        preparation.prepareNext(next, settings)
        preparation.prepareUpcoming(listOf(next, tail), settings)
        runCurrent()
        preparation.take(next, settings)
        preparation.take(tail, settings)
        assertEquals(listOf(next.spokenText, tail.spokenText), generated)
    }

    @Test
    fun rebuiltLocalPrefixStartsImmediatelyAndKeepsTheReadyNeighbor() = runTest {
        val restored = next.copy(spokenText = "恢复的广告。")
        val neighbor = next.copy(chapterIndex = 3, spokenText = "邻章。")
        val generated = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            generated += segment.spokenText
            ReaderSpeechAudio(floatArrayOf(1f), 22_050)
        }
        preparation.prepareUpcoming(listOf(next, neighbor), settings)
        runCurrent()
        preparation.prepareUpcoming(listOf(restored, next), settings, completeThroughChapter = 2)
        runCurrent()
        assertEquals(listOf(next.spokenText, neighbor.spokenText, restored.spokenText), generated)
        preparation.prepareUpcoming(listOf(restored, next, neighbor), settings)
        runCurrent()
        assertEquals(3, generated.size)
    }

    @Test
    fun aShortHeadKeepsItsReadyAudibleSuccessorAcrossSilentSourceUnits() = runTest {
        val head = next.copy(spokenText = "早。")
        val silent = next.copy(spokenText = "🙂")
        val silentAgain = silent.copy(startCharOffset = 50)
        val audible = next.copy(spokenText = "这是一句远长于开头的真实正文。")
        var audibleCalls = 0
        val preparation = singleBlockPreparation(backgroundScope, isSilent = { it.spokenText == "🙂" }) { segment, _ ->
            when (segment.spokenText) {
                "🙂" -> null
                audible.spokenText -> {
                    audibleCalls++
                    ReaderSpeechAudio(FloatArray(8_000), 1_000)
                }
                else -> ReaderSpeechAudio(FloatArray(900), 1_000)
            }
        }
        preparation.takeForPlayback(head, settings, 1f) { audible }
        assertEquals(1, audibleCalls)
        preparation.prepareUpcoming(listOf(silent, silentAgain, audible), settings)
        runCurrent()
        assertNull(preparation.take(silent, settings))
        assertNull(preparation.take(silentAgain, settings))
        assertEquals(8_000, preparation.take(audible, settings).samples.size)
        assertEquals("Silent source consumption must not evict and regenerate the startup buffer", 1, audibleCalls)
    }

    @Test
    fun literalHashContextCannotReuseAHeadingMarkersDifferentSpeech() = runTest {
        val literal = next.copy(spokenText = "# 键。", decorationAlreadyClassified = true)
        val heading = literal.copy(decorationAlreadyClassified = false)
        val frontend = ReaderTtsChineseFrontend("井号键。".codePoints().toArray().toSet())
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            val text = (frontend.prepare(segment) as ReaderTtsPreparedText.Speech).text
            ReaderSpeechAudio(floatArrayOf(if (text.contains("井号")) 1f else 2f), 22_050)
        }
        preparation.prepareNext(literal, settings)
        runCurrent()
        assertEquals(2f, preparation.take(heading, settings).samples.single(), 0f)
    }

    @Test
    fun unreadablePreparedUnitIsConsumedWithoutStartupLookahead() = runTest {
        var calls = 0
        val preparation = singleBlockPreparation(backgroundScope) { _, _ ->
            calls++
            null
        }
        preparation.prepareNext(next, settings)
        runCurrent()
        val result = preparation.takeForPlayback(next, settings, 1.3f) {
            error("A skipped unit must not use the tiny-audio startup barrier")
        }
        assertNull(result)
        assertEquals(1, calls)
    }

    @Test
    fun skippedPrefetchKeepsTheFollowingReadableAudioAvailable() = runTest {
        val following = next.copy(spokenText = "继续读这句话。")
        var calls = 0
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            calls++
            if (segment == next) null else ReaderSpeechAudio(floatArrayOf(0.5f), 22_050)
        }
        preparation.prepareUpcoming(listOf(next, following), settings)
        runCurrent()
        assertNull(preparation.take(next, settings))
        assertArrayEquals(floatArrayOf(0.5f), preparation.take(following, settings).samples, 0f)
        assertEquals(2, calls)
    }

    @Test
    fun identicalDigitsFromAModelAndAQuantityNeverReuseDifferentReadings() = runTest {
        val modelTail = ReaderTtsSegmenter.segment(0, "X-100", startCharOffset = 2).single()
        val quantity = ReaderTtsSegmenter.segment(1, "100").single()
        assertEquals("100", modelTail.spokenText)
        assertEquals("100", quantity.spokenText)
        val readings = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            val reading = ReaderTtsChineseNumberNormalizer.normalize(segment)
            readings += reading
            ReaderSpeechAudio(floatArrayOf(if (reading == "一零零") 1f else 2f), 22_050)
        }
        preparation.prepareNext(modelTail, settings)
        runCurrent()
        assertEquals(2f, preparation.take(quantity, settings).samples.single(), 0f)
        assertEquals(listOf("一零零", "一百"), readings)
    }

    @Test
    fun shortInitialAudioWaitsForLongNextAudioWithoutConsumingOrGeneratingItTwice() = runTest {
        val first = next.copy(spokenText = "天亮了。")
        val following = next.copy(chapterIndex = 3, spokenText = "他推开窗，看见远处的山林和清晨的薄雾。")
        val followingReady = CompletableDeferred<Unit>()
        val generated = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            generated += segment.spokenText
            if (segment == following) followingReady.await()
            ReaderSpeechAudio(FloatArray(if (segment == first) 950 else 8_000), 1_000)
        }
        val starting = async { preparation.takeForPlayback(first, settings, 1f) { following } }
        runCurrent()
        assertFalse("A sub-second head must not play before its much longer successor is ready", starting.isCompleted)
        assertEquals(listOf(first.spokenText, following.spokenText), generated)

        followingReady.complete(Unit)
        runCurrent()
        assertEquals(950, starting.await().samples.size)
        assertEquals(8_000, preparation.take(following, settings).samples.size)
        assertEquals("Waiting must leave the following PCM available for its normal consumer", 2, generated.size)
    }

    @Test
    fun ordinaryInitialAudioDoesNotEvenLoadTheFollowingChapter() = runTest {
        val preparation = singleBlockPreparation(backgroundScope) { _, _ ->
            ReaderSpeechAudio(FloatArray(8_000), 1_000)
        }
        val audio = preparation.takeForPlayback(next, settings, 2f) {
            error("A four-second playback window must not request extra chapter IO")
        }
        assertEquals(8_000, audio.samples.size)
    }

    @Test
    fun startupBufferKeepsAnAlreadyMatchingTwoUnitWindow() = runTest {
        val following = next.copy(spokenText = "这是一句比开头长得多的后续正文。")
        val later = next.copy(spokenText = "再往后的下一段。")
        val followingReady = CompletableDeferred<Unit>()
        val generated = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            generated += segment.spokenText
            if (segment == following) followingReady.await()
            ReaderSpeechAudio(FloatArray(950), 1_000)
        }
        val starting = async {
            preparation.takeForPlayback(next, settings, 1f) {
                preparation.prepareUpcoming(listOf(following, later), settings)
                following
            }
        }
        runCurrent()
        followingReady.complete(Unit)
        runCurrent()
        starting.await()

        assertEquals(listOf(next.spokenText, following.spokenText, later.spokenText), generated)
        preparation.take(following, settings)
        preparation.take(later, settings)
        assertEquals(3, generated.size)
    }

    @Test
    fun startupBufferUsesPlaybackRateAndOnlyWaitsForAMuchLongerSuccessor() = runTest {
        val following = next.copy(spokenText = "这是一句比开头长得多的后续正文。")
        val ready = CompletableDeferred<Unit>()
        val generated = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            generated += segment.spokenText
            if (segment == following) ready.await()
            ReaderSpeechAudio(FloatArray(3_000), 1_000)
        }
        val faster = async { preparation.takeForPlayback(next, settings, 2f) { following } }
        runCurrent()
        assertFalse("Three seconds of PCM only gives 1.5 seconds of lead at 2×", faster.isCompleted)
        ready.complete(Unit)
        faster.await()
        preparation.clear()

        val similar = next.copy(spokenText = "再读下一句。")
        preparation.takeForPlayback(next, settings, 2f) { similar }
        assertFalse("Similar short sentences must retain immediate startup", similar.spokenText in generated)
    }

    @Test
    fun stoppingDuringStartupBufferCancelsPendingAudioAndNeverReleasesTheHead() = runTest {
        val following = next.copy(spokenText = "这是一句比开头长得多的后续正文。")
        var followingCancelled = false
        var headReleased = false
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            if (segment == following) {
                try { awaitCancellation() } finally { followingCancelled = true }
            }
            ReaderSpeechAudio(FloatArray(950), 1_000)
        }
        val starting = launch {
            preparation.takeForPlayback(next, settings, 1f) { following }
            headReleased = true
        }
        runCurrent()
        starting.cancelAndJoin()
        preparation.clear()
        runCurrent()

        assertTrue(followingCancelled)
        assertFalse(headReleased)
    }

    @Test
    fun failedStartupPrefetchStillPlaysTheHeadAndReportsFailureWhenFollowingAudioIsTaken() = runTest {
        val following = next.copy(spokenText = "这是一句比开头长得多的后续正文。")
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            if (segment == following) error("following synthesis failed")
            ReaderSpeechAudio(FloatArray(950), 1_000)
        }
        assertEquals(950, preparation.takeForPlayback(next, settings, 1f) { following }.samples.size)
        assertEquals("following synthesis failed", runCatching { preparation.take(following, settings) }.exceptionOrNull()?.message)
    }

    @Test
    fun shortFutureAudioIsPreparedInOrderWithoutWaitingForPlayback() = runTest {
        val firstReady = CompletableDeferred<Unit>()
        val started = mutableListOf<String>()
        val second = next.copy(spokenText = "再下一句话")
        val third = next.copy(spokenText = "还没到这句")
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            started += segment.spokenText
            if (segment.spokenText == next.spokenText) firstReady.await()
            ReaderSpeechAudio(floatArrayOf(if (segment.spokenText == next.spokenText) 0.25f else 0.5f), 24_000)
        }

        preparation.prepareUpcoming(listOf(next, second, third), settings)
        runCurrent()
        assertEquals(listOf("下一句话"), started)
        firstReady.complete(Unit)
        runCurrent()
        assertEquals(listOf("下一句话", "再下一句话", "还没到这句"), started)

        assertArrayEquals(floatArrayOf(0.25f), preparation.take(next, settings).samples, 0f)
        assertArrayEquals(floatArrayOf(0.5f), preparation.take(second, settings).samples, 0f)
        assertEquals(listOf("下一句话", "再下一句话", "还没到这句"), started)
    }

    @Test
    fun atMostTwentyFourAudibleCandidatesArePreparedAndPartialChapterUpdatesKeepTheirTail() = runTest {
        val silent = next.copy(spokenText = "🙂")
        val candidates = List(26) { next.copy(spokenText = "第${it}句") }
        val generated = mutableListOf<ReaderTtsSegment>()
        val preparation = singleBlockPreparation(backgroundScope, isSilent = { it == silent }) { segment, _ ->
            generated += segment
            ReaderSpeechAudio(floatArrayOf(0.5f), 24_000)
        }
        preparation.prepareUpcoming(listOf(silent) + candidates, settings)
        runCurrent()
        assertEquals(candidates.take(24), generated)
        preparation.prepareUpcoming(candidates.take(3), settings, retainMatchingTail = true)
        runCurrent()
        assertNull(preparation.take(silent, settings))
        preparation.take(candidates.first(), settings)
        preparation.prepareUpcoming(candidates.drop(1), settings)
        runCurrent()
        assertEquals(candidates.take(25), generated)
    }

    @Test
    fun aSegmentCrossingTheSoftByteLimitIsRetainedWholeAndBlocksFurtherGeneration() = runTest {
        val candidates = List(3) { next.copy(spokenText = "第${it}句") }
        val generated = mutableListOf<ReaderTtsSegment>()
        val snapshots = mutableListOf<Pair<Long, Long>>()
        val preparation = singleBlockPreparation(backgroundScope,
            onBufferChanged = { bytes, largest -> snapshots += bytes to largest }) { segment, _ ->
            generated += segment
            // A high fixture sample rate keeps duration below the target to isolate the byte limit.
            ReaderSpeechAudio(FloatArray(if (segment == candidates[1]) 2_097_153 else 200_000), 1_000_000)
        }
        preparation.prepareUpcoming(candidates, settings)
        runCurrent()
        assertEquals(candidates.take(2), generated)
        assertEquals(9_188_612L to 8_388_612L, snapshots.last())
        assertEquals(200_000, preparation.take(candidates.first(), settings).samples.size)
        runCurrent()
        assertEquals("The oversized second segment still occupies the reserve", candidates.take(2), generated)
        assertEquals(2_097_153, preparation.take(candidates[1], settings).samples.size)
        runCurrent()
        assertEquals(candidates, generated)
        assertEquals(800_000L to 800_000L, snapshots.last())
    }

    @Test
    fun advancingTheWindowKeepsTheSecondOccurrenceEvenWhenTheTextRepeats() = runTest {
        val repeated = next.copy(chapterIndex = 3, startCharOffset = 0, endCharOffset = 4)
        val later = next.copy(chapterIndex = 3, startCharOffset = 4, endCharOffset = 8, spokenText = "后面的句子")
        val generatedAt = mutableListOf<Pair<Int, Int>>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            generatedAt += segment.chapterIndex to segment.startCharOffset
            ReaderSpeechAudio(floatArrayOf(generatedAt.size / 4f), 24_000)
        }

        preparation.prepareUpcoming(listOf(next, repeated), settings)
        runCurrent()
        assertEquals(listOf(2 to 40, 3 to 0), generatedAt)
        assertArrayEquals(floatArrayOf(0.25f), preparation.take(next, settings).samples, 0f)

        preparation.prepareUpcoming(listOf(repeated, later), settings)
        runCurrent()

        assertArrayEquals(floatArrayOf(0.5f), preparation.take(repeated, settings).samples, 0f)
        assertArrayEquals(floatArrayOf(0.75f), preparation.take(later, settings).samples, 0f)
        assertEquals(listOf(2 to 40, 3 to 0, 3 to 4), generatedAt)
    }

    @Test
    fun replacingAndClearingFutureUnitsDoesNotCancelAudioAlreadyTaken() = runTest {
        val ready = CompletableDeferred<Unit>()
        var takenCancelled = false
        val started = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            started += segment.spokenText
            if (segment.spokenText == next.spokenText) {
                try {
                    ready.await()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    takenCancelled = true
                    throw cancelled
                }
            }
            ReaderSpeechAudio(floatArrayOf(0.25f), 24_000)
        }
        preparation.prepareUpcoming(listOf(next, next.copy(spokenText = "已撤回的后句")), settings)
        runCurrent()
        val consuming = async { preparation.take(next, settings) }
        runCurrent()

        preparation.prepareUpcoming(listOf(next.copy(spokenText = "新的后句")), settings)
        preparation.clear()
        runCurrent()
        assertFalse(takenCancelled)
        assertFalse(consuming.isCompleted)

        ready.complete(Unit)
        assertArrayEquals(floatArrayOf(0.25f), consuming.await().samples, 0f)
        runCurrent()
        assertEquals(listOf("下一句话"), started)
    }

    @Test
    fun matchingPendingAudioIsGeneratedOnceDespiteDifferentLocationPitchAndTimer() = runTest {
        val ready = CompletableDeferred<Unit>()
        var calls = 0
        val preparation = singleBlockPreparation(backgroundScope) { _, _ ->
            calls++
            ready.await()
            ReaderSpeechAudio(floatArrayOf(0.25f, -0.5f), 24_000)
        }
        preparation.prepareNext(next, settings)
        preparation.prepareNext(next.copy(chapterIndex = 3, startCharOffset = 0, endCharOffset = 4), settings)
        runCurrent()
        assertEquals(1, calls)

        val consuming = async {
            preparation.take(next, settings.copy(pitch = 0.9f, timerPreset = ReaderTtsTimerPreset.Countdown(15)))
        }
        runCurrent()
        assertFalse(consuming.isCompleted)
        ready.complete(Unit)
        val audio = consuming.await()

        assertArrayEquals(floatArrayOf(0.25f, -0.5f), audio.samples, 0f)
        assertEquals(24_000, audio.sampleRate)
        assertEquals(1, calls)
    }

    @Test
    fun differentVoiceCancelsOldPreparationAndReturnsTheRequestedSound() = runTest {
        var oldCancelled = false
        val obsoleteStarted = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, chosen ->
            if (chosen.voiceName == settings.voiceName) {
                obsoleteStarted += segment.spokenText
                try {
                    awaitCancellation()
                } finally {
                    oldCancelled = true
                }
            }
            ReaderSpeechAudio(floatArrayOf(if (chosen.voiceName == "male-b") 0.75f else 0.125f), 24_000)
        }
        preparation.prepareUpcoming(listOf(next, next.copy(spokenText = "旧声音后句")), settings)
        runCurrent()
        val audio = preparation.take(next, settings.copy(voiceName = "male-b"))
        runCurrent()

        assertTrue(oldCancelled)
        assertEquals(listOf("下一句话"), obsoleteStarted)
        assertArrayEquals(floatArrayOf(0.75f), audio.samples, 0f)
    }

    @Test
    fun differentTextIsNeverReplacedByAlreadyPreparedAudio() = runTest {
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            ReaderSpeechAudio(floatArrayOf(if (segment.spokenText == "另一句话") 0.5f else -0.5f), 24_000)
        }
        preparation.prepareNext(next, settings)
        runCurrent()

        val audio = preparation.take(next.copy(spokenText = "另一句话"), settings)

        assertArrayEquals(floatArrayOf(0.5f), audio.samples, 0f)
    }

    @Test
    fun changingSpeedAcrossTheChapterBoundaryKeepsBothNaturalRateSegments() = runTest {
        val nextChapter = ReaderTtsSegment(3, 0, 4, "新的章节")
        val generated = mutableListOf<Pair<Int, Float>>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, selected ->
            generated += segment.chapterIndex to selected.speechRate
            ReaderSpeechAudio(floatArrayOf(selected.speechRate / 4f), 24_000)
        }
        preparation.prepareUpcoming(listOf(next, nextChapter), settings)
        runCurrent()
        assertEquals(listOf(2 to 1f, 3 to 1f), generated)

        val faster = settings.copy(speechRate = 2f)
        assertArrayEquals(floatArrayOf(0.25f), preparation.take(next, faster).samples, 0f)
        preparation.prepareUpcoming(listOf(nextChapter), faster)
        runCurrent()
        assertArrayEquals(floatArrayOf(0.25f), preparation.take(nextChapter, faster).samples, 0f)
        assertEquals(listOf(2 to 1f, 3 to 1f), generated)
    }

    @Test
    fun replacingOrClearingNextAudioCancelsTheSupersededWork() = runTest {
        val started = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            started += segment.spokenText
            try {
                awaitCancellation()
            } finally {
                cancelled += segment.spokenText
            }
        }
        preparation.prepareNext(next, settings)
        runCurrent()
        preparation.prepareNext(next.copy(spokenText = "替换的话"), settings)
        runCurrent()
        assertEquals(listOf("下一句话", "替换的话"), started)
        assertEquals(listOf("下一句话"), cancelled)

        preparation.clear()
        runCurrent()
        assertEquals(listOf("下一句话", "替换的话"), cancelled)
    }

    @Test
    fun cancellingTheConsumerStopsGenerationEvenAfterItTookThePendingTask() = runTest {
        var cancelled = false
        val preparation = singleBlockPreparation(backgroundScope) { _, _ ->
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        preparation.prepareNext(next, settings)
        runCurrent()
        val consuming = launch { preparation.take(next, settings) }
        runCurrent()

        consuming.cancelAndJoin()
        runCurrent()

        assertTrue(cancelled)
    }

    @Test
    fun cancellingTheConsumerAlsoStopsAnUnpreparedCurrentSentence() = runTest {
        var cancelled = false
        val preparation = singleBlockPreparation(backgroundScope) { _, _ ->
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        val consuming = launch { preparation.take(next, settings) }
        runCurrent()

        consuming.cancelAndJoin()

        assertTrue(cancelled)
    }

    @Test
    fun failedPrefetchIsReportedOnlyWhenThatSoundIsActuallyRequested() = runTest {
        val failure = IllegalStateException("local synthesis failed")
        val later = next.copy(spokenText = "故障之后的正文")
        val generated = mutableListOf<ReaderTtsSegment>()
        val preparation = singleBlockPreparation(backgroundScope) { segment, _ ->
            generated += segment
            if (segment == next) throw failure
            ReaderSpeechAudio(floatArrayOf(0.5f), 24_000)
        }
        preparation.prepareUpcoming(listOf(next, later), settings)
        runCurrent()
        assertEquals("Audio beyond a failed successor cannot be heard continuously", listOf(next), generated)

        val result = runCatching { preparation.take(next, settings) }

        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals("local synthesis failed", result.exceptionOrNull()?.message)
        assertArrayEquals(floatArrayOf(0.5f), preparation.take(later, settings).samples, 0f)
    }
}
