package com.longerlsx.storyapp.data.online

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DownloadArchiveAndroidTest {
    @Test fun legacyEntryNameAndChineseBodySurviveAndroidZipReader() {
        val root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "zip").toFile()
        try {
            val archive = File(root, "download")
            val body = "第一章 重逢\r\n河上的月光。".toByteArray(Charset.forName("GB18030"))
            ZipOutputStream(archive.outputStream(), Charset.forName("GBK")).use { zip ->
                for ((name, bytes) in listOf("说明.txt" to "说明".toByteArray(), "长篇正文.txt" to body)) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            assertArrayEquals(body, DownloadText.extract(archive, root).readBytes())
        } finally {
            root.deleteRecursively()
        }
    }
}
