package com.longerlsx.storyapp.data.online

import com.longerlsx.storyapp.core.model.Book
import java.text.Normalizer
import java.util.Locale

enum class SearchStatus { Idle, Searching, Complete, Incomplete, Offline }
enum class DownloadPhase { Queued, Fetching, Downloading, Importing, Failed }

data class OnlineWork(
    val key: String,
    val title: String,
    val author: String?,
    val complete: Boolean?,
    val sizeLabel: String?,
    internal val hits: List<SiteHit> = emptyList(),
)
data class BookTask(val work: OnlineWork, val phase: DownloadPhase, val percent: Int? = null, val error: String? = null)
data class BookNotice(val id: Long, val title: String, val localId: String, val duplicate: Boolean)
data class LocalDownload(val id: String, val duplicate: Boolean)

data class OnlineBookState(
    val query: String = "",
    val status: SearchStatus = SearchStatus.Idle,
    val results: List<OnlineWork> = emptyList(),
    val tasks: List<BookTask> = emptyList(),
    val notice: BookNotice? = null,
    internal val knownBooks: Map<String, String> = emptyMap(),
) {
    fun localId(work: OnlineWork, books: List<Book>): String? {
        knownBooks[work.key]?.let { id -> if (books.any { it.id == id }) return id }
        val author = normalized(work.author)
        if (author.isEmpty()) return null
        val title = normalized(work.title)
        return books.singleOrNull { normalized(displayTitle(it.title)) == title && normalized(it.author) == author }?.id
    }
}

private val spaces = Regex("\\s+")
private fun displayTitle(raw: String): String = raw.trim().removeSuffix("(精校版)")
    .removeSuffix("（精校版）").trim().removeSurrounding("《", "》").trim()

private fun normalized(value: String?): String =
    Normalizer.normalize(value.orEmpty(), Normalizer.Form.NFKC).trim().removeSurrounding("《", "》")
        .replace(spaces, "").lowercase(Locale.ROOT)

internal fun searchResults(query: String, hits: List<SiteHit>): List<OnlineWork> {
    val term = normalized(query)
    if (term.isEmpty()) return emptyList()
    return hits.filter { it.title.isNotBlank() && (normalized(it.title).contains(term) || normalized(it.author).contains(term)) }
        .distinctBy { it.siteId to it.detailUrl }
        .groupBy {
            val author = normalized(it.author)
            if (author.isEmpty()) "hit:${it.siteId}:${it.detailUrl}" else "book:${normalized(displayTitle(it.title))}\u0000$author"
        }.map { (key, copies) ->
            val first = copies.first()
            val complete = copies.mapNotNull { it.complete }.maxOrNull()
            OnlineWork(key, displayTitle(first.title), first.author?.trim(), complete, copies.firstNotNullOfOrNull { it.sizeLabel }, copies)
        }.sortedWith(compareBy<OnlineWork> {
            when (term) {
                normalized(it.title) -> 0
                normalized(it.author) -> 1
                else -> 2
            }
        }.thenBy { normalized(it.title) }.thenBy { normalized(it.author) }.thenBy { it.key })
}
