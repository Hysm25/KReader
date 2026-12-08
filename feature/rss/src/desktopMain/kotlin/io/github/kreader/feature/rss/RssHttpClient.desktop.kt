package io.github.kreader.feature.rss

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.util.zip.GZIPInputStream

actual suspend fun fetchRssUrl(url: String, timeoutMs: Int): RssFetchResult =
    withContext(Dispatchers.IO) {
        executeRssHttpGet(url, timeoutMs)
    }

private fun executeRssHttpGet(url: String, timeoutMs: Int): RssFetchResult {
    val normalizedUrl = url.trim().let { raw ->
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            raw
        } else {
            "https://$raw"
        }
    }

    return try {
        var currentUrl = normalizedUrl
        var redirects = 0

        while (true) {
            val parsed = URL(currentUrl)
            val connection = (parsed.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", "KReader/2.5 (Offline-First RSS Reader)")
                setRequestProperty("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml;q=0.9, */*;q=0.8")
                setRequestProperty("Accept-Encoding", "gzip")
            }

            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank() || redirects >= 5) {
                    return RssFetchResult.Error("Too many redirects (HTTP $code)")
                }
                currentUrl = URL(parsed, location).toString()
                redirects++
                continue
            }

            if (code !in 200..299) {
                connection.disconnect()
                return RssFetchResult.Error("Server returned HTTP $code")
            }

            val contentType = connection.contentType.orEmpty()
            val charsetName = Regex("""charset=([^\s;]+)""", RegexOption.IGNORE_CASE)
                .find(contentType)
                ?.groupValues
                ?.getOrNull(1)
                ?.trim('"', '\'')
            val charset = runCatching {
                if (!charsetName.isNullOrBlank()) Charset.forName(charsetName) else Charsets.UTF_8
            }.getOrDefault(Charsets.UTF_8)

            val rawStream = connection.inputStream
            val stream = if (connection.contentEncoding.equals("gzip", ignoreCase = true)) {
                GZIPInputStream(rawStream)
            } else {
                rawStream
            }

            val body = stream.bufferedReader(charset).use { it.readText() }
            connection.disconnect()
            return RssFetchResult.Success(body = body, finalUrl = currentUrl)
        }
        @Suppress("UNREACHABLE_CODE")
        RssFetchResult.Error("Unexpected end of HTTP loop")
    } catch (_: UnknownHostException) {
        RssFetchResult.Error("Offline or host unreachable", isOfflineOrTimeout = true)
    } catch (_: SocketTimeoutException) {
        RssFetchResult.Error("Connection timed out", isOfflineOrTimeout = true)
    } catch (_: ConnectException) {
        RssFetchResult.Error("Unable to connect (offline or refused)", isOfflineOrTimeout = true)
    } catch (e: IOException) {
        RssFetchResult.Error(e.message ?: "Network error", isOfflineOrTimeout = true)
    } catch (e: Exception) {
        RssFetchResult.Error(e.message ?: "Invalid feed URL")
    }
}
