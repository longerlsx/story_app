package com.longerlsx.storyapp.feature.reader.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.os.Process
import android.util.Log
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
import kotlinx.coroutines.delay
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
    private var frontend: ReaderTtsChineseFrontend? = null
    private var chineseFrontend: MnnChineseFrontend? = null
    @Volatile private var settings = ReaderTtsSettings()
    private var playbackJob: Job? = null
    private var audioOutput: AudioOutput? = null
    private val activeTrack: AudioTrack? get() = audioOutput?.track
    private var segmentDrained = true
    private var activeTrackUtterance: String? = null
    private var focusPauseGate: CompletableDeferred<Unit>? = null
    private var focusPauseStartedAt: Long? = null
    private var totalFocusPauseMillis = 0L
    private var resumeCheckpoint: ResumeCheckpoint? = null
    private val preparation = ReaderTtsAudioPreparation(
        scope, isSilent = { !hasSpeech(it) },
        onBufferChanged = { readyBytes, largestSegmentBytes ->
            Log.i(TAG, "prefetch readyBytes=$readyBytes largestReadySegmentBytes=$largestSegmentBytes")
        },
        generate = ::generateAudio,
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

    override fun hasSpeech(segment: ReaderTtsSegment): Boolean =
        frontend?.prepare(segment) != ReaderTtsPreparedText.NoSpeech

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
        }
        val generation = epoch.get()
        val selected = settings
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val generated = preparation.takeForPlayback(
                    segment, selected, selected.speechRate, initialNextSegment,
                )
                ensureCurrent(generation)
                when (generated) {
                    is ReaderSpeechAudio -> {
                        play(generation, utteranceId, segment, generated.samples, generated.sampleRate, selected.speechRate, selected.pitch)
                        notifyWhilePlaying(generation) { callback.onUtteranceCompleted(utteranceId) }
                    }
                    ReaderSkippedAudio -> notifyWhilePlaying(generation) {
                        synchronized(audioLock) { segmentDrained = true }
                        Log.i(TAG, "sourceSkipped utterance=$utteranceId chapter=${segment.chapterIndex} offset=${segment.startCharOffset} end=${segment.endCharOffset}")
                        callback.onUtteranceSkipped(utteranceId)
                    }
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

    private suspend fun generateAudio(segment: ReaderTtsSegment, selected: ReaderTtsSettings): ReaderPreparedAudio =
        nativeMutex.withLock {
            val jobContext = currentCoroutineContext()
            jobContext.ensureActive()
            if (closed) throw CancellationException("Engine closed")
            val readyModel = checkNotNull(model)
            val preparedSpeech = when (val prepared = checkNotNull(frontend).prepare(segment)) {
                is ReaderTtsPreparedText.Speech -> prepared
                ReaderTtsPreparedText.NoSpeech -> return@withLock ReaderSkippedAudio
            }
            val startedAt = SystemClock.elapsedRealtime()
            val cpuStartedAt = Process.getElapsedCpuTime()
            val voice = ReaderBundledVoices.resolve(selected.voiceName)
            Log.i(TAG, "synthesisStart chapter=${segment.chapterIndex} offset=${segment.startCharOffset} end=${segment.endCharOffset} chars=${segment.spokenText.length} sid=${voice.speakerId} elapsedRealtime=$startedAt")
            val chinese = checkNotNull(chineseFrontend)
            // Bound decoder workspace after letter/number expansion. Existing ICU word boundaries
            // keep a forced memory limit from splitting ordinary Chinese words unnecessarily.
            val inputs = preparedSpeech.units.flatMap { unit ->
                val chunks = chinese.prepareBounded(unit.text, boundaries = AndroidReaderTtsTextBoundaries::analyze)
                chunks.mapIndexed { index, input ->
                    input to if (index == chunks.lastIndex) unit.endBoundary else ReaderTtsEndBoundary.NONE
                }
            }
            val parts = inputs.mapIndexed { index, (input, boundary) ->
                jobContext.ensureActive()
                val samples = MnnReaderNative.nativeGenerate(readyModel, input.phones, input.tones,
                    input.languages, input.bertTokens, input.word2ph)
                jobContext.ensureActive()
                if (closed) throw CancellationException("Engine closed")
                check(samples.isNotEmpty()) { "这段文字没有生成声音，请重试或换一处开始" }
                val natural = ReaderSpeechAudio(samples, SAMPLE_RATE)
                ReaderTtsProsody.prepare(natural, boundary).also { prepared ->
                    Log.i(TAG, "prosody chapter=${segment.chapterIndex} offset=${segment.startCharOffset} unit=$index boundary=$boundary rawMs=${natural.samples.size * 1000L / natural.sampleRate} preparedMs=${prepared.samples.size * 1000L / prepared.sampleRate}")
                }
            }
            if (parts.isEmpty()) return@withLock ReaderSkippedAudio
            val audio = ReaderSpeechAudio(FloatArray(parts.sumOf { it.samples.size }), SAMPLE_RATE)
            var destination = 0
            for (part in parts) {
                part.samples.copyInto(audio.samples, destination)
                destination += part.samples.size
            }
            val completedAt = SystemClock.elapsedRealtime()
            // Diagnostic only: never trim consonants or reinterpret every quiet interval as a pause.
            val firstSignal = audio.samples.indexOfFirst { kotlin.math.abs(it) > 0.01f }.coerceAtLeast(0)
            val lastSignal = audio.samples.indexOfLast { kotlin.math.abs(it) > 0.01f }.coerceAtLeast(0)
            Log.i(TAG, "synthesisMs=${completedAt - startedAt} audioMs=${audio.samples.size.toLong() * 1000 / audio.sampleRate} chars=${segment.spokenText.length} rate=${selected.speechRate} chapter=${segment.chapterIndex} offset=${segment.startCharOffset} end=${segment.endCharOffset} sid=${voice.speakerId} processCpuMs=${Process.getElapsedCpuTime() - cpuStartedAt} leadingQuietMs=${firstSignal * 1000L / audio.sampleRate} trailingQuietMs=${(audio.samples.size - 1 - lastSignal) * 1000L / audio.sampleRate} boundary=${segment.endBoundary} elapsedRealtime=$completedAt")
            ReaderSpeechAudio(audio.samples, audio.sampleRate)
        }

    private suspend fun play(
        generation: Long,
        utteranceId: String,
        segment: ReaderTtsSegment,
        samples: FloatArray,
        sampleRate: Int,
        speechRate: Float,
        pitch: Float,
    ) {
        awaitPlaybackAllowed(generation)
        val output = synchronized(audioLock) {
            ensureCurrent(generation)
            audioOutput ?: run {
                val created = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT), sampleRate / 5 * 4))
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
        val endFrame = startFrame + samples.size
        fun playedFrames(): Long = synchronized(audioLock) {
            ensureCurrent(generation)
            output.playedFrames()
        }
        fun logPlayback(event: String) {
            Log.i(TAG, "$event utterance=$utteranceId chapter=${segment.chapterIndex} offset=${segment.startCharOffset} chars=${segment.spokenText.length} session=${track.audioSessionId} startFrame=$startFrame endFrame=$endFrame playedFrame=${playedFrames()} elapsedRealtime=${SystemClock.elapsedRealtime()}")
        }
        var completed = false
        try {
            synchronized(audioLock) {
                ensureCurrent(generation)
                activeTrackUtterance = utteranceId
                // The preceding unit is drained before changing parameters on this shared track.
                track.playbackParams = track.playbackParams
                    .setPitch(pitch.coerceIn(0.8f, 1.2f))
                    .setSpeed(speechRate.coerceIn(0.5f, 2f))
                if (focusPauseGate == null) track.play() else track.pause()
            }
            var offset = 0
            var announced = false
            suspend fun announceIfStarted(head: Long) {
                if (!announced && head > startFrame) {
                    announced = true
                    logPlayback("playStart")
                    notifyWhilePlaying(generation) {
                        callback.onUtteranceStarted(utteranceId)
                        callback.onUtteranceRangeStart(utteranceId, 0, segment.spokenText.length)
                    }
                }
            }
            while (offset < samples.size) {
                currentCoroutineContext().ensureActive()
                awaitPlaybackAllowed(generation)
                val written = track.write(samples, offset, minOf(sampleRate / 20, samples.size - offset), AudioTrack.WRITE_BLOCKING)
                ensureCurrent(generation)
                check(written >= 0) { "音频输出已中断，请继续或重新开始" }
                if (written == 0) {
                    delay(10)
                    continue
                }
                offset += written
                synchronized(audioLock) {
                    ensureCurrent(generation)
                    output.writtenFrames += written
                }
                reportResumedPlayback(track)
                announceIfStarted(playedFrames())
            }
            var lastHead = -1L
            var lastAdvancedAt = playbackClockMillis()
            while (true) {
                awaitPlaybackAllowed(generation)
                val head = playedFrames()
                reportResumedPlayback(track)
                announceIfStarted(head)
                if (head >= endFrame) break
                if (head != lastHead) {
                    lastHead = head
                    lastAdvancedAt = playbackClockMillis()
                }
                check(playbackClockMillis() - lastAdvancedAt < 5_000) { "音频播放停滞，请继续或重新开始" }
                delay(10)
            }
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
