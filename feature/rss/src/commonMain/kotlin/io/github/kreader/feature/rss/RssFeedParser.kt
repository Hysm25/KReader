package io.github.kreader.feature.rss

import io.github.kreader.core.model.RssArticle
import io.github.kreader.core.model.RssFeed
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.Month
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant

data class ParsedRssFeed(
    val feed: RssFeed,
    val articles: List<RssArticle>
)

internal data class XmlNode(
    val name: String,
    val attributes: Map<String, String> = emptyMap(),
    val text: String = "",
    val children: List<XmlNode> = emptyList()
) {
    val localName: String
        get() = name.substringAfter(':').lowercase()

    fun firstChild(vararg localNames: String): XmlNode? {
        val targets = localNames.map { it.lowercase() }.toSet()
        return children.firstOrNull { it.localName in targets }
    }

    fun childrenByName(vararg localNames: String): List<XmlNode> {
        val targets = localNames.map { it.lowercase() }.toSet()
        return children.filter { it.localName in targets }
    }
}

object RssFeedParser {

    fun feedIdForUrl(url: String): String {
        val normalized = url.trim().lowercase().trimEnd('/')
        return "rss_${stableHash(normalized)}"
    }

    fun parseFeed(xml: String, feedUrl: String, nowMs: Long): ParsedRssFeed {
        val root = parseXmlTree(xml)
            ?: throw IllegalArgumentException("Unable to parse feed XML")

        val feedId = feedIdForUrl(feedUrl)
        val rootLocal = root.localName

        return when {
            rootLocal == "feed" -> parseAtomFeed(root, feedId, feedUrl, nowMs)
            rootLocal == "rss" -> {
                val channel = root.firstChild("channel")
                    ?: throw IllegalArgumentException("RSS feed missing <channel>")
                parseRssChannel(channel, emptyList(), feedId, feedUrl, nowMs)
            }
            rootLocal == "rdf" -> {
                val channel = root.firstChild("channel")
                val topLevelItems = root.childrenByName("item")
                if (channel != null) {
                    parseRssChannel(channel, topLevelItems, feedId, feedUrl, nowMs)
                } else {
                    throw IllegalArgumentException("RDF feed missing <channel>")
                }
            }
            else -> {
                // Fallback: try finding channel or feed inside wrapper
                val channel = root.firstChild("channel")
                if (channel != null) {
                    parseRssChannel(channel, emptyList(), feedId, feedUrl, nowMs)
                } else {
                    throw IllegalArgumentException("Unsupported feed format: <${root.name}>")
                }
            }
        }
    }

    private fun parseRssChannel(
        channel: XmlNode,
        extraItems: List<XmlNode>,
        feedId: String,
        feedUrl: String,
        nowMs: Long
    ): ParsedRssFeed {
        val title = decodeXmlEntities(channel.firstChild("title")?.text?.trim().orEmpty())
            .ifBlank { feedUrl }
        val description = htmlToReadableText(channel.firstChild("description", "subtitle")?.text.orEmpty())
        val siteUrl = channel.firstChild("link")?.text?.trim().orEmpty()

        val feed = RssFeed(
            id = feedId,
            url = feedUrl,
            title = title,
            description = description,
            siteUrl = siteUrl,
            addedTimestamp = nowMs,
            lastSyncedTimestamp = nowMs,
            lastError = null
        )

        val itemNodes = channel.childrenByName("item").ifEmpty { extraItems }
        val articles = itemNodes.mapNotNull { item ->
            val rawTitle = decodeXmlEntities(item.firstChild("title")?.text?.trim().orEmpty())
            val link = item.firstChild("link")?.text?.trim().orEmpty()
            val guid = item.firstChild("guid")?.text?.trim().orEmpty()
            val rawDesc = item.firstChild("description")?.text.orEmpty()
            val rawEncoded = item.children.firstOrNull {
                it.name.equals("content:encoded", ignoreCase = true) || it.localName == "encoded"
            }?.text.orEmpty()

            val summaryText = htmlToReadableText(rawDesc)
            val contentText = htmlToReadableText(rawEncoded.ifBlank { rawDesc })
            val finalTitle = rawTitle.ifBlank {
                summaryText.lineSequence().firstOrNull { it.isNotBlank() }?.take(80) ?: "(Untitled)"
            }
            if (finalTitle.isBlank() && contentText.isBlank() && link.isBlank()) return@mapNotNull null

            val author = decodeXmlEntities(
                item.children.firstOrNull {
                    it.name.equals("dc:creator", ignoreCase = true) || it.localName == "creator"
                }?.text?.trim()
                    ?: item.firstChild("author")?.text?.trim().orEmpty()
            )

            val dateStr = item.firstChild("pubDate", "date")?.text?.trim()
                ?: item.children.firstOrNull { it.localName == "date" }?.text?.trim()
            val publishedMs = parseDateToEpochMs(dateStr) ?: nowMs

            val imageUrl = extractImageUrl(item, rawEncoded.ifBlank { rawDesc })
            val uniqueKey = guid.ifBlank { link }.ifBlank { "$finalTitle|$publishedMs" }
            val articleId = "${feedId}_${stableHash(uniqueKey)}"

            RssArticle(
                id = articleId,
                feedId = feedId,
                feedTitle = title,
                title = finalTitle,
                url = link,
                author = author,
                summary = summaryText.take(400),
                content = contentText.ifBlank { summaryText },
                publishedTimestamp = publishedMs,
                fetchedTimestamp = nowMs,
                imageUrl = imageUrl
            )
        }

        return ParsedRssFeed(feed = feed, articles = articles)
    }

