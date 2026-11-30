package com.longerlsx.storyapp.core.model

data class ReaderBundledVoice(
    val name: String,
    val displayName: String,
    val speakerId: Int,
)

object ReaderBundledVoices {
    const val DEFAULT_NAME = "piper:aishell3:ssb1448"

    val options = listOf(
        ReaderBundledVoice(DEFAULT_NAME, "SSB1448", 127),
    )

    fun resolve(name: String?): ReaderBundledVoice = options.firstOrNull { it.name == name } ?: options.first()
}
