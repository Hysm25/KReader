package io.github.kreader.feature.reader

import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.kreader.core.engine.TocItem
import io.github.kreader.core.model.Book
import io.github.kreader.core.model.BookSource
import io.github.kreader.core.model.CbzImageFit
import io.github.kreader.core.model.CbzReadingMode
import io.github.kreader.core.model.Locator
import io.github.kreader.engine.cbz.DesktopCbzArchive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image as SkiaImage
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

private sealed interface DesktopCbzState {
    data object Loading : DesktopCbzState
    data object Ready : DesktopCbzState
    data class Error(val message: String) : DesktopCbzState
}

private class DesktopCbzSession(
    private val chapters: List<Book>,
    private val isSeriesSession: Boolean,
    private val scope: CoroutineScope
) {
    val archives = mutableStateMapOf<String, DesktopCbzArchive>()
    val resolvedCounts = mutableStateMapOf<String, Int>()
    val bitmapCache = object : LinkedHashMap<String, ImageBitmap>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean {
            return size > 40
        }
    }
    private val mutex = Mutex()
    private val inFlightOpens = mutableMapOf<String, Deferred<DesktopCbzArchive?>>()

    var initialized by mutableStateOf(false)
    var activeChapterId by mutableStateOf<String?>(null)
    var activeChapterIndex by mutableIntStateOf(0)
    var loadedStartIndex by mutableIntStateOf(0)
    var loadedEndIndex by mutableIntStateOf(0)

    init {
        for (ch in chapters) {
            val count = ch.pageCount?.takeIf { it > 0 }
            if (count != null) {
                resolvedCounts[ch.id] = count
            }
        }
    }

    suspend fun openChapter(chapter: Book, updateTimelineCount: Boolean = true): DesktopCbzArchive? {
        archives[chapter.id]?.let { existing ->
            if (updateTimelineCount && resolvedCounts[chapter.id] != existing.pageCount) {
                mutex.withLock {
                    resolvedCounts[chapter.id] = existing.pageCount
                }
            }
            return existing
        }
        val path = (chapter.source as? BookSource.FilePath)?.path ?: return null
        val deferred = mutex.withLock {
            archives[chapter.id]?.let { existing ->
                if (updateTimelineCount && resolvedCounts[chapter.id] != existing.pageCount) {
                    resolvedCounts[chapter.id] = existing.pageCount
                }
                return existing
            }
            inFlightOpens[chapter.id]?.takeIf { it.isActive } ?: scope.async(Dispatchers.IO) {
                try {
                    val archive = runCatching { DesktopCbzArchive.openFile(File(path)) }.getOrNull()
                    if (archive == null || archive.pageCount <= 0) {
                        archive?.close()
                        null
                    } else {
                        mutex.withLock {
                            archives[chapter.id] = archive
                            if (updateTimelineCount) {
                                resolvedCounts[chapter.id] = archive.pageCount
                            }
                        }
                        archive
                    }
                } finally {
                    mutex.withLock { inFlightOpens.remove(chapter.id) }
                }
            }.also { inFlightOpens[chapter.id] = it }
        }
        val result = deferred.await()
        if (result != null && updateTimelineCount && resolvedCounts[chapter.id] != result.pageCount) {
            mutex.withLock {
                resolvedCounts[chapter.id] = result.pageCount
            }
        }
        return result
    }

    suspend fun loadPageBitmap(chapter: Book, pageIndex: Int): ImageBitmap? {
        val cacheKey = "${chapter.id}#$pageIndex"
        synchronized(bitmapCache) { bitmapCache[cacheKey] }?.let { return it }
        val archive = openChapter(chapter) ?: return null
        val loaded = withContext(Dispatchers.IO) {
            val bytes = archive.readPageBytes(pageIndex) ?: return@withContext null
            runCatching { SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()
        }
        if (loaded != null) {
            synchronized(bitmapCache) { bitmapCache[cacheKey] = loaded }
        }
        return loaded
    }

    fun preloadPage(chapterIndex: Int, pageIndexProvider: (Int) -> Int, isNext: Boolean) {
        if (!isSeriesSession || chapterIndex !in chapters.indices) return
        val ch = chapters[chapterIndex]
        scope.launch(Dispatchers.IO) {
            val archive = openChapter(ch, updateTimelineCount = isNext) ?: return@launch
            if (isNext && chapterIndex > loadedEndIndex) {
                loadedEndIndex = chapterIndex
            }
            val targetIdx = pageIndexProvider(archive.pageCount).coerceIn(0, (archive.pageCount - 1).coerceAtLeast(0))
            loadPageBitmap(ch, targetIdx)
        }
    }

    fun ensureChapterInLoadedRange(chapterIndex: Int) {
        if (chapterIndex !in chapters.indices) return
        if (chapterIndex > loadedEndIndex) loadedEndIndex = chapterIndex
        if (chapterIndex < loadedStartIndex) loadedStartIndex = chapterIndex
    }

    suspend fun evictOutsideWindow(centerChapterIndex: Int) {
        val toClose = mutableListOf<Pair<String, DesktopCbzArchive>>()
        mutex.withLock {
            val iter = archives.entries.iterator()
            while (iter.hasNext()) {
                val (id, archive) = iter.next()
                val idx = chapters.indexOfFirst { it.id == id }
                if (idx < 0 || abs(idx - centerChapterIndex) > 1) {
                    iter.remove()
                    toClose.add(id to archive)
                }
            }
        }
        for ((id, archive) in toClose) {
            synchronized(bitmapCache) {
                val keys = bitmapCache.keys.filter { it.startsWith("$id#") }
                keys.forEach { bitmapCache.remove(it) }
            }
            archive.close()
        }
    }

    fun closeAll() {
        inFlightOpens.values.forEach { it.cancel() }
        inFlightOpens.clear()
        archives.values.forEach { it.close() }
        archives.clear()
        synchronized(bitmapCache) { bitmapCache.clear() }
    }
}

