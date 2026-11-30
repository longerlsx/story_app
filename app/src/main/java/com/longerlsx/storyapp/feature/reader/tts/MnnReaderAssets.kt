package com.longerlsx.storyapp.feature.reader.tts

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** Caller holds the engine's native mutex and runs installation on an IO dispatcher. */
internal object MnnReaderAssets {
    private const val VERSION = "ayato-guetlzy-v1"
    private const val MARKER = ".manifest.sha256"
    data class AssetSpec(val name: String, val size: Long, val sha256: String)

    fun install(root: File, files: List<AssetSpec>, open: (String) -> InputStream): File {
        require(files.isNotEmpty() && files.map { it.name }.distinct().size == files.size)
        for (spec in files) {
            require(!File(spec.name).isAbsolute && '\\' !in spec.name && spec.name != MARKER &&
                spec.name.none { it.isISOControl() } &&
                spec.name.split('/').all { it.isNotEmpty() && it != "." && it != ".." })
            require(spec.size > 0 && spec.sha256.matches(Regex("[a-fA-F0-9]{64}")))
        }
        val identity = hex(MessageDigest.getInstance("SHA-256").digest(files.sortedBy { it.name }
            .joinToString("\n") { "${it.name}\t${it.size}\t${it.sha256.lowercase()}" }.toByteArray(Charsets.UTF_8)))
        val installed = root.resolve(VERSION)
        val marker = installed.resolve(MARKER)
        if (marker.isFile && marker.readText() == identity && files.all {
                val file = installed.resolve(it.name)
                file.isFile && file.length() == it.size
            }) return installed

        val staging = root.resolve(".$VERSION.partial")
        if (staging.exists() && !staging.deleteRecursively()) throw IOException("无法清理未完成的语音资源")
        if (!staging.mkdirs()) throw IOException("无法创建语音资源目录")
        try {
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            for (spec in files) {
                val outputFile = staging.resolve(spec.name)
                val parent = requireNotNull(outputFile.parentFile)
                if (!parent.isDirectory && !parent.mkdirs()) {
                    throw IOException("无法创建语音资源子目录")
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                open(spec.name).use { input ->
                    outputFile.outputStream().use { output ->
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            copied += count
                            if (copied > spec.size) throw IOException("语音资源大小不匹配：${spec.name}")
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                    }
                }
                if (copied != spec.size || !hex(digest.digest()).equals(spec.sha256, ignoreCase = true)) {
                    throw IOException("语音资源校验失败：${spec.name}")
                }
            }
            staging.resolve(MARKER).writeText(identity)
            if (installed.exists() && !installed.deleteRecursively()) throw IOException("无法替换语音资源")
            if (!staging.renameTo(installed)) throw IOException("无法启用语音资源")
            return installed
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}
