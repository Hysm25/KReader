package io.github.kreader.feature.rss

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import io.github.kreader.core.database.BookRepository
import io.github.kreader.core.model.RssArticle
import io.github.kreader.core.model.RssFeed
import io.github.kreader.core.model.RssFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.datetime.Clock

@Immutable
data class RssUiState(
    val feeds: List<RssFeed> = emptyList(),
    val filteredArticles: List<RssArticle> = emptyList(),
    val selectedFeedId: String? = null,
    val filterMode: RssFilterMode = RssFilterMode.ALL,
    val searchQuery: String = "",
    val selectedArticle: RssArticle? = null,
    val readerFontSizeSp: Float = 18f,
    val isSyncing: Boolean = false,
    val isAddingFeed: Boolean = false,
    val syncStatusMessage: String? = null,
    val errorMessage: String? = null,
    val unreadCount: Int = 0,
    val unreadCountByFeed: Map<String, Int> = emptyMap(),
    val lastSyncedTimestamp: Long? = null
)

class RssViewModel(
    private val repository: BookRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _selectedFeedId = MutableStateFlow<String?>(null)
    private val _filterMode = MutableStateFlow(RssFilterMode.ALL)
    private val _searchQuery = MutableStateFlow("")
    private val _selectedArticleId = MutableStateFlow<String?>(null)
    private val _readerFontSizeSp = MutableStateFlow(18f)
    private val _isSyncing = MutableStateFlow(false)
    private val _isAddingFeed = MutableStateFlow(false)
    private val _syncStatusMessage = MutableStateFlow<String?>(null)
    private val _errorMessage = MutableStateFlow<String?>(null)

    private val _uiState = MutableStateFlow(RssUiState())
    val uiState: StateFlow<RssUiState> = _uiState.asStateFlow()

    private var syncJob: Job? = null

    init {
        scope.launch {
            val baseFlow = combine(
                repository.observeRssFeeds(),
                repository.observeRssArticles(),
                _selectedFeedId,
                _filterMode,
                _searchQuery
            ) { feeds, articles, selectedFeedId, filterMode, searchQuery ->
                FilterTuple(feeds, articles, selectedFeedId, filterMode, searchQuery)
            }

            val metaFlow = combine(
                _selectedArticleId,
                _readerFontSizeSp,
                _isSyncing,
                _isAddingFeed,
                _syncStatusMessage,
                _errorMessage
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                MetaTuple(
                    selectedArticleId = values[0] as String?,
                    readerFontSizeSp = values[1] as Float,
                    isSyncing = values[2] as Boolean,
                    isAddingFeed = values[3] as Boolean,
                    syncStatusMessage = values[4] as String?,
                    errorMessage = values[5] as String?
                )
            }

            combine(baseFlow, metaFlow) { filter, meta ->
                val validSelectedFeedId = filter.selectedFeedId?.takeIf { id ->
                    filter.feeds.any { it.id == id }
                }
                val query = filter.searchQuery.trim()
                val unreadByFeed = filter.articles
                    .filter { !it.isRead }
                    .groupingBy { it.feedId }
                    .eachCount()

                val filteredArticles = filter.articles.filter { article ->
                    val matchesFeed = validSelectedFeedId == null || article.feedId == validSelectedFeedId
                    val matchesMode = when (filter.filterMode) {
                        RssFilterMode.ALL -> true
                        RssFilterMode.UNREAD -> !article.isRead
                        RssFilterMode.SAVED -> article.isSaved
                    }
                    val matchesQuery = query.isBlank() ||
                        article.title.contains(query, ignoreCase = true) ||
                        article.summary.contains(query, ignoreCase = true) ||
                        article.feedTitle.contains(query, ignoreCase = true)
                    matchesFeed && matchesMode && matchesQuery
                }

                val selectedArticle = meta.selectedArticleId?.let { id ->
                    filter.articles.find { it.id == id }
                }
                val lastSynced = filter.feeds.mapNotNull { it.lastSyncedTimestamp }.maxOrNull()

                RssUiState(
                    feeds = filter.feeds,
                    filteredArticles = filteredArticles,
                    selectedFeedId = validSelectedFeedId,
                    filterMode = filter.filterMode,
                    searchQuery = filter.searchQuery,
                    selectedArticle = selectedArticle,
                    readerFontSizeSp = meta.readerFontSizeSp,
                    isSyncing = meta.isSyncing,
                    isAddingFeed = meta.isAddingFeed,
                    syncStatusMessage = meta.syncStatusMessage,
                    errorMessage = meta.errorMessage,
                    unreadCount = filter.articles.count { !it.isRead },
                    unreadCountByFeed = unreadByFeed,
                    lastSyncedTimestamp = lastSynced
                )
            }.collect { newState ->
                _uiState.value = newState
            }
        }
    }

    fun selectFeed(feedId: String?) {
        _selectedFeedId.value = feedId
    }

    fun setFilterMode(mode: RssFilterMode) {
        _filterMode.value = mode
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setReaderFontSize(sizeSp: Float) {
        _readerFontSizeSp.value = sizeSp.coerceIn(13f, 30f)
    }

    fun clearMessages() {
        _errorMessage.value = null
        _syncStatusMessage.value = null
    }

    fun openArticle(articleId: String) {
        _selectedArticleId.value = articleId
        scope.launch {
            repository.markRssArticleRead(articleId, isRead = true)
        }
    }

    fun closeArticle() {
        _selectedArticleId.value = null
    }

    fun toggleArticleRead(articleId: String) {
        val current = _uiState.value.filteredArticles.find { it.id == articleId }
            ?: _uiState.value.selectedArticle?.takeIf { it.id == articleId }
            ?: return
        scope.launch {
            repository.markRssArticleRead(articleId, isRead = !current.isRead)
        }
    }

    fun toggleArticleSaved(articleId: String) {
        scope.launch {
            repository.toggleRssArticleSaved(articleId)
        }
    }

    fun markAllRead() {
        val feedId = _selectedFeedId.value
        scope.launch {
            repository.markAllRssArticlesRead(feedId)
        }
    }

    fun addFeed(rawUrl: String, onSuccess: () -> Unit = {}) {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) {
            _errorMessage.value = "Please enter a feed URL"
            return
        }
        val normalizedUrl = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "https://$trimmed"
        }

        scope.launch {
            _isAddingFeed.value = true
            _errorMessage.value = null
            _syncStatusMessage.value = null
            try {
                when (val result = fetchRssUrl(normalizedUrl)) {
                    is RssFetchResult.Success -> {
                        val now = Clock.System.now().toEpochMilliseconds()
                        val parsed = runCatching {
                            RssFeedParser.parseFeed(result.body, result.finalUrl, now)
                        }.getOrElse { err ->
                            _errorMessage.value = err.message ?: "Invalid RSS/Atom feed"
                            return@launch
                        }
                        repository.upsertRssFeed(parsed.feed)
                        repository.mergeRssArticles(parsed.feed.id, parsed.articles)
                        _syncStatusMessage.value = "Added \"${parsed.feed.title}\" (${parsed.articles.size} articles)"
                        onSuccess()
                    }
                    is RssFetchResult.Error -> {
                        _errorMessage.value = if (result.isOfflineOrTimeout) {
                            "Offline or timed out: ${result.message}. Connect to fetch this feed."
                        } else {
                            "Could not fetch feed: ${result.message}"
                        }
                    }
                }
            } finally {
                _isAddingFeed.value = false
            }
        }
    }

    fun deleteFeed(feedId: String) {
        scope.launch {
            if (_selectedFeedId.value == feedId) {
                _selectedFeedId.value = null
            }
            repository.deleteRssFeed(feedId)
            _syncStatusMessage.value = "Feed removed"
        }
    }

    fun refreshAllFeeds() {
        val feeds = _uiState.value.feeds
        if (feeds.isEmpty()) {
            _syncStatusMessage.value = "Add an RSS or Atom feed first"
            return
        }
        if (syncJob?.isActive == true) return

        syncJob = scope.launch {
            _isSyncing.value = true
            _errorMessage.value = null
            _syncStatusMessage.value = null
            try {
                val semaphore = Semaphore(3)
                var successCount = 0
                var failureCount = 0
                var offlineDetected = false

                coroutineScope {
                    feeds.map { feed ->
                        async(Dispatchers.Default) {
                            semaphore.withPermit {
                                val res = syncSingleFeed(feed)
                                when (res) {
                                    SyncOutcome.SUCCESS -> successCount++
                                    SyncOutcome.OFFLINE -> {
                                        failureCount++
                                        offlineDetected = true
                                    }
                                    SyncOutcome.ERROR -> failureCount++
                                }
                            }
                        }
                    }.awaitAll()
                }

                when {
                    failureCount == 0 -> {
                        _syncStatusMessage.value = "Synced $successCount feed${if (successCount == 1) "" else "s"}"
                    }
                    successCount == 0 && offlineDetected -> {
                        _errorMessage.value = "Offline or timed out — showing cached articles"
                    }
                    else -> {
                        _syncStatusMessage.value = "Synced $successCount/${feeds.size} feeds ($failureCount failed)"
                    }
                }
            } finally {
                _isSyncing.value = false
            }
        }
    }

    fun refreshFeed(feedId: String) {
        val feed = _uiState.value.feeds.find { it.id == feedId } ?: return
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            _isSyncing.value = true
            _errorMessage.value = null
            try {
                when (syncSingleFeed(feed)) {
                    SyncOutcome.SUCCESS -> _syncStatusMessage.value = "Synced ${feed.title}"
                    SyncOutcome.OFFLINE -> _errorMessage.value = "Offline or timed out — showing cached articles"
                    SyncOutcome.ERROR -> _errorMessage.value = "Failed to sync ${feed.title}"
                }
            } finally {
                _isSyncing.value = false
            }
        }
    }

    private suspend fun syncSingleFeed(feed: RssFeed): SyncOutcome {
        return when (val result = fetchRssUrl(feed.url)) {
            is RssFetchResult.Success -> {
                val now = Clock.System.now().toEpochMilliseconds()
                val parsed = runCatching {
                    RssFeedParser.parseFeed(result.body, feed.url, now)
                }.getOrNull()
                if (parsed == null) {
                    repository.upsertRssFeed(feed.copy(lastError = "Invalid XML feed"))
                    return SyncOutcome.ERROR
                }
                val updatedFeed = feed.copy(
                    title = parsed.feed.title.ifBlank { feed.title },
                    description = parsed.feed.description.ifBlank { feed.description },
                    siteUrl = parsed.feed.siteUrl.ifBlank { feed.siteUrl },
                    lastSyncedTimestamp = now,
                    lastError = null
                )
                repository.upsertRssFeed(updatedFeed)
                repository.mergeRssArticles(feed.id, parsed.articles)
                SyncOutcome.SUCCESS
            }
            is RssFetchResult.Error -> {
                repository.upsertRssFeed(feed.copy(lastError = result.message))
                if (result.isOfflineOrTimeout) SyncOutcome.OFFLINE else SyncOutcome.ERROR
            }
        }
    }

    fun importOpml(opmlXml: String, onComplete: () -> Unit = {}) {
        val entries = OpmlParser.parseOpml(opmlXml)
        if (entries.isEmpty()) {
            _errorMessage.value = "No valid RSS feeds found in OPML"
            return
        }
        scope.launch {
            val now = Clock.System.now().toEpochMilliseconds()
            val existingUrls = _uiState.value.feeds.map { it.url.lowercase() }.toSet()
            var added = 0
            for (entry in entries) {
                if (entry.url.lowercase() !in existingUrls) {
                    val feed = RssFeed(
                        id = RssFeedParser.feedIdForUrl(entry.url),
                        url = entry.url,
                        title = entry.title,
                        siteUrl = entry.siteUrl,
                        addedTimestamp = now
                    )
                    repository.upsertRssFeed(feed)
                    added++
                }
            }
            _syncStatusMessage.value = "Imported $added feed${if (added == 1) "" else "s"} from OPML"
            onComplete()
            if (added > 0) {
                refreshAllFeeds()
            }
        }
    }

    fun exportOpml(): String = OpmlParser.exportOpml(_uiState.value.feeds)

    fun dispose() {
        syncJob?.cancel()
        scope.cancel()
    }

    private enum class SyncOutcome {
        SUCCESS,
        OFFLINE,
        ERROR
    }

    private data class FilterTuple(
        val feeds: List<RssFeed>,
        val articles: List<RssArticle>,
        val selectedFeedId: String?,
        val filterMode: RssFilterMode,
        val searchQuery: String
    )

    private data class MetaTuple(
        val selectedArticleId: String?,
        val readerFontSizeSp: Float,
        val isSyncing: Boolean,
        val isAddingFeed: Boolean,
        val syncStatusMessage: String?,
        val errorMessage: String?
    )
}

@Composable
fun rememberRssViewModel(repository: BookRepository): RssViewModel {
    val vm = remember(repository) { RssViewModel(repository) }
    DisposableEffect(vm) {
        onDispose { vm.dispose() }
    }
    return vm
}
