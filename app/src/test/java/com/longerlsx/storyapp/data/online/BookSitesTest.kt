package com.longerlsx.storyapp.data.online

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BookSitesTest {
    @Test
    fun selectsOnlyWholeTxtAndWorkMirrors() {
        val tt = TtNovels()
        val detail = """<div class="download-list"><a class="download-button" href="/download/1/1">EPUB 免费下载</a>
            <a class="download-button" href="/download/1/2">TXT 免费下载</a></div>"""
        assertEquals(listOf("https://ttnovels.com/download/1/2"), tt.downloadLinks(detail, "https://ttnovels.com/book/1"))
        val gateway = """<table class="bookbutton"><tr><td>
          <a class="downbtn" href="https://d.txt80.la/d/file/down/书.txt ">下载地址1</a>
          <a class="downbtn" href="https://d.txt80.com/d/file/down/书.txt ">下载地址2</a>
          <a class="downbtn" href="http://d.txt80.la/d/file/down/other.txt">过期链接</a>
          <a class="downbtn" href="https://example.org/ad.apk">推广</a>
          <a class="greenBtn">本站APP下载</a></td></tr></table>"""
        assertEquals(
            listOf("https://d.txt80.la/d/file/down/%E4%B9%A6.txt", "https://d.txt80.com/d/file/down/%E4%B9%A6.txt"),
            Txt80().downloadLinks(gateway, "https://m.txt80.cc/down/txt1.html"),
        )
    }

    @Test
    fun distinguishesEmptyResultsFromUnexpectedHtml() {
        val tt = TtNovels()
        assertEquals(emptyList<SiteHit>(), tt.parseSearch("<section class='list-page'><div class='empty-state'></div></section>", "https://ttnovels.com/search"))
        assertEquals(emptyList<SiteHit>(), Txt80().parseSearch("<title>信息提示</title><b>没有搜索到相关的内容</b>", "https://m.txt80.cc/e/search/index.php"))
        assertThrows(IOException::class.java) { tt.parseSearch("<title>请稍候</title>", "https://ttnovels.com/search") }
        assertThrows(IOException::class.java) { Txt80().parseSearch("<title>维护中</title>", "https://m.txt80.cc/") }
    }
}
