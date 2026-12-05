package io.github.kreader.feature.reader

import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.kreader.core.engine.TocItem
import io.github.kreader.core.model.Book
import io.github.kreader.core.model.BookSource
import io.github.kreader.core.model.CbzImageFit
import io.github.kreader.core.model.CbzReadingMode
import io.github.kreader.core.model.Locator
import io.github.kreader.engine.cbz.AndroidCbzArchive
import io.github.kreader.engine.cbz.CbzBitmapCache
import io.github.kreader.engine.cbz.CbzDecodedPage
import io.github.kreader.engine.cbz.CbzPageLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

private sealed interface CbzOpenState {
    data object Loading : CbzOpenState
    data object Ready : CbzOpenState
    data class Error(val message: String) : CbzOpenState
}

/**
 * Manages open CBZ chapter archives, a shared bounded [CbzBitmapCache], and sliding-window
 * eviction (`[activeChapterIndex - 1 .. activeChapterIndex + 1]`) for flat memory usage across
 * long multi-chapter reading sessions.
 */
private class AndroidCbzSession(
    private val context: Context,
    private val chapters: List<Book>,
    private val isSeriesSession: Boolean,
    private val scope: CoroutineScope
) {
    val bitmapCache = CbzBitmapCache()
    val loaders = mutableStateMapOf<String, CbzPageLoader>()
    val resolvedCounts = mutableStateMapOf<String, Int>()
    private val mutex = Mutex()
    private val inFlightOpens = mutableMapOf<String, Deferred<CbzPageLoader?>>()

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

    suspend fun openChapter(chapter: Book, updateTimelineCount: Boolean = true): CbzPageLoader? {
        loaders[chapter.id]?.let { existing ->
            if (updateTimelineCount && resolvedCounts[chapter.id] != existing.pageCount) {
                mutex.withLock {
                    resolvedCounts[chapter.id] = existing.pageCount
                }
            }
            return existing
        }

        val deferred = mutex.withLock {
            loaders[chapter.id]?.let { existing ->
                if (updateTimelineCount && resolvedCounts[chapter.id] != existing.pageCount) {
                    resolvedCounts[chapter.id] = existing.pageCount
                }
                return existing
            }
            inFlightOpens[chapter.id]?.takeIf { it.isActive } ?: scope.async(Dispatchers.IO) {
                try {
                    val archive = AndroidCbzArchive.open(context, chapter.source).getOrNull()
                    if (archive == null || archive.pageCount <= 0) {
                        archive?.close()
                        null
                    } else {
                        val loader = CbzPageLoader(
                            archive = archive,
                            cacheNamespace = chapter.id,
                            bitmapCache = bitmapCache
                        )
                        mutex.withLock {
                            loaders[chapter.id] = loader
                            if (updateTimelineCount) {
                                resolvedCounts[chapter.id] = archive.pageCount
                            }
                        }
                        loader
                    }
                } finally {
                    mutex.withLock {
                        inFlightOpens.remove(chapter.id)
                    }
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

    suspend fun openInitialAndDetectMode(
        chapter: Book,
        fallbackTitle: String
    ): Triple<CbzPageLoader?, Boolean?, CbzReadingMode?> = coroutineScope {
        val archive = AndroidCbzArchive.open(context, chapter.source).getOrNull()
        if (archive == null || archive.pageCount <= 0) {
            archive?.close()
            return@coroutineScope Triple(null, null, null)
        }
        val detectedMode = archive.detectPreferredReadingMode(fallbackTitle)
        val isMangaRtl = archive.metadata.isMangaRtl
        val loader = CbzPageLoader(
            archive = archive,
            cacheNamespace = chapter.id,
            bitmapCache = bitmapCache
        )
        mutex.withLock {
            loaders[chapter.id] = loader
            resolvedCounts[chapter.id] = archive.pageCount
        }
        Triple(loader, isMangaRtl, detectedMode)
    }

    fun ensureChapterInLoadedRange(chapterIndex: Int) {
        if (chapterIndex !in chapters.indices) return
        if (chapterIndex > loadedEndIndex) {
            loadedEndIndex = chapterIndex
        }
        if (chapterIndex < loadedStartIndex) {
            loadedStartIndex = chapterIndex
        }
    }

    fun preloadAdjacent(
        targetChapterIndex: Int,
        isNext: Boolean,
        isWebtoon: Boolean,
        reqWidth: Int,
        reqHeight: Int
    ) {
        if (!isSeriesSession || targetChapterIndex !in chapters.indices) return
        val targetChapter = chapters[targetChapterIndex]
        scope.launch(Dispatchers.IO) {
            val loader = openChapter(targetChapter, updateTimelineCount = isNext) ?: return@launch
            val total = loader.pageCount
            if (total <= 0) return@launch
            if (isNext) {
                if (targetChapterIndex > loadedEndIndex) {
                    loadedEndIndex = targetChapterIndex
                }
                val pagesToWarm = if (total > 1) listOf(0, 1) else listOf(0)
                loader.preloadPages(pagesToWarm, isWebtoon, reqWidth, reqHeight, scope)
            } else {
                val pagesToWarm = if (total > 1) listOf(total - 1, total - 2) else listOf(total - 1)
                loader.preloadPages(pagesToWarm, isWebtoon, reqWidth, reqHeight, scope)
            }
        }
    }

    suspend fun evictOutsideWindow(centerChapterIndex: Int) {
        val toClose = mutableListOf<CbzPageLoader>()
        mutex.withLock {
            val iter = loaders.entries.iterator()
            while (iter.hasNext()) {
                val (id, loader) = iter.next()
                val idx = chapters.indexOfFirst { it.id == id }
                if (idx < 0 || abs(idx - centerChapterIndex) > 1) {
                    iter.remove()
                    toClose.add(loader)
                }
            }
        }
        for (loader in toClose) {
            loader.close()
        }
    }

    fun closeAll() {
        inFlightOpens.values.forEach { it.cancel() }
        inFlightOpens.clear()
        loaders.values.forEach { it.close() }
        loaders.clear()
        bitmapCache.evictAll()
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
    val context = LocalContext.current.applicationContext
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
        AndroidCbzSession(context, chapters, isSeriesSession, scope)
    }

    var openState by remember(sessionKey) {
        mutableStateOf<CbzOpenState>(CbzOpenState.Loading)
    }
    var currentPageInActiveChapter by remember(sessionKey) {
        mutableIntStateOf(0)
    }

    DisposableEffect(session) {
        onDispose {
            session.closeAll()
        }
    }

    // Initialize session or jump when book changes externally (not via internal swipe crossing)
    LaunchedEffect(sessionKey, book.id) {
        if (session.initialized && session.activeChapterId == book.id) {
            return@LaunchedEffect
        }

        openState = CbzOpenState.Loading
        val targetChIdx = chapters.indexOfFirst { it.id == book.id }.coerceAtLeast(0)
        val fallbackTitle = book.cbzSeriesFolder?.substringAfterLast('/') ?: book.title

        val prevPeekJob = if (isSeriesSession && targetChIdx > 0 &&
            session.resolvedCounts[chapters[targetChIdx - 1].id] == null
        ) {
            val prevChapter = chapters[targetChIdx - 1]
            val timeoutMs = if (prevChapter.source is BookSource.FilePath) 1500L else 550L
            async(Dispatchers.IO) {
                withTimeoutOrNull(timeoutMs) {
                    session.openChapter(prevChapter)
                }
            }
        } else null

        val (loader, isMangaRtl, detectedMode) = session.openInitialAndDetectMode(book, fallbackTitle)
        if (loader == null || loader.pageCount <= 0) {
            prevPeekJob?.cancel()
            openState = CbzOpenState.Error("No readable images found in CBZ archive.")
            return@LaunchedEffect
        }

        prevPeekJob?.await()

        val count = loader.pageCount
        val initialPage = cbzInitialPageIndex(initialLocator, count)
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

        currentPageInActiveChapter = initialPage

        currentOnPageCountLoaded(count)
        currentOnCbzMetadataLoaded(count, isMangaRtl, detectedMode)
        currentOnTableOfContentsLoaded(
            List(count) { idx -> TocItem(title = "Page ${idx + 1}", locator = cbzPageLocator(idx, count)) }
        )
        openState = CbzOpenState.Ready
    }

    val timeline = remember(
        openState,
        chapters,
        isSeriesSession,
        session.loadedStartIndex,
        session.loadedEndIndex,
        session.resolvedCounts.toMap()
    ) {
        if (openState !is CbzOpenState.Ready) {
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
        when (val state = openState) {
            CbzOpenState.Loading -> {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }

            is CbzOpenState.Error -> {
                Text(
                    text = state.message,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp)
                )
            }

            CbzOpenState.Ready -> {
                if (timeline.isEmpty()) return@Box
                val currentTimeline by rememberUpdatedState(timeline)

                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val density = LocalDensity.current
                    val viewportWidthPx = with(density) { maxWidth.roundToPx().coerceAtLeast(720) }
                    val viewportHeightPx = with(density) { maxHeight.roundToPx().coerceAtLeast(1080) }

                    when (readingMode) {
                        CbzReadingMode.MANGA_RTL,
                        CbzReadingMode.COMIC_LTR -> {
                            val isRtl = readingMode == CbzReadingMode.MANGA_RTL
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
                                    val totalItems = currentTimeline.size
                                    if (pagerState.currentPage < totalItems - 1) {
                                        val target = pagerState.currentPage + 1
                                        scope.launch { pagerState.animateScrollToPage(target) }
                                    }
                                }
                                controller.goPrevious = {
                                    if (pagerState.currentPage > 0) {
                                        val target = pagerState.currentPage - 1
                                        scope.launch { pagerState.animateScrollToPage(target) }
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
                                controller.seekToProgression = { targetProg ->
                                    val activeChIdx = session.activeChapterIndex
                                    val activeCh = chapters.getOrNull(activeChIdx)
                                    val activeCount = activeCh?.let { session.resolvedCounts[it.id] } ?: 1
                                    val targetPage = (targetProg * (activeCount - 1).coerceAtLeast(1))
                                        .roundToInt()
                                        .coerceIn(0, activeCount - 1)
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

                            // Expand placeholder previous chapter once settled on its last page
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
                                            val loader = session.openChapter(item.chapter, updateTimelineCount = true) ?: return@collect
                                            val actualCount = loader.pageCount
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
                                    handleTimelineItemFocused(
                                        item = resolvedItem,
                                        chapters = chapters,
                                        session = session,
                                        isWebtoon = false,
                                        viewportWidthPx = viewportWidthPx,
                                        viewportHeightPx = viewportHeightPx,
                                        scope = scope,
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

                            LaunchedEffect(pagerState, viewportWidthPx, viewportHeightPx) {
                                snapshotFlow { pagerState.currentPage }
                                    .distinctUntilChanged()
                                    .collect { timelineIdx ->
                                        val item = currentTimeline.getOrNull(timelineIdx) ?: return@collect
                                        handleTimelineItemFocused(
                                            item = item,
                                            chapters = chapters,
                                            session = session,
                                            isWebtoon = false,
                                            viewportWidthPx = viewportWidthPx,
                                            viewportHeightPx = viewportHeightPx,
                                            scope = scope,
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
                                    reverseLayout = isRtl,
                                    key = { idx -> currentTimeline.getOrNull(idx)?.stableKey ?: "idx_$idx" },
                                    modifier = Modifier.fillMaxSize()
                                ) { timelineIdx ->
                                    val item = currentTimeline.getOrNull(timelineIdx)
                                    when (item) {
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
                                            val loader = session.loaders[item.chapter.id]
                                            LaunchedEffect(item.chapter.id, loader == null) {
                                                if (loader == null) {
                                                    session.openChapter(item.chapter)
                                                }
                                            }
                                            val resolvedCount = loader?.pageCount ?: item.chapterPageCount
                                            val actualPageIdx = if (item.isLastPagePlaceholder) {
                                                (resolvedCount - 1).coerceAtLeast(0)
                                            } else {
                                                item.pageIndex
                                            }

                                            val decodedPage by produceState<CbzDecodedPage?>(
                                                initialValue = loader?.getCached(
                                                    pageIndex = actualPageIdx,
                                                    isWebtoon = false,
                                                    reqWidth = viewportWidthPx,
                                                    reqHeight = viewportHeightPx
                                                ),
                                                key1 = item.stableKey,
                                                key2 = loader,
                                                key3 = viewportWidthPx
                                            ) {
                                                if (value == null && loader != null) {
                                                    value = loader.loadPage(
                                                        pageIndex = actualPageIdx,
                                                        isWebtoon = false,
                                                        reqWidth = viewportWidthPx,
                                                        reqHeight = viewportHeightPx
                                                    )
                                                }
                                            }

                                            CbzPagedImageViewport(
                                                stableKey = item.stableKey,
                                                pageDisplayNumber = actualPageIdx + 1,
                                                decodedPage = decodedPage,
                                                imageFit = imageFit,
                                                isSettledCurrentPage = pagerState.settledPage == timelineIdx,
                                                viewportSize = IntSize(viewportWidthPx, viewportHeightPx),
                                                onTap = { currentOnTap() }
                                            )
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
                                    val totalItems = currentTimeline.size
                                    if (listState.firstVisibleItemIndex < totalItems - 1) {
                                        val target = listState.firstVisibleItemIndex + 1
                                        scope.launch { listState.animateScrollToItem(target) }
                                    }
                                }
                                controller.goPrevious = {
                                    if (listState.firstVisibleItemIndex > 0) {
                                        val target = listState.firstVisibleItemIndex - 1
                                        scope.launch { listState.animateScrollToItem(target) }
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
                                controller.seekToProgression = { targetProg ->
                                    val activeChIdx = session.activeChapterIndex
                                    val activeCh = chapters.getOrNull(activeChIdx)
                                    val activeCount = activeCh?.let { session.resolvedCounts[it.id] } ?: 1
                                    val targetPage = (targetProg * (activeCount - 1).coerceAtLeast(1))
                                        .roundToInt()
                                        .coerceIn(0, activeCount - 1)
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

                            // Expand placeholder previous chapter in Webtoon when settled on it
                            var pendingWebtoonPlaceholderJump by remember(readingMode, sessionKey) {
                                mutableStateOf<Pair<Int, Int>?>(null)
                            }
                            LaunchedEffect(listState) {
                                snapshotFlow {
                                    listState.firstVisibleItemIndex to listState.isScrollInProgress
                                }
                                    .distinctUntilChanged()
                                    .collect { (firstIdx, scrolling) ->
                                        if (scrolling) return@collect
                                        val item = currentTimeline.getOrNull(firstIdx) as? CbzTimelineItem.Page ?: return@collect
                                        if (item.isLastPagePlaceholder) {
                                            val loader = session.openChapter(item.chapter, updateTimelineCount = true) ?: return@collect
                                            val actualCount = loader.pageCount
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
                                    handleTimelineItemFocused(
                                        item = resolvedItem,
                                        chapters = chapters,
                                        session = session,
                                        isWebtoon = true,
                                        viewportWidthPx = viewportWidthPx,
                                        viewportHeightPx = viewportHeightPx,
                                        scope = scope,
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

                            LaunchedEffect(listState, viewportWidthPx, viewportHeightPx) {
                                snapshotFlow {
                                    resolveWebtoonActiveTimelineIndex(listState, currentTimeline.size)
                                }
                                    .distinctUntilChanged()
                                    .collect { timelineIdx ->
                                        val item = currentTimeline.getOrNull(timelineIdx) ?: return@collect
                                        handleTimelineItemFocused(
                                            item = item,
                                            chapters = chapters,
                                            session = session,
                                            isWebtoon = true,
                                            viewportWidthPx = viewportWidthPx,
                                            viewportHeightPx = viewportHeightPx,
                                            scope = scope,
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

                            CbzWebtoonTimelineViewport(
                                timeline = timeline,
                                session = session,
                                listState = listState,
                                viewportWidthPx = viewportWidthPx,
                                viewportHeightPx = viewportHeightPx,
                                onTap = { currentOnTap() }
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun resolveWebtoonActiveTimelineIndex(
    listState: LazyListState,
    timelineSize: Int
): Int {
    if (timelineSize <= 0) return 0
    val visible = listState.layoutInfo.visibleItemsInfo
    if (visible.isEmpty()) return listState.firstVisibleItemIndex.coerceIn(0, timelineSize - 1)

    if (!listState.canScrollForward) {
        return visible.last().index.coerceIn(0, timelineSize - 1)
    }

    val first = visible.first()
    if (visible.size > 1 && first.offset < -(first.size / 2)) {
        return visible[1].index.coerceIn(0, timelineSize - 1)
    }
    return first.index.coerceIn(0, timelineSize - 1)
}

private suspend fun handleTimelineItemFocused(
    item: CbzTimelineItem,
    chapters: List<Book>,
    session: AndroidCbzSession,
    isWebtoon: Boolean,
    viewportWidthPx: Int,
    viewportHeightPx: Int,
    scope: CoroutineScope,
    onPageInChapter: (Int) -> Unit,
    onProgressChanged: (Float, Locator) -> Unit,
    onActiveChapterChanged: (Book?, Book, Locator, Float, Int) -> Unit
) {
    when (item) {
        is CbzTimelineItem.Page -> {
            val loader = session.loaders[item.chapter.id]
                ?: session.openChapter(item.chapter, updateTimelineCount = !item.isLastPagePlaceholder)
            val actualCount = loader?.pageCount ?: item.chapterPageCount
            val actualPageIdx = if (item.isLastPagePlaceholder) {
                (actualCount - 1).coerceAtLeast(0)
            } else {
                item.pageIndex.coerceIn(0, (actualCount - 1).coerceAtLeast(0))
            }
            val locator = cbzPageLocator(actualPageIdx, actualCount)
            val prog = locator.locations.totalProgression ?: 0f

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
                onActiveChapterChanged(finishedChapter, enteredChapter, locator, prog, actualCount)
                session.evictOutsideWindow(item.chapterIndex)
            } else {
                onPageInChapter(actualPageIdx)
                onProgressChanged(prog, locator)
            }

            loader?.preloadAround(
                currentPage = actualPageIdx,
                isWebtoon = isWebtoon,
                reqWidth = viewportWidthPx,
                reqHeight = viewportHeightPx,
                scope = scope
            )

            if (actualPageIdx >= actualCount - 3 && item.chapterIndex + 1 < chapters.size) {
                session.preloadAdjacent(
                    targetChapterIndex = item.chapterIndex + 1,
                    isNext = true,
                    isWebtoon = isWebtoon,
                    reqWidth = viewportWidthPx,
                    reqHeight = viewportHeightPx
                )
            }
            if (actualPageIdx <= 2 && item.chapterIndex - 1 >= 0) {
                session.preloadAdjacent(
                    targetChapterIndex = item.chapterIndex - 1,
                    isNext = false,
                    isWebtoon = isWebtoon,
                    reqWidth = viewportWidthPx,
                    reqHeight = viewportHeightPx
                )
            }
        }

        is CbzTimelineItem.ChapterTransition -> {
            // Warm adjacent chapters while user views the transition page
            item.nextChapterIndex?.let { nextIdx ->
                session.preloadAdjacent(
                    targetChapterIndex = nextIdx,
                    isNext = true,
                    isWebtoon = isWebtoon,
                    reqWidth = viewportWidthPx,
                    reqHeight = viewportHeightPx
                )
            }
            session.preloadAdjacent(
                targetChapterIndex = item.chapterIndex,
                isNext = false,
                isWebtoon = isWebtoon,
                reqWidth = viewportWidthPx,
                reqHeight = viewportHeightPx
            )
            // If moving forward onto the transition page of the currently active chapter,
            // record 100% completion for the finished chapter immediately.
            if (session.activeChapterIndex == item.chapterIndex) {
                val finishedCount = session.resolvedCounts[item.chapter.id]
                    ?: item.chapter.pageCount
                    ?: 1
                val lastLoc = cbzPageLocator((finishedCount - 1).coerceAtLeast(0), finishedCount)
                onProgressChanged(1f, lastLoc)
            }
        }
    }
}

@Composable
private fun CbzPagedImageViewport(
    stableKey: String,
    pageDisplayNumber: Int,
    decodedPage: CbzDecodedPage?,
    imageFit: CbzImageFit,
    isSettledCurrentPage: Boolean,
    viewportSize: IntSize,
    onTap: () -> Unit
) {
    val scaleAnim = remember(stableKey) { Animatable(1f) }
    val offsetAnim = remember(stableKey) { Animatable(Offset.Zero, Offset.VectorConverter) }
    val scope = rememberCoroutineScope()
    val currentOnTap by rememberUpdatedState(onTap)
    val currentViewportSize by rememberUpdatedState(viewportSize)

    LaunchedEffect(isSettledCurrentPage) {
        if (!isSettledCurrentPage && scaleAnim.value > 1f) {
            scaleAnim.snapTo(1f)
            offsetAnim.snapTo(Offset.Zero)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .pointerInput(stableKey) {
                detectTapGestures(
                    onTap = { currentOnTap() },
                    onDoubleTap = { tapOffset ->
                        val vp = currentViewportSize
                        scope.launch {
                            if (scaleAnim.value > 1.05f) {
                                launch { scaleAnim.animateTo(1f, tween(220)) }
                                launch { offsetAnim.animateTo(Offset.Zero, tween(220)) }
                            } else {
                                val targetScale = 2.5f
                                val center = Offset(vp.width / 2f, vp.height / 2f)
                                val rawOffset = (center - tapOffset) * (targetScale - 1f)
                                val clamped = clampOffset(rawOffset, targetScale, vp)
                                launch { scaleAnim.animateTo(targetScale, tween(220)) }
                                launch { offsetAnim.animateTo(clamped, tween(220)) }
                            }
                        }
                    }
                )
            }
            .pointerInput(stableKey) {
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var panAccum = Offset.Zero
                    var pastSlop = false

                    do {
                        val event = awaitPointerEvent()
                        val pressedCount = event.changes.count { it.pressed }
                        if (pressedCount == 0) break

                        val vp = currentViewportSize
                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()

                        if (pressedCount >= 2) {
                            val newScale = (scaleAnim.value * zoomChange).coerceIn(1f, 4f)
                            val centroid = event.calculateCentroid(useCurrent = false)
                            val center = Offset(vp.width / 2f, vp.height / 2f)
                            val scaleFactor = if (scaleAnim.value > 0f) newScale / scaleAnim.value else 1f
                            val nextOffset = if (newScale <= 1.01f) {
                                Offset.Zero
                            } else {
                                val adjusted = (offsetAnim.value + panChange) * scaleFactor +
                                    (centroid - center) * (1f - scaleFactor)
                                clampOffset(adjusted, newScale, vp)
                            }
                            scope.launch {
                                scaleAnim.snapTo(newScale)
                                offsetAnim.snapTo(nextOffset)
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        } else if (scaleAnim.value > 1.02f) {
                            panAccum += panChange
                            if (!pastSlop && panAccum.getDistance() > touchSlop) {
                                pastSlop = true
                            }
                            if (pastSlop) {
                                val nextOffset = clampOffset(
                                    offsetAnim.value + panChange,
                                    scaleAnim.value,
                                    vp
                                )
                                scope.launch {
                                    offsetAnim.snapTo(nextOffset)
                                }
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center
    ) {
        if (decodedPage == null) {
            CircularProgressIndicator()
        } else {
            val bitmapModifier = Modifier
                .graphicsLayer {
                    scaleX = scaleAnim.value
                    scaleY = scaleAnim.value
                    translationX = offsetAnim.value.x
                    translationY = offsetAnim.value.y
                }

            val firstBitmap = decodedPage.slices.firstOrNull()
            if (firstBitmap != null) {
                val imageBitmap = remember(firstBitmap) { firstBitmap.asImageBitmap() }
                if (imageFit == CbzImageFit.FIT_WIDTH) {
                    val scrollState = rememberScrollState()
                    val aspect = (firstBitmap.width.toFloat() / firstBitmap.height.toFloat()).coerceAtLeast(0.05f)
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(scrollState, enabled = scaleAnim.value <= 1.02f),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            bitmap = imageBitmap,
                            contentDescription = "Page $pageDisplayNumber",
                            contentScale = ContentScale.FillWidth,
                            modifier = bitmapModifier
                                .fillMaxWidth()
                                .aspectRatio(aspect)
                        )
                    }
                } else {
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = "Page $pageDisplayNumber",
                        contentScale = ContentScale.Fit,
                        modifier = bitmapModifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

@Composable
private fun CbzWebtoonTimelineViewport(
    timeline: List<CbzTimelineItem>,
    session: AndroidCbzSession,
    listState: LazyListState,
    viewportWidthPx: Int,
    viewportHeightPx: Int,
    onTap: () -> Unit
) {
    val scaleAnim = remember { Animatable(1f) }
    val offsetAnim = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val scope = rememberCoroutineScope()
    val currentOnTap by rememberUpdatedState(onTap)
    val currentViewportWidth by rememberUpdatedState(viewportWidthPx)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { currentOnTap() },
                    onDoubleTap = { tapOffset ->
                        val vpW = currentViewportWidth
                        scope.launch {
                            if (scaleAnim.value > 1.05f) {
                                launch { scaleAnim.animateTo(1f, tween(220)) }
                                launch { offsetAnim.animateTo(Offset.Zero, tween(220)) }
                            } else {
                                val targetScale = 2.5f
                                val centerX = vpW / 2f
                                val rawX = (centerX - tapOffset.x) * (targetScale - 1f)
                                val clampedX = clampHorizontalOffset(rawX, targetScale, vpW)
                                launch { scaleAnim.animateTo(targetScale, tween(220)) }
                                launch { offsetAnim.animateTo(Offset(clampedX, 0f), tween(220)) }
                            }
                        }
                    }
                )
            }
            .pointerInput(Unit) {
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var panAccum = Offset.Zero
                    var pastSlop = false

                    do {
                        val event = awaitPointerEvent()
                        val pressedCount = event.changes.count { it.pressed }
                        if (pressedCount == 0) break

                        val vpW = currentViewportWidth
                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()

                        if (pressedCount >= 2) {
                            val newScale = (scaleAnim.value * zoomChange).coerceIn(1f, 4f)
                            val centroid = event.calculateCentroid(useCurrent = false)
                            val centerX = vpW / 2f
                            val scaleFactor = if (scaleAnim.value > 0f) newScale / scaleAnim.value else 1f
                            val nextX = if (newScale <= 1.01f) {
                                0f
                            } else {
                                val adjustedX = (offsetAnim.value.x + panChange.x) * scaleFactor +
                                    (centroid.x - centerX) * (1f - scaleFactor)
                                clampHorizontalOffset(adjustedX, newScale, vpW)
                            }
                            scope.launch {
                                scaleAnim.snapTo(newScale)
                                offsetAnim.snapTo(Offset(nextX, 0f))
                                if (abs(panChange.y) > 0.1f) {
                                    listState.dispatchRawDelta(-panChange.y / newScale)
                                }
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        } else if (scaleAnim.value > 1.02f) {
                            panAccum += panChange
                            if (!pastSlop && panAccum.getDistance() > touchSlop) {
                                pastSlop = true
                            }
                            if (pastSlop) {
                                val nextX = clampHorizontalOffset(
                                    offsetAnim.value.x + panChange.x,
                                    scaleAnim.value,
                                    vpW
                                )
                                scope.launch {
                                    offsetAnim.snapTo(Offset(nextX, 0f))
                                    if (abs(panChange.y) > 0.1f) {
                                        listState.dispatchRawDelta(-panChange.y / scaleAnim.value)
                                    }
                                }
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
    ) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(0.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scaleAnim.value
                    scaleY = scaleAnim.value
                    translationX = offsetAnim.value.x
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
                        val loader = session.loaders[item.chapter.id]
                        LaunchedEffect(item.chapter.id, loader == null) {
                            if (loader == null) {
                                session.openChapter(item.chapter)
                            }
                        }
                        val resolvedCount = loader?.pageCount ?: item.chapterPageCount
                        val actualPageIdx = if (item.isLastPagePlaceholder) {
                            (resolvedCount - 1).coerceAtLeast(0)
                        } else {
                            item.pageIndex
                        }

                        val decodedPage by produceState<CbzDecodedPage?>(
                            initialValue = loader?.getCached(
                                pageIndex = actualPageIdx,
                                isWebtoon = true,
                                reqWidth = viewportWidthPx,
                                reqHeight = viewportHeightPx
                            ),
                            key1 = item.stableKey,
                            key2 = loader,
                            key3 = viewportWidthPx
                        ) {
                            if (value == null && loader != null) {
                                value = loader.loadPage(
                                    pageIndex = actualPageIdx,
                                    isWebtoon = true,
                                    reqWidth = viewportWidthPx,
                                    reqHeight = viewportHeightPx
                                )
                            }
                        }

                        if (decodedPage == null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(400.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator()
                            }
                        } else {
                            val page = decodedPage!!
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(0.dp)
                            ) {
                                for (slice in page.slices) {
                                    val imageBitmap = remember(slice) { slice.asImageBitmap() }
                                    val aspect = (slice.width.toFloat() / slice.height.toFloat()).coerceAtLeast(0.05f)
                                    Image(
                                        bitmap = imageBitmap,
                                        contentDescription = "Page ${actualPageIdx + 1}",
                                        contentScale = ContentScale.FillWidth,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(aspect)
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

private fun clampOffset(offset: Offset, scale: Float, viewportSize: IntSize): Offset {
    val maxX = ((scale - 1f) * viewportSize.width / 2f).coerceAtLeast(0f)
    val maxY = ((scale - 1f) * viewportSize.height / 2f).coerceAtLeast(0f)
    return Offset(
        x = offset.x.coerceIn(-maxX, maxX),
        y = offset.y.coerceIn(-maxY, maxY)
    )
}

private fun clampHorizontalOffset(offsetX: Float, scale: Float, viewportWidth: Int): Float {
    val maxX = ((scale - 1f) * viewportWidth / 2f).coerceAtLeast(0f)
    return offsetX.coerceIn(-maxX, maxX)
}
