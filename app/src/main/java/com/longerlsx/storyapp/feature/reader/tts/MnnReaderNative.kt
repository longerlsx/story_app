package com.longerlsx.storyapp.feature.reader.tts

/** Lifecycle is serialized by the reader engine's shared native mutex. */
internal object MnnReaderNative {
    init { System.loadLibrary("story_mnn") }

    external fun nativeCreate(modelDir: String): Long
    external fun nativeGenerate(
        handle: Long,
        phones: IntArray,
        tones: IntArray,
        languages: IntArray,
        bertTokens: IntArray,
        word2ph: IntArray,
    ): FloatArray
    external fun nativeRelease(handle: Long)
}
