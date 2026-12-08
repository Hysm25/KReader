# Core Database

## Overview
Provides the local-first storage engine and repository layer for KReader. Implements the Obsidian-style folder vault philosophy, persisting reading progression, bookmarks, highlights, typography preferences, and custom themes inside human-readable JSON files within the `.kreader/` vault directory.

## Interface
- `BookRepository`: Core repository interface exposing reactive flows and asynchronous mutations for books, reading progression (`updateProgress`, `flushPendingWorkspace`), annotations, preferences (including atomic `updateReaderPreferences`), RSS feeds/articles (`observeRssFeeds`, `observeRssArticles`, `mergeRssArticles`), and markdown exports (`[BookRepository.kt:BookRepository]`).
- `JsonVaultBookRepository`: Concrete repository implementation coordinating `VaultStorage` and JSON serialization (`[BookRepository.kt:JsonVaultBookRepository]`).
- `VaultStorage`: Platform-specific file system and Storage Access Framework (SAF) abstraction (`[VaultStorage.kt:VaultStorage]`).
- `VaultWorkspace`: Data contract for `.kreader/workspace.json` storing per-book reading progression records (`[VaultModels.kt:VaultWorkspace]`).
- `VaultAnnotations`: Data contract for `.kreader/annotations.json` storing bookmarks and highlights (`[VaultModels.kt:VaultAnnotations]`).
- `VaultThemes`: Data contract for `.kreader/themes.json` storing custom color themes (`[VaultModels.kt:VaultThemes]`).
- `VaultRssFeeds`, `VaultRssArticles`: Data contracts for `.kreader/rss_feeds.json` and `.kreader/rss_articles.json` persisting offline RSS subscriptions, cached article bodies, and read/saved states (`[VaultModels.kt:VaultRssFeeds]`).
- `convertHtmlToMarkdown`: Utility extracting structured Markdown from EPUB chapter HTML/XHTML documents (`[EpubToMarkdown.kt:convertHtmlToMarkdown]`).

## Invariants
- `[VaultStorage.android.kt:writeConfig]`: Concurrent writes to vault configuration files (`workspace.json`, `appearance.json`, `annotations.json`, `themes.json`, `rss_feeds.json`, `rss_articles.json`) are guarded by per-filename `Mutex` locks in a `ConcurrentHashMap`. Config file Uris are cached in `configFileUriCache` to avoid expensive SAF directory traversal queries on every write, and internal `.kreader/` mutations suppress self-triggered `ContentObserver` vault rescans.
- `[BookRepository.kt:JsonVaultBookRepository]`: In-memory state mutations for `_books`, `_workspace`, `_annotations`, `_preferences`, `_rssFeeds`, and `_rssArticles` are serialized via atomic `StateFlow.update` and `workspaceMutex`, `annotationsMutex`, `prefsMutex`, and `rssMutex`; `mergeRssArticles` preserves existing `isRead`/`isSaved` flags and bounds unsaved cached articles to 500 items while retaining all saved articles; direct `workspace.json` mutations (`updateBookPreferencesOverride`, `resetPreferences`, `deleteBook`) cancel any pending debounced `saveWorkspaceJob` so stale progress snapshots never overwrite overrides or deletions, and `flushPendingWorkspace()` flushes dirty progress on reader exit. `BookProgressRecord` caches CBZ `pageCount` and `isManga` hints for instant cold-start series timeline construction.
- `[VaultStorage.android.kt:scanDocumentTree]`: Recursively scans the active SAF tree for `.epub` and `.cbz` files (excluding `.kreader/`) plus optional `cover.*` artwork inside CBZ series folders, batch-indexes `.kreader/covers/` in `vaultCoverDocCache` to eliminate O(N) SAF queries during cover restoration, and normalizes cover cache keys via `coverCacheBaseName`.
- `[BookRepository.kt:updateCbzPreferencesOverride]`: Persists CBZ settings (`cbzReadingMode`, `cbzImageFit`) at the series level (`"series:<folderPath>"`) when reading a series chapter and clears conflicting chapter-level CBZ overrides so mode changes apply uniformly across the series.
- `[VaultModels.kt:VaultWorkspace]`: Books, CBZ chapters, and CBZ series overrides are keyed in `VaultWorkspace` by portable relative paths (`series:<folderPath>` for series), ensuring full vault portability across devices.
- `[BookRepository.kt:exportBookToMarkdown]`: Book titles are sanitized against regex `[^a-zA-Z0-9_ \u0600-\u06FF-]` before creating markdown export files in the vault.

## Side Effects
- `[VaultStorage.android.kt:writeConfig]`: Writes UTF-8 JSON payloads directly to Android `ContentResolver` streams using `"wt"` truncate mode.
- `[VaultStorage.android.kt:registerVaultContentObserver]`: Registers and unregisters Android system `ContentObserver` listening for external changes to the document tree URI.
- `[VaultStorage.desktop.kt:setActiveVault]`: Persists the active vault path to Java `Preferences.userRoot().node("io.github.kreader.vault")`.
- `[VaultStorage.kt:saveCover, saveFont]`: Creates subdirectories `.kreader/covers` and `.kreader/fonts` and writes binary files to local storage.

## Verification
- Run: `./gradlew :core:database:assemble`
