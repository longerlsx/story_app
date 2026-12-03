package com.longerlsx.storyapp.data.online

import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadTextTest {
    @get:Rule val folder = TemporaryFolder()
    private val novel = "第一章 开篇\n月光落在河岸。\n第二章 归来\n终。".toByteArray(Charsets.UTF_8)

    private fun archive(vararg entries: Pair<String, ByteArray>, encoding: Charset = Charsets.UTF_8): File =
        folder.newFile().also { file ->
            ZipOutputStream(file.outputStream(), encoding).use { zip ->
                entries.forEach { (name, bytes) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }

    @Test fun startupCleanupRemovesOnlyTransferFilesAndNeverFollowsLinksToBooks() {
        val library = folder.newFolder("books")
        val published = File(library, "original.txt").also { it.writeBytes(novel) }
        val tmp = folder.newFolder("downloads")
        File(tmp, "partial").writeText("半本")
        Files.createSymbolicLink(File(tmp, "stale").toPath(), library.toPath())
        cleanDownloadDirectory(tmp)
        assertTrue(tmp.listFiles().isNullOrEmpty())
        assertArrayEquals(novel, published.readBytes())
    }

    @Test fun explanationBeforeNovelStillReturnsExactOriginalBytes() {
        for (encoding in listOf(Charsets.UTF_8, Charset.forName("GBK"))) {
            val archive = archive("说明.txt" to "本站介绍".toByteArray(), "目录/正文.txt" to novel, encoding = encoding)
            assertArrayEquals(novel, DownloadText.extract(archive, folder.root).readBytes())
        }
    }

    @Test fun htmlErrorFragmentsAreRejectedButAngleBracketsInProseSurvive() {
        for (page in listOf("<h1>下载地址已失效</h1>", "<div><a href='/'>返回首页</a></div>")) {
            val file = folder.newFile().also { it.writeText(page) }
            assertThrows(java.io.IOException::class.java) { DownloadText.extract(file, folder.root) }
        }
        val story = folder.newFile().also { it.writeText("第1章 我在信中写道：<再见>。") }
        assertEquals(story, DownloadText.extract(story, folder.root))
    }

    @Test fun retryingLegacyNamesDoesNotResetTheExpandedByteLimit() {
        val zip = archive("readme.txt" to ByteArray(100), "长篇正文.txt" to novel, encoding = Charset.forName("GBK"))
        assertThrows(java.io.IOException::class.java) {
            DownloadText.extract(zip, folder.root, maxBody = 128, maxExpanded = 100L + novel.size)
        }
    }

    @Test fun ambiguousArchiveApkTruncatedZipAndHtmlAreRejected() {
        val badZip = archive("正文.txt" to novel).also { it.writeBytes(it.readBytes().dropLast(10).toByteArray()) }
        val html = folder.newFile().also { it.writeText("  <!doctype html><html>下载失败</html>") }
        val empty = folder.newFile()
        for (file in listOf(badZip, html, empty,
            archive("甲.txt" to novel, "乙.txt" to novel),
            archive("正文.txt" to novel, "AndroidManifest.xml" to byteArrayOf(1)))) {
            assertThrows(java.io.IOException::class.java) { DownloadText.extract(file, folder.root) }
        }
    }

    @Test fun measured24MiBBoundaryAppliesToRawAndExpandedText() {
        val raw = folder.newFile()
        val block = ByteArray(64 * 1024) { 'A'.code.toByte() }
        raw.outputStream().use { out -> repeat(384) { out.write(block) } }
        for (extra in 0..1) {
            if (extra == 1) raw.appendText("B")
            val zip = folder.newFile()
            ZipOutputStream(zip.outputStream()).use { out ->
                out.putNextEntry(ZipEntry("原著.txt"))
                raw.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
            for (file in listOf(raw, zip)) {
                if (extra == 0) assertEquals(24L * 1024 * 1024, DownloadText.extract(file, folder.root).length())
                else assertThrows(BodyTooLarge::class.java) { DownloadText.extract(file, folder.root) }
            }
        }
    }

    @Test fun sameBodyLimitForRawAndZipCountsActualBytes() {
        for (file in listOf(folder.newFile().also { it.writeBytes(novel) }, archive("正文.txt" to novel))) {
            assertArrayEquals(novel, DownloadText.extract(file, folder.root, novel.size.toLong()).readBytes())
            assertThrows(BodyTooLarge::class.java) { DownloadText.extract(file, folder.root, novel.size - 1L) }
        }
        val junk = archive("说明.txt" to ByteArray(150), "正文.txt" to novel)
        assertThrows(java.io.IOException::class.java) { DownloadText.extract(junk, folder.root, 120L, 140L) }
    }
}
