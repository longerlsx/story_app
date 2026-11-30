package com.longerlsx.storyapp.feature.reader.tts

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MnnReaderAssetsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val specs = listOf(
        MnnReaderAssets.AssetSpec("enc.mnn", 3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),
        MnnReaderAssets.AssetSpec("dict/words.txt", 5, "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"),
    )
    private fun source(name: String) = when (name) {
        "enc.mnn" -> "abc"
        "dict/words.txt" -> "hello"
        else -> error("Unexpected asset: $name")
    }.byteInputStream()

    @Test
    fun publishesCompleteAssetsAndReusesThemWithoutReopeningSources() {
        val root = temporary.newFolder()
        val unrelated = root.resolve("reader-settings.properties").apply { writeText("keep") }
        val installed = MnnReaderAssets.install(root, specs, ::source)
        assertEquals("abc", installed.resolve("enc.mnn").readText())
        assertEquals("hello", installed.resolve("dict/words.txt").readText())
        assertEquals(installed, MnnReaderAssets.install(root, specs) { error("Must reuse valid files") })
        assertEquals("keep", unrelated.readText())
        assertEquals(2, root.listFiles()!!.size)
    }

    @Test
    fun revisedManifestReplacesSameSizedFiles() {
        val root = temporary.newFolder()
        MnnReaderAssets.install(root, specs, ::source)
        val revised = specs.map {
            if (it.name == "enc.mnn") it.copy(sha256 = "b5d4045c3f466fa91fe2cc6abe79232a1a57cdf104f7a26e716e0a1e2789df78") else it
        }
        val installed = MnnReaderAssets.install(root, revised) { name ->
            if (name == "enc.mnn") "ABC".byteInputStream() else source(name)
        }
        assertEquals("ABC", installed.resolve("enc.mnn").readText())
    }

    @Test
    fun badHashTruncationAndInterruptedCopyNeverReplaceExistingFilesAndCanBeRetried() {
        for (failure in listOf("hash", "size", "io")) {
            val root = temporary.newFolder()
            val installed = root.resolve("ayato-guetlzy-v1").apply { mkdirs() }
            val previous = installed.resolve("enc.mnn").apply { writeText("ab") }
            val unrelated = root.resolve("book.txt").apply { writeText("novel") }
            val error = runCatching {
                MnnReaderAssets.install(root, specs) { name ->
                    if (name == "enc.mnn") source(name) else when (failure) {
                        "hash" -> "HELLO".byteInputStream()
                        "size" -> "he".byteInputStream()
                        else -> throw IOException("Interrupted asset source")
                    }
                }
            }.exceptionOrNull()
            assertTrue("Expected failed $failure copy", error is IOException)
            assertEquals("ab", previous.readText())
            assertFalse(installed.resolve("dict/words.txt").exists())
            assertEquals("novel", unrelated.readText())
            assertEquals(2, root.listFiles()!!.size)
            assertEquals("hello", MnnReaderAssets.install(root, specs, ::source).resolve("dict/words.txt").readText())
        }
    }

    @Test
    fun stalePartialInstallationIsDiscardedBeforeRetry() {
        val root = temporary.newFolder()
        root.resolve(".ayato-guetlzy-v1.partial").apply { mkdirs() }.resolve("enc.mnn").writeText("incomplete")
        val installed = MnnReaderAssets.install(root, specs, ::source)
        assertEquals("abc", installed.resolve("enc.mnn").readText())
        assertEquals(listOf(installed), root.listFiles()!!.toList())
    }

    @Test
    fun invalidAssetPathsCannotWriteOutsideTheModelDirectory() {
        val root = temporary.newFolder()
        val existing = root.resolve("book.txt").apply { writeText("novel") }
        for (name in listOf("../book.txt", "/book.txt", "dict/../../book.txt")) {
            val error = runCatching {
                MnnReaderAssets.install(root, listOf(specs.first().copy(name = name)), ::source)
            }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
        }
        assertEquals("novel", existing.readText())
        assertEquals(listOf(existing), root.listFiles()!!.toList())
    }
}
