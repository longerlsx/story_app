package com.longerlsx.storyapp.data.online

import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

fun builtInBookSites(): List<BookSite> = listOf(TtNovels(), Txt80())

internal class TtNovels : BookSite {
    override val id = "ttnovels"
    private val hosts = setOf("ttnovels.com")
    private val http = BookHttp(hosts)

    override suspend fun search(query: String): List<SiteHit> {
        val page = http.page("https://ttnovels.com/search?q=" + URLEncoder.encode(query, "UTF-8"))
        return parseSearch(page.html, page.url)
    }

    fun parseSearch(html: String, url: String): List<SiteHit> {
        val doc = Jsoup.parse(html, url)
        if (doc.selectFirst(".list-page .empty-state") != null) return emptyList()
        return doc.select(".list-page .book-list .book-card").mapNotNull { card ->
            val link = card.selectFirst("h3 a[href]") ?: return@mapNotNull null
            val detail = link.workLink(hosts) ?: return@mapNotNull null
            val title = link.bookTitle() ?: return@mapNotNull null
            val author = card.selectFirst(".book-author")?.text()?.field("作者")
            val complete = card.selectFirst(".status")?.text()?.let { it.contains("完结") }
            SiteHit(id, detail, title, author, complete)
        }.ifEmpty { throw IOException("搜索结果页不可用") }
    }

    override suspend fun candidates(hit: SiteHit): List<String> {
        val page = http.page(hit.detailUrl)
        return downloadLinks(page.html, page.url)
    }

    fun downloadLinks(html: String, url: String): List<String> = Jsoup.parse(html, url)
        .select(".download-list a.download-button[href]").filter { it.text().startsWith("TXT", true) }
        .mapNotNull { it.workLink(hosts) }.distinct()

    override suspend fun download(url: String, file: File, onBytes: (Long, Long?) -> Unit) =
        http.download(url, file, onBytes)
}

internal class Txt80 : BookSite {
    override val id = "txt80"
    private val pageHosts = setOf("m.txt80.cc")
    private val mirrors = setOf("d.txt80.la", "d.txt80.com")
    private val pages = BookHttp(pageHosts)
    private val files = BookHttp(mirrors)

    override suspend fun search(query: String): List<SiteHit> {
        val form = "show=title%2Csoftwriter&tbname=download&tempid=1&keyboard=" + URLEncoder.encode(query, "UTF-8")
        val page = pages.page("https://m.txt80.cc/e/search/index.php", form)
        return parseSearch(page.html, page.url)
    }

    fun parseSearch(html: String, url: String): List<SiteHit> {
        val doc = Jsoup.parse(html, url)
        if (doc.title() == "信息提示" && doc.select("b").any { it.text() == "没有搜索到相关的内容" }) return emptyList()
        val results = doc.select(".module").firstOrNull {
            it.selectFirst(".module-hd h2")?.text()?.startsWith("搜索") == true
        } ?: throw IOException("搜索结果页不可用")
        return results.select(".imgtextlist li").mapNotNull { row ->
            val link = row.selectFirst(".title a[href]") ?: return@mapNotNull null
            val detail = link.workLink(pageHosts) ?: return@mapNotNull null
            val title = link.bookTitle() ?: return@mapNotNull null
            val fields = row.select(".author").map { it.text() }
            val author = fields.firstNotNullOfOrNull { it.field("作者") }
            val size = fields.firstNotNullOfOrNull { it.field("大小") }
            SiteHit(id, detail, title, author, sizeLabel = size)
        }.ifEmpty {
            if (Regex("""共有\s*0\s*条记录""").containsMatchIn(results.selectFirst("h2")?.text().orEmpty())) emptyList()
            else throw IOException("搜索结果页不可用")
        }
    }

    override suspend fun candidates(hit: SiteHit): List<String> {
        val detail = pages.page(hit.detailUrl)
        val gateway = Jsoup.parse(detail.html, detail.url).select(".bookbutton a[href]")
            .firstNotNullOfOrNull { link -> link.workLink(pageHosts)?.takeIf { URI(it).path.startsWith("/down/") } }
            ?: return emptyList()
        val page = pages.page(gateway)
        return downloadLinks(page.html, page.url)
    }

    fun downloadLinks(html: String, url: String): List<String> = Jsoup.parse(html, url)
        .select(".bookbutton a.downbtn[href]").mapNotNull { it.workLink(mirrors) }.distinct()

    override suspend fun download(url: String, file: File, onBytes: (Long, Long?) -> Unit) =
        files.download(url, file, onBytes)
}

private fun Element.workLink(hosts: Set<String>): String? {
    val href = attr("href").trim()
    if (href.isEmpty()) return null
    return runCatching {
        val url = URL(URL(baseUri()), href.replace(" ", "%20"))
        if (BookHttp.permitted(url, hosts)) url.toURI().toASCIIString() else null
    }.getOrNull()
}

private fun Element.bookTitle() = text().trim().removeSurrounding("《", "》").trim().ifEmpty { null }

private fun String.field(key: String): String? {
    val text = replace('：', ':')
    return if (text.substringBefore(':').trim() == key) text.substringAfter(':', "").trim().ifEmpty { null } else null
}
