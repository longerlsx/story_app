package com.longerlsx.storyapp.feature.reader.tts

import android.icu.text.BreakIterator
import java.util.Locale

/** System ICU is available on every supported Android version (minSdk 28). */
object AndroidReaderTtsTextBoundaries {
    fun analyze(text: String): ReaderTtsTextBoundaries {
        fun ends(iterator: BreakIterator): IntArray {
            iterator.setText(text)
            iterator.first()
            val result = ArrayList<Int>()
            var end = iterator.next()
            while (end != BreakIterator.DONE) {
                result += end
                end = iterator.next()
            }
            return result.toIntArray()
        }
        // Each analysis owns its iterators; chapter prefetch must not share mutable ICU state.
        return ReaderTtsTextBoundaries(
            ends(BreakIterator.getCharacterInstance(Locale.ROOT)),
            ends(BreakIterator.getWordInstance(Locale.CHINESE)),
        )
    }
}
