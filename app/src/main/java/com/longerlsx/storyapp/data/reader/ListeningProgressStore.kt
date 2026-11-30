package com.longerlsx.storyapp.data.reader

import com.longerlsx.storyapp.core.model.ListeningProgress
import com.longerlsx.storyapp.data.book.writeFileAtomically
import java.io.File
import java.util.Base64
import java.util.Properties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ListeningProgressStore(
    filesDir: File,
    private val writeScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val progressFile = File(filesDir, "listening-progress.properties")
    private val mutex = Mutex()
    private val pendingLock = Any()
    private var session = 0L
    private val pending = ArrayDeque<PendingWrite>()
    private val confirmed = mutableMapOf<String, ListeningProgress>()
    private var lastConfirmed: ListeningProgress? = null
    private var latestWrite: Deferred<Result<Unit>>? = null
    private var writerRunning = false

    /** A new explicit starting point may move backwards; arrival order, never max(offset), wins. */
    fun beginSession(): Long = synchronized(pendingLock) { ++session }

    fun enqueue(progress: ListeningProgress, session: Long): Deferred<Result<Unit>>? =
        enqueueWrite(progress, session)

    suspend fun save(progress: ListeningProgress) {
        requireNotNull(enqueueWrite(progress, null)).await().getOrThrow()
    }

    suspend fun awaitPendingWrites() {
        synchronized(pendingLock) { latestWrite }?.await()?.getOrThrow()
    }

    private fun enqueueWrite(progress: ListeningProgress, owner: Long?): Deferred<Result<Unit>>? {
        require(progress.bookId.isNotBlank()) { "Listening progress requires a book ID" }
        require(progress.chapterIndex >= 0 && progress.charOffset >= 0 && progress.updatedAt >= 0) {
            "Listening progress cannot contain negative positions or timestamps"
        }
        val completion: CompletableDeferred<Result<Unit>>
        val startWriter: Boolean
        synchronized(pendingLock) {
            if (owner != null && owner != session) return null
            confirmed[progress.bookId] = progress
            lastConfirmed = progress
            // Coalesce only consecutive pending events of the same owner/book. An old
            // book still gets its final checkpoint before the next book becomes last.
            val tail = pending.lastOrNull()?.takeIf { it.owner == owner && it.progress.bookId == progress.bookId }
            if (tail != null) {
                tail.progress = progress
                completion = tail.completion
            } else {
                completion = CompletableDeferred()
                pending.addLast(PendingWrite(progress, owner, completion))
            }
            latestWrite = completion
            startWriter = !writerRunning
            writerRunning = true
        }
        if (startWriter) writeScope.launch {
            while (true) {
                val next = synchronized(pendingLock) {
                    pending.removeFirstOrNull().also { if (it == null) writerRunning = false }
                } ?: break
                val result = try {
                    persist(next.progress)
                    synchronized(pendingLock) {
                        if (confirmed[next.progress.bookId] == next.progress) confirmed.remove(next.progress.bookId)
                        if (lastConfirmed == next.progress) lastConfirmed = null
                    }
                    Result.success(Unit)
                } catch (cancelled: CancellationException) {
                    next.completion.complete(Result.failure(cancelled))
                    synchronized(pendingLock) {
                        pending.forEach { it.completion.complete(Result.failure(cancelled)) }
                        pending.clear()
                        writerRunning = false
                    }
                    throw cancelled
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
                next.completion.complete(result)
            }
        }
        return completion
    }

    private suspend fun persist(progress: ListeningProgress) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                // A malformed existing file must not silently become an empty replacement.
                val properties = readProperties()
                val prefix = keyPrefix(progress.bookId)
                properties.setProperty("$prefix.bookTitle", progress.bookTitle)
                properties.setProperty("$prefix.chapterIndex", progress.chapterIndex.toString())
                properties.setProperty("$prefix.charOffset", progress.charOffset.toString())
                properties.setProperty("$prefix.chapterTitle", progress.chapterTitle)
                properties.setProperty("$prefix.updatedAt", progress.updatedAt.toString())
                properties.setProperty("$prefix.completed", progress.completed.toString())
                properties.setProperty(KEY_LAST_BOOK_ID, progress.bookId)
                writeFileAtomically(progressFile) { properties.store(it, null) }
            }
        }
    }

    suspend fun load(bookId: String): ListeningProgress? {
        synchronized(pendingLock) { confirmed[bookId] }?.let { return it }
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                readPropertiesForRestore()?.readProgress(bookId)
            }
        }
    }

    suspend fun loadLast(): ListeningProgress? {
        synchronized(pendingLock) { lastConfirmed }?.let { return it }
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                val properties = readPropertiesForRestore() ?: return@withContext null
                val bookId = properties.getProperty(KEY_LAST_BOOK_ID) ?: return@withContext null
                properties.readProgress(bookId)
            }
        }
    }

    private fun readProperties(): Properties = Properties().apply {
        if (progressFile.exists()) progressFile.inputStream().use(::load)
    }

    // Invalid Properties syntax (for example a malformed Unicode escape) invalidates
    // this file as a whole. Restoration remains read-only; IO errors still reach callers.
    private fun readPropertiesForRestore(): Properties? = try {
        readProperties()
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun Properties.readProgress(bookId: String): ListeningProgress? {
        if (bookId.isBlank()) return null
        val prefix = keyPrefix(bookId)
        val bookTitle = getProperty("$prefix.bookTitle") ?: return null
        val chapterIndex = getProperty("$prefix.chapterIndex")?.toIntOrNull() ?: return null
        val charOffset = getProperty("$prefix.charOffset")?.toIntOrNull() ?: return null
        val chapterTitle = getProperty("$prefix.chapterTitle") ?: return null
        val updatedAt = getProperty("$prefix.updatedAt")?.toLongOrNull() ?: return null
        val completed = getProperty("$prefix.completed")?.toBooleanStrictOrNull() ?: return null
        if (chapterIndex < 0 || charOffset < 0 || updatedAt < 0) return null
        return ListeningProgress(bookId, bookTitle, chapterIndex, charOffset, chapterTitle, updatedAt, completed)
    }

    private fun keyPrefix(bookId: String): String =
        "book." + Base64.getUrlEncoder().withoutPadding().encodeToString(bookId.toByteArray(Charsets.UTF_8))

    private data class PendingWrite(
        var progress: ListeningProgress,
        val owner: Long?,
        val completion: CompletableDeferred<Result<Unit>>,
    )

    private companion object {
        const val KEY_LAST_BOOK_ID = "lastBookId"
    }
}
