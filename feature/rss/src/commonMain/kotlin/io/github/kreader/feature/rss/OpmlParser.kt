package io.github.kreader.feature.rss

import io.github.kreader.core.model.RssFeed

data class OpmlFeedEntry(
    val url: String,
    val title: String,
    val siteUrl: String = ""
)

object OpmlParser {

    fun parseOpml(xml: String): List<OpmlFeedEntry> {
        val root = RssFeedParser.parseXmlTree(xml) ?: return emptyList()
        val entries = mutableListOf<OpmlFeedEntry>()

        fun collectOutlines(node: XmlNode) {
            if (node.localName == "outline") {
                val xmlUrl = node.attributes["xmlurl"]?.trim()
                if (!xmlUrl.isNullOrBlank()) {
                    val title = node.attributes["title"]?.trim()
                        ?.ifBlank { null }
                        ?: node.attributes["text"]?.trim()?.ifBlank { null }
                        ?: xmlUrl
                    val htmlUrl = node.attributes["htmlurl"]?.trim().orEmpty()
                    entries.add(OpmlFeedEntry(url = xmlUrl, title = title, siteUrl = htmlUrl))
                }
            }
            for (child in node.children) {
                collectOutlines(child)
            }
        }

        collectOutlines(root)
        return entries.distinctBy { it.url.lowercase() }
    }

    fun exportOpml(feeds: List<RssFeed>): String {
        val sb = StringBuilder()
        sb.appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        sb.appendLine("""<opml version="2.0">""")
        sb.appendLine("""  <head>""")
        sb.appendLine("""    <title>KReader RSS Subscriptions</title>""")
        sb.appendLine("""  </head>""")
        sb.appendLine("""  <body>""")
        for (feed in feeds) {
            val titleEsc = escapeXml(feed.title)
            val urlEsc = escapeXml(feed.url)
            val siteEsc = escapeXml(feed.siteUrl)
            sb.appendLine(
                """    <outline type="rss" text="$titleEsc" title="$titleEsc" xmlUrl="$urlEsc" htmlUrl="$siteEsc" />"""
            )
        }
        sb.appendLine("""  </body>""")
        sb.appendLine("""</opml>""")
        return sb.toString()
    }

    private fun escapeXml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
