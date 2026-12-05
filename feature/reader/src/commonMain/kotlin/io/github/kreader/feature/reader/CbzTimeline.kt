package io.github.kreader.feature.reader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kreader.core.model.Book
import io.github.kreader.core.model.CbzReadingMode

/**
 * Virtual timeline item across a CBZ chapter or multi-chapter series.
 */
sealed interface CbzTimelineItem {
    val stableKey: String
    val chapterIndex: Int
    val chapter: Book

    data class Page(
        override val chapterIndex: Int,
        override val chapter: Book,
        val pageIndex: Int,
        val chapterPageCount: Int,
        val isLastPagePlaceholder: Boolean = false
    ) : CbzTimelineItem {
        override val stableKey: String
            get() = if (isLastPagePlaceholder) {
                "page:${chapter.id}:last_placeholder"
            } else {
                "page:${chapter.id}:$pageIndex"
            }
    }

    data class ChapterTransition(
        override val chapterIndex: Int,
        override val chapter: Book,
        val nextChapterIndex: Int?,
        val nextChapter: Book?,
        val isSeriesEnd: Boolean
    ) : CbzTimelineItem {
        override val stableKey: String
            get() = if (isSeriesEnd) {
                "transition:end:${chapter.id}"
            } else {
                "transition:${chapter.id}->${nextChapter?.id}"
            }
    }
}

/**
 * Builds a contiguous virtual timeline for [chapters] covering [loadedChapterRange].
 *
 * - If `loadedChapterRange.first > 0` and the immediately preceding chapter is not yet expanded
 *   with a known page count, prepends a single last-page placeholder + transition divider so the
 *   user can still swipe/scroll seamlessly backward into the previous chapter.
 * - For every chapter in [loadedChapterRange] with a known page count, emits its pages followed by
 *   a [CbzTimelineItem.ChapterTransition] divider (either pointing to `i + 1` or marking series end).
 */
fun buildCbzTimeline(
    chapters: List<Book>,
    isSeriesSession: Boolean,
    loadedChapterRange: IntRange,
    resolvedPageCounts: Map<String, Int>
): List<CbzTimelineItem> {
    if (chapters.isEmpty()) return emptyList()

    val startIdx = loadedChapterRange.first.coerceIn(0, chapters.lastIndex)
    val endIdx = loadedChapterRange.last.coerceIn(startIdx, chapters.lastIndex)
    val items = ArrayList<CbzTimelineItem>(64)

    if (isSeriesSession && startIdx > 0) {
        val prevIdx = startIdx - 1
        val prevChapter = chapters[prevIdx]
        val prevCount = resolvedPageCounts[prevChapter.id] ?: prevChapter.pageCount?.takeIf { it > 0 }
        if (prevCount != null) {
            for (p in 0 until prevCount) {
                items.add(
                    CbzTimelineItem.Page(
                        chapterIndex = prevIdx,
                        chapter = prevChapter,
                        pageIndex = p,
                        chapterPageCount = prevCount
                    )
                )
            }
        } else {
            items.add(
                CbzTimelineItem.Page(
                    chapterIndex = prevIdx,
                    chapter = prevChapter,
                    pageIndex = 0,
                    chapterPageCount = 1,
                    isLastPagePlaceholder = true
                )
            )
        }
        items.add(
            CbzTimelineItem.ChapterTransition(
                chapterIndex = prevIdx,
                chapter = prevChapter,
                nextChapterIndex = startIdx,
                nextChapter = chapters[startIdx],
                isSeriesEnd = false
            )
        )
    }

    for (chIdx in startIdx..endIdx) {
        val ch = chapters[chIdx]
        val count = resolvedPageCounts[ch.id] ?: ch.pageCount?.takeIf { it > 0 } ?: continue
        for (p in 0 until count) {
            items.add(
                CbzTimelineItem.Page(
                    chapterIndex = chIdx,
                    chapter = ch,
                    pageIndex = p,
                    chapterPageCount = count
                )
            )
        }

        if (isSeriesSession) {
            if (chIdx + 1 < chapters.size) {
                items.add(
                    CbzTimelineItem.ChapterTransition(
                        chapterIndex = chIdx,
                        chapter = ch,
                        nextChapterIndex = chIdx + 1,
                        nextChapter = chapters[chIdx + 1],
                        isSeriesEnd = false
                    )
                )
            } else {
                items.add(
                    CbzTimelineItem.ChapterTransition(
                        chapterIndex = chIdx,
                        chapter = ch,
                        nextChapterIndex = null,
                        nextChapter = null,
                        isSeriesEnd = true
                    )
                )
            }
        }
    }

    return items
}

