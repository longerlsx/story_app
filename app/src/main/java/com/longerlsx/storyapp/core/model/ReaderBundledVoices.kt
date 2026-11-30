package com.longerlsx.storyapp.core.model

data class ReaderBundledVoice(
    val name: String,
    val displayName: String,
    val speakerId: Int,
)

object ReaderBundledVoices {
    const val DEFAULT_NAME = "mnn:guetlzy:ayato"

    val options = listOf(
        ReaderBundledVoice(DEFAULT_NAME, "神里绫人", 7),
    )

    fun resolve(name: String?): ReaderBundledVoice = options.firstOrNull { it.name == name } ?: options.first()
}
