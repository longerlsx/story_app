package com.longerlsx.storyapp.feature.reader.tts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderTtsChunkPlaybackTest {
    private class Output(val scope: TestScope) : ReaderChunkTrack {
        val accepted = mutableListOf<Int>()
        var head = 0L
        var capacity = 1
        var focus: CompletableDeferred<Unit>? = null
        override val startThresholdFrames = 2
        override val writtenFrames get() = accepted.size.toLong()
        override fun playedFrames() = head
        override fun clockMillis() = scope.testScheduler.currentTime
        override suspend fun awaitAllowed() { focus?.await() }
        override fun write(samples: FloatArray, offset: Int, count: Int): Int {
            check(focus == null)
            val wrote = minOf(count, capacity)
            for (i in offset until offset + wrote) accepted += samples[i].toInt()
            return wrote
        }
    }

    private fun chunk(id: Int, last: Boolean = false) =
        ReaderAudioChunk(ReaderSpeechAudio(floatArrayOf(id.toFloat(), id.toFloat()), 44_100), last)

    @Test fun delayedSecondChunkDoesNotHideFirstPlaybackOrRepeatPartialWrites() = runTest {
        val output = Output(this)
        val available = ArrayDeque(listOf(chunk(1)))
        var starts = 0
        val released = mutableListOf<Int>()
        val playback = async {
            playReaderChunks(output, available::firstOrNull, { available.removeFirst() },
                { it.audio.samples.size }, { starts++ }, { index, _, _ -> released += index })
        }
        runCurrent()
        assertEquals(listOf(1, 1), output.accepted)
        assertEquals(listOf(0), released)
        assertEquals(0, starts)
        output.head = 2
        advanceTimeBy(6_000)
        assertEquals(1, starts)
        assertFalse(playback.isCompleted)
        available += chunk(2)
        available += chunk(3, last = true)
        advanceTimeBy(20)
        assertEquals(listOf(1, 1, 2, 2, 3, 3), output.accepted)
        assertEquals(listOf(0, 1, 2), released)
        assertFalse(playback.isCompleted)
        output.head = 6
        playback.await()
        assertEquals(1, starts)
    }

    @Test fun slowStartDeliveryDoesNotInterruptWritingAndStillPrecedesCompletion() = runTest {
        val output = Output(this)
        val available = ArrayDeque(listOf(chunk(1)))
        val events = mutableListOf<String>()
        val playback = async {
            playReaderChunks(output, available::firstOrNull, { available.removeFirst() },
                { it.audio.samples.size }, {
                    delay(500) // Main is busy handling a previous UI update.
                    events += "start-and-highlight"
                }, { unit, _, _ -> events += "release-$unit" })
            events += "complete"
        }
        runCurrent()
        output.head = 2
        advanceTimeBy(20)
        available += chunk(2, last = true)
        advanceTimeBy(20)
        assertEquals(listOf(1, 1, 2, 2), output.accepted)
        assertEquals(listOf("release-0", "release-1"), events)
        output.head = 4
        advanceTimeBy(100)
        assertFalse("Completion must wait for the pending start event", playback.isCompleted)
        playback.await()
        assertEquals(listOf("release-0", "release-1", "start-and-highlight", "complete"), events)
    }

    @Test fun pendingStartNotificationIsDiscardedOnFailureOrStop() = runTest {
        for (failAfterStart in listOf(true, false)) {
            val output = Output(this)
            val available = ArrayDeque(listOf(chunk(1)))
            var failed = false
            var entered = false
            var delivered = false
            val playback = async {
                runCatching {
                    playReaderChunks(output, { if (failed) error("第二块合成失败") else available.firstOrNull() },
                        { available.removeFirst() }, { it.audio.samples.size }, {
                            entered = true
                            delay(500)
                            delivered = true
                        }, { _, _, _ -> })
                }.exceptionOrNull()
            }
            runCurrent()
            output.head = 2
            advanceTimeBy(20)
            assertTrue(entered)
            if (failAfterStart) {
                failed = true
                advanceTimeBy(30)
                assertTrue("The writer must observe the failure before Main recovers", playback.isCompleted)
                assertEquals("第二块合成失败", playback.await()?.message)
            } else {
                playback.cancelAndJoin()
            }
            advanceTimeBy(600)
            assertFalse(delivered)
        }
    }

    @Test fun repeatedZeroWritesAllowFocusPauseAndStopWithoutOpeningTheOutput() = runTest {
        val output = Output(this).apply { capacity = 0 }
        val available = ArrayDeque(listOf(chunk(1, last = true)))
        val playback = launch {
            playReaderChunks(output, available::firstOrNull, { available.removeFirst() },
                { it.audio.samples.size }, { fail("Unexpected start") }, { _, _, _ -> fail("Unexpected release") })
        }
        advanceTimeBy(50)
        val gate = CompletableDeferred<Unit>()
        output.focus = gate
        advanceTimeBy(30)
        output.capacity = 1
        advanceTimeBy(6_000)
        assertTrue(output.accepted.isEmpty())
        playback.cancelAndJoin()
        output.focus = null
        gate.complete(Unit)
        advanceTimeBy(50)
        assertTrue(output.accepted.isEmpty())
    }

    @Test fun subthresholdFirstChunkWaitsForGenerationAndFocusGainResumesFromItsTail() = runTest {
        val output = Output(this)
        val available = ArrayDeque(listOf(ReaderAudioChunk(ReaderSpeechAudio(floatArrayOf(1f), 44_100), false)))
        var starts = 0
        val playback = async {
            playReaderChunks(output, available::firstOrNull, { available.removeFirst() },
                { it.audio.samples.size }, { starts++ }, { _, _, _ -> })
        }
        advanceTimeBy(6_000)
        assertEquals(0, starts)
        val gate = CompletableDeferred<Unit>()
        output.focus = gate
        available += chunk(2, last = true)
        advanceTimeBy(6_000)
        assertEquals(listOf(1), output.accepted)
        output.focus = null
        gate.complete(Unit)
        advanceTimeBy(20)
        assertEquals(listOf(1, 2, 2), output.accepted)
        output.head = 3
        playback.await()
        assertEquals(1, starts)
    }

    @Test fun finalPauseCanChangeAfterZeroWritesButLocksAtTheFirstAcceptedFrame() = runTest {
        val output = Output(this).apply { capacity = 0 }
        val tail = ReaderAudioChunk(ReaderSpeechAudio(floatArrayOf(1f, 2f, 3f, 4f), 44_100, shortReplyFrames = 2), true)
        val available = ArrayDeque(listOf(tail))
        var shortPause = true
        val playback = async {
            playReaderChunks(output, available::firstOrNull, { available.removeFirst() },
                { it.frames(shortPause || output.accepted.isNotEmpty()) }, {}, { _, _, _ -> })
        }
        runCurrent()
        assertTrue(output.accepted.isEmpty())
        // While writing was blocked the neighbor changed (4 frames). It changes back
        // immediately after the first short write; the already-started final block stays whole.
        shortPause = false
        output.capacity = 1
        advanceTimeBy(20)
        assertEquals(listOf(1, 2, 3, 4), output.accepted)
        output.head = 4
        playback.await()
    }

    @Test fun genuineHardwareStallIsReportedWhileWaitingForAnotherChunk() = runTest {
        val output = Output(this)
        val available = ArrayDeque(listOf(chunk(1)))
        val error = runCatching {
            playReaderChunks(output, available::firstOrNull, { available.removeFirst() },
                { it.audio.samples.size }, { fail("Unexpected start") }, { _, _, _ -> })
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals(5_000L, testScheduler.currentTime)
    }

    @Test fun trackWhichStartedAndThenStallsWithItsLastQueuedFrameReportsTheStall() = runTest {
        val output = Output(this)
        val available = ArrayDeque(listOf(chunk(1)))
        val playback = async {
            runCatching {
                playReaderChunks(output, available::firstOrNull, { available.removeFirst() },
                    { it.audio.samples.size }, {}, { _, _, _ -> })
            }.exceptionOrNull()
        }
        runCurrent()
        output.head = 1
        advanceTimeBy(5_030)
        val detected = playback.isCompleted
        if (!detected) playback.cancelAndJoin()
        assertTrue("The running track still owes one frame", detected)
        assertTrue(playback.await() is IllegalStateException)
    }

    @Test fun failureAfterAudibleFirstChunkTerminatesWithoutWritingAnySuccessor() = runTest {
        val output = Output(this)
        var current: ReaderAudioChunk? = chunk(1)
        var failNext = false
        var starts = 0
        val playback = async {
            runCatching {
                playReaderChunks(output, { if (failNext) error("第二块合成失败") else current },
                    { current = null }, { it.audio.samples.size }, { starts++ }, { _, _, _ -> })
            }.exceptionOrNull()
        }
        runCurrent()
        output.head = 1
        advanceTimeBy(20)
        assertEquals(1, starts)
        failNext = true
        assertEquals("第二块合成失败", playback.await()?.message)
        assertEquals(listOf(1, 1), output.accepted)
    }
}
