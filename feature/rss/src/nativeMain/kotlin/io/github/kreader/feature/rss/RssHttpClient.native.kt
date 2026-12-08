package io.github.kreader.feature.rss

actual suspend fun fetchRssUrl(url: String, timeoutMs: Int): RssFetchResult =
    RssFetchResult.Error("Network fetch not supported on this target", isOfflineOrTimeout = true)
