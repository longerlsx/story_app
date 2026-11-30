package com.longerlsx.storyapp.data.reader

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TextBlockingTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun reopenedParagraphOnlyOffersRemainingSourceRuns() {
        val raw = "欢迎【广告】阅读。\n欢迎阅读。"
        val projection = TextProjection(raw, listOf(TextBlockRule("【广告】")))
        assertEquals("欢迎阅读。\n欢迎阅读。", projection.text)
        assertEquals(6, projection.rawOffset(2))
        assertEquals(2, projection.rawEnd(2))
        assertEquals(2, projection.visibleOffset(4))
        val pieces = projection.piecesAt(6)
        assertEquals(listOf("欢迎", "阅读。"), pieces.map { it.text })
        assertEquals(listOf("欢迎", "阅读。"), TextProjection.selectedRuns(pieces, setOf(0, 1)))
        assertEquals(listOf("欢迎"), TextProjection.selectedRuns(pieces, setOf(0)))
        assertEquals(1, projection.preview(TextBlockRule("欢迎阅读")).count)
        assertEquals(0, projection.preview(TextBlockRule("广告")).count)
        assertFalse(projection.preview(TextBlockRule("欢迎")).excerpts.any { it.text.contains("广告") })
        val both = listOf(TextBlockRule("欢迎阅读"), TextBlockRule("【广告】"))
        assertEquals("欢迎阅读。\n。", TextProjection(raw, both).text)
        assertEquals("欢迎阅读。\n。", TextProjection(raw, both.reversed()).text)
    }

    @Test fun splitsVisibleSentencesUrlAndBracketsWhilePreservingFullText() {
        val raw = "甲句！【站点广告】墨迹干了www.bqg.com落款只剩半行。"
        val pieces = TextProjection(raw, emptyList()).piecesAt(3)
        assertEquals(listOf("甲句！", "【站点广告】", "墨迹干了", "www.bqg.com", "落款只剩半行。"), pieces.map { it.text })
        assertEquals(listOf("甲句！【站点广告】", "落款只剩半行。"), TextProjection.selectedRuns(pieces, setOf(0, 1, 4)))
    }

    @Test fun variationsRespectWholeTokensAndRawUrlDelimiters() {
        val rule = TextBlockRule("请记住域名www.bqg123.com", varyUrl = true)
        fun remaining(raw: String) = TextProjection(raw, listOf(rule)).text
        assertEquals("，正文", remaining("请记住域名m.bqg99.cc，正文"))
        assertEquals("落款", remaining("请记住域名m.bqg99.cc落款"))
        assertEquals(" 后文", remaining("请记住域名m.bqg99.cc 后文"))
        val url256 = "m.bqg.cc/" + "a".repeat(247)
        assertEquals("。", remaining("请记住域名$url256。"))
        assertEquals("请记住域名${url256}b。", remaining("请记住域名${url256}b。"))
        assertEquals(rule.key, rule.copy(text = "请记住域名m.bqg99.cc").key)
        assertFalse(rule.canVaryNumber)
    }

    @Test fun numericVariantsAndMinimumsApplyToEachRule() {
        val number = TextBlockRule("第123章未完", varyNumber = true)
        assertTrue(number.valid)
        assertEquals("\n第1234567890123章未完", TextProjection("第１２３４５６７８９０１２章未完\n第1234567890123章未完", listOf(number)).text)
        val prefixOnly = TextBlockRule("本站编号123", varyNumber = true)
        val numbered = "本站编号123456789012。本站编号1234567890123。"
        assertEquals("。本站编号1234567890123。", TextProjection(numbered, listOf(prefixOnly)).text)
        assertTrue(TextBlockRule("阅读").valid)
        assertFalse(TextBlockRule("的，").valid)
        assertFalse(TextBlockRule("QQ群：123456").canVaryNumber)
        assertFalse(TextBlockRule("QQ群：123456", varyNumber = true).valid)
        assertTrue(TextBlockRule("请加QQ群：123456").canVaryNumber)
        assertFalse(TextBlockRule("备用域a.co").canVaryUrl)
        assertTrue(TextBlockRule("备用域名a.co").canVaryUrl)
        assertFalse(TextBlockRule("a.co").canVaryUrl)
    }

    @Test fun matchOverlapsAreHiddenOnceWithoutCrossingParagraphs() {
        val raw = "首Ａ bＣ尾\n留在\n书中\n哈哈哈"
        val rules = listOf("ab", "bc", "在书", "哈哈").map { TextBlockRule(it) }
        assertEquals("首尾\n留在\n书中\n", TextProjection(raw, rules).text)
        assertSame(raw, TextProjection(raw, listOf(TextBlockRule("未命中"))).text)
    }

    @Test fun undoRestoresOnlyChangedRulesAndReloadReflectsCommittedRules() {
        val store = TextBlockRules(directory.root)
        val existing = TextBlockRule("已有广告")
        val disabled = TextBlockRule("暂停广告")
        val fresh = TextBlockRule("新增广告")
        store.add(listOf(existing, disabled))
        store.setEnabled(disabled, false)
        val old = store.rules.value
        val undo = requireNotNull(store.add(listOf(existing, disabled, fresh, fresh)))
        assertEquals(listOf(existing, disabled, fresh), store.rules.value)
        assertEquals(store.rules.value, TextBlockRules(directory.root).rules.value)
        store.undo(undo)
        assertEquals(old, store.rules.value)
        assertEquals(old, TextBlockRules(directory.root).rules.value)
        assertNull(store.add(listOf(fresh, TextBlockRule("的"))))
        assertEquals(old, store.rules.value)
        val deletion = requireNotNull(store.delete(existing))
        store.undo(deletion)
        assertEquals(old, store.rules.value)
    }
}
