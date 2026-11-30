package com.longerlsx.storyapp.feature.reader.tts

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises shipped assets and JNI, without an injected engine or cached PCM. */
@RunWith(AndroidJUnit4::class)
class MnnReaderNativeTest {
    @Test
    fun realModelsGenerateDifferentLengthsAndRejectInvalidOrReleasedCalls() {
        val application = ApplicationProvider.getApplicationContext<Context>()
        val modelDirectory = installModels(application)
        val samples = listOf(
            "我外公说，你的方法很好。",
            "夜色渐深，他推开窗，看见远处的山林。清风穿过树梢，带来一阵熟悉的花香，让人心安。",
        )
        assertEquals(40, samples.last().length)
        MnnChineseFrontend(modelDirectory).use { frontend ->
            val inputs = samples.map { checkNotNull(frontend.prepare(it)) }
            val handle = MnnReaderNative.nativeCreate(modelDirectory.absolutePath)
            assertTrue("Native engine must have a valid handle", handle > 0)
            try {
                val lengths = inputs.mapIndexed { index, input ->
                    exportInput(application.cacheDir, index, input)
                    val wallStart = SystemClock.elapsedRealtime()
                    val cpuStart = Process.getElapsedCpuTime()
                    val pcm = generate(handle, input)
                    val wallMs = SystemClock.elapsedRealtime() - wallStart
                    val cpuMs = Process.getElapsedCpuTime() - cpuStart
                    assertTrue("Segment $index must produce speech", pcm.size >= SAMPLE_RATE / 10)
                    assertEquals("Decoder hop size must remain 512", 0, pcm.size % 512)
                    assertTrue("Segment $index must contain only finite samples", pcm.all(Float::isFinite))
                    assertTrue("Segment $index must not be silent", pcm.any { abs(it) > 0.00001f })
                    writeFloatWav(File(application.cacheDir, "ayato-android-$index.wav"), pcm)
                    Log.i("MnnReaderNativeTest", "segment=$index frames=${pcm.size} sampleRate=$SAMPLE_RATE wallMs=$wallMs cpuMs=$cpuMs")
                    pcm.size
                }
                assertTrue("Longer text must resize the decoder output", lengths[1] > lengths[0])
                val input = inputs.first()
                expectNativeError("lengths differ") {
                    MnnReaderNative.nativeGenerate(handle, input.phones, input.tones.dropLast(1).toIntArray(),
                        input.languages, input.bertTokens, input.word2ph)
                }
            } finally {
                MnnReaderNative.nativeRelease(handle)
            }
            expectNativeError("closed or unavailable") { generate(handle, inputs.first()) }
            // A second release is harmless and must never dereference a freed native object.
            MnnReaderNative.nativeRelease(handle)
        }
    }

    private fun installModels(context: Context): File {
        val manifest = context.assets.open("$ASSET_DIRECTORY/manifest.json").bufferedReader().use {
            JSONObject(it.readText()).getJSONArray("files")
        }
        val specs = (0 until manifest.length()).map { index ->
            val file = manifest.getJSONObject(index)
            MnnReaderAssets.AssetSpec(file.getString("name"), file.getLong("size"), file.getString("sha256"))
        }
        return MnnReaderAssets.install(File(context.filesDir, "offline-voice"), specs) {
            context.assets.open("$ASSET_DIRECTORY/$it")
        }
    }

    private fun generate(handle: Long, input: MnnChineseInput) = MnnReaderNative.nativeGenerate(
        handle, input.phones, input.tones, input.languages, input.bertTokens, input.word2ph,
    )

    private fun expectNativeError(message: String, action: () -> Unit) {
        val error = runCatching(action).exceptionOrNull()
        assertTrue("Expected a Java exception, received $error", error is IllegalStateException)
        assertTrue("Unexpected native failure: $error", error!!.message.orEmpty().contains(message))
    }

    private fun exportInput(directory: File, index: Int, input: MnnChineseInput) {
        val json = JSONObject().put("text", input.text).put("sampleRate", SAMPLE_RATE)
        mapOf("phones" to input.phones, "tones" to input.tones, "languages" to input.languages,
            "bertTokens" to input.bertTokens, "word2ph" to input.word2ph).forEach { (name, values) ->
            json.put(name, JSONArray(values.toList()))
        }
        File(directory, "ayato-android-$index-input.json").writeText(json.toString(2))
    }

    private fun writeFloatWav(file: File, pcm: FloatArray) {
        val bytes = pcm.size * Float.SIZE_BYTES
        val output = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        output.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + bytes)
        output.put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
        output.putShort(3).putShort(1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * Float.SIZE_BYTES)
        output.putShort(Float.SIZE_BYTES.toShort()).putShort(32)
        output.put("data".toByteArray(Charsets.US_ASCII)).putInt(bytes)
        pcm.forEach { output.putFloat(it) }
        file.writeBytes(output.array())
    }

    private companion object {
        const val ASSET_DIRECTORY = "ayato-guetlzy-v1"
        const val SAMPLE_RATE = 44_100
    }
}
