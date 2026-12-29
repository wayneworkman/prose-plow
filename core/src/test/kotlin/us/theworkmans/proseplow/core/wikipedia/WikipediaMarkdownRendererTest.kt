package us.theworkmans.proseplow.core.wikipedia

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import us.theworkmans.proseplow.core.tools.ToolCall

class WikipediaMarkdownRendererTest {

    @Test
    fun `renders headings, emphasis, dropped citations with spacing, explanatory notes and excludes apparatus`() {
        val html = """
            <div class="mw-parser-output">
              <div class="shortdescription">Short desc</div>
              <div class="hatnote">Main article: Foo</div>
              <table class="infobox"><tr><th>Born</th><td>1912</td></tr></table>
              <p><b>Alan Mathison Turing</b> (23 June 1912&#160;&#8211;&#32;7 June 1954)<sup class="reference"><a href="#cite_note-1">[1]</a></sup> was an English mathematician.<sup class="reference"><a href="#cite_note-2">[2]</a></sup>He worked at <a href="/wiki/Bletchley_Park">Bletchley Park</a>.<sup class="reference"><a href="#cite_note-noteA">[a]</a></sup><sup class="noprint Inline-Template">[<i>citation needed</i>]</sup></p>
              <div class="mw-heading mw-heading2"><h2>Cryptanalysis</h2><span class="mw-editsection">[edit]</span></div>
              <p>Area was 12&#160;km<sup>2</sup> and combinations exceeded 2<sup>501</sup>&#x2011;fold.</p>
              <div class="mw-heading mw-heading2"><h2>Empty gallery section</h2></div>
              <ul class="gallery"><li>img</li></ul>
              <div class="mw-heading mw-heading2"><h2>References and notes</h2></div>
              <ol class="references">
                <li id="cite_note-1"><span class="mw-cite-backlink">^</span> Smith 2020, p. 4.</li>
                <li id="cite_note-noteA"><span class="mw-cite-backlink">^</span> <p>He led Hut 8.</p><p>See also https://example.com/debris.</p></li>
              </ol>
            </div>
        """.trimIndent()

        val rendered = WikipediaMarkdownRenderer.renderHtml(html, "*Alan* Turing")
        val md = rendered.markdown
        assertTrue(md.startsWith("# *Alan* Turing\n\n"))
        // Dropped [2] between "mathematician." and "He" inserts a space instead of fusing sentences!
        assertTrue("**Alan Mathison Turing** (23 June 1912 \u2013 7 June 1954) was an English mathematician. He worked at Bletchley Park.[note 1]" in md)
        // Footnote flushed right after the block that used it, with URL sentence stripped.
        assertTrue("[note 1]: He led Hut 8." in md)
        assertFalse("https://example.com" in md)
        // Unit superscript vs numeric-base caret exponent, and U+2011 non-breaking hyphen normalised.
        assertTrue("12 km\u00B2 and combinations exceeded 2^501-fold." in md)
        // Empty gallery section and compound "References and notes" section both excluded!
        assertFalse("Empty gallery section" in md)
        assertFalse("References and notes" in md)
        assertFalse("Short desc" in md)
        assertFalse("Born" in md)
    }

    @Test
    fun `renders multi-tier rowspan colspan tables, diagonal split headers, and blockquotes with attributions`() {
        val html = """
            <div class="mw-parser-output">
              <table class="wikitable">
                <caption>Carrier losses</caption>
                <tr>
                  <th rowspan="2" style="background: linear-gradient(to top right, transparent 49%, #ccc 51%);"><div>Year</div><div>Navy</div></th>
                  <th colspan="2">Sunk</th>
                </tr>
                <tr>
                  <th>Fleet</th>
                  <th>Escort</th>
                </tr>
                <tr>
                  <th>Royal Navy</th>
                  <td>5</td>
                  <td>3</td>
                </tr>
              </table>
              <blockquote><p>We shall never surrender.</p></blockquote>
              <div class="templatequotecite">${"\u2014"} Winston Churchill</div>
            </div>
        """.trimIndent()

        val md = WikipediaMarkdownRenderer.renderHtml(html, "Test").markdown
        assertTrue("**Carrier losses**" in md)
        assertTrue("| Navy / Year | Fleet | Escort |" in md)
        assertTrue("| Royal Navy | 5 | 3 |" in md)
        assertTrue("> We shall never surrender.\n>\n> \u2014 Winston Churchill" in md)
    }

    @Test
    fun `converts math LaTeX expressions to readable Unicode`() {
        assertEquals(
            "\u03C7\u2081 \u2295\u03C8\u2082 = C(26, 2) \u2192(n+1)/2",
            WikipediaMarkdownRenderer.latexToText("""{\displaystyle \chi _1 \oplus \psi_{2} = \binom{26}{2} \rightarrow \frac{n+1}{2}}"""),
        )
    }

