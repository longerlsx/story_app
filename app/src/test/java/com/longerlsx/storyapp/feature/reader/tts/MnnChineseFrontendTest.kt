package com.longerlsx.storyapp.feature.reader.tts

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MnnChineseFrontendTest {
    private val lexicon = """
        @neutral	漂亮
        你	n,i:3
        好	h,ao:3
        不	b,u:4
        漂	p,iao:4
        亮	l,iang:4
        漂亮	p,iao:4 l,iang:4
        一	y,i:1
        段	d,uan:4
        看	k,an:4
        诶	EE,ei:2
        爱	AA,ai:4
        重	zh,ong:4
        庆	q,ing:4
        银	y,in:2
        行	x,ing:2
        重庆	ch,ong:2 q,ing:4
        银行	y,in:2 h,ang:2
    """.trimIndent()
    private val vocabulary = "[PAD]\n[UNK]\n[CLS]\n[SEP]\n你\n好\n.\n不\n漂\n亮\n一\n段\n看\n诶\n爱\n重\n庆\n银\n行\n,\n"

    private fun frontend(vararg words: Pair<String, String>): MnnChineseFrontend {
        val segmenter = object : MnnChineseSegmenter {
            override fun tag(text: String): List<Pair<String, String>> {
                val result = mutableListOf<Pair<String, String>>()
                var offset = 0
                while (offset < text.length) {
                    val item = words.firstOrNull { text.startsWith(it.first, offset) }
                        ?: (text[offset].toString() to "x")
                    result += item
                    offset += item.first.length
                }
                return result
            }
            override fun cutForSearch(text: String) = listOf(text)
            override fun close() = Unit
        }
        return MnnChineseFrontend(lexicon.reader(), vocabulary.reader(), segmenter)
    }

    @Test
    fun chineseUsesBv211PhonesThirdToneSandhiAndBertBlankAlignment() {
        val input = requireNotNull(frontend("你好" to "l").prepare("你好。"))
        assertEquals("你好.", input.text)
        assertArrayEquals(intArrayOf(0, 0, 0, 62, 0, 40, 0, 37, 0, 16, 0, 107, 0, 0, 0), input.phones)
        assertArrayEquals(intArrayOf(0, 0, 0, 2, 0, 2, 0, 3, 0, 3, 0, 0, 0, 0, 0), input.tones)
        assertArrayEquals(IntArray(15), input.languages)
        assertArrayEquals(intArrayOf(2, 4, 5, 6, 3), input.bertTokens)
        assertArrayEquals(intArrayOf(3, 4, 4, 2, 2), input.word2ph)
        assertEquals(input.phones.size, input.word2ph.sum())
    }

    @Test
    fun buYiAndNeutralToneRulesOperateAcrossTokenizerWordBoundaries() {
        val frontend = frontend("不" to "d", "漂亮" to "a", "一" to "m", "段" to "n", "看" to "v")
        val bu = requireNotNull(frontend.prepare("不漂亮"))
        assertEquals(listOf(0, 2, 2, 4, 4, 5, 5, 0), bu.tones.filterIndexed { i, _ -> i % 2 == 1 })
        val yi = requireNotNull(frontend.prepare("一段"))
        assertEquals(listOf(0, 2, 2, 4, 4, 0), yi.tones.filterIndexed { i, _ -> i % 2 == 1 })
        val repeat = requireNotNull(frontend.prepare("看一看"))
        assertEquals(listOf(0, 4, 4, 5, 5, 4, 4, 0), repeat.tones.filterIndexed { i, _ -> i % 2 == 1 })
    }

    @Test
    fun phrasePronunciationsOverrideAmbiguousSingleCharacters() {
        val input = requireNotNull(frontend("重庆" to "ns", "银行" to "n").prepare("重庆银行"))
        assertEquals(listOf(0, 22, 67, 73, 50, 99, 49, 37, 15, 0), input.phones.filterIndexed { i, _ -> i % 2 == 1 })
        assertEquals(listOf(0, 2, 2, 4, 4, 2, 2, 2, 2, 0), input.tones.filterIndexed { i, _ -> i % 2 == 1 })
    }

    @Test
    fun unknownCodepointsAreSkippedLocallyAndLettersRemainSpeakable() {
        val frontend = frontend("你好" to "l")
        val input = requireNotNull(frontend.prepare("你𰻞🙂好 AI。"))
        assertEquals("你,好诶爱.", input.text)
        assertEquals(input.bertTokens.size, input.word2ph.size)
        assertEquals(input.phones.size, input.word2ph.sum())
        assertNotNull(frontend.prepare("A"))
        assertNull(frontend.prepare("#🙂𰻞。"))
    }

    @Test
    fun thirdToneBeforeAMixedToneWordUsesTheOriginalBv2Rule() {
        val sandhi = MnnChineseToneSandhi(
            pronounce = { emptyList() },
            search = { listOf("好", "喜欢", "好喜欢") },
            neutral = emptySet(),
            nonNeutral = emptySet(),
        )
        assertEquals(listOf(2, 3, 1), sandhi.modify("好喜欢", "v", listOf(3, 3, 1)))
    }

    @Test
    fun boundedPreparationKeepsSentencePunctuationAtTheExactCharacterLimit() {
        val frontend = frontend("你好" to "l")
        for (ending in listOf("？", "。")) {
            val inputs = frontend.prepareBounded("你好你好$ending", 4, ReaderTtsTextBoundaries::codePoints)
            assertEquals(listOf(if (ending == "？") "你好你好?" else "你好你好."), inputs.map { it.text })
            assertEquals(inputs.single().phones.size, inputs.single().word2ph.sum())
        }
        val longer = frontend.prepareBounded("你好你好你好。", 4, ReaderTtsTextBoundaries::codePoints)
        assertEquals(listOf("你好你好", "你好."), longer.map { it.text })
    }

    @Test
    fun boundedPreparationCountsExpandedLetterNamesAndPreservesAllContent() {
        val inputs = frontend("你好" to "l").prepareBounded("你AI好你好。", 4, ReaderTtsTextBoundaries::codePoints)
        assertEquals(listOf("你诶爱好", "你好."), inputs.map { it.text })
        inputs.forEach {
            assertEquals(it.bertTokens.size, it.word2ph.size)
            assertEquals(it.phones.size, it.word2ph.sum())
        }
    }
}
