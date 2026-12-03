package com.longerlsx.storyapp.data.online

import com.longerlsx.storyapp.core.model.Book
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Actions and session bookkeeping run on the application main scope; I/O never owns screen state. */
class OnlineBookManager(
    private val scope: CoroutineScope,
    sources: List<BookSite>,
    private val directory: File,
    private val shelf: Flow<List<Book>>,
    private val isOffline: () -> Boolean,
    private val save: suspend (File, OnlineWork) -> LocalDownload,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val sites = sources.associateBy { it.id }
    private val mutable = MutableStateFlow(OnlineBookState())
    val state = mutable.asStateFlow()
    private var current: Search? = null
    private val jobs = linkedMapOf<String, Entry>()
    private var active: Job? = null
    private var nextNotice = 0L

    private class Search(val query: String, var remaining: Int) {
        var failed = false
        val hits = mutableListOf<SiteHit>()
        val changes = MutableStateFlow(0)
        val requests = mutableListOf<Job>()
    }

    private class Entry(var task: BookTask, var search: Search?)

    fun search(query: String) {
        val old = current
        current = null
        release(old)
        val term = query.trim()
        mutable.value = mutable.value.copy(query = term, status = SearchStatus.Idle, results = emptyList())
        if (term.isEmpty()) return
        val session = Search(term, sites.size)
        current = session
        start(session)
    }

    private fun start(session: Search) {
        if (isOffline()) {
            session.remaining = 0
            session.failed = true
        }
        publishSearch(session)
        if (session.remaining == 0) return
        sites.values.forEach { site ->
            session.requests += scope.launch {
                val hits = try {
                    withTimeoutOrNull(12_000) { withContext(io) { site.search(session.query) } }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                if (hits == null) session.failed = true else session.hits.addAll(hits)
                session.remaining--
                session.changes.value++
                publishSearch(session)
            }
        }
    }

    private fun publishSearch(session: Search) {
        if (current !== session) return
        val status = when {
            session.remaining > 0 -> SearchStatus.Searching
            session.failed && isOffline() -> SearchStatus.Offline
            session.failed -> SearchStatus.Incomplete
            else -> SearchStatus.Complete
        }
        mutable.value = mutable.value.copy(status = status, results = searchResults(session.query, session.hits))
    }

    private fun release(session: Search?) {
        if (session != null && session !== current && jobs.values.none { it.search === session }) {
            session.requests.forEach { it.cancel() }
        }
    }

    fun enqueue(work: OnlineWork) {
        if (jobs.containsKey(work.key)) return
        jobs[work.key] = Entry(BookTask(work, DownloadPhase.Queued), current)
        publishTasks()
        advance()
    }

    fun retry(key: String) {
        val entry = jobs[key]?.takeIf { it.task.phase == DownloadPhase.Failed } ?: return
        val work = entry.task.work
        jobs.remove(key)
        val session = Search(work.title, sites.size)
        jobs[key] = Entry(BookTask(work, DownloadPhase.Queued), session)
        start(session)
        publishTasks()
        advance()
    }

    fun cancel(key: String) {
        val entry = jobs[key] ?: return
        when (entry.task.phase) {
            DownloadPhase.Importing -> return
            DownloadPhase.Downloading, DownloadPhase.Fetching -> active?.cancel()
            else -> {
                jobs.remove(key)
                release(entry.search)
                publishTasks()
            }
        }
    }

    fun dismiss(key: String) {
        if (jobs[key]?.task?.phase == DownloadPhase.Failed) cancel(key)
    }

    fun consumeNotice(id: Long) {
        if (mutable.value.notice?.id == id) mutable.value = mutable.value.copy(notice = null)
    }

    private fun advance() {
        if (active != null) return
        val entry = jobs.values.firstOrNull { it.task.phase == DownloadPhase.Queued } ?: return
        active = scope.launch(start = CoroutineStart.LAZY) {
            val work = entry.task.work
            try {
                // A queued tap can be cancelled or re-enqueued before this launch runs.
                if (jobs[work.key] !== entry) return@launch
                phase(entry, DownloadPhase.Fetching)
                val existing = mutable.value.localId(work, shelf.first())
                val result = existing?.let { LocalDownload(it, true) } ?: obtain(entry)
                jobs.remove(work.key)
                mutable.value = mutable.value.copy(
                    knownBooks = mutable.value.knownBooks + (work.key to result.id),
                    notice = BookNotice(++nextNotice, work.title, result.id, result.duplicate),
                )
            } catch (cancelled: CancellationException) {
                jobs.remove(work.key)
                throw cancelled
            } catch (failure: Exception) {
                val message = when {
                    storageFull(failure) -> "存储空间不足，请清理后重试"
                    isOffline() -> "网络已断开，请联网后重试"
                    failure is BodyTooLarge -> failure.message
                    else -> "暂时无法获取完整文件"
                }
                entry.task = entry.task.copy(phase = DownloadPhase.Failed, percent = null, error = message)
            } finally {
                val previous = entry.search
                entry.search = null
                release(previous)
                publishTasks()
                active = null
                advance()
            }
        }
        active?.start()
    }

    private suspend fun obtain(entry: Entry): LocalDownload {
        val work = entry.task.work
        val session = requireNotNull(entry.search)
        val details = mutableSetOf<Pair<String, String>>()
        val urls = mutableSetOf<String>()
        var tooLarge = false
        var otherFailure = false
        while (true) {
            val version = session.changes.value
            val updated = searchResults(session.query, session.hits).firstOrNull { it.key == work.key }
            val hits = (work.hits + updated?.hits.orEmpty()).distinctBy { it.siteId to it.detailUrl }
                .sortedWith(compareByDescending<SiteHit> { it.complete == true }.thenByDescending { reasonableSize(it.sizeLabel) })
            entry.task = entry.task.copy(work = work.copy(hits = hits))
            for (hit in hits) {
                if (!details.add(hit.siteId to hit.detailUrl)) continue
                val site = sites[hit.siteId] ?: continue
                val candidates = try {
                    checkConnection()
                    withContext(io) { site.candidates(hit) }
                } catch (failure: Exception) {
                    rethrowTerminal(failure)
                    otherFailure = true
                    continue
                }
                if (candidates.isEmpty()) otherFailure = true
                for (url in candidates) {
                    if (!urls.add(url)) continue
                    try {
                        return attempt(site, url, entry)
                    } catch (failure: Exception) {
                        rethrowTerminal(failure)
                        if (failure is BodyTooLarge) tooLarge = true else otherFailure = true
                        phase(entry, DownloadPhase.Fetching)
                    }
                }
            }
            if (version != session.changes.value) continue
            if (session.remaining == 0) break
            session.changes.first { it != version }
        }
        if (tooLarge && !otherFailure) throw BodyTooLarge()
        throw IOException("没有可用的完整文件")
    }

    private suspend fun attempt(site: BookSite, url: String, entry: Entry): LocalDownload {
        checkConnection()
        var staging: File? = null
        try {
            phase(entry, DownloadPhase.Downloading)
            var last = -1
            val transfer = currentCoroutineContext()[Job]
            val body = withContext(io) {
                Files.createDirectories(directory.toPath())
                val attemptDir = Files.createTempDirectory(directory.toPath(), "book-").toFile()
                staging = attemptDir
                val payload = File(attemptDir, "download")
                site.download(url, payload) { received, total ->
                    val percent = total?.takeIf { it > 0 }?.let { (received * 100.0 / it).toInt().coerceIn(0, 100) }
                    if (percent != null && percent != last) {
                        last = percent
                        scope.launch {
                            if (transfer?.isActive == true && entry.task.phase == DownloadPhase.Downloading)
                                phase(entry, DownloadPhase.Downloading, percent)
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                DownloadText.extract(payload, attemptDir, checkActive = currentCoroutineContext()::ensureActive)
            }
            phase(entry, DownloadPhase.Importing)
            return save(body, entry.task.work)
        } finally {
            withContext(NonCancellable + io) { staging?.deleteRecursively() }
        }
    }

    private fun phase(entry: Entry, phase: DownloadPhase, percent: Int? = null) {
        entry.task = entry.task.copy(phase = phase, percent = percent)
        publishTasks()
    }

    private fun publishTasks() {
        mutable.value = mutable.value.copy(tasks = jobs.values.map { it.task })
    }

    private fun checkConnection() {
        if (isOffline()) throw IOException("网络已断开")
    }

    private fun rethrowTerminal(failure: Exception) {
        if (failure is CancellationException || storageFull(failure) || isOffline()) throw failure
    }

    private fun storageFull(failure: Throwable): Boolean = generateSequence(failure) { it.cause }
        .map { it.message.orEmpty().lowercase(Locale.ROOT) }
        .any { "enospc" in it || "no space left" in it }

    private fun reasonableSize(label: String?): Boolean {
        if (label == null) return false
        val size = Regex("""(?i)([0-9.]+)\s*(k|m|g)(?:i?b)?""").find(label) ?: return false
        val number = size.groupValues[1].toDoubleOrNull() ?: return false
        val mib = when (size.groupValues[2].lowercase(Locale.ROOT)) {
            "k" -> number / 1024
            "g" -> number * 1024
            else -> number
        }
        return mib > 0 && mib <= 80
    }
}