    private fun parseAtomFeed(
        feedNode: XmlNode,
        feedId: String,
        feedUrl: String,
        nowMs: Long
    ): ParsedRssFeed {
        val title = decodeXmlEntities(feedNode.firstChild("title")?.text?.trim().orEmpty())
            .ifBlank { feedUrl }
        val description = htmlToReadableText(feedNode.firstChild("subtitle", "tagline")?.text.orEmpty())
        val siteUrl = feedNode.childrenByName("link")
            .firstOrNull { it.attributes["rel"].isNullOrBlank() || it.attributes["rel"] == "alternate" }
            ?.attributes?.get("href")
            ?.trim()
            .orEmpty()

        val feed = RssFeed(
            id = feedId,
            url = feedUrl,
            title = title,
            description = description,
            siteUrl = siteUrl,
            addedTimestamp = nowMs,
            lastSyncedTimestamp = nowMs,
            lastError = null
        )

        val entries = feedNode.childrenByName("entry")
        val articles = entries.mapNotNull { entry ->
            val rawTitle = decodeXmlEntities(entry.firstChild("title")?.text?.trim().orEmpty())
            val link = entry.childrenByName("link")
                .firstOrNull { it.attributes["rel"].isNullOrBlank() || it.attributes["rel"] == "alternate" }
                ?.attributes?.get("href")
                ?.trim()
                ?: entry.firstChild("link")?.text?.trim().orEmpty()
            val entryId = entry.firstChild("id")?.text?.trim().orEmpty()
            val rawSummary = entry.firstChild("summary")?.text.orEmpty()
            val rawContent = entry.firstChild("content")?.text.orEmpty()

            val summaryText = htmlToReadableText(rawSummary.ifBlank { rawContent })
            val contentText = htmlToReadableText(rawContent.ifBlank { rawSummary })
            val finalTitle = rawTitle.ifBlank { "(Untitled)" }
            if (finalTitle.isBlank() && contentText.isBlank() && link.isBlank()) return@mapNotNull null

            val authorNode = entry.firstChild("author")
            val author = decodeXmlEntities(
                authorNode?.firstChild("name")?.text?.trim()
                    ?: authorNode?.text?.trim().orEmpty()
            )

            val dateStr = entry.firstChild("published", "updated")?.text?.trim()
            val publishedMs = parseDateToEpochMs(dateStr) ?: nowMs
            val imageUrl = extractImageUrl(entry, rawContent.ifBlank { rawSummary })

            val uniqueKey = entryId.ifBlank { link }.ifBlank { "$finalTitle|$publishedMs" }
            val articleId = "${feedId}_${stableHash(uniqueKey)}"

            RssArticle(
                id = articleId,
                feedId = feedId,
                feedTitle = title,
                title = finalTitle,
                url = link,
                author = author,
                summary = summaryText.take(400),
                content = contentText.ifBlank { summaryText },
                publishedTimestamp = publishedMs,
                fetchedTimestamp = nowMs,
                imageUrl = imageUrl
            )
        }

        return ParsedRssFeed(feed = feed, articles = articles)
    }

