package io.github.kreader.core.database

import io.github.kreader.core.model.BookFormat
import io.github.kreader.core.model.BookSource
import io.github.kreader.core.model.Bookmark
import io.github.kreader.core.model.CustomTheme
import io.github.kreader.core.model.Highlight
import io.github.kreader.core.model.Locator
import io.github.kreader.core.model.ReaderPreferencesOverride
import io.github.kreader.core.model.RssArticle
import io.github.kreader.core.model.RssFeed
import kotlinx.serialization.Serializable

@Serializable
data class BookProgressRecord(
    val relativePath: String,
    val totalProgression: Float = 0f,
    val lastReadTimestamp: Long? = null,
    val lastLocator: Locator? = null,
    val preferencesOverride: ReaderPreferencesOverride? = null,
    val pageCount: Int? = null,
    val isManga: Boolean? = null
)

@Serializable
data class VaultWorkspace(
    val books: Map<String, BookProgressRecord> = emptyMap()
)

@Serializable
data class VaultAnnotations(
    val bookmarks: Map<String, List<Bookmark>> = emptyMap(),
    val highlights: Map<String, List<Highlight>> = emptyMap()
)

@Serializable
data class VaultThemes(
    val themes: List<CustomTheme> = emptyList()
)

@Serializable
data class VaultRssFeeds(
    val feeds: List<RssFeed> = emptyList()
)

@Serializable
data class VaultRssArticles(
    val articles: List<RssArticle> = emptyList()
)

data class VaultBookFile(
    val relativePath: String,
    val displayName: String,
    val source: BookSource,
    val format: BookFormat = BookFormat.EPUB,
    val fileSizeBytes: Long = 0L,
    val lastModified: Long = 0L
)

data class VaultScanResult(
    val books: List<VaultBookFile> = emptyList(),
    val seriesCovers: Map<String, BookSource> = emptyMap()
)

internal fun stripBookExtension(path: String): String =
    path.replace(Regex("""\.(epub|cbz)$""", RegexOption.IGNORE_CASE), "")

internal fun coverCacheBaseName(relativePath: String): String =
    stripBookExtension(relativePath).replace('/', '_').replace('\\', '_')
