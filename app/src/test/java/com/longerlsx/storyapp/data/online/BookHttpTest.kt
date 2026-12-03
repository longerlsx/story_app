package com.longerlsx.storyapp.data.online

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BookHttpTest {
    private open class Response(url: URL, val status: Int, val next: String? = null) : HttpURLConnection(url) {
        val posted = java.io.ByteArrayOutputStream()
        var closed = false
        override fun getOutputStream() = posted
        override fun getResponseCode() = status
        override fun getHeaderField(name: String?) = if (name == "Location") next else null
        override fun getInputStream(): InputStream = ByteArrayInputStream("done".toByteArray())
        override fun connect() {}
        override fun usingProxy() = false
        override fun disconnect() { closed = true }
    }

    @Test
    fun postFollows302AsGetAndChecksEachRedirectBeforeOpening() = runBlocking {
        val seen = mutableListOf<Response>()
        val http = BookHttp(setOf("m.txt80.cc")) { url ->
            Response(url, if (seen.isEmpty()) 302 else 200, "/result").also(seen::add)
        }
        val page = http.page("https://m.txt80.cc/search", "keyboard=test")
        assertEquals(listOf("POST", "GET"), seen.map { it.requestMethod })
        assertEquals("keyboard=test", seen.first().posted.toString("UTF-8"))
        assertEquals("https://m.txt80.cc/result", page.url)
        assertEquals("done", page.html)
        assertTrue(seen.all { it.closed })
        for (next in listOf("http://m.txt80.cc/", "https://m.txt80.cc.evil.example/", "https://m.txt80.cc:8443/path")) {
            var opens = 0
            val redirected = BookHttp(setOf("m.txt80.cc")) { opens++; Response(it, 302, next) }
            assertThrows(IOException::class.java) { runBlocking { redirected.page("https://m.txt80.cc/search") } }
            assertEquals(1, opens)
        }
    }

    @Test
    fun reportsRealBytesWhenSizeUnknownAndRejectsTruncation() = runBlocking {
        val file = File.createTempFile("novel-response", ".txt")
        try {
            var claimed: String? = null
            val http = BookHttp(setOf("example.test")) { url ->
                object : Response(url, 200) {
                    override fun getHeaderField(name: String?) = if (name == "Content-Length") claimed else null
                }
            }
            val progress = mutableListOf<Pair<Long, Long?>>()
            http.download("https://example.test/book", file) { count, size -> progress += count to size }
            assertEquals(listOf(4L to null), progress)
            assertEquals("done", file.readText())
            claimed = "8"
            assertThrows(IOException::class.java) { runBlocking { http.download("https://example.test/book", file) { _, _ -> } } }
        } finally {
            file.delete()
        }
        Unit
    }

    @Test
    fun cancellingAnIdleReadDisconnectsIt() = runBlocking {
        val reading = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val http = BookHttp(setOf("example.test")) { url ->
            object : Response(url, 200) {
                override fun getInputStream() = object : InputStream() {
                    override fun read(): Int {
                        reading.countDown()
                        check(disconnected.await(3, TimeUnit.SECONDS)) { "read was left running" }
                        throw IOException("closed")
                    }
                }
                override fun disconnect() { disconnected.countDown() }
            }
        }
        val worker = launch(Dispatchers.IO) { http.page("https://example.test/search") }
        try {
            assertTrue(reading.await(3, TimeUnit.SECONDS))
            worker.cancelAndJoin()
            assertEquals(0, disconnected.count)
        } finally {
            disconnected.countDown()
            worker.cancelAndJoin()
        }
    }
}
