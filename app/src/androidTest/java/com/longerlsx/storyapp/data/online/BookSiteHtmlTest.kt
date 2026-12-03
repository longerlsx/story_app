package com.longerlsx.storyapp.data.online

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BookSiteHtmlTest {
    @Test
    fun parsesSearchCardsAndResolvesRelativeLinksOnAndroid() {
        val context = InstrumentationRegistry.getInstrumentation().context
        val tt = context.assets.open("online/tt.html").bufferedReader().use { it.readText() }
        val eighty = context.assets.open("online/txt80.html").bufferedReader().use { it.readText() }
        val first = TtNovels().parseSearch(tt, "https://ttnovels.com/search").single()
        val second = Txt80().parseSearch(eighty, "https://m.txt80.cc/e/search/result/").single()
        org.junit.Assert.assertEquals("天蚕土豆", first.author)
        org.junit.Assert.assertEquals("斗破苍穹", first.title)
        org.junit.Assert.assertEquals("https://ttnovels.com/book/17882-qiye-19039", first.detailUrl)
        org.junit.Assert.assertEquals("凡人修仙传", second.title)
        org.junit.Assert.assertEquals("忘语", second.author)
        org.junit.Assert.assertEquals("22 MB", second.sizeLabel)
        org.junit.Assert.assertEquals("https://m.txt80.cc/wuxia/2018/09/txt9190.html", second.detailUrl)
    }
}