    private fun extractImageUrl(node: XmlNode, rawHtml: String): String? {
        val mediaThumb = node.children.firstOrNull {
            it.localName == "thumbnail" ||
                (it.localName == "content" && it.attributes["medium"] == "image")
        }?.attributes?.get("url")
        if (!mediaThumb.isNullOrBlank()) return mediaThumb.trim()

        val enclosure = node.childrenByName("enclosure").firstOrNull {
            it.attributes["type"]?.startsWith("image/", ignoreCase = true) == true
        }?.attributes?.get("url")
        if (!enclosure.isNullOrBlank()) return enclosure.trim()

        val imgMatch = Regex("""<img[^>]+src\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(rawHtml)
        return imgMatch?.groupValues?.getOrNull(1)?.trim()
    }

    internal fun htmlToReadableText(html: String): String {
        if (html.isBlank()) return ""
        var text = decodeXmlEntities(html)
        // Strip script and style blocks
        text = text.replace(Regex("""<script[^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE), "")
        text = text.replace(Regex("""<style[^>]*>[\s\S]*?</style>""", RegexOption.IGNORE_CASE), "")
        // Convert block/break tags to newlines
        text = text.replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
        text = text.replace(Regex("""</?(p|div|h[1-6]|blockquote|pre|tr|section|article)[^>]*>""", RegexOption.IGNORE_CASE), "\n\n")
        text = text.replace(Regex("""<li[^>]*>""", RegexOption.IGNORE_CASE), "\n• ")
        text = text.replace(Regex("""</li>""", RegexOption.IGNORE_CASE), "")
        // Strip remaining tags
        text = text.replace(Regex("""<[^>]+>"""), "")
        text = decodeXmlEntities(text)
        // Normalize whitespace within lines while preserving paragraph breaks
        val lines = text.lines().map { line ->
            line.replace(Regex("""[ \t\u00A0]+"""), " ").trim()
        }
        val sb = StringBuilder()
        var blankRun = 0
        for (line in lines) {
            if (line.isEmpty()) {
                blankRun++
                if (blankRun == 1 && sb.isNotEmpty()) {
                    sb.append("\n\n")
                }
            } else {
                if (blankRun == 0 && sb.isNotEmpty()) {
                    sb.append('\n')
                }
                blankRun = 0
                sb.append(line)
            }
        }
        return sb.toString().trim()
    }

