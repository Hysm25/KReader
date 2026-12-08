package io.github.kreader.core.model

import kotlinx.serialization.Serializable

@Serializable
data class RssFeed(
    val id: String,
    val url: String,
    val title: String,
    val description: String = "",
    val siteUrl: String = "",
    val addedTimestamp: Long = 0L,
    val lastSyncedTimestamp: Long? = null,
    val lastError: String? = null
)

@Serializable
data class RssArticle(
    val id: String,
    val feedId: String,
    val feedTitle: String = "",
    val title: String,
    val url: String = "",
    val author: String = "",
    val summary: String = "",
    val content: String = "",
    val publishedTimestamp: Long = 0L,
    val fetchedTimestamp: Long = 0L,
    val isRead: Boolean = false,
    val isSaved: Boolean = false,
    val imageUrl: String? = null
)

enum class RssFilterMode {
    ALL,
    UNREAD,
    SAVED
}
