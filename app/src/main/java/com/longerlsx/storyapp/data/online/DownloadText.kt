package com.longerlsx.storyapp.data.online

import com.longerlsx.storyapp.data.book.TxtCharsetDetector
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.zip.ZipInputStream

internal class BodyTooLarge : IOException("文件过大，暂不支持导入")

internal fun cleanDownloadDirectory(directory: File) {
    val root = directory.toPath()
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
    try {
        // Walk without FOLLOW_LINKS. Even an unexpected link can only be unlinked.
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    } catch (_: IOException) {
        // A locked leftover can be reclaimed on the next launch; the local library is independent.
    } catch (_: java.io.UncheckedIOException) {
        // Deferred directory traversal can report the same I/O failure through the stream.
    }
}

internal object DownloadText {
    const val MAX_BODY_BYTES = 24L * 1024 * 1024
    private const val MAX_EXPANDED_BYTES = 100L * 1024 * 1024
    private val extraText = Regex("说明|免责声明|版权声明|广告|网址|下载地址|readme", RegexOption.IGNORE_CASE)
    private val html = Regex("""(?is)^\s*(?:<\?xml|<!--|<!doctype\s+html|<(?:html|head|body|script|meta|title)\b)""")
    private val htmlFragment = Regex("""(?is)^<(h[1-6]|div|a|form|p|span|section|table|button)\b[^>]*>.*?</\1\s*>""")

    fun extract(
        source: File,
        directory: File,
        maxBody: Long = MAX_BODY_BYTES,
        maxExpanded: Long = MAX_EXPANDED_BYTES,
        checkActive: () -> Unit = {},
    ): File {
        val header = prefix(source)
        if (!header.startsWith(0x50, 0x4b, 3, 4) && !header.startsWith(0x50, 0x4b, 5, 6)) {
            validateText(source, header, maxBody)
            return source
        }
        val count = zipEntryCount(source)
        val output = File.createTempFile("正文-", ".txt", directory)
        var expanded = 0L
        fun account(bytes: Int) {
            checkActive()
            expanded += bytes
            if (expanded > maxExpanded) invalid()
        }
        try {
            try {
                unpack(source, output, Charsets.UTF_8, count, maxBody, ::account)
            } catch (_: IllegalArgumentException) {
                // Older ZIPs may omit the UTF-8 flag and store the entry names in GBK.
                unpack(source, output, Charset.forName("GBK"), count, maxBody, ::account)
            }
            validateText(output, prefix(output), maxBody)
            return output
        } catch (failure: Exception) {
            output.delete()
            throw failure
        }
    }

    private fun unpack(
        source: File, output: File, charset: Charset, expectedCount: Int,
        maxBody: Long, account: (Int) -> Unit,
    ) {
        var count = 0
        var novels = 0
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        ZipInputStream(source.inputStream().buffered(), charset).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++count > expectedCount || entry.name.endsWith("AndroidManifest.xml", true)) invalid()
                val name = entry.name.substringAfterLast('/').substringAfterLast('\\')
                val isBook = !entry.isDirectory && name.endsWith(".txt", true) && !extraText.containsMatchIn(name)
                if (isBook && ++novels > 1) invalid()
                var size = 0L
                (if (isBook) output.outputStream().buffered() else null).use { out ->
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        account(read)
                        size += read
                        if (isBook && size > maxBody) throw BodyTooLarge()
                        out?.write(buffer, 0, read)
                    }
                }
                zip.closeEntry()
            }
        }
        if (novels != 1 || count != expectedCount) invalid()
    }

    // ZipInputStream accepts streams ending immediately after the final local entry.
    // Require a complete central directory/end record as well as each entry's CRC.
    private fun zipEntryCount(file: File): Int = RandomAccessFile(file, "r").use { input ->
        val length = input.length()
        val tail = ByteArray(minOf(length, 65557L).toInt())
        input.seek(length - tail.size)
        input.readFully(tail)
        fun word(i: Int) = (tail[i].toInt() and 255) or ((tail[i + 1].toInt() and 255) shl 8)
        fun dword(i: Int) = word(i).toLong() or (word(i + 2).toLong() shl 16)
        for (i in tail.size - 22 downTo 0) {
            if (dword(i) != 0x06054b50L || i + 22 + word(i + 20) != tail.size) continue
            val entries = word(i + 10)
            val centralOffset = dword(i + 16)
            if (word(i + 4) != 0 || word(i + 6) != 0 || word(i + 8) != entries ||
                entries == 0 || centralOffset + dword(i + 12) != length - tail.size + i) invalid()
            input.seek(centralOffset)
            if (input.readInt() != 0x504b0102) invalid()
            return@use entries
        }
        invalid()
    }

    private fun prefix(file: File): ByteArray = file.inputStream().buffered().use { input ->
        val bytes = ByteArray(minOf(file.length(), 8192L).toInt())
        java.io.DataInputStream(input).readFully(bytes)
        bytes
    }

    private fun validateText(file: File, head: ByteArray, maxBody: Long) {
        if (file.length() > maxBody) throw BodyTooLarge()
        if (head.isEmpty() || head.startsWith(0x52, 0x61, 0x72, 0x21) || head.startsWith(0x1f, 0x8b) ||
            head.startsWith(0x37, 0x7a, 0xbc, 0xaf) || head.startsWith(0x25, 0x50, 0x44, 0x46)) invalid()
        val preview = head.toString(TxtCharsetDetector.detect(head)).removePrefix("\uFEFF").trimStart()
        if (html.containsMatchIn(preview) || htmlFragment.containsMatchIn(preview) ||
            preview.any { it < ' ' && it != '\t' && it != '\r' && it != '\n' && it != '\u000c' }) invalid()
    }

    private fun ByteArray.startsWith(vararg signature: Int) =
        size >= signature.size && signature.indices.all { (this[it].toInt() and 255) == signature[it] }

    private fun invalid(): Nothing = throw IOException("暂时无法获取完整文件")
}
