package io.github.kreader.feature.rss

import io.github.kreader.core.model.RssFeed
import io.github.kreader.core.model.isRtlText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RssFeedParserTest {

    @Test
    fun parsesRss2AndCdataArabicContent() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/" xmlns:dc="http://purl.org/dc/elements/1.1/">
              <channel>
                <title>مدونة التقنية</title>
                <link>https://example.com</link>
                <description>أخبار ومقالات</description>
                <item>
                  <title><![CDATA[مقالة عن القراءة الرقمية &amp; الكتب]]></title>
                  <link>https://example.com/post-1</link>
                  <guid>post-1</guid>
                  <dc:creator>أحمد</dc:creator>
                  <pubDate>Sat, 05 Dec 2026 08:29:32 +0000</pubDate>
                  <description><![CDATA[<p>ملخص قصير للمقالة.</p>]]></description>
                  <content:encoded><![CDATA[<p>الفقرة الأولى من المقالة.</p><p>الفقرة الثانية.</p>]]></content:encoded>
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val parsed = RssFeedParser.parseFeed(xml, "https://example.com/rss.xml", nowMs = 1_000_000L)
        assertEquals("مدونة التقنية", parsed.feed.title)
        assertEquals(1, parsed.articles.size)
        val article = parsed.articles.first()
        assertTrue(article.title.contains("مقالة عن القراءة الرقمية & الكتب"))
        assertTrue(isRtlText(article.title))
        assertEquals("أحمد", article.author)
        assertTrue(article.content.contains("الفقرة الأولى"))
        assertTrue(article.content.contains("الفقرة الثانية"))
    }

    @Test
    fun parsesAtomFeedAndOpmlRoundTrip() {
        val atom = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Engineering Notes</title>
              <link href="https://eng.example.com/" rel="alternate" />
              <entry>
                <id>urn:uuid:1234</id>
                <title>Offline-First Design</title>
                <link href="https://eng.example.com/offline" rel="alternate" />
                <updated>2026-12-05T10:00:00Z</updated>
                <author><name>Jane Doe</name></author>
                <summary>Short summary</summary>
                <content type="html">&lt;p&gt;Full body paragraph.&lt;/p&gt;</content>
              </entry>
            </feed>
        """.trimIndent()

        val parsed = RssFeedParser.parseFeed(atom, "https://eng.example.com/atom.xml", nowMs = 2_000_000L)
        assertEquals("Engineering Notes", parsed.feed.title)
        assertEquals(1, parsed.articles.size)
        assertEquals("Jane Doe", parsed.articles.first().author)
        assertEquals("Full body paragraph.", parsed.articles.first().content)

        val opml = OpmlParser.exportOpml(listOf(RssFeed(id = "f1", url = "https://eng.example.com/atom.xml", title = "Engineering Notes")))
        val imported = OpmlParser.parseOpml(opml)
        assertEquals(1, imported.size)
        assertEquals("https://eng.example.com/atom.xml", imported.first().url)
        assertEquals("Engineering Notes", imported.first().title)
    }
}
