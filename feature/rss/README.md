# Feature RSS

## Overview
Provides KReader's built-in, offline-first RSS 2.0, RDF, and Atom 1.0 feed reader. Manages feed subscriptions, concurrent background synchronization, OPML 2.0 import/export, offline article browsing with unread/saved filtering, and a distraction-free Material 3 article reader supporting Arabic RTL and English LTR text directionality and typography scaling.

## Interface
- `RssFeedsScreen`: Top-level Material 3 feeds and articles hub displaying unread counts, offline article search, `All` / `Unread` / `Saved` filter chips, per-feed chips, last-synced timestamps, feed subscription/OPML management dialogs, and transitions to `RssArticleReaderScreen` (`[RssFeedsScreen.kt:RssFeedsScreen]`).
- `RssArticleReaderScreen`: Distraction-free Material 3 article reader rendering cached offline body/summary paragraphs with automatic RTL/LTR layout detection (`isRtlText`), adjustable text size (`13sp`–`30sp`), read/unread and bookmark toggles, and clipboard link sharing (`[RssArticleReaderScreen.kt:RssArticleReaderScreen]`).
- `RssViewModel` & `rememberRssViewModel`: State holder observing `.kreader/` RSS feeds and articles reactively, coordinating bounded concurrent feed syncs (`Semaphore(3)`), offline/timeout error reporting, OPML import/export, and read/saved mutations (`[RssViewModel.kt:RssViewModel]`).
- `RssFeedParser`: Pure Kotlin XML tree parser supporting RSS 2.0, RDF/RSS 1.0, and Atom 1.0 feeds, CDATA blocks, XML/HTML entity decoding, RFC-822/ISO-8601 date parsing, HTML-to-readable-paragraph conversion, and deterministic feed/article IDs (`[RssFeedParser.kt:RssFeedParser]`).
- `OpmlParser`: Pure Kotlin OPML 1.0/2.0 parser and OPML 2.0 XML exporter (`[OpmlParser.kt:OpmlParser]`).
- `fetchRssUrl`: Multiplatform HTTP/HTTPS fetcher (`HttpURLConnection` on Android/Desktop with redirect handling, gzip decompression, charset decoding, and 15s timeouts; graceful unsupported error on Native) (`[RssHttpClient.kt:fetchRssUrl]`).

## Invariants
- `[RssFeedParser.kt:parseFeed]`: Generates deterministic feed IDs (`feedIdForUrl`) and article IDs (`<feedId>_<hash>`) so refreshing feeds merges new articles while preserving existing `isRead` and `isSaved` states in `BookRepository`.
- `[RssViewModel.kt:refreshAllFeeds]`: Executes network fetches on `Dispatchers.Default` / `Dispatchers.IO` bounded by `Semaphore(3)` without blocking the UI thread; offline or timeout failures record per-feed `lastError` and emit user-visible status messages while keeping all cached articles readable 100% offline.
- `[RssArticleReaderScreen.kt:RssArticleReaderScreen]`: Evaluates `isRtlText` across title and article body to configure `LayoutDirection.Rtl` / `TextDirection.ContentOrRtl` for Arabic/Persian/Urdu/Hebrew articles and `LayoutDirection.Ltr` / `TextDirection.ContentOrLtr` for English articles.

## Side Effects
- `[RssHttpClient.android.kt]`, `[RssHttpClient.desktop.kt]`: Issues outbound HTTP/HTTPS `GET` requests during user-initiated feed subscription, OPML import refresh, or manual feed sync.
- `[RssViewModel.kt]`: Persists updated feed metadata and cached articles to `.kreader/rss_feeds.json` and `.kreader/rss_articles.json` via `BookRepository`.

## Verification
- Run: `./gradlew :feature:rss:assemble`
