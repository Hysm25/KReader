package io.github.kreader.engine.cbz

import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared bounded LRU bitmap cache across one or more [CbzPageLoader] instances so multi-chapter
 * reading sessions keep total decoded bitmap memory strictly capped (`1/8` JVM heap, 24–96 MB).
 */
class CbzBitmapCache(
    maxCacheKb: Int = (Runtime.getRuntime().maxMemory() / 1024L / 8L)
        .toInt()
        .coerceIn(24 * 1024, 96 * 1024)
) {
    private val cache = object : LruCache<String, CbzDecodedPage>(maxCacheKb) {
        override fun sizeOf(key: String, value: CbzDecodedPage): Int {
            return (value.approximateByteCount / 1024).coerceAtLeast(1)
        }
    }

    fun get(key: String): CbzDecodedPage? {
        val cached = cache.get(key)
        if (cached != null && cached.slices.none { it.isRecycled }) {
            return cached
        }
        return null
    }

    fun put(key: String, page: CbzDecodedPage) {
        cache.put(key, page)
    }

    fun evictNamespace(namespace: String) {
        val prefix = "$namespace#"
        val keys = cache.snapshot().keys.filter { it.startsWith(prefix) }
        for (key in keys) {
            cache.remove(key)
        }
    }

    fun evictAll() {
        cache.evictAll()
    }
}

/**
 * Bounded LRU memory cache + adjacent page preloader (`current + 1`, `current + 2`, `current - 1`)
 * and cross-chapter target preloader backed by an open [AndroidCbzArchive].
 */
class CbzPageLoader(
    private val archive: AndroidCbzArchive,
    private val cacheNamespace: String = "default",
    private val bitmapCache: CbzBitmapCache = CbzBitmapCache()
) : Closeable {

    val pageCount: Int get() = archive.pageCount

    private val inFlightLoads = ConcurrentHashMap<String, Deferred<CbzDecodedPage?>>()
    private val preloadSemaphore = Semaphore(2)
    private var preloadJob: Job? = null

    fun getCached(pageIndex: Int, isWebtoon: Boolean, reqWidth: Int, reqHeight: Int): CbzDecodedPage? {
        val key = cacheKey(pageIndex, isWebtoon, reqWidth, reqHeight)
        return bitmapCache.get(key)
    }

    suspend fun loadPage(
        pageIndex: Int,
        isWebtoon: Boolean,
        reqWidth: Int,
        reqHeight: Int
    ): CbzDecodedPage? {
        if (pageIndex !in 0 until archive.pageCount) return null
        val key = cacheKey(pageIndex, isWebtoon, reqWidth, reqHeight)

        bitmapCache.get(key)?.let { return it }

        return coroutineScope {
            val existing = inFlightLoads[key]
            if (existing != null && existing.isActive) {
                return@coroutineScope existing.await()
            }

            val deferred = async(Dispatchers.IO) {
                try {
                    val decoded = archive.decodePage(
                        pageIndex = pageIndex,
                        reqWidth = reqWidth,
                        reqHeight = reqHeight,
                        isWebtoon = isWebtoon
                    )
                    if (decoded != null) {
                        bitmapCache.put(key, decoded)
                    }
                    decoded
                } finally {
                    inFlightLoads.remove(key)
                }
            }
            inFlightLoads[key] = deferred
            deferred.await()
        }
    }

    fun preloadAround(
        currentPage: Int,
        isWebtoon: Boolean,
        reqWidth: Int,
        reqHeight: Int,
        scope: CoroutineScope
    ) {
        val total = archive.pageCount
        if (total <= 1) return

        val targets = listOf(currentPage + 1, currentPage + 2, currentPage - 1)
            .filter { it in 0 until total }
            .distinct()

        preloadPages(targets, isWebtoon, reqWidth, reqHeight, scope)
    }

    fun preloadPages(
        targets: List<Int>,
        isWebtoon: Boolean,
        reqWidth: Int,
        reqHeight: Int,
        scope: CoroutineScope
    ) {
        val total = archive.pageCount
        if (total <= 0) return

        val validTargets = targets.filter { it in 0 until total }.distinct()
        if (validTargets.isEmpty()) return

        preloadJob?.cancel()
        preloadJob = scope.launch(Dispatchers.IO) {
            for (target in validTargets) {
                if (getCached(target, isWebtoon, reqWidth, reqHeight) != null) continue
                preloadSemaphore.withPermit {
                    runCatching {
                        loadPage(target, isWebtoon, reqWidth, reqHeight)
                    }
                }
            }
        }
    }

    override fun close() {
        preloadJob?.cancel()
        inFlightLoads.values.forEach { it.cancel() }
        inFlightLoads.clear()
        bitmapCache.evictNamespace(cacheNamespace)
        archive.close()
    }

    private fun cacheKey(pageIndex: Int, isWebtoon: Boolean, reqWidth: Int, reqHeight: Int): String {
        val wBucket = ((reqWidth.coerceIn(720, 2160) + 127) / 128) * 128
        val hBucket = if (isWebtoon) 0 else ((reqHeight.coerceIn(1080, 3840) + 127) / 128) * 128
        return "$cacheNamespace#$pageIndex#$isWebtoon#$wBucket#$hBucket"
    }
}
