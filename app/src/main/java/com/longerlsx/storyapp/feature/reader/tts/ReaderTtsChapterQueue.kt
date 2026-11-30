package com.longerlsx.storyapp.feature.reader.tts

import com.longerlsx.storyapp.core.model.Chapter
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield

internal data class ReaderTtsQueuedSegment(val segment: ReaderTtsSegment, val chapterTitle: String)
internal data class ReaderTtsScannedPosition(val chapterIndex: Int, val charOffset: Int, val chapterTitle: String)
internal data class ReaderTtsChapterQueueResult(
    val segments: List<ReaderTtsQueuedSegment>,
    val scannedThrough: ReaderTtsScannedPosition?,
)

/** Scanning is read-only. Only the service consuming this result may confirm its source range. */
internal object ReaderTtsChapterQueue {
    suspend fun load(
        chapters: List<Chapter>,
        location: ReaderTextStartLocation,
        loadText: suspend (Int) -> String,
        segment: (Int, String, Int) -> List<ReaderTtsSegment>,
    ): ReaderTtsChapterQueueResult {
        var scannedThrough: ReaderTtsScannedPosition? = null
        for (chapter in chapters) {
            currentCoroutineContext().ensureActive()
            if (chapter.chapterIndex < location.chapterIndex) continue
            val text = loadText(chapter.chapterIndex)
            val offset = if (chapter.chapterIndex == location.chapterIndex) location.charOffset else 0
            val segments = segment(chapter.chapterIndex, text, offset)
            scannedThrough = ReaderTtsScannedPosition(chapter.chapterIndex, text.length, chapter.title)
            if (segments.isNotEmpty()) return ReaderTtsChapterQueueResult(
                segments.map { ReaderTtsQueuedSegment(it, chapter.title) }, scannedThrough,
            )
            yield()
        }
        return ReaderTtsChapterQueueResult(emptyList(), scannedThrough)
    }
}
