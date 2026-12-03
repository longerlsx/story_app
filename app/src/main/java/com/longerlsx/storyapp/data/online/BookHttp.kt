package com.longerlsx.storyapp.data.online

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

internal data class HtmlPage(val html: String, val url: String)

internal class BookHttp(
    private val hosts: Set<String>,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    suspend fun page(url: String, form: String? = null): HtmlPage = request(url, form) { connection, active ->
        val bytes = ByteArrayOutputStream()
        copyBody(connection, bytes, 2L * 1024 * 1024, active) { _, _ -> }
        HtmlPage(bytes.toString("UTF-8"), connection.url.toExternalForm())
    }

    suspend fun download(url: String, file: File, onBytes: (Long, Long?) -> Unit) {
        request(url, null) { connection, active ->
            file.outputStream().buffered().use { output ->
                copyBody(connection, output, 80L * 1024 * 1024, active, onBytes)
            }
        }
    }

    private suspend fun <T> request(
        address: String,
        form: String?,
        read: (HttpURLConnection, () -> Boolean) -> T,
    ): T = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            val current = AtomicReference<HttpURLConnection?>()
            continuation.invokeOnCancellation { current.get()?.disconnect() }
            try {
                var url = URL(address)
                var body = form
                var redirects = 0
                while (continuation.isActive) {
                    if (!permitted(url, hosts)) throw IOException("下载地址不可用")
                    val connection = open(url)
                    current.set(connection)
                    try {
                        if (!continuation.isActive) break
                        connection.instanceFollowRedirects = false
                        connection.connectTimeout = 20_000
                        connection.readTimeout = 20_000
                        connection.setRequestProperty("Accept-Encoding", "identity")
                        if (body != null) {
                            connection.requestMethod = "POST"
                            connection.doOutput = true
                            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                        }
                        val status = connection.responseCode
                        if (status in redirectCodes) {
                            if (++redirects > 5) throw IOException("重定向过多")
                            val location = connection.getHeaderField("Location") ?: throw IOException("缺少重定向地址")
                            url = URL(url, location.trim())
                            if (status in 301..303) body = null
                            continue
                        }
                        if (status != 200) throw IOException("HTTP " + status)
                        continuation.resume(read(connection) { continuation.isActive })
                        return@suspendCancellableCoroutine
                    } finally {
                        current.compareAndSet(connection, null)
                        connection.disconnect()
                    }
                }
            } catch (failure: Exception) {
                if (continuation.isActive) continuation.resumeWithException(failure)
            }
        }
    }

    private fun copyBody(
        connection: HttpURLConnection,
        output: OutputStream,
        limit: Long,
        active: () -> Boolean,
        onBytes: (Long, Long?) -> Unit,
    ) {
        if (connection.contentEncoding?.equals("identity", ignoreCase = true) == false) {
            throw IOException("响应编码不可用")
        }
        val length = connection.getHeaderField("Content-Length")?.toLongOrNull()?.takeIf { it >= 0 }
        if (length != null && length > limit) throw IOException("响应超过大小限制")
        var count = 0L
        connection.inputStream.use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                if (!active()) throw CancellationException()
                val read = input.read(buffer)
                if (read < 0) break
                count += read
                if (count > limit) throw IOException("响应超过大小限制")
                output.write(buffer, 0, read)
                onBytes(count, length)
            }
        }
        if (count == 0L || (length != null && length != count)) throw IOException("未取得完整文件")
    }

    companion object {
        private val redirectCodes = setOf(301, 302, 303, 307, 308)

        fun permitted(url: URL, hosts: Set<String>) = url.protocol == "https" &&
            url.host.lowercase() in hosts && url.userInfo == null && (url.port == -1 || url.port == 443)
    }
}