fun findTimelineIndexForPage(
    timeline: List<CbzTimelineItem>,
    chapterIndex: Int,
    pageIndex: Int
): Int {
    val exact = timeline.indexOfFirst { item ->
        item is CbzTimelineItem.Page &&
            item.chapterIndex == chapterIndex &&
            !item.isLastPagePlaceholder &&
            item.pageIndex == pageIndex
    }
    if (exact >= 0) return exact
    val chapterFirst = timeline.indexOfFirst { item ->
        item is CbzTimelineItem.Page && item.chapterIndex == chapterIndex
    }
    return chapterFirst.coerceAtLeast(0)
}

/**
 * Clean Material 3 Mihon-style chapter transition divider page rendered between adjacent chapters
 * and at the end of a series.
 */
@Composable
fun ChapterTransitionPage(
    transition: CbzTimelineItem.ChapterTransition,
    activeChapterIndex: Int,
    readingMode: CbzReadingMode,
    isWebtoon: Boolean,
    onTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isMovingBackward = !transition.isSeriesEnd && transition.nextChapterIndex == activeChapterIndex

    val badgeLabel: String
    val primaryLine: String
    val secondaryLine: String
    val hintText: String

    when {
        transition.isSeriesEnd -> {
            badgeLabel = "Series Completed"
            primaryLine = "Finished: ${transition.chapter.title}"
            secondaryLine = "Series Completed"
            hintText = "You have reached the end of this series"
        }
        isMovingBackward -> {
            badgeLabel = "Previous Chapter"
            primaryLine = "Previous: ${transition.chapter.title}"
            secondaryLine = "Current: ${transition.nextChapter?.title.orEmpty()}"
            hintText = when (readingMode) {
                CbzReadingMode.MANGA_RTL -> "Swipe right to go back to previous chapter"
                CbzReadingMode.COMIC_LTR -> "Swipe left to go back to previous chapter"
                CbzReadingMode.WEBTOON -> "Scroll up to go back to previous chapter"
            }
        }
        else -> {
            badgeLabel = "Chapter Complete"
            primaryLine = "Finished: ${transition.chapter.title}"
            secondaryLine = "Next: ${transition.nextChapter?.title.orEmpty()}"
            hintText = when (readingMode) {
                CbzReadingMode.MANGA_RTL -> "Swipe left to continue to next chapter"
                CbzReadingMode.COMIC_LTR -> "Swipe right to continue to next chapter"
                CbzReadingMode.WEBTOON -> "Scroll down to continue to next chapter"
            }
        }
    }

    Box(
        modifier = modifier
            .then(
                if (isWebtoon) {
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 28.dp)
                } else {
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp)
                }
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onTap
            ),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 3.dp,
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = if (isWebtoon) 24.dp else 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (transition.isSeriesEnd) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = if (transition.isSeriesEnd) {
                                Icons.Rounded.DoneAll
                            } else {
                                Icons.Rounded.CheckCircle
                            },
                            contentDescription = null,
                            tint = if (transition.isSeriesEnd) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (transition.isSeriesEnd) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            }
                        )
                    }
                }

                Text(
                    text = primaryLine,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    modifier = Modifier.padding(horizontal = 16.dp)
                )

                Text(
                    text = secondaryLine,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.height(2.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (!transition.isSeriesEnd && !isWebtoon) {
                        val arrowIcon = when {
                            isMovingBackward && readingMode == CbzReadingMode.MANGA_RTL ->
                                Icons.AutoMirrored.Rounded.ArrowForward
                            isMovingBackward ->
                                Icons.AutoMirrored.Rounded.ArrowBack
                            readingMode == CbzReadingMode.MANGA_RTL ->
                                Icons.AutoMirrored.Rounded.ArrowBack
                            else ->
                                Icons.AutoMirrored.Rounded.ArrowForward
                        }
                        Icon(
                            imageVector = arrowIcon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Text(
                        text = hintText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}