    @Test
    fun `WikipediaTools searches, outlines, reads sections and greps with one cached fetch`() = runTest {
        var parseCalls = 0
        val transport = WikipediaTransport { params ->
            when (params["action"]) {
                "query" -> """{"query":{"search":[{"title":"Bombe","snippet":"Electromechanical <span class=\"searchmatch\">cipher</span> machine"}]}}"""
                "parse" -> {
                    parseCalls++
                    val longHistory = (1..90).joinToString("") { "<p>Paragraph $it about electromechanical rotors and drums in Hut 8.</p>" }
                    """{"parse":{"title":"Bombe","displaytitle":"Bombe","revid":123,"text":"<div class=\"mw-parser-output\"><p>The <b>Bombe</b> was an electromechanical device used at Bletchley Park.</p><h2>History</h2>$longHistory<h2>Design</h2><p>Designed by Alan Turing and Gordon Welchman in 1939\u20131940.</p></div>"}}"""
                }
                else -> error("unexpected")
            }
        }
        val tools = WikipediaTools(WikipediaService(transport))

        val searchRes = tools.execute(ToolCall("wiki_search", mapOf("query" to "Bombe cipher")))
        assertFalse(searchRes.isError)
        assertTrue("1. Bombe \u2014 Electromechanical cipher machine" in searchRes.output)

        val outlineRes = tools.execute(ToolCall("wiki_read", mapOf("title" to "Bombe")))
        assertFalse(outlineRes.isError)
        assertTrue("Sections in 'Bombe'" in outlineRes.output)
        assertTrue("1 History" in outlineRes.output)
        assertTrue("2 Design" in outlineRes.output)

        val sectionRes = tools.execute(ToolCall("wiki_read", mapOf("title" to "Bombe", "section" to "Design")))
        assertFalse(sectionRes.isError)
        assertTrue("Gordon Welchman" in sectionRes.output)

        val grepRes = tools.execute(ToolCall("wiki_grep", mapOf("title" to "Bombe", "pattern" to "Welchman")))
        assertFalse(grepRes.isError)
        assertTrue("[Design]" in grepRes.output)
        assertEquals("article HTML is fetched once and reused from memory cache", 1, parseCalls)
    }

    @Test
    fun `WikipediaTools handles missing articles, numeric and lead sections, invalid grep regex and cache clearing`() = runTest {
        var parseCalls = 0
        val transport = WikipediaTransport { params ->
            when {
                params["action"] == "parse" && params["page"] == "Does Not Exist" ->
                    """{"error":{"code":"missingtitle","info":"The page you specified doesn't exist."}}"""
                params["action"] == "parse" -> {
                    parseCalls++
                    """{"parse":{"title":"Enigma machine","displaytitle":"Enigma machine","revid":42,"text":"<div class=\"mw-parser-output\"><p>Lead summary with [bracket] token.</p><h2>1.1 Early models</h2><p>Commercial Enigma models appeared in the 1920s.</p><h2>Cryptanalysis</h2><p>Polish Cipher Bureau broke early Enigma traffic.</p></div>"}}"""
                }
                else -> """{"query":{"search":[]}}"""
            }
        }
        val service = WikipediaService(transport)
        val tools = WikipediaTools(service)

        val emptySearch = tools.execute(ToolCall("wiki_search", mapOf("query" to "zzzznonexistent")))
        assertFalse(emptySearch.isError)
        assertTrue("No Wikipedia articles found" in emptySearch.output)

        val missing = tools.execute(ToolCall("wiki_read", mapOf("title" to "Does Not Exist")))
        assertTrue(missing.isError)
        assertTrue("Use wiki_search" in missing.output)

        val leadOnly = tools.execute(ToolCall("wiki_read", mapOf("title" to "Enigma machine", "section" to "lead")))
        assertFalse(leadOnly.isError)
        assertTrue("Lead summary" in leadOnly.output)
        assertFalse("Polish Cipher Bureau" in leadOnly.output)

        val bySectionNumber = tools.execute(ToolCall("wiki_read", mapOf("title" to "Enigma machine", "section" to "2")))
        assertFalse(bySectionNumber.isError)
        assertTrue("Polish Cipher Bureau" in bySectionNumber.output)

        val badSection = tools.execute(ToolCall("wiki_read", mapOf("title" to "Enigma machine", "section" to "Nonexistent")))
        assertTrue(badSection.isError)
        assertTrue("Available sections:" in badSection.output)

        // Invalid regex pattern '[bracket' falls back to literal matching without throwing.
        val literalGrep = tools.execute(ToolCall("wiki_grep", mapOf("title" to "Enigma machine", "pattern" to "[bracket")))
        assertFalse(literalGrep.isError)
        assertTrue("[Lead] line 3:" in literalGrep.output || "[Lead]" in literalGrep.output)
        assertEquals(1, parseCalls)

        // Clearing the in-memory session cache forces a fresh parse on the next read.
        service.clearCache()
        assertFalse(tools.execute(ToolCall("wiki_read", mapOf("title" to "Enigma machine", "section" to "all"))).isError)
        assertEquals(2, parseCalls)
    }
}
