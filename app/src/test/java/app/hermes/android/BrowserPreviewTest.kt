package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserPreviewTest {
    @Test
    fun explicitSvgDimensionsProduceAnUncroppedViewBoxWithoutChangingTheSource() {
        val source = """<svg width="1280px" height="640"><rect width="1280" height="640"/></svg>"""
        val page = offlinePreviewHtml(WebFormat.SVG, source, false)
        assertTrue(page.contains("viewBox=\"0 0 1280 640\""))
        val original = """<svg width="40" height="30" viewBox="-6 -5 12 10"></svg>"""
        assertTrue(offlinePreviewHtml(WebFormat.SVG, original, false).contains(original))
        val text = "参考图：$source 后面还有说明。"
        val doc = messageDocuments(text).single()
        assertEquals(source, doc.revealed(text, text.length))
        assertEquals(" 后面还有说明。", text.substring(doc.end))
    }

    @Test
    fun embeddedPicturesNeverAcceptHtmlOrArbitrarySchemes() {
        val png = "data:image/png;base64,AQIDBA=="
        val image = classifyAssistantImage("像素", png)
        assertFalse(image.blocked)
        assertNull(image.safeHttpsUrl)
        assertEquals(WebFormat.PNG, image.inlineFormat)
        assertTrue(offlinePreviewHtml(WebFormat.PNG, png, false).contains("<img src=\"$png\">"))
        for (raw in listOf("data:text/html;base64,AQIDBA==", "data:image/png;base64,AAA\" onload=\"alert(1)", "file:///test")) {
            val rejected = classifyAssistantImage("测试", raw)
            assertNull(rejected.inlineFormat)
            assertTrue(rejected.blocked)
        }
    }

    @Test
    fun longSvgPathsAndAttributesStayInOneDocument() {
        val path = " M10 10 L20 20".repeat(8000)
        val drawing = "<svg><path d='$path'/><image href='data:image/png;base64," + "A".repeat(45000) + "'/></svg>"
        val doc = messageDocuments(drawing + "\n正文").single()
        assertEquals(drawing, doc.revealed(drawing, doc.end))
    }

    @Test
    fun incompleteFenceRendersOnlyTheCharactersRevealedSoFar() {
        val before = "这一页\n\n```html\n<h1>春"
        val more = "天</h1>"
        val complete = before + more + "\n```\n\n结尾"
        val partial = messageDocuments(before).single()
        assertEquals(WebFormat.HTML, partial.format)
        assertFalse(partial.complete)
        assertEquals("<h1>春", partial.revealed(before, before.length))
        val after = messageDocuments(complete).single()
        assertTrue(after.complete)
        assertEquals("<h1>春", after.revealed(complete, before.length))
        assertEquals("<h1>春天</h1>\n", after.revealed(complete, complete.length))
        assertEquals("结尾", complete.substring(after.end).trim())
    }

    @Test
    fun rawMarkupCanContainBlankLinesNestedSvgAndTextFollowingTheRoot() {
        val page =
            "<!doctype html>\n<html><head><style>h1{color:red}</style></head>\n\n" +
                "<body><script>const html='</html>'</script><h1>你好</h1></body></html>"
        val art = """<svg viewBox="0 0 10 10"><svg><path d="M1 3"/></svg></svg>"""
        val source = "开头\n$page\n中间\n$art\n结尾"
        val docs = messageDocuments(source)
        assertEquals(listOf(WebFormat.HTML, WebFormat.SVG), docs.map { it.format })
        assertEquals(listOf(page, art), docs.map { it.revealed(source, source.length) })
        assertTrue(docs.all { it.complete })
        val incomplete = messageDocuments("开头\n<svg viewBox=\"0 0 5 5\"><circle").single()
        assertFalse(incomplete.complete)
        assertEquals(WebFormat.SVG, incomplete.format)
    }

    @Test
    fun neverTurnsExamplesOrPartOfAnExistingFenceIntoLiveDocuments() {
        listOf(
            "示例 `<svg></svg>`",
            "    <html><p>缩进代码</p></html>",
            "```markdown\n<svg></svg>\n```",
            "~~~~python\n<html>不是页面</html>\n~~~~",
            "示例 <a> 和 <strong> 元素，a < b",
            "~~~mermaid\ngraph TD\nA-->B\n~~~",
        ).forEach { assertTrue(it, messageDocuments(it).isEmpty()) }
        val raw = "~~~image/svg+xml\r\n<svg></svg>\r\n~~~"
        assertEquals(WebFormat.SVG, messageDocuments(raw).single().format)
        assertEquals(WebFormat.HTML, messageDocuments("```\n<html></html>\n```").single().format)
    }

    @Test
    fun offlinePagesDefaultToInertMarkupAndKeepTheirOriginalColors() {
        val source = "<svg><script>alert(1)</script><rect fill=\"#000\"/></svg>"
        val page = offlinePreviewHtml(WebFormat.SVG, source, false)
        assertTrue(page.indexOf("Content-Security-Policy") in 0 until page.indexOf("<svg"))
        assertTrue(page.contains("default-src 'none'"))
        assertTrue(page.contains("script-src 'none'"))
        assertTrue(page.contains("form-action 'none'"))
        assertTrue(page.contains("base-uri 'none'"))
        assertTrue(page.contains("fill=\"#000\""))
    }

    @Test
    fun linksNeverUseAppSchemesOrTheInternalHermesAddress() {
        listOf(
            "file:///data/user/0/app",
            "content://contacts",
            "javascript:alert(1)",
            "data:text/html,bad",
            "intent://app",
            "http://127.0.0.1:8080",
            "http://[::1]/",
            "https://on-device.hermes.invalid/",
            "https://user:secret@example.org/",
            "https://localhost/",
            "https://examp\nle.org",
            "http://127.1/",
        ).forEach { assertNull(it, browserUrl(it)) }
        assertEquals("https://example.org/a?q=3#test", browserUrl("https://example.org/a?q=3#test"))
        assertEquals("https://example.org/", browserUrl("example.org", typed = true))
    }
}
