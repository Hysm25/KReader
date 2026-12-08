package io.github.kreader.feature.rss

sealed interface RssFetchResult {
    data class Success(val body: String, val finalUrl: String) : RssFetchResult
    data class Error(val message: String, val isOfflineOrTimeout: Boolean = false) : RssFetchResult
}

expect suspend fun fetchRssUrl(url: String, timeoutMs: Int = 15_000): RssFetchResult
