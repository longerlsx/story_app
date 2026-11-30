package com.longerlsx.storyapp.feature.reader.tts

/** UTF-16 offsets into the unchanged chapter. Zero is implicit; the final end is included. */
data class ReaderTtsTextBoundaries(val characterEnds: IntArray, val wordEnds: IntArray) {
    companion object {
        /** Non-Android callers may supply explicit word/grapheme boundaries in tests. */
        fun codePoints(text: String): ReaderTtsTextBoundaries {
            val ends = ArrayList<Int>()
            var offset = 0
            while (offset < text.length) {
                offset += Character.charCount(text.codePointAt(offset))
                ends += offset
            }
            return ReaderTtsTextBoundaries(ends.toIntArray(), intArrayOf())
        }
    }
}
