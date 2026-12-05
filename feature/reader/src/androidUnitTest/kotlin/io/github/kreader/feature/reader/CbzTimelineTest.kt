package io.github.kreader.feature.reader

import io.github.kreader.core.model.Book
import io.github.kreader.core.model.BookFormat
import io.github.kreader.core.model.BookSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CbzTimelineTest {

    private fun chapter(idx: Int, pageCount: Int? = null): Book = Book(
        id = "Berserk/Chapter-0$idx.cbz",
        title = "Chapter 0$idx",
        format = BookFormat.CBZ,
        source = BookSource.FilePath("/vault/Berserk/Chapter-0$idx.cbz", "Chapter-0$idx.cbz"),
        addedTimestamp = 1000L + idx,
        pageCount = pageCount
    )

    @Test
    fun testBuildCbzTimelineAppendsTransitionPagesAndSeriesEnd() {
        val chapters = listOf(chapter(1, 3), chapter(2, 2), chapter(3, 2))
        val counts = mapOf(
            chapters[0].id to 3,
            chapters[1].id to 2,
            chapters[2].id to 2
        )

        val timeline = buildCbzTimeline(
            chapters = chapters,
            isSeriesSession = true,
            loadedChapterRange = 0..2,
            resolvedPageCounts = counts
        )

        // Expected: Ch1 (3 pages) + Transition(1->2) + Ch2 (2 pages) + Transition(2->3) + Ch3 (2 pages) + Transition(end)
        assertEquals(10, timeline.size)
        val t1 = timeline[3] as CbzTimelineItem.ChapterTransition
        assertFalse(t1.isSeriesEnd)
        assertEquals("Chapter 01", t1.chapter.title)
        assertEquals("Chapter 02", t1.nextChapter?.title)

        val t2 = timeline[6] as CbzTimelineItem.ChapterTransition
        assertFalse(t2.isSeriesEnd)
        assertEquals("Chapter 02", t2.chapter.title)
        assertEquals("Chapter 03", t2.nextChapter?.title)

        val tEnd = timeline[9] as CbzTimelineItem.ChapterTransition
        assertTrue(tEnd.isSeriesEnd)
        assertEquals("Chapter 03", tEnd.chapter.title)
        assertEquals(null, tEnd.nextChapter)

        assertEquals(4, findTimelineIndexForPage(timeline, chapterIndex = 1, pageIndex = 0))
        assertEquals(8, findTimelineIndexForPage(timeline, chapterIndex = 2, pageIndex = 1))
    }

    @Test
    fun testBuildCbzTimelineUsesLastPagePlaceholderWhenPreviousCountUnknown() {
        val chapters = listOf(chapter(1, null), chapter(2, 4))
        val counts = mapOf(chapters[1].id to 4)

        val timeline = buildCbzTimeline(
            chapters = chapters,
            isSeriesSession = true,
            loadedChapterRange = 1..1,
            resolvedPageCounts = counts
        )

        // Expected: Placeholder(Ch1 last) + Transition(1->2) + Ch2 (4 pages) + Transition(end)
        assertEquals(7, timeline.size)
        val placeholder = timeline[0] as CbzTimelineItem.Page
        assertTrue(placeholder.isLastPagePlaceholder)
        assertEquals(0, placeholder.chapterIndex)

        val transition = timeline[1] as CbzTimelineItem.ChapterTransition
        assertEquals(0, transition.chapterIndex)
        assertEquals(1, transition.nextChapterIndex)

        assertEquals(2, findTimelineIndexForPage(timeline, chapterIndex = 1, pageIndex = 0))
    }

    @Test
    fun testStandaloneCbzOmitsSeriesTransitionPages() {
        val single = listOf(chapter(1, 5))
        val timeline = buildCbzTimeline(
            chapters = single,
            isSeriesSession = false,
            loadedChapterRange = 0..0,
            resolvedPageCounts = mapOf(single[0].id to 5)
        )
        assertEquals(5, timeline.size)
        assertTrue(timeline.all { it is CbzTimelineItem.Page })
    }
}