@Composable
actual fun CbzNavigatorHost(
    book: Book,
    seriesChapters: List<Book>,
    isSeriesSession: Boolean,
    initialLocator: Locator?,
    readingMode: CbzReadingMode,
    imageFit: CbzImageFit,
    controller: EpubNavigatorController,
    onActiveChapterChanged: (
        finishedChapter: Book?,
        enteredChapter: Book,
        initialLocator: Locator,
        progression: Float,
        pageCount: Int
    ) -> Unit,
    onProgressChanged: (progression: Float, locator: Locator) -> Unit,
    onTableOfContentsLoaded: (List<TocItem>) -> Unit,
    onPageCountLoaded: (Int) -> Unit,
    onCbzMetadataLoaded: (pageCount: Int, isMangaRtl: Boolean?, detectedMode: CbzReadingMode?) -> Unit,
    onTap: () -> Unit,
    modifier: Modifier
) {
    val scope = rememberCoroutineScope()
    val currentOnProgressChanged by rememberUpdatedState(onProgressChanged)
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnActiveChapterChanged by rememberUpdatedState(onActiveChapterChanged)
    val currentOnTableOfContentsLoaded by rememberUpdatedState(onTableOfContentsLoaded)
    val currentOnPageCountLoaded by rememberUpdatedState(onPageCountLoaded)
    val currentOnCbzMetadataLoaded by rememberUpdatedState(onCbzMetadataLoaded)

    val sessionKey = remember(isSeriesSession, book.cbzSeriesFolder, book.id) {
        if (isSeriesSession) (book.cbzSeriesFolder ?: book.id) else book.id
    }
    val chapterIdsKey = remember(seriesChapters, book.id) {
        if (seriesChapters.isEmpty()) listOf(book.id) else seriesChapters.map { it.id }
    }
    val chapters = remember(sessionKey, chapterIdsKey) {
        seriesChapters.ifEmpty { listOf(book) }
    }
    val session = remember(sessionKey) {
        DesktopCbzSession(chapters, isSeriesSession, scope)
    }

    var cbzState by remember(sessionKey) { mutableStateOf<DesktopCbzState>(DesktopCbzState.Loading) }
    var currentPageInActiveChapter by remember(sessionKey) { mutableIntStateOf(0) }

    DisposableEffect(session) {
        onDispose {
            session.closeAll()
        }
    }

    LaunchedEffect(sessionKey, book.id) {
        if (session.initialized && session.activeChapterId == book.id) {
            return@LaunchedEffect
        }
        cbzState = DesktopCbzState.Loading
        if (book.source !is BookSource.FilePath) {
            cbzState = DesktopCbzState.Error("Unsupported CBZ source on desktop")
            return@LaunchedEffect
        }

        val targetChIdx = chapters.indexOfFirst { it.id == book.id }.coerceAtLeast(0)
        val prevJob = if (isSeriesSession && targetChIdx > 0 &&
            session.resolvedCounts[chapters[targetChIdx - 1].id] == null
        ) {
            async(Dispatchers.IO) { session.openChapter(chapters[targetChIdx - 1]) }
        } else null

        val archive = session.openChapter(book)
        if (archive == null || archive.pageCount <= 0) {
            prevJob?.cancel()
            cbzState = DesktopCbzState.Error("No readable images found in CBZ archive.")
            return@LaunchedEffect
        }
        prevJob?.await()

        val detectedMode = withContext(Dispatchers.IO) {
            archive.detectPreferredReadingMode(book.cbzSeriesFolder?.substringAfterLast('/') ?: book.title)
        }
        val count = archive.pageCount
        currentPageInActiveChapter = cbzInitialPageIndex(initialLocator, count)
        session.activeChapterIndex = targetChIdx
        session.activeChapterId = book.id
        session.loadedStartIndex = if (isSeriesSession && targetChIdx > 0 &&
            session.resolvedCounts[chapters[targetChIdx - 1].id] != null
        ) {
            targetChIdx - 1
        } else {
            targetChIdx
        }
        session.loadedEndIndex = if (isSeriesSession && targetChIdx + 1 < chapters.size &&
            session.resolvedCounts[chapters[targetChIdx + 1].id] != null
        ) {
            targetChIdx + 1
        } else {
            targetChIdx
        }
        session.initialized = true

        currentOnPageCountLoaded(count)
        currentOnCbzMetadataLoaded(count, archive.metadata.isMangaRtl, detectedMode)
        currentOnTableOfContentsLoaded(
            List(count) { idx -> TocItem(title = "Page ${idx + 1}", locator = cbzPageLocator(idx, count)) }
        )
        cbzState = DesktopCbzState.Ready
    }

    val timeline = remember(
        cbzState,
        chapters,
        isSeriesSession,
        session.loadedStartIndex,
        session.loadedEndIndex,
        session.resolvedCounts.toMap()
    ) {
        if (cbzState !is DesktopCbzState.Ready) {
            emptyList()
        } else {
            buildCbzTimeline(
                chapters = chapters,
                isSeriesSession = isSeriesSession,
                loadedChapterRange = session.loadedStartIndex..session.loadedEndIndex,
                resolvedPageCounts = session.resolvedCounts
            )
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        when (val state = cbzState) {
            DesktopCbzState.Loading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            is DesktopCbzState.Error -> Text(
                text = state.message,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).padding(24.dp)
            )
            DesktopCbzState.Ready -> {
                if (timeline.isEmpty()) return@Box
                val currentTimeline by rememberUpdatedState(timeline)

                when (readingMode) {
                    CbzReadingMode.MANGA_RTL,
                    CbzReadingMode.COMIC_LTR -> {
                        val startIdx = remember(readingMode, sessionKey) {
                            findTimelineIndexForPage(
                                timeline,
                                session.activeChapterIndex,
                                currentPageInActiveChapter
                            ).coerceIn(0, timeline.lastIndex)
                        }
                        val pagerState = rememberPagerState(
                            initialPage = startIdx.coerceIn(0, timeline.lastIndex),
                            pageCount = { currentTimeline.size }
                        )

                        DisposableEffect(pagerState, sessionKey) {
                            controller.goNext = {
                                if (pagerState.currentPage < currentTimeline.size - 1) {
                                    scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
                                }
                            }
                            controller.goPrevious = {
                                if (pagerState.currentPage > 0) {
                                    scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) }
                                }
                            }
                            controller.goTo = { locator ->
                                val activeChIdx = session.activeChapterIndex
                                val activeCh = chapters.getOrNull(activeChIdx)
                                val activeCount = activeCh?.let { session.resolvedCounts[it.id] } ?: 1
                                val targetPage = cbzInitialPageIndex(locator, activeCount)
                                val idx = findTimelineIndexForPage(currentTimeline, activeChIdx, targetPage)
                                scope.launch { pagerState.scrollToPage(idx.coerceIn(0, (currentTimeline.size - 1).coerceAtLeast(0))) }
                            }
                            controller.seekToProgression = { prog ->
                                val activeChIdx = session.activeChapterIndex
                                val activeCh = chapters.getOrNull(activeChIdx)
                                val activeCount = activeCh?.let { session.resolvedCounts[it.id] } ?: 1
                                val targetPage = (prog * (activeCount - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, activeCount - 1)
                                val idx = findTimelineIndexForPage(currentTimeline, activeChIdx, targetPage)
                                scope.launch { pagerState.scrollToPage(idx.coerceIn(0, (currentTimeline.size - 1).coerceAtLeast(0))) }
                            }
                            onDispose {
                                controller.goNext = null
                                controller.goPrevious = null
                                controller.goTo = null
                                controller.seekToProgression = null
                            }
                        }

                        var pendingPlaceholderJump by remember(readingMode, sessionKey) {
                            mutableStateOf<Pair<Int, Int>?>(null)
                        }
                        LaunchedEffect(pagerState) {
                            snapshotFlow { pagerState.settledPage to pagerState.isScrollInProgress }
                                .distinctUntilChanged()
                                .collect { (settled, scrolling) ->
                                    if (scrolling) return@collect
                                    val item = currentTimeline.getOrNull(settled) as? CbzTimelineItem.Page ?: return@collect
                                    if (item.isLastPagePlaceholder) {
                                        val archive = session.openChapter(item.chapter, updateTimelineCount = true) ?: return@collect
                                        val actualCount = archive.pageCount
                                        pendingPlaceholderJump = item.chapterIndex to (actualCount - 1).coerceAtLeast(0)
                                        session.ensureChapterInLoadedRange(item.chapterIndex)
                                    }
                                }
                        }
                        LaunchedEffect(timeline) {
                            val target = pendingPlaceholderJump ?: return@LaunchedEffect
                            val newIdx = findTimelineIndexForPage(timeline, target.first, target.second)
                            val resolvedItem = timeline.getOrNull(newIdx) as? CbzTimelineItem.Page ?: return@LaunchedEffect
                            if (!resolvedItem.isLastPagePlaceholder && resolvedItem.chapterIndex == target.first) {
                                pendingPlaceholderJump = null
                                pagerState.scrollToPage(newIdx.coerceIn(0, (timeline.size - 1).coerceAtLeast(0)))
                                handleDesktopTimelineItemFocused(
                                    item = resolvedItem,
                                    chapters = chapters,
                                    session = session,
                                    onPageInChapter = { currentPageInActiveChapter = it },
                                    onProgressChanged = currentOnProgressChanged,
                                    onActiveChapterChanged = { finished, entered, loc, prog, count ->
                                        currentOnPageCountLoaded(count)
                                        currentOnTableOfContentsLoaded(
                                            List(count) { i -> TocItem("Page ${i + 1}", cbzPageLocator(i, count)) }
                                        )
                                        currentOnActiveChapterChanged(finished, entered, loc, prog, count)
                                    }
                                )
                            }
                        }

                        LaunchedEffect(pagerState) {
                            snapshotFlow { pagerState.currentPage }.distinctUntilChanged().collect { timelineIdx ->
                                val item = currentTimeline.getOrNull(timelineIdx) ?: return@collect
                                handleDesktopTimelineItemFocused(
                                    item = item,
                                    chapters = chapters,
                                    session = session,
                                    onPageInChapter = { currentPageInActiveChapter = it },
                                    onProgressChanged = currentOnProgressChanged,
                                    onActiveChapterChanged = { finished, entered, loc, prog, count ->
                                        currentOnPageCountLoaded(count)
                                        currentOnTableOfContentsLoaded(
                                            List(count) { i -> TocItem("Page ${i + 1}", cbzPageLocator(i, count)) }
                                        )
                                        currentOnActiveChapterChanged(finished, entered, loc, prog, count)
                                    }
                                )
                            }
                        }

                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            HorizontalPager(
                                state = pagerState,
                                reverseLayout = readingMode == CbzReadingMode.MANGA_RTL,
                                key = { idx -> currentTimeline.getOrNull(idx)?.stableKey ?: "idx_$idx" },
                                modifier = Modifier.fillMaxSize()
                            ) { timelineIdx ->
                                when (val item = currentTimeline.getOrNull(timelineIdx)) {
                                    is CbzTimelineItem.ChapterTransition -> {
                                        ChapterTransitionPage(
                                            transition = item,
                                            activeChapterIndex = session.activeChapterIndex,
                                            readingMode = readingMode,
                                            isWebtoon = false,
                                            onTap = { currentOnTap() }
                                        )
                                    }
                                    is CbzTimelineItem.Page -> {
                                        val archive = session.archives[item.chapter.id]
                                        val resolvedCount = archive?.pageCount
                                            ?: session.resolvedCounts[item.chapter.id]
                                            ?: item.chapterPageCount
                                        val actualPageIdx = if (item.isLastPagePlaceholder) {
                                            (resolvedCount - 1).coerceAtLeast(0)
                                        } else {
                                            item.pageIndex
                                        }
                                        val cacheKey = "${item.chapter.id}#$actualPageIdx"
                                        val bmp by produceState<ImageBitmap?>(
                                            initialValue = synchronized(session.bitmapCache) { session.bitmapCache[cacheKey] },
                                            key1 = item.stableKey,
                                            key2 = resolvedCount
                                        ) {
                                            if (value == null) {
                                                value = session.loadPageBitmap(item.chapter, actualPageIdx)
                                            }
                                        }
                                        var zoom by remember(item.stableKey) { mutableStateOf(1f) }
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .pointerInput(item.stableKey) {
                                                    detectTapGestures(
                                                        onTap = { currentOnTap() },
                                                        onDoubleTap = { zoom = if (zoom > 1.1f) 1f else 2.5f }
                                                    )
                                                },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (bmp == null) {
                                                CircularProgressIndicator()
                                            } else {
                                                Image(
                                                    bitmap = bmp!!,
                                                    contentDescription = "Page ${actualPageIdx + 1}",
                                                    contentScale = if (imageFit == CbzImageFit.FIT_WIDTH) ContentScale.FillWidth else ContentScale.Fit,
                                                    modifier = Modifier
                                                        .fillMaxSize()
                                                        .graphicsLayer { scaleX = zoom; scaleY = zoom }
                                                )
                                            }
                                        }
                                    }
                                    null -> Unit
                                }
                            }
                        }
                    }

                    CbzReadingMode.WEBTOON -> {
                        val startIdx = remember(readingMode, sessionKey) {
                            findTimelineIndexForPage(
                                timeline,
                                session.activeChapterIndex,
                                currentPageInActiveChapter
                            ).coerceIn(0, timeline.lastIndex)
                        }
                        val listState = rememberLazyListState(
                            initialFirstVisibleItemIndex = startIdx.coerceIn(0, timeline.lastIndex)
                        )

                        DisposableEffect(listState, sessionKey) {
                            controller.goNext = {
                                if (listState.firstVisibleItemIndex < currentTimeline.size - 1) {
                                    scope.launch { listState.animateScrollToItem(listState.firstVisibleItemIndex + 1) }
                                }
                            }
                            controller.goPrevious = {
                                if (listState.firstVisibleItemIndex > 0) {
                                    scope.launch { listState.animateScrollToItem(listState.firstVisibleItemIndex - 1) }
                                }
                            }
                            controller.goTo = { locator ->
                                val activeChIdx = session.activeChapterIndex
                                val activeCh = chapters.getOrNull(activeChIdx)
                                val activeCount = activeCh?.let { session.resolvedCounts[it.id] } ?: 1
                                val targetPage = cbzInitialPageIndex(locator, activeCount)
                                val idx = findTimelineIndexForPage(currentTimeline, activeChIdx, targetPage)
                                scope.launch { listState.scrollToItem(idx.coerceIn(0, (currentTimeline.size - 1).coerceAtLeast(0))) }
                            }
                            controller.seekToProgression = { prog ->
                                val activeChIdx = session.activeChapterIndex
                                val activeCh = chapters.getOrNull(activeChIdx)
                                val activeCount = activeCh?.let { session.resolvedCounts[it.id] } ?: 1
                                val targetPage = (prog * (activeCount - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, activeCount - 1)
                                val idx = findTimelineIndexForPage(currentTimeline, activeChIdx, targetPage)
                                scope.launch { listState.scrollToItem(idx.coerceIn(0, (currentTimeline.size - 1).coerceAtLeast(0))) }
                            }
                            onDispose {
                                controller.goNext = null
                                controller.goPrevious = null
                                controller.goTo = null
                                controller.seekToProgression = null
                            }
                        }

                        var pendingWebtoonPlaceholderJump by remember(readingMode, sessionKey) {
                            mutableStateOf<Pair<Int, Int>?>(null)
                        }
                        LaunchedEffect(listState) {
                            snapshotFlow { listState.firstVisibleItemIndex to listState.isScrollInProgress }
                                .distinctUntilChanged()
                                .collect { (firstIdx, scrolling) ->
                                    if (scrolling) return@collect
                                    val item = currentTimeline.getOrNull(firstIdx) as? CbzTimelineItem.Page ?: return@collect
                                    if (item.isLastPagePlaceholder) {
                                        val archive = session.openChapter(item.chapter, updateTimelineCount = true) ?: return@collect
                                        val actualCount = archive.pageCount
                                        pendingWebtoonPlaceholderJump = item.chapterIndex to (actualCount - 1).coerceAtLeast(0)
                                        session.ensureChapterInLoadedRange(item.chapterIndex)
                                    }
                                }
                        }
                        LaunchedEffect(timeline) {
                            val target = pendingWebtoonPlaceholderJump ?: return@LaunchedEffect
                            val newIdx = findTimelineIndexForPage(timeline, target.first, target.second)
                            val resolvedItem = timeline.getOrNull(newIdx) as? CbzTimelineItem.Page ?: return@LaunchedEffect
                            if (!resolvedItem.isLastPagePlaceholder && resolvedItem.chapterIndex == target.first) {
                                pendingWebtoonPlaceholderJump = null
                                listState.scrollToItem(newIdx.coerceIn(0, (timeline.size - 1).coerceAtLeast(0)))
                                handleDesktopTimelineItemFocused(
                                    item = resolvedItem,
                                    chapters = chapters,
                                    session = session,
                                    onPageInChapter = { currentPageInActiveChapter = it },
                                    onProgressChanged = currentOnProgressChanged,
                                    onActiveChapterChanged = { finished, entered, loc, prog, count ->
                                        currentOnPageCountLoaded(count)
                                        currentOnTableOfContentsLoaded(
                                            List(count) { i -> TocItem("Page ${i + 1}", cbzPageLocator(i, count)) }
                                        )
                                        currentOnActiveChapterChanged(finished, entered, loc, prog, count)
                                    }
                                )
                            }
                        }

                        LaunchedEffect(listState) {
                            snapshotFlow {
                                resolveDesktopWebtoonActiveIndex(listState, currentTimeline.size)
                            }.distinctUntilChanged().collect { timelineIdx ->
                                val item = currentTimeline.getOrNull(timelineIdx) ?: return@collect
                                handleDesktopTimelineItemFocused(
                                    item = item,
                                    chapters = chapters,
                                    session = session,
                                    onPageInChapter = { currentPageInActiveChapter = it },
                                    onProgressChanged = currentOnProgressChanged,
                                    onActiveChapterChanged = { finished, entered, loc, prog, count ->
                                        currentOnPageCountLoaded(count)
                                        currentOnTableOfContentsLoaded(
                                            List(count) { i -> TocItem("Page ${i + 1}", cbzPageLocator(i, count)) }
                                        )
                                        currentOnActiveChapterChanged(finished, entered, loc, prog, count)
                                    }
                                )
                            }
                        }

                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(0.dp),
                            verticalArrangement = Arrangement.spacedBy(0.dp),
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(Unit) {
                                    detectTapGestures(onTap = { currentOnTap() })
                                }
                        ) {
                            items(
                                count = timeline.size,
                                key = { idx -> timeline[idx].stableKey },
                                contentType = { idx ->
                                    if (timeline[idx] is CbzTimelineItem.ChapterTransition) "transition" else "page"
                                }
                            ) { idx ->
                                when (val item = timeline[idx]) {
                                    is CbzTimelineItem.ChapterTransition -> {
                                        ChapterTransitionPage(
                                            transition = item,
                                            activeChapterIndex = session.activeChapterIndex,
                                            readingMode = CbzReadingMode.WEBTOON,
                                            isWebtoon = true,
                                            onTap = { currentOnTap() }
                                        )
                                    }
                                    is CbzTimelineItem.Page -> {
                                        val archive = session.archives[item.chapter.id]
                                        val resolvedCount = archive?.pageCount
                                            ?: session.resolvedCounts[item.chapter.id]
                                            ?: item.chapterPageCount
                                        val actualPageIdx = if (item.isLastPagePlaceholder) {
                                            (resolvedCount - 1).coerceAtLeast(0)
                                        } else {
                                            item.pageIndex
                                        }
                                        val cacheKey = "${item.chapter.id}#$actualPageIdx"
                                        val bmp by produceState<ImageBitmap?>(
                                            initialValue = synchronized(session.bitmapCache) { session.bitmapCache[cacheKey] },
                                            key1 = item.stableKey,
                                            key2 = resolvedCount
                                        ) {
                                            if (value == null) {
                                                value = session.loadPageBitmap(item.chapter, actualPageIdx)
                                            }
                                        }
                                        if (bmp == null) {
                                            Box(modifier = Modifier.fillMaxWidth().height(400.dp), contentAlignment = Alignment.Center) {
                                                CircularProgressIndicator()
                                            }
                                        } else {
                                            val aspect = (bmp!!.width.toFloat() / bmp!!.height.toFloat()).coerceAtLeast(0.05f)
                                            Image(
                                                bitmap = bmp!!,
                                                contentDescription = "Page ${actualPageIdx + 1}",
                                                contentScale = ContentScale.FillWidth,
                                                modifier = Modifier.fillMaxWidth().aspectRatio(aspect)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun resolveDesktopWebtoonActiveIndex(listState: LazyListState, timelineSize: Int): Int {
    if (timelineSize <= 0) return 0
    val visible = listState.layoutInfo.visibleItemsInfo
    if (visible.isEmpty()) return listState.firstVisibleItemIndex.coerceIn(0, timelineSize - 1)
    if (!listState.canScrollForward) return visible.last().index.coerceIn(0, timelineSize - 1)
    val first = visible.first()
    if (visible.size > 1 && first.offset < -(first.size / 2)) {
        return visible[1].index.coerceIn(0, timelineSize - 1)
    }
    return first.index.coerceIn(0, timelineSize - 1)
}

private suspend fun handleDesktopTimelineItemFocused(
    item: CbzTimelineItem,
    chapters: List<Book>,
    session: DesktopCbzSession,
    onPageInChapter: (Int) -> Unit,
    onProgressChanged: (Float, Locator) -> Unit,
    onActiveChapterChanged: (Book?, Book, Locator, Float, Int) -> Unit
) {
    when (item) {
        is CbzTimelineItem.Page -> {
            val archive = session.archives[item.chapter.id]
                ?: session.openChapter(item.chapter, updateTimelineCount = !item.isLastPagePlaceholder)
            val actualCount = archive?.pageCount ?: item.chapterPageCount
            val actualPageIdx = if (item.isLastPagePlaceholder) {
                (actualCount - 1).coerceAtLeast(0)
            } else {
                item.pageIndex.coerceIn(0, (actualCount - 1).coerceAtLeast(0))
            }
            val loc = cbzPageLocator(actualPageIdx, actualCount)
            val prog = loc.locations.totalProgression ?: 0f

            val prevActiveIdx = session.activeChapterIndex
            if (item.chapterIndex != prevActiveIdx) {
                val movingForward = item.chapterIndex > prevActiveIdx
                val finishedChapter = if (movingForward) {
                    chapters.getOrNull(prevActiveIdx)?.let { prev ->
                        val prevCount = session.resolvedCounts[prev.id] ?: prev.pageCount
                        if (prevCount != null && prevCount > 0) prev.copy(pageCount = prevCount) else prev
                    }
                } else null
                val enteredChapter = if (actualCount > 0 && item.chapter.pageCount != actualCount) {
                    item.chapter.copy(pageCount = actualCount)
                } else {
                    item.chapter
                }
                session.activeChapterIndex = item.chapterIndex
                session.activeChapterId = enteredChapter.id
                if (!item.isLastPagePlaceholder) {
                    session.ensureChapterInLoadedRange(item.chapterIndex)
                }
                onPageInChapter(actualPageIdx)
                onActiveChapterChanged(finishedChapter, enteredChapter, loc, prog, actualCount)
                session.evictOutsideWindow(item.chapterIndex)
            } else {
                onPageInChapter(actualPageIdx)
                onProgressChanged(prog, loc)
            }

            if (actualPageIdx >= actualCount - 3 && item.chapterIndex + 1 < chapters.size) {
                session.preloadPage(item.chapterIndex + 1, { 0 }, isNext = true)
            }
            if (actualPageIdx <= 2 && item.chapterIndex - 1 >= 0) {
                session.preloadPage(item.chapterIndex - 1, { cnt -> cnt - 1 }, isNext = false)
            }
        }
        is CbzTimelineItem.ChapterTransition -> {
            item.nextChapterIndex?.let { nextIdx ->
                session.preloadPage(nextIdx, { 0 }, isNext = true)
            }
            if (session.activeChapterIndex == item.chapterIndex) {
                val finishedCount = session.resolvedCounts[item.chapter.id] ?: item.chapter.pageCount ?: 1
                onProgressChanged(1f, cbzPageLocator((finishedCount - 1).coerceAtLeast(0), finishedCount))
            }
        }
    }
}
