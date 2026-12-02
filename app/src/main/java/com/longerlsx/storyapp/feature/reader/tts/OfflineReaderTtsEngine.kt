package com.longerlsx.storyapp.feature.reader.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import android.os.Process
import android.util.Log
import android.util.LruCache
import com.longerlsx.storyapp.core.model.ReaderBundledVoices
import com.longerlsx.storyapp.core.model.ReaderTtsSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** Local synthesis and actual audio completion are separate boundaries. No system TTS is used. */
class OfflineReaderTtsEngine(
    context: Context,
    private val callback: ReaderTtsEngine.Callback,
) : ReaderTtsEngine {
    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val epoch = AtomicLong()
    private val audioLock = Any()
    @Volatile private var closed = false
    @Volatile private var model: Long? = null
    @Volatile private var frontend: ReaderTtsChineseFrontend? = null
    // The service and the producer inspect the same candidate window. Cache only text
    // preparation; pronunciation inputs and waveforms have their own bounded lifetimes.
    // Two full 24-sentence windows, independent of the audio prefetch limit.
    private val preparedText = object : LruCache<ReaderTtsSegment, ReaderTtsPreparedText>(48) {
        override fun create(key: ReaderTtsSegment): ReaderTtsPreparedText? = frontend?.prepare(key)
    }
    private var chineseFrontend: MnnChineseFrontend? = null
    @Volatile private var settings = ReaderTtsSettings()
    private var playbackJob: Job? = null
    private var audioOutput: AudioOutput? = null
    private val activeTrack: AudioTrack? get() = audioOutput?.track
    private var segmentDrained = true
    private var activeTrackUtterance: String? = null
    private var pausePolicyUtterance: String? = null
    @Volatile private var shortReplyPause = false
    private var focusPauseGate: CompletableDeferred<Unit>? = null
    private var focusPauseStartedAt: Long? = null
    private var totalFocusPauseMillis = 0L
    private var resumeCheckpoint: ResumeCheckpoint? = null
    private val preparation = ReaderTtsAudioPreparation(
        scope, isSilent = { !hasSpeech(it) },
        onBufferChanged = { readyBytes, largestSegmentBytes ->
            Log.i(TAG, "prefetch readyBytes=$readyBytes largestReadySegmentBytes=$largestSegmentBytes")
        },
        openSource = ::openSource,
    )

    override suspend fun initialize(): Result<List<ReaderTtsVoiceOption>> {
        return try {
            withContext(Dispatchers.IO) {
                // Keep initialization, generation and release serialized across engine lifetimes.
                nativeMutex.withLock {
                    check(!closed) { "朗读已停止，请重新开始" }
                    if (model == null) {
                        val startedAt = SystemClock.elapsedRealtime()
                        val manifest = context.assets.open("$MODEL_DIR/manifest.json").bufferedReader().use {
                            JSONObject(it.readText()).getJSONArray("files")
                        }
                        val files = (0 until manifest.length()).map { index ->
                            val file = manifest.getJSONObject(index)
                            MnnReaderAssets.AssetSpec(file.getString("name"), file.getLong("size"), file.getString("sha256"))
                        }
                        val directory = MnnReaderAssets.install(File(context.filesDir, "offline-voice"), files) {
                            context.assets.open("$MODEL_DIR/$it")
                        }
                        currentCoroutineContext().ensureActive()
                        val supported = directory.resolve("frontend/supported-codepoints.txt")
                            .useLines { lines -> lines.map { it.toInt(16) }.toSet() }
                        check(supported.isNotEmpty()) { "内置中文词典无法读取" }
                        val chinese = MnnChineseFrontend(directory)
                        val created = try { MnnReaderNative.nativeCreate(directory.absolutePath) }
                        catch (failure: Throwable) { chinese.close(); throw failure }
                        try {
                            currentCoroutineContext().ensureActive()
                            if (closed) throw CancellationException("Engine closed during initialization")
                        } catch (failure: Throwable) {
                            MnnReaderNative.nativeRelease(created)
                            chinese.close()
                            throw failure
                        }
                        frontend = ReaderTtsChineseFrontend(supported)
                        chineseFrontend = chinese
                        model = created
                        Log.i(TAG, "model=ayato-guetlzy-mnn distilledBert=true threads=2 frontPrecision=High decodePrecision=Low sid=7 sampleRate=$SAMPLE_RATE modelReadyMs=${SystemClock.elapsedRealtime() - startedAt}")
                    }
                }
            }
            Result.success(voices)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(IllegalStateException("离线声音准备失败，请重试：${failure.message}", failure))
        }
    }

    override fun applySettings(settings: ReaderTtsSettings) {
        // Speed and pitch are applied at playback; prepared natural-rate PCM remains valid.
        val resolved = settings.copy(voiceName = ReaderBundledVoices.resolve(settings.voiceName).name)
        if (resolved.voiceName != this.settings.voiceName) preparation.clearUndo()
        this.settings = resolved
    }

    override fun prepareNext(segment: ReaderTtsSegment) {
        if (!closed && model != null) preparation.prepareNext(segment, settings)
    }

    private fun preparedSpeech(segment: ReaderTtsSegment): ReaderTtsPreparedText? {
        // A shorter tail is a write-time decision. Both policies use the same text and phones.
        val key = if (segment.shortReplyPause) segment.copy(shortReplyPause = false) else segment
        return preparedText.get(key)
    }

    override fun hasSpeech(segment: ReaderTtsSegment): Boolean =
        preparedSpeech(segment) != ReaderTtsPreparedText.NoSpeech

    override fun canReadShortReply(segment: ReaderTtsSegment): Boolean = frontend?.canReadShortReply(segment) == true

    override fun updateShortReplyPause(utteranceId: String, enabled: Boolean) {
        synchronized(audioLock) {
            if (pausePolicyUtterance == utteranceId) shortReplyPause = enabled
        }
    }

    override fun prepareUpcoming(segments: List<ReaderTtsSegment>, retainMatchingTail: Boolean) {
        if (!closed && model != null) preparation.prepareUpcoming(segments, settings, retainMatchingTail)
    }

    override fun prepareAfterTextChange(segments: List<ReaderTtsSegment>, completeThroughChapter: Int?) {
        if (!closed && model != null) preparation.prepareUpcoming(segments, settings,
            completeThroughChapter = completeThroughChapter, afterRuleEdit = true)
    }

    override fun speak(utteranceId: String, segment: ReaderTtsSegment): Boolean =
        startSpeech(utteranceId, segment, initialNextSegment = null)

    override fun speak(
        utteranceId: String,
        segment: ReaderTtsSegment,
        initialNextSegment: suspend () -> ReaderTtsSegment?,
    ): Boolean = startSpeech(utteranceId, segment, initialNextSegment)

    private fun startSpeech(
        utteranceId: String,
        segment: ReaderTtsSegment,
        initialNextSegment: (suspend () -> ReaderTtsSegment?)?,
    ): Boolean {
        if (closed || model == null) return false
        synchronized(audioLock) {
            if (!segmentDrained) stopCurrentPlayback()
            else {
                // A natural successor keeps the drained track, including its cumulative head.
                epoch.incrementAndGet()
                playbackJob?.cancel()
                playbackJob = null
            }
            segmentDrained = false
            pausePolicyUtterance = utteranceId
            shortReplyPause = segment.shortReplyPause
        }
        val generation = epoch.get()
        val selected = settings
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val stream = preparation.openForPlayback(segment, selected, selected.speechRate, initialNextSegment)
                if (stream == null) {
                    notifyWhilePlaying(generation) {
                        synchronized(audioLock) { segmentDrained = true }
                        Log.i(TAG, "sourceSkipped utterance=$utteranceId chapter=${segment.chapterIndex} offset=${segment.startCharOffset} end=${segment.endCharOffset}")
                        callback.onUtteranceSkipped(utteranceId)
                    }
                } else {
                    try {
                        play(generation, utteranceId, segment, stream, selected)
                    } finally {
                        stream.close()
                    }
                    notifyWhilePlaying(generation) { callback.onUtteranceCompleted(utteranceId) }
                }
            } catch (_: CancellationException) {
                // Stopping an old request must neither confirm nor fail a later request.
            } catch (failure: Exception) {
                synchronized(audioLock) {
                    if (isCurrent(generation)) releaseAudioOutput()
                }
                notifyCurrent(generation) {
                    callback.onUtteranceError(utteranceId, failure.message ?: "离线播放失败，请重试")
                }
            }
        }
        playbackJob = job
        job.start()
        return true
    }

    private suspend fun openSource(segment: ReaderTtsSegment, selected: ReaderTtsSettings): ReaderAudioChunkSource {
        val speech = preparedSpeech(segment) as? ReaderTtsPreparedText.Speech
            ?: return ReaderAudioChunkSource { null }
        val startedAt = SystemClock.elapsedRealtime()
        val cpuStartedAt = Process.getElapsedCpuTime()
        val voice = ReaderBundledVoices.resolve(selected.voiceName)
        val location = "chapter=${segment.chapterIndex} offset=${segment.startCharOffset}"
        Log.i(TAG, "synthesisStart $location end=${segment.endCharOffset} chars=${segment.spokenText.length} sid=${voice.speakerId} elapsedRealtime=$startedAt")
        val inputs = nativeMutex.withLock {
            if (closed) throw CancellationException("Engine closed")
            val chinese = checkNotNull(chineseFrontend)
            speech.units.flatMap { unit ->
                val chunks = chinese.prepareBounded(unit.text, boundaries = AndroidReaderTtsTextBoundaries::analyze)
                chunks.mapIndexed { index, input ->
                    input to if (index == chunks.lastIndex) unit.endBoundary else ReaderTtsEndBoundary.NONE
                }
            }
        }
        var index = 0
        var totalFrames = 0L
        var firstSignal = -1L
        var lastSignal = -1L
        return ReaderAudioChunkSource {
            val part = inputs.getOrNull(index)
            if (part == null) null else {
                val (input, boundary) = part
                val samples = nativeMutex.withLock {
                    if (closed) throw CancellationException("Engine closed")
                    MnnReaderNative.nativeGenerate(checkNotNull(model), input.phones, input.tones,
                        input.languages, input.bertTokens, input.word2ph)
                }
                currentCoroutineContext().ensureActive()
                if (closed) throw CancellationException("Engine closed")
                check(samples.isNotEmpty()) { "这段文字没有生成声音，请重试或换一处开始" }
                val prepared = ReaderTtsProsody.prepare(ReaderSpeechAudio(samples, SAMPLE_RATE), boundary)
                val frames = prepared.samples.size
                val first = prepared.samples.indexOfFirst { kotlin.math.abs(it) > 0.01f }
                val last = prepared.samples.indexOfLast { kotlin.math.abs(it) > 0.01f }
                if (firstSignal < 0 && first >= 0) firstSignal = totalFrames + first
                if (last >= 0) lastSignal = totalFrames + last
                totalFrames += frames
                val now = SystemClock.elapsedRealtime()
                val isLast = index == inputs.lastIndex
                Log.i(TAG, "prosody $location unit=$index boundary=$boundary rawMs=${samples.size * 1000L / SAMPLE_RATE} preparedMs=${frames * 1000L / SAMPLE_RATE}")
                Log.i(TAG, "chunkReady $location unit=$index frames=$frames shortReplyFrames=${prepared.shortReplyFrames} firstSignalFrame=$first lastSignalFrame=$last elapsedRealtime=$now")
                if (isLast) {
                    Log.i(TAG, "synthesisMs=${now - startedAt} audioMs=${totalFrames * 1000 / SAMPLE_RATE} chars=${segment.spokenText.length} rate=${selected.speechRate} $location end=${segment.endCharOffset} sid=${voice.speakerId} processCpuMs=${Process.getElapsedCpuTime() - cpuStartedAt} leadingQuietMs=${firstSignal.coerceAtLeast(0) * 1000 / SAMPLE_RATE} trailingQuietMs=${(totalFrames - 1 - lastSignal.coerceAtLeast(0)) * 1000 / SAMPLE_RATE} boundary=${segment.endBoundary} elapsedRealtime=$now")
                }
                index++
                ReaderAudioChunk(prepared, isLast)
            }
        }
    }

    private suspend fun play(
        generation: Long,
        utteranceId: String,
        segment: ReaderTtsSegment,
        stream: ReaderAudioStream,
        selected: ReaderTtsSettings,
    ) {
        awaitPlaybackAllowed(generation)
        val output = synchronized(audioLock) {
            ensureCurrent(generation)
            audioOutput ?: run {
                val created = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT), SAMPLE_RATE / 5 * Float.SIZE_BYTES))
                    .build()
                if (created.state != AudioTrack.STATE_INITIALIZED) {
                    created.release()
                    error("无法打开音频输出，请重试")
                }
                AudioOutput(created).also {
                    audioOutput = it
                    Log.i(TAG, "trackBuilt utterance=$utteranceId session=${created.audioSessionId} elapsedRealtime=${SystemClock.elapsedRealtime()}")
                }
            }
        }
        val track = output.track
        val startFrame = output.writtenFrames
        fun logPlayback(event: String) = synchronized(audioLock) {
            ensureCurrent(generation)
            Log.i(TAG, "$event utterance=$utteranceId chapter=${segment.chapterIndex} offset=${segment.startCharOffset} chars=${segment.spokenText.length} session=${track.audioSessionId} startFrame=$startFrame endFrame=${output.writtenFrames} playedFrame=${output.playedFrames()} elapsedRealtime=${SystemClock.elapsedRealtime()}")
        }
        var completed = false
        try {
            var threshold = synchronized(audioLock) {
                ensureCurrent(generation)
                activeTrackUtterance = utteranceId
                track.playbackParams = track.playbackParams
                    .setPitch(selected.pitch.coerceIn(0.8f, 1.2f))
                    .setSpeed(selected.speechRate.coerceIn(0.5f, 2f))
                if (focusPauseGate == null) track.play() else track.pause()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val nominal = minOf(output.initialThreshold, track.bufferSizeInFrames)
                    if (track.startThresholdInFrames == nominal) nominal else track.setStartThresholdInFrames(nominal)
                } else track.bufferSizeInFrames
            }
            val writer = object : ReaderChunkTrack {
                override val writtenFrames get() = output.writtenFrames
                override val startThresholdFrames get() = threshold
                override fun playedFrames(): Long = synchronized(audioLock) {
                    ensureCurrent(generation)
                    reportResumedPlayback(track)
                    output.playedFrames()
                }
                override suspend fun awaitAllowed() = awaitPlaybackAllowed(generation)
                override fun clockMillis() = playbackClockMillis()
                override fun write(samples: FloatArray, offset: Int, count: Int): Int = synchronized(audioLock) {
                    ensureCurrent(generation)
                    if (focusPauseGate != null) return@synchronized 0
                    val accepted = track.write(samples, offset, minOf(count, SAMPLE_RATE / 20), AudioTrack.WRITE_NON_BLOCKING)
                    if (accepted > 0) output.writtenFrames += accepted
                    accepted
                }
            }
            playReaderChunks(writer, stream::peek, stream::releaseChunk,
                effectiveFrames = { chunk -> chunk.frames(shortReplyPause) },
                onStarted = {
                    logPlayback("playStart")
                    notifyWhilePlaying(generation) {
                        callback.onUtteranceStarted(utteranceId)
                        callback.onUtteranceRangeStart(utteranceId, 0, segment.spokenText.length)
                    }
                },
                onChunkWritten = { index, from, until ->
                    // A tiny clause may be all the producer can supply right now. Lower the
                    // startup threshold only after its PCM is safely in the track.
                    val frames = (until - from).toInt()
                    if (frames in 1 until threshold && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        synchronized(audioLock) {
                            ensureCurrent(generation)
                            threshold = track.setStartThresholdInFrames(frames)
                        }
                    }
                    Log.i(TAG, "chunkWritten utterance=$utteranceId chapter=${segment.chapterIndex} offset=${segment.startCharOffset} unit=$index session=${track.audioSessionId} startFrame=$from endFrame=$until elapsedRealtime=${SystemClock.elapsedRealtime()}")
                },
            )
            logPlayback("playEnd")
            completed = true
        } finally {
            synchronized(audioLock) {
                if (audioOutput === output) {
                    if (completed) {
                        segmentDrained = true
                        activeTrackUtterance = null
                        resumeCheckpoint = null
                    } else releaseAudioOutput()
                }
            }
        }
    }

    override fun pauseForAudioFocus(): Boolean = synchronized(audioLock) {
        if (closed) return@synchronized false
        if (focusPauseGate != null) return@synchronized true
        val gate = CompletableDeferred<Unit>()
        focusPauseGate = gate
        focusPauseStartedAt = SystemClock.elapsedRealtime()
        try {
            activeTrack?.let { track ->
                track.pause()
                Log.i(TAG, "focusPaused utterance=$activeTrackUtterance session=${track.audioSessionId} frame=${track.playbackHeadPosition}")
            }
        } catch (_: IllegalStateException) {
            // The service will cancel this task and rebuild if the track can no longer be retained.
            return@synchronized false
        }
        true
    }

    override fun resumeAfterAudioFocus(): Boolean {
        val gate = synchronized(audioLock) {
            if (closed) return false
            val pending = focusPauseGate ?: return false
            try {
                activeTrack?.let { track ->
                    resumeCheckpoint = activeTrackUtterance?.let { id ->
                        ResumeCheckpoint(id, track.audioSessionId,
                            requireNotNull(audioOutput).playedFrames(), SystemClock.elapsedRealtime())
                    }
                    track.play()
                }
            } catch (_: IllegalStateException) {
                return false
            }
            totalFocusPauseMillis += SystemClock.elapsedRealtime() - requireNotNull(focusPauseStartedAt)
            focusPauseStartedAt = null
            focusPauseGate = null
            pending
        }
        gate.complete(Unit)
        return true
    }

    private suspend fun awaitPlaybackAllowed(generation: Long) {
        while (true) {
            currentCoroutineContext().ensureActive()
            ensureCurrent(generation)
            val gate = synchronized(audioLock) { focusPauseGate } ?: return
            gate.await()
        }
    }

    private fun playbackClockMillis(): Long = synchronized(audioLock) {
        val now = SystemClock.elapsedRealtime()
        now - totalFocusPauseMillis - (focusPauseStartedAt?.let { now - it } ?: 0)
    }

    private fun reportResumedPlayback(track: AudioTrack) = synchronized(audioLock) {
        val checkpoint = resumeCheckpoint ?: return@synchronized
        if (activeTrack !== track || focusPauseGate != null) return@synchronized
        val frame = requireNotNull(audioOutput).playedFrames()
        if (frame > checkpoint.frame) {
            val now = SystemClock.elapsedRealtime()
            Log.i(TAG, "focusResumed utterance=${checkpoint.utteranceId} session=${checkpoint.sessionId} frame=$frame elapsedRealtime=$now resumeDelayMs=${now - checkpoint.requestedAt}")
            resumeCheckpoint = null
        }
    }

    override fun stop() {
        // Invalidating the consumer first prevents a cancelled prefetch from releasing
        // the startup join barrier while its old playback generation is still current.
        stopCurrentPlayback()
        preparation.clear()
        val gate = synchronized(audioLock) {
            focusPauseGate.also {
                focusPauseGate = null
                focusPauseStartedAt = null
                totalFocusPauseMillis = 0
            }
        }
        gate?.cancel()
    }

    override fun interruptForTextChange() = stopCurrentPlayback()

    private fun stopCurrentPlayback() {
        epoch.incrementAndGet()
        playbackJob?.cancel()
        playbackJob = null
        synchronized(audioLock) { releaseAudioOutput() }
    }

    /** Caller owns audioLock; stale playback jobs must never release a successor's output. */
    private fun releaseAudioOutput() {
        val output = audioOutput
        audioOutput = null
        pausePolicyUtterance = null
        activeTrackUtterance = null
        resumeCheckpoint = null
        segmentDrained = true
        output?.track?.let { track ->
            val session = track.audioSessionId
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.release() }
            Log.i(TAG, "trackReleased session=$session elapsedRealtime=${SystemClock.elapsedRealtime()}")
        }
    }

    override fun shutdown() {
        closed = true
        stop()
        scope.launch {
            nativeMutex.withLock {
                model?.let(MnnReaderNative::nativeRelease)
                chineseFrontend?.close()
                chineseFrontend = null
                model = null
                frontend = null
            }
            scope.cancel()
        }
    }

    private fun isCurrent(generation: Long) = !closed && epoch.get() == generation

    private fun ensureCurrent(generation: Long) {
        if (!isCurrent(generation)) throw CancellationException("Superseded speech")
    }

    private suspend fun notifyCurrent(generation: Long, action: () -> Unit) = withContext(Dispatchers.Main) {
        if (isCurrent(generation)) action()
    }

    private suspend fun notifyWhilePlaying(generation: Long, action: () -> Unit) {
        while (true) {
            awaitPlaybackAllowed(generation)
            val delivered = withContext(Dispatchers.Main) {
                if (!isCurrent(generation)) true
                else if (synchronized(audioLock) { focusPauseGate != null }) false
                else {
                    action()
                    true
                }
            }
            if (delivered) return
        }
    }

    private data class ResumeCheckpoint(val utteranceId: String, val sessionId: Int, val frame: Long, val requestedAt: Long)

    private class AudioOutput(val track: AudioTrack) {
        val initialThreshold = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            track.startThresholdInFrames else track.bufferSizeInFrames
        var writtenFrames = 0L
        private var previousHead = 0L
        private var headEpoch = 0L

        // AudioTrack exposes an unsigned 32-bit counter, not an utterance-relative offset.
        fun playedFrames(): Long {
            val head = track.playbackHeadPosition.toLong() and 0xffff_ffffL
            if (head < previousHead) headEpoch += 1L shl 32
            previousHead = head
            return headEpoch + head
        }
    }

    companion object {
        private const val TAG = "OfflineReaderTts"
        private const val MODEL_DIR = "ayato-guetlzy-v1"
        private const val SAMPLE_RATE = 44_100
        private val nativeMutex = Mutex()
        val voices = ReaderBundledVoices.options.map { ReaderTtsVoiceOption(it.name, it.displayName) }
    }
}
