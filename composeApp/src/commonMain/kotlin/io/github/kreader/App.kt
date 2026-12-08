package io.github.kreader

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.github.kreader.core.model.Book
import io.github.kreader.core.model.ExternalBookOpener
import io.github.kreader.core.model.ReaderPreferences
import io.github.kreader.feature.library.LibraryScreen
import io.github.kreader.feature.library.metadata.rememberBookMetadataExtractor
import io.github.kreader.feature.library.rememberLibraryViewModel
import io.github.kreader.feature.library.repository.rememberBookRepository
import io.github.kreader.feature.reader.ManageSystemBars
import io.github.kreader.feature.reader.NavigationDrawerTab
import io.github.kreader.feature.reader.ReaderScreen
import io.github.kreader.feature.reader.ReaderSettingsSheet
import io.github.kreader.feature.reader.getReaderColorScheme
import io.github.kreader.feature.reader.rememberReaderViewModel
import io.github.kreader.feature.rss.RssFeedsScreen
import io.github.kreader.feature.rss.rememberRssViewModel
import kotlinx.coroutines.launch

@Composable
fun App() {
    val bookRepository = rememberBookRepository()
    val metadataExtractor = rememberBookMetadataExtractor()
    val libraryViewModel = rememberLibraryViewModel(bookRepository, metadataExtractor)
    val rssViewModel = rememberRssViewModel(bookRepository)
    val rssUiState by rssViewModel.uiState.collectAsState()
    val persistedPreferences by bookRepository.observeReaderPreferences().collectAsState(ReaderPreferences())
    val incomingSource by ExternalBookOpener.incomingSource.collectAsState()
    val scope = rememberCoroutineScope()

    var selectedBook by remember { mutableStateOf<Book?>(null) }
    var showRssReader by remember { mutableStateOf(false) }

    LaunchedEffect(incomingSource) {
        val src = incomingSource ?: return@LaunchedEffect
        libraryViewModel.importBook(src) { importedBook ->
            selectedBook = importedBook
        }
        ExternalBookOpener.clear()
    }

    DisposableEffect(bookRepository) {
        VaultSyncBridge.onResumeCallback = {
            scope.launch {
                bookRepository.refreshVault()
            }
        }
        onDispose {
            VaultSyncBridge.onResumeCallback = null
        }
    }

    val activeTheme = persistedPreferences.theme
    ManageSystemBars(isControlsVisible = true, theme = activeTheme)

    MaterialTheme(colorScheme = getReaderColorScheme(activeTheme)) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            val bookToRead = selectedBook
            if (bookToRead == null && showRssReader) {
                RssFeedsScreen(
                    state = rssUiState,
                    onBack = { showRssReader = false },
                    onAddFeed = { url, onSuccess -> rssViewModel.addFeed(url, onSuccess) },
                    onDeleteFeed = { feedId -> rssViewModel.deleteFeed(feedId) },
                    onRefreshAll = { rssViewModel.refreshAllFeeds() },
                    onRefreshFeed = { feedId -> rssViewModel.refreshFeed(feedId) },
                    onSelectFeed = { feedId -> rssViewModel.selectFeed(feedId) },
                    onFilterModeChange = { mode -> rssViewModel.setFilterMode(mode) },
                    onSearchQueryChange = { query -> rssViewModel.setSearchQuery(query) },
                    onOpenArticle = { articleId -> rssViewModel.openArticle(articleId) },
                    onCloseArticle = { rssViewModel.closeArticle() },
                    onToggleArticleRead = { articleId -> rssViewModel.toggleArticleRead(articleId) },
                    onToggleArticleSaved = { articleId -> rssViewModel.toggleArticleSaved(articleId) },
                    onMarkAllRead = { rssViewModel.markAllRead() },
                    onFontSizeChange = { size -> rssViewModel.setReaderFontSize(size) },
                    onImportOpml = { xml, onComplete -> rssViewModel.importOpml(xml, onComplete) },
                    onExportOpml = { rssViewModel.exportOpml() },
                    onClearMessages = { rssViewModel.clearMessages() }
                )
            } else if (bookToRead == null) {
                val libraryUiState by libraryViewModel.uiState.collectAsState()
                var showGlobalSettings by remember { mutableStateOf(false) }
                val customThemes by bookRepository.observeCustomThemes().collectAsState(emptyList())

                LibraryScreen(
                    state = libraryUiState,
                    onBookClick = { book -> selectedBook = book },
                    onSelectVaultFolder = { uriOrPath -> libraryViewModel.setVault(uriOrPath) },
                    onRefreshVault = { libraryViewModel.refreshVault() },
                    onOpenGlobalSettings = { showGlobalSettings = true },
                    onDeleteBook = { book -> libraryViewModel.deleteBook(book) },
                    onDeleteBooks = { books -> libraryViewModel.deleteBooks(books) },
                    onDeleteSeries = { series -> libraryViewModel.deleteSeries(series) },
                    onDeleteItems = { items -> libraryViewModel.deleteItems(items) },
                    onResetBookProgress = { book -> libraryViewModel.resetBookProgress(book) },
                    onResetSeriesProgress = { series -> libraryViewModel.resetSeriesProgress(series) },
                    onSeriesClick = { series -> libraryViewModel.openSeries(series.id) },
                    onDismissSeries = { libraryViewModel.dismissSeries() },
                    onSearchQueryChanged = { query -> libraryViewModel.onSearchQueryChanged(query) },
                    onFilterChanged = { filter -> libraryViewModel.onFilterChanged(filter) },
                    onSortOrderChanged = { sort -> libraryViewModel.onSortOrderChanged(sort) },
                    onExportBookToMarkdown = { book -> bookRepository.exportBookToMarkdown(book.id) },
                    rssUnreadCount = rssUiState.unreadCount,
                    onOpenRssFeeds = { showRssReader = true }
                )

                ReaderSettingsSheet(
                    isOpen = showGlobalSettings,
                    title = "Global Reading Settings",
                    isGlobal = true,
                    theme = persistedPreferences.theme,
                    typography = persistedPreferences.typography,
                    isScrollMode = persistedPreferences.isScrollMode,
                    customFonts = persistedPreferences.customFonts,
                    customThemes = customThemes,
                    keepScreenOn = persistedPreferences.keepScreenOn,
                    volumeKeyNavigation = persistedPreferences.volumeKeyNavigation,
                    orientationLock = persistedPreferences.orientationLock,
                    onThemeChange = { newTheme ->
                        scope.launch {
                            bookRepository.updateReaderPreferences { it.copy(theme = newTheme) }
                        }
                    },
                    onTypographyChange = { newTypo ->
                        scope.launch {
                            bookRepository.updateReaderPreferences { it.copy(typography = newTypo) }
                        }
                    },
                    onScrollModeChange = { isScroll ->
                        scope.launch {
                            bookRepository.updateReaderPreferences { it.copy(isScrollMode = isScroll) }
                        }
                    },
                    onKeepScreenOnChange = { enabled ->
                        scope.launch {
                            bookRepository.updateReaderPreferences { it.copy(keepScreenOn = enabled) }
                        }
                    },
                    onVolumeKeyNavigationChange = { enabled ->
                        scope.launch {
                            bookRepository.updateReaderPreferences { it.copy(volumeKeyNavigation = enabled) }
                        }
                    },
                    onOrientationLockChange = { lock ->
                        scope.launch {
                            bookRepository.updateReaderPreferences { it.copy(orientationLock = lock) }
                        }
                    },
                    onResetToDefaults = {
                        scope.launch {
                            bookRepository.resetGlobalPreferences()
                        }
                    },
                    onImportCustomFont = { font ->
                        scope.launch {
                            bookRepository.addCustomFont(font)
                            bookRepository.updateReaderPreferences { current ->
                                current.copy(
                                    typography = current.typography.copy(fontFamily = font.name, overrideFont = true)
                                )
                            }
                        }
                    },
                    onDeleteCustomFont = { fontName ->
                        scope.launch {
                            bookRepository.deleteCustomFont(fontName)
                        }
                    },
                    onSaveCustomTheme = { newTheme ->
                        scope.launch {
                            bookRepository.saveCustomTheme(newTheme)
                        }
                    },
                    onDeleteCustomTheme = { themeId ->
                        scope.launch {
                            bookRepository.deleteCustomTheme(themeId)
                        }
                    },
                    onDismiss = { showGlobalSettings = false }
                )
            } else {
                val libraryUiState by libraryViewModel.uiState.collectAsState()
                val seriesForBook = remember(bookToRead.id, libraryUiState.seriesList) {
                    bookToRead.cbzSeriesFolder?.let { folder ->
                        libraryUiState.seriesList.find { it.id == folder }
                    }
                }
                val seriesChapters = remember(seriesForBook, bookToRead) {
                    seriesForBook?.chapters ?: listOf(bookToRead)
                }
                val isSeriesSession = seriesForBook != null
                val sessionKey = seriesForBook?.id ?: bookToRead.id

                val readerViewModel = rememberReaderViewModel(bookRepository, bookToRead, sessionKey)
                LaunchedEffect(bookToRead.id) {
                    readerViewModel.syncExternalBookChange(bookToRead)
                }
                val readerUiState by readerViewModel.uiState.collectAsState()

                ReaderScreen(
                    state = readerUiState,
                    seriesTitle = seriesForBook?.title,
                    seriesChapters = seriesChapters,
                    isSeriesSession = isSeriesSession,
                    onActiveChapterChanged = { finishedChapter, enteredChapter, initialLocator, progression, pageCount ->
                        readerViewModel.onChapterCrossed(
                            finishedChapter = finishedChapter,
                            enteredChapter = enteredChapter,
                            initialLocator = initialLocator,
                            progression = progression,
                            pageCount = pageCount
                        )
                        val latestChapter = libraryUiState.books.find { it.id == enteredChapter.id }
                            ?.copy(pageCount = pageCount)
                            ?: enteredChapter
                        selectedBook = latestChapter
                    },
                    onBackClick = { selectedBook = null },
                    onToggleControls = { readerViewModel.toggleControls() },
                    onSeek = { target -> readerViewModel.seek(target) },
                    onTocClick = { readerViewModel.openNavigationDrawer(NavigationDrawerTab.CONTENTS) },
                    onDismissNavigationDrawer = { readerViewModel.dismissNavigationDrawer() },
                    onTabSelected = { tab -> readerViewModel.selectTab(tab) },
                    onSearchClick = { readerViewModel.openSearch() },
                    onDismissSearch = { readerViewModel.dismissSearch() },
                    onSearchQueryChange = { q -> readerViewModel.updateSearchQuery(q) },
                    onSearchResultsChange = { res -> readerViewModel.updateSearchResults(res) },
                    onIsSearchingChange = { s -> readerViewModel.updateIsSearching(s) },
                    onBookmarkToggle = { readerViewModel.toggleBookmark() },
                    onDeleteBookmark = { id -> readerViewModel.deleteBookmark(id) },
                    onSettingsClick = { readerViewModel.openSettings() },
                    onDismissSettings = { readerViewModel.dismissSettings() },
                    onThemeChange = { theme -> readerViewModel.changeTheme(theme) },
                    onTypographyChange = { typo -> readerViewModel.changeTypography(typo) },
                    onScrollModeChange = { scroll -> readerViewModel.changeScrollMode(scroll) },
                    onResetToDefaults = { readerViewModel.resetToDefaults() },
                    onProgressChanged = { prog, loc -> readerViewModel.updateProgress(prog, loc) },
                    onTableOfContentsLoaded = { toc -> readerViewModel.setTableOfContents(toc) },
                    onPageCountLoaded = { count -> readerViewModel.setTotalPageCount(count) },
                    customFonts = readerUiState.customFonts,
                    customThemes = readerUiState.customThemes,
                    onSaveCustomTheme = { theme -> readerViewModel.saveCustomTheme(theme) },
                    onDeleteCustomTheme = { id -> readerViewModel.deleteCustomTheme(id) },
                    onKeepScreenOnChange = { enabled -> readerViewModel.changeKeepScreenOn(enabled) },
                    onVolumeKeyNavigationChange = { enabled -> readerViewModel.changeVolumeKeyNavigation(enabled) },
                    onOrientationLockChange = { lock -> readerViewModel.changeOrientationLock(lock) },
                    onImportCustomFont = { font -> readerViewModel.importCustomFont(font) },
                    onDeleteCustomFont = { name -> readerViewModel.deleteCustomFont(name) },
                    onDirectionDetected = { isRtl -> readerViewModel.onDirectionDetected(isRtl) },
                    onCbzMetadataLoaded = { count, isMangaRtl, detectedMode ->
                        readerViewModel.onCbzMetadataLoaded(count, isMangaRtl, detectedMode)
                    },
                    onCbzReadingModeChange = { mode -> readerViewModel.changeCbzReadingMode(mode) },
                    onCbzImageFitChange = { fit -> readerViewModel.changeCbzImageFit(fit) },
                    onExportMarkdown = {
                        readerViewModel.exportMarkdown()
                    }
                )
            }
        }
    }
}
