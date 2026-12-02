package com.longerlsx.storyapp.feature.reader.tts

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** One streaming mono track. write() never waits for space and only counts accepted frames. */
internal interface ReaderChunkTrack {
    val writtenFrames: Long
    val startThresholdFrames: Int
    fun playedFrames(): Long
    fun write(samples: FloatArray, offset: Int, count: Int): Int
    suspend fun awaitAllowed()
    fun clockMillis(): Long
}

/** Single consumer. Each accepted frame advances one cursor, even when focus or synthesis pauses. */
internal suspend fun playReaderChunks(
    track: ReaderChunkTrack,
    peek: () -> ReaderAudioChunk?,
    release: () -> Unit,
    effectiveFrames: (ReaderAudioChunk) -> Int,
    onStarted: suspend () -> Unit,
    onChunkWritten: (index: Int, startFrame: Long, endFrame: Long) -> Unit,
) = coroutineScope {
    val startFrame = track.writtenFrames
    var chunkStart = startFrame
    var offset = 0
    var startedBlockFrames = 0
    var index = 0
    var sealed = false
    var startDelivery: Deferred<Unit>? = null
    var lastHead = startFrame
    var stallSince: Long? = null
    var canDrain = false

    // Keep the sample-array reference off the coroutine frame during all waits and callbacks.
    fun writeOnce(): Boolean {
        if (sealed) return false
        val chunk = peek() ?: return false
        // Zero accepts no PCM, so a rule edit may still change this block's tail.
        // Freeze the chosen effective length as soon as the track accepts its first frame.
        val frames = if (offset == 0) effectiveFrames(chunk) else startedBlockFrames
        val remaining = frames - offset
        val accepted = if (remaining > 0) track.write(chunk.audio.samples, offset, remaining) else 0
        check(accepted >= 0) { "音频输出已中断，请继续或重新开始" }
        if (accepted > 0) startedBlockFrames = frames
        offset += accepted
        if (accepted >= remaining) {
            sealed = chunk.isLast
            release()
            onChunkWritten(index++, chunkStart, track.writtenFrames)
            chunkStart = track.writtenFrames
            offset = 0
        }
        return accepted > 0
    }

    while (true) {
        currentCoroutineContext().ensureActive()
        track.awaitAllowed()
        val beforeWrite = track.writtenFrames
        val wrote = writeOnce()
        val head = track.playedFrames()
        if (startDelivery == null && head > startFrame) {
            // Observe the crossing now. Main-thread notification/highlighting may suspend
            // while this writer keeps filling the track. A writer failure cancels delivery.
            startDelivery = async(start = CoroutineStart.UNDISPATCHED) { onStarted() }
        }
        val outstanding = track.writtenFrames - head
        if (sealed && outstanding <= 0) {
            startDelivery?.await()
            return@coroutineScope
        }
        val now = track.clockMillis()
        // An underrun or a short first chunk can leave fewer than the startup threshold
        // in the track. Only the producer can make progress until it supplies the next chunk.
        if (head >= beforeWrite) canDrain = false
        if (outstanding >= track.startThresholdFrames || head > lastHead && head < beforeWrite) canDrain = true
        // Once playback starts, a partially drained buffer can still owe its last frame.
        // At EOS no further synthesis can unblock the track; retain its bounded drain timeout.
        if (outstanding <= 0 || !canDrain && !sealed || head != lastHead) {
            stallSince = null
        } else {
            val since = stallSince ?: now
            check(now - since < 5_000) { "音频播放停滞，请继续或重新开始" }
            stallSince = since
        }
        lastHead = head
        if (!wrote) delay(10)
    }
}
