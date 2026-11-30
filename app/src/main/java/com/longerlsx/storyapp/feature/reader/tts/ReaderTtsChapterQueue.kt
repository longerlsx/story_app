package com.longerlsx.storyapp.feature.reader.tts

import com.longerlsx.storyapp.core.model.Chapter
import com.longerlsx.storyapp.data.reader.TextBlockRule
import com.longerlsx.storyapp.data.reader.TextProjection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield

internal data class ReaderTtsQueuedSegment(val segment: ReaderTtsSegment, val chapterTitle: String)
internal data class ReaderTtsScannedPosition(val chapterIndex: Int, val charOffset: Int, val chapterTitle: String)
internal data class ReaderTtsChapterQueueResult(
    val segments: List<ReaderTtsQueuedSegment>,
    val scannedThrough: ReaderTtsScannedPosition?,
    val projection: TextProjection? = null,
)

/** Scanning is read-only. Only the service consuming this result may confirm its source range. */
internal object ReaderTtsChapterQueue {
    suspend fun load(
        chapters: List<Chapter>,
        location: ReaderTextStartLocation,
        loadText: suspend (Int) -> String,
        rules: List<TextBlockRule> = emptyList(),
        segment: (Int, String, Int) -> List<ReaderTtsSegment>,
    ): ReaderTtsChapterQueueResult {
        var scannedThrough: ReaderTtsScannedPosition? = null
        for (chapter in chapters) {
            currentCoroutineContext().ensureActive()
            if (chapter.chapterIndex < location.chapterIndex) continue
            val text = loadText(chapter.chapterIndex)
            val offset = if (chapter.chapterIndex == location.chapterIndex) location.charOffset else 0
            val projection = TextProjection(text, rules)
            val segments = projectedSegments(chapter.chapterIndex, projection, offset, segment)
            scannedThrough = ReaderTtsScannedPosition(chapter.chapterIndex, text.length, chapter.title)
            if (segments.isNotEmpty()) return ReaderTtsChapterQueueResult(
                segments.map { ReaderTtsQueuedSegment(it, chapter.title) }, scannedThrough, projection,
            )
            yield()
        }
        return ReaderTtsChapterQueueResult(emptyList(), scannedThrough)
    }

    fun projectedSegments(
        chapterIndex: Int,
        projection: TextProjection,
        rawStart: Int,
        segment: (Int, String, Int) -> List<ReaderTtsSegment>,
    ): List<ReaderTtsSegment> {
        val segments = segment(chapterIndex, projection.text, projection.visibleOffset(rawStart))
        if (projection.text.length == projection.raw.length) return segments
        return segments.map { item ->
            item.copy(
                startCharOffset = projection.rawOffset(item.startCharOffset),
                endCharOffset = projection.rawEnd(item.endCharOffset),
                spokenCharSourceRanges = item.spokenCharSourceRanges.map { range ->
                    ReaderTtsCharacterRange(projection.rawOffset(range.startCharOffset), projection.rawEnd(range.endCharOffset))
                },
            )
        }
    }

    /** Only the visible source of the current utterance determines whether it must be interrupted. */
    fun retainsCurrent(segment: ReaderTtsSegment, old: TextProjection, updated: TextProjection): Boolean {
        val oldStart = old.visibleOffset(segment.startCharOffset)
        val newStart = updated.visibleOffset(segment.startCharOffset)
        val length = old.visibleOffset(segment.endCharOffset) - oldStart
        return updated.visibleOffset(segment.endCharOffset) - newStart == length &&
            (0 until length).all { old.rawOffset(oldStart + it) == updated.rawOffset(newStart + it) }
    }
}