    internal fun decodeXmlEntities(input: String): String {
        if (!input.contains('&')) return input
        var out = input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&rsquo;", "’")
            .replace("&lsquo;", "‘")
            .replace("&rdquo;", "”")
            .replace("&ldquo;", "“")
            .replace("&hellip;", "…")
        out = Regex("""&#(\d+);""").replace(out) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null && code in 1..0x10FFFF) code.toChar().toString() else m.value
        }
        out = Regex("""&#x([0-9a-fA-F]+);""").replace(out) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null && code in 1..0x10FFFF) code.toChar().toString() else m.value
        }
        return out
    }

    internal fun parseDateToEpochMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        // 1. Try ISO-8601 directly
        runCatching { return Instant.parse(trimmed).toEpochMilliseconds() }
        // 2. Try ISO-8601 without zone (assume UTC)
        runCatching {
            val ldt = LocalDateTime.parse(trimmed.take(19))
            return ldt.toInstant(TimeZone.UTC).toEpochMilliseconds()
        }
        // 3. Try RFC 822 / RFC 2822 e.g. "Sat, 05 Dec 2026 08:29:32 +0000"
        val rfcMatch = Regex(
            """(?:\w{3},\s*)?(\d{1,2})\s+([A-Za-z]{3})\s+(\d{4})\s+(\d{2}):(\d{2})(?::(\d{2}))?(?:\s+([+-]\d{4}|GMT|UTC|Z))?"""
        ).find(trimmed) ?: return null

        val day = rfcMatch.groupValues[1].toIntOrNull() ?: return null
        val monthStr = rfcMatch.groupValues[2].lowercase()
        val month = when (monthStr) {
            "jan" -> Month.JANUARY
            "feb" -> Month.FEBRUARY
            "mar" -> Month.MARCH
            "apr" -> Month.APRIL
            "may" -> Month.MAY
            "jun" -> Month.JUNE
            "jul" -> Month.JULY
            "aug" -> Month.AUGUST
            "sep" -> Month.SEPTEMBER
            "oct" -> Month.OCTOBER
            "nov" -> Month.NOVEMBER
            "dec" -> Month.DECEMBER
            else -> return null
        }
        val year = rfcMatch.groupValues[3].toIntOrNull() ?: return null
        val hour = rfcMatch.groupValues[4].toIntOrNull() ?: 0
        val minute = rfcMatch.groupValues[5].toIntOrNull() ?: 0
        val second = rfcMatch.groupValues[6].toIntOrNull() ?: 0

        return runCatching {
            val baseMs = LocalDateTime(year, month, day, hour, minute, second)
                .toInstant(TimeZone.UTC)
                .toEpochMilliseconds()
            val tz = rfcMatch.groupValues[7]
            if (tz.length == 5 && (tz[0] == '+' || tz[0] == '-')) {
                val sign = if (tz[0] == '+') 1L else -1L
                val offH = tz.substring(1, 3).toLongOrNull() ?: 0L
                val offM = tz.substring(3, 5).toLongOrNull() ?: 0L
                val offsetMs = sign * (offH * 3600_000L + offM * 60_000L)
                baseMs - offsetMs
            } else {
                baseMs
            }
        }.getOrNull()
    }

    internal fun parseXmlTree(xml: String): XmlNode? {
        val len = xml.length
        var pos = 0

        class MutableNode(
            val name: String,
            val attributes: Map<String, String>,
            val children: MutableList<XmlNode> = mutableListOf(),
            val textBuilder: StringBuilder = StringBuilder()
        ) {
            fun toImmutable(): XmlNode = XmlNode(
                name = name,
                attributes = attributes,
                text = textBuilder.toString(),
                children = children
            )
        }

        val stack = ArrayDeque<MutableNode>()
        var root: XmlNode? = null

        while (pos < len) {
            val lt = xml.indexOf('<', pos)
            if (lt < 0) {
                if (stack.isNotEmpty()) {
                    stack.last().textBuilder.append(xml.substring(pos))
                }
                break
            }
            if (lt > pos && stack.isNotEmpty()) {
                stack.last().textBuilder.append(xml.substring(pos, lt))
            }

            if (xml.startsWith("<![CDATA[", lt)) {
                val endCdata = xml.indexOf("]]>", lt + 9)
                val close = if (endCdata >= 0) endCdata else len
                if (stack.isNotEmpty()) {
                    stack.last().textBuilder.append(xml.substring(lt + 9, close))
                }
                pos = if (endCdata >= 0) endCdata + 3 else len
                continue
            }

            if (xml.startsWith("<!--", lt)) {
                val endComment = xml.indexOf("-->", lt + 4)
                pos = if (endComment >= 0) endComment + 3 else len
                continue
            }

            if (xml.startsWith("<?", lt) || xml.startsWith("<!", lt)) {
                val endDecl = xml.indexOf('>', lt + 2)
                pos = if (endDecl >= 0) endDecl + 1 else len
                continue
            }

            // Find closing '>' outside quotes
            var gt = lt + 1
            var quoteChar: Char? = null
            while (gt < len) {
                val ch = xml[gt]
                if (quoteChar != null) {
                    if (ch == quoteChar) quoteChar = null
                } else {
                    if (ch == '"' || ch == '\'') {
                        quoteChar = ch
                    } else if (ch == '>') {
                        break
                    }
                }
                gt++
            }
            if (gt >= len) break

            val tagBody = xml.substring(lt + 1, gt).trim()
            pos = gt + 1
            if (tagBody.isEmpty()) continue

            if (tagBody.startsWith('/')) {
                val closeName = tagBody.substring(1).trim()
                while (stack.isNotEmpty()) {
                    val popped = stack.removeLast()
                    val immutable = popped.toImmutable()
                    if (stack.isEmpty()) {
                        root = immutable
                    } else {
                        stack.last().children.add(immutable)
                    }
                    if (popped.name.equals(closeName, ignoreCase = true)) {
                        break
                    }
                }
            } else {
                val selfClosing = tagBody.endsWith('/')
                val cleanBody = if (selfClosing) tagBody.dropLast(1).trim() else tagBody
                val firstSpace = cleanBody.indexOfFirst { it.isWhitespace() }
                val tagName = if (firstSpace < 0) cleanBody else cleanBody.substring(0, firstSpace)
                val attrString = if (firstSpace < 0) "" else cleanBody.substring(firstSpace + 1)
                val attrs = parseAttributes(attrString)
                val node = MutableNode(name = tagName, attributes = attrs)
                if (selfClosing) {
                    val immutable = node.toImmutable()
                    if (stack.isEmpty()) {
                        root = immutable
                    } else {
                        stack.last().children.add(immutable)
                    }
                } else {
                    stack.addLast(node)
                }
            }
        }

        while (stack.isNotEmpty()) {
            val popped = stack.removeLast()
            val immutable = popped.toImmutable()
            if (stack.isEmpty()) {
                root = immutable
            } else {
                stack.last().children.add(immutable)
            }
        }

        return root
    }

    private fun parseAttributes(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val attrs = mutableMapOf<String, String>()
        val regex = Regex("""([A-Za-z_][\w:.-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
        for (match in regex.findAll(raw)) {
            val key = match.groupValues[1].lowercase()
            val value = decodeXmlEntities(match.groupValues[2].ifEmpty { match.groupValues[3] })
            attrs[key] = value
        }
        return attrs
    }

    private fun stableHash(value: String): String {
        var h1 = 0x811c9dc5u
        var h2 = 0x9e3779b9u
        for (ch in value) {
            val c = ch.code.toUInt()
            h1 = (h1 xor c) * 0x01000193u
            h2 = ((h2 shl 5) or (h2 shr 27)) xor (c * 0x85ebca6bu)
        }
        return "${h1.toString(16)}_${h2.toString(16)}"
    }
}
