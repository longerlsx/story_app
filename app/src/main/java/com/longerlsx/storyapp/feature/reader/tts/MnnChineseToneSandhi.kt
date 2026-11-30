// Copyright (c) 2021 PaddlePaddle Authors. All Rights Reserved.
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.longerlsx.storyapp.feature.reader.tts

/* Adapted from BV2 1.1.1 text/tone_sandhi.py (PaddlePaddle, Apache-2.0).
 * Keep this order: 不、一、轻声、三声. Voine's partial Kotlin port changes
 * merge boundaries and omits part of the three-tone rule, so it is not used.
 */
internal class MnnChineseToneSandhi(
    private val pronounce: (String) -> List<MnnChineseSyllable>,
    private val search: (String) -> List<String>,
    private val neutral: Set<String>,
    private val nonNeutral: Set<String>,
) {
    fun preMerge(words: List<Pair<String, String>>): List<Pair<String, String>> {
        var pendingBu = ""
        val bu = mutableListOf<Pair<String, String>>()
        for ((word, pos) in words) {
            val merged = pendingBu + word
            if (merged != "不") bu += merged to pos
            pendingBu = if (merged == "不") merged else ""
        }
        if (pendingBu.isNotEmpty()) bu += pendingBu to "d"
        val repeats = mutableListOf<Pair<String, String>>()
        var index = 0
        while (index < bu.size) {
            val (word, pos) = bu[index]
            if (index > 0 && index + 1 < bu.size && word == "一" &&
                bu[index - 1].first == bu[index + 1].first && bu[index - 1].second == "v"
            ) {
                val previous = repeats.removeAt(repeats.lastIndex)
                repeats += previous.first + "一" + bu[index + 1].first to previous.second
                index += 2
            } else {
                repeats += word to pos
                index++
            }
        }
        val yi = mutableListOf<Pair<String, String>>()
        for (word in repeats) {
            if (yi.lastOrNull()?.first == "一") {
                val previous = yi.removeAt(yi.lastIndex)
                yi += previous.first + word.first to previous.second
            } else yi += word
        }
        val reduplication = mutableListOf<Pair<String, String>>()
        for (word in yi) {
            if (reduplication.lastOrNull()?.first == word.first) {
                val previous = reduplication.removeAt(reduplication.lastIndex)
                reduplication += previous.first + word.first to previous.second
            } else reduplication += word
        }
        val threes = mergeThrees(mergeThrees(reduplication, all = true), all = false)
        val er = mutableListOf<Pair<String, String>>()
        for (word in threes) {
            if (word.first == "儿" && er.isNotEmpty() && er.last().first != "#") {
                val previous = er.removeAt(er.lastIndex)
                er += previous.first + word.first to previous.second
            } else er += word
        }
        return er
    }

    private fun mergeThrees(words: List<Pair<String, String>>, all: Boolean): List<Pair<String, String>> {
        val tones = words.map { pronounce(it.first).map(MnnChineseSyllable::tone) }
        val result = mutableListOf<Pair<String, String>>()
        val merged = BooleanArray(words.size)
        for (index in words.indices) {
            val canMerge = index > 0 && !merged[index - 1] && if (all) {
                tones[index - 1].all { it == 3 } && tones[index].all { it == 3 }
            } else tones[index - 1].last() == 3 && tones[index].first() == 3
            val previous = words.getOrNull(index - 1)?.first.orEmpty()
            if (canMerge && !(previous.length == 2 && previous[0] == previous[1]) &&
                previous.length + words[index].first.length <= 3
            ) {
                val last = result.removeAt(result.lastIndex)
                result += last.first + words[index].first to last.second
                merged[index] = true
            } else result += words[index]
        }
        return result
    }

    fun modify(word: String, pos: String, original: List<Int>): List<Int> {
        require(word.length == original.size && word.isNotEmpty())
        val tones = original.toMutableList()
        if (word.length == 3 && word[1] == '不') tones[1] = 5
        else word.forEachIndexed { index, char ->
            if (char == '不' && tones.getOrNull(index + 1) == 4) tones[index] = 2
        }
        when {
            '一' in word && word.filter { it != '一' }.all(::isNumeric) -> Unit
            word.length == 3 && word[1] == '一' && word[0] == word[2] -> tones[1] = 5
            word.startsWith("第一") -> tones[1] = 1
            else -> word.forEachIndexed { index, char ->
                if (char == '一' && index + 1 < word.length && word[index + 1] !in PUNCTUATION) {
                    tones[index] = if (tones[index + 1] == 4) 2 else 4
                }
            }
        }
        for (index in 1 until word.length) {
            if (word[index] == word[index - 1] && pos.firstOrNull() in listOf('n', 'v', 'a') && word !in nonNeutral) {
                tones[index] = 5
            }
        }
        val ge = word.indexOf('个')
        when {
            word.last() in "吧呢啊呐噻嘛吖嗨呐哦哒额滴哩哟喽啰耶喔诶的地得" -> tones[tones.lastIndex] = 5
            word.length > 1 && word.last() in "们子" && pos in setOf("r", "n") && word !in nonNeutral -> tones[tones.lastIndex] = 5
            word.length > 1 && word.last() in "上下里" && pos in setOf("s", "l", "f") -> tones[tones.lastIndex] = 5
            word.length > 1 && word.last() in "来去" && word[word.lastIndex - 1] in "上下进出回过起开" -> tones[tones.lastIndex] = 5
            ge >= 1 && (isNumeric(word[ge - 1]) || word[ge - 1] in "几有两半多各整每做是") || word == "个" -> tones[ge] = 5
            isNeutral(word) -> tones[tones.lastIndex] = 5
        }
        val parts = splitWord(word)
        var offset = 0
        for (part in parts) {
            if (part.isNotEmpty() && isNeutral(part)) tones[offset + part.lastIndex] = 5
            offset += part.length
        }
        when (word.length) {
            2 -> if (tones.all { it == 3 }) tones[0] = 2
            3 -> {
                val split = parts[0].length
                if (tones.all { it == 3 }) {
                    if (split == 2) { tones[0] = 2; tones[1] = 2 }
                    else if (split == 1) tones[1] = 2
                } else {
                    var start = 0
                    for ((index, part) in parts.withIndex()) {
                        val end = start + part.length
                        val sub = tones.subList(start, end)
                        if (sub.size == 2 && sub.all { it == 3 }) tones[start] = 2
                        else if (index == 1 && sub.isNotEmpty() && !sub.all { it == 3 } &&
                            start > 0 && sub.first() == 3 && tones[start - 1] == 3
                        ) tones[start - 1] = 2
                        start = end
                    }
                }
            }
            4 -> for (start in listOf(0, 2)) {
                if (tones[start] == 3 && tones[start + 1] == 3) tones[start] = 2
            }
        }
        return tones
    }

    private fun splitWord(word: String): List<String> {
        val first = search(word).filter { it.isNotEmpty() && it in word }.minByOrNull(String::length) ?: word
        return if (word.startsWith(first)) listOf(first, word.substring(first.length))
        else listOf(word.dropLast(first.length), first)
    }
    private fun isNeutral(word: String) = word in neutral || word.takeLast(2) in neutral
    private fun isNumeric(char: Char) = char.isDigit() || char in "零〇一二三四五六七八九十百千万亿兆两壹贰叁肆伍陆柒捌玖拾佰仟"

    companion object { private const val PUNCTUATION = "：，；。？！“”‘’':,;.?!…-" }
}
