package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class ExtendedMermaidAndMediaTest {
    // -----------------------------------------------------------------------
    // 1. Complete 12-Type Mermaid Coverage + Lifted Caps
    // -----------------------------------------------------------------------

    @Test
    fun parsesAllNineExtendedMermaidTypesWithDeterministicLayoutSizes() {
        val classSrc =
            """
            classDiagram
                class Animal {
                    <<abstract>>
                    +String name
                    +speak() String
                }
                class Dog {
                    +fetch() void
                }
                Animal <|-- Dog : extends
            """.trimIndent()
        val classParsed = parseMermaidDiagram(classSrc) as MermaidParseResult.Parsed
        val classFlow = classParsed.diagram as MermaidDiagram.Flowchart
        val classExt = classFlow.extended as MermaidExtendedDiagram.ClassDiagram
        assertEquals(2, classExt.classes.size)
        assertEquals("abstract", classExt.classes[0].stereotype)
        assertEquals(listOf("+String name"), classExt.classes[0].fields)
        assertEquals(listOf("+speak() String"), classExt.classes[0].methods)
        assertEquals(1, classExt.relations.size)
        assertTrue(layoutMermaidFlowchart(classFlow).widthDp > 0f)

        val erSrc =
            """
            erDiagram
                USER {
                    int id PK
                    string email UK "unique login"
                }
                ORDER {
                    int id PK
                    int user_id FK
                }
                USER ||--o{ ORDER : places
            """.trimIndent()
        val erFlow = (parseMermaidDiagram(erSrc) as MermaidParseResult.Parsed).diagram as MermaidDiagram.Flowchart
        val erExt = erFlow.extended as MermaidExtendedDiagram.ErDiagram
        assertEquals(2, erExt.entities.size)
        assertEquals("PK", erExt.entities[0].attributes[0].keyTag)
        assertEquals("places", erExt.relations[0].label)
        assertTrue(layoutMermaidFlowchart(erFlow).heightDp > 0f)

        val ganttSrc =
            """
            gantt
                title Launch Plan
                dateFormat YYYY-MM-DD
                section Design
                Wireframes :done, w1, 2026-01-01, 4d
                Prototype :active, after w1, 3d
                section Ship
                Release :crit, milestone, 2026-01-10, 1d
            """.trimIndent()
        val ganttFlow = (parseMermaidDiagram(ganttSrc) as MermaidParseResult.Parsed).diagram as MermaidDiagram.Flowchart
        val ganttExt = ganttFlow.extended as MermaidExtendedDiagram.Gantt
        assertEquals("Launch Plan", ganttExt.title)
        assertEquals(2, ganttExt.sections.size)
        assertEquals(4f, ganttExt.sections[0].tasks[1].startDay, 0.01f)
        assertEquals(MermaidGanttTaskStatus.MILESTONE, ganttExt.sections[1].tasks[0].status)
        assertTrue(layoutMermaidFlowchart(ganttFlow).widthDp > 0f)

        val pieSrc =
            """
            pie showData
                title Language Share
                "Kotlin" : 60
                "Python" : 30
                "TypeScript" : 10
                "Invalid" : -5
            """.trimIndent()
        val pieFlow = (parseMermaidDiagram(pieSrc) as MermaidParseResult.Parsed).diagram as MermaidDiagram.Flowchart
        val pieExt = pieFlow.extended as MermaidExtendedDiagram.Pie
        assertTrue(pieExt.showData)
        assertEquals("Language Share", pieExt.title)
        assertEquals(3, pieExt.slices.size)
        assertEquals(0.6f, pieExt.slices[0].fraction, 0.001f)
        assertTrue(layoutMermaidFlowchart(pieFlow).heightDp > 0f)

        val gitSrc =
            """
            gitGraph
                commit id: "init"
                branch feature
                checkout feature
                commit id: "feat-1" type: HIGHLIGHT
                checkout main
                merge feature tag: "v1.0"
            """.trimIndent()
        val gitFlow = (parseMermaidDiagram(gitSrc) as MermaidParseResult.Parsed).diagram as MermaidDiagram.Flowchart
        val gitExt = gitFlow.extended as MermaidExtendedDiagram.GitGraph
        assertEquals(listOf("main", "feature"), gitExt.branches)
        assertEquals(3, gitExt.commits.size)
        assertEquals(1, gitExt.commits[2].mergeParentIndex)
        assertEquals("v1.0", gitExt.commits[2].tag)
        assertTrue(layoutMermaidFlowchart(gitFlow).widthDp > 0f)

        val mindmapSrc =
            """
            ---
            title: Product Mindmap
            ---
            mindmap
              root((Hermes))
                Mobile
                  Android 14
                  GeckoView
                Desktop
                  Electron
            """.trimIndent()
        val mindFlow = (parseMermaidDiagram(mindmapSrc) as MermaidParseResult.Parsed).diagram as MermaidDiagram.Flowchart
        val mindExt = mindFlow.extended as MermaidExtendedDiagram.Mindmap
        assertEquals("Hermes", mindExt.root.label)
        assertEquals(2, mindExt.root.children.size)
        assertEquals(2, mindExt.root.children[0].children.size)
        assertTrue(layoutMermaidFlowchart(mindFlow).widthDp > 0f)

        val timelineSrc =
            """
            timeline
                title Roadmap
                section Q1
                Jan : Alpha : Tests
                    : Benchmarks
                Feb : Beta
            """.trimIndent()
        val tlFlow = (parseMermaidDiagram(timelineSrc) as MermaidParseResult.Parsed).diagram as MermaidDiagram.Flowchart
        val tlExt = tlFlow.extended as MermaidExtendedDiagram.Timeline
        assertEquals("Roadmap", tlExt.title)
        assertEquals(listOf("Alpha", "Tests", "Benchmarks"), tlExt.sections[0].entries[0].events)
        assertTrue(layoutMermaidFlowchart(tlFlow).widthDp > 0f)

        val xySrc =
            """
            xychart-beta
                title "Monthly Active Users"
                x-axis ["Jan", "Feb", "Mar"]
                y-axis "Users" 0 --> 100
                bar [20, 45, 80]
                line [25, 50, 85]
            """.trimIndent()
        val xyFlow = (parseMermaidDiagram(xySrc) as MermaidParseResult.Parsed).diagram as MermaidDiagram.Flowchart
        val xyExt = xyFlow.extended as MermaidExtendedDiagram.XyChart
        assertEquals("Monthly Active Users", xyExt.title)
        assertEquals(listOf("Jan", "Feb", "Mar"), xyExt.xCategories)
        assertEquals(2, xyExt.series.size)
        assertEquals(MermaidXySeriesKind.BAR, xyExt.series[0].kind)
        assertEquals(MermaidXySeriesKind.LINE, xyExt.series[1].kind)
        assertTrue(layoutMermaidFlowchart(xyFlow).heightDp > 0f)

        val journeySrc =
            """
            journey
                title Morning Commute
                section Start
                Make coffee: 5: Me
                Catch bus: 2: Me, Driver
            """.trimIndent()
        val jFlow = (parseMermaidDiagram(journeySrc) as MermaidParseResult.Parsed).diagram as MermaidDiagram.Flowchart
        val jExt = jFlow.extended as MermaidExtendedDiagram.Journey
        assertEquals("Morning Commute", jExt.title)
        assertEquals(2, jExt.sections[0].tasks.size)
        assertEquals(5, jExt.sections[0].tasks[0].score)
        assertEquals(listOf("Me", "Driver"), jExt.sections[0].tasks[1].actors)
        assertTrue(layoutMermaidFlowchart(jFlow).widthDp > 0f)
    }

    @Test
    fun liftedMermaidCapsAllowLargeFlowchartsWhileStillEnforcingSafeCeiling() {
        val mediumNodes = (1..120).joinToString("\n") { "N$it[Step $it]" }
        val mediumResult = parseMermaidDiagram("flowchart TD\n$mediumNodes")
        assertTrue("120-node flowchart should now parse cleanly", mediumResult is MermaidParseResult.Parsed)

        val hugeNodes = (1..(MERMAID_MAX_NODES + 5)).joinToString("\n") { "N$it[Step $it]" }
        val hugeResult = parseMermaidDiagram("flowchart TD\n$hugeNodes")
        assertEquals(MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED), hugeResult)

        // Gantt: milestone, crit keeps MILESTONE & out-of-order earlier date normalizes to 0
        val ganttOrder =
            """
            gantt
                section S
                Later :2026-01-10, 2d
                Earlier :milestone, crit, 2026-01-05, 1d
            """.trimIndent()
        val ganttExt =
            ((parseMermaidDiagram(ganttOrder) as MermaidParseResult.Parsed).diagram as MermaidDiagram.Flowchart)
                .extended as MermaidExtendedDiagram.Gantt
        assertEquals(5f, ganttExt.sections[0].tasks[0].startDay, 0.01f)
        assertEquals(0f, ganttExt.sections[0].tasks[1].startDay, 0.01f)
        assertEquals(MermaidGanttTaskStatus.MILESTONE, ganttExt.sections[0].tasks[1].status)

        // Caps enforced on timeline continuations, xychart points, and gitGraph branches
        val manyEvents = "timeline\n  2026 : start\n" + (1..(MERMAID_MAX_NODES + 5)).joinToString("\n") { "  : e$it" }
        assertEquals(MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED), parseMermaidDiagram(manyEvents))

        val manyPoints = "xychart-beta\n  bar [" + (1..(MERMAID_MAX_NODES + 5)).joinToString(",") + "]"
        assertEquals(MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED), parseMermaidDiagram(manyPoints))

        val manyBranches = "gitGraph\n  commit\n" + (1..(MERMAID_MAX_NODES + 2)).joinToString("\n") { "  branch b$it" }
        assertEquals(MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED), parseMermaidDiagram(manyBranches))
    }

    // -----------------------------------------------------------------------
    // 2. Rich Media & Privacy-Gated URL Embeds
    // -----------------------------------------------------------------------

    @Test
    fun urlClassifierRecognizesAllSupportedProvidersAndBlocksUnsafeOrPrivateUrls() {
        val yt = RichEmbedUrlClassifier.classify("https://youtu.be/dQw4w9WgXcQ")!!
        assertEquals(RichEmbedProvider.YOUTUBE, yt.provider)
        assertEquals("dQw4w9WgXcQ", yt.resourceId)
        assertTrue(yt.oEmbedEndpoint!!.contains("youtube.com/oembed"))

        val vimeo = RichEmbedUrlClassifier.classify("https://vimeo.com/123456789")!!
        assertEquals(RichEmbedProvider.VIMEO, vimeo.provider)
        assertEquals("123456789", vimeo.resourceId)

        val tweet = RichEmbedUrlClassifier.classify("https://x.com/nousresearch/status/189000111222333")!!
        assertEquals(RichEmbedProvider.X_TWITTER, tweet.provider)
        assertEquals("@nousresearch", tweet.subKind)

        val spotify = RichEmbedUrlClassifier.classify("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT")!!
        assertEquals(RichEmbedProvider.SPOTIFY, spotify.provider)
        assertEquals("track", spotify.subKind)

        val maps = RichEmbedUrlClassifier.classify("https://maps.google.com/?q=Tokyo+Tower")!!
        assertEquals(RichEmbedProvider.MAPS, maps.provider)
        assertEquals("Tokyo Tower", maps.resourceId)

        // Public domains starting with fc/fd MUST NOT be false-blocked as IPv6 ULA!
        for (publicDomain in listOf("https://fda.gov/news", "https://fdroid.org/packages", "https://fc2.com/video")) {
            val classified = RichEmbedUrlClassifier.classify(publicDomain)
            assertNotNull("Public domain must be allowed: $publicDomain", classified)
        }

        // Unsafe schemes, credentials, IPv6 ULA/link-local/v4-mapped, and loopback/LAN SSRF hosts MUST be rejected
        for (bad in listOf(
            "http://example.com/page",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "https://user:pass@youtube.com/watch?v=dQw4w9WgXcQ",
            "https://127.0.0.1/admin",
            "https://192.168.1.10/status",
            "https://10.0.0.5/internal",
            "https://localhost/secret",
            "https://[fc00::1]/secret",
            "https://[fd12:3456::1]/secret",
            "https://[fe90::1]/secret",
            "https://[::ffff:169.254.169.254]/latest",
            "https://[::ffff:172.16.0.1]/admin",
        )) {
            assertNull("Expected rejection for $bad", RichEmbedUrlClassifier.classify(bad))
        }
    }

    @Test
    fun dnsRebindingToPrivateOrLoopbackIpIsBlockedByMetadataClient() =
        runTest {
            val consent = RichEmbedConsentStore(initialMode = RichEmbedPrivacyMode.ALWAYS)
            val rebindingDns =
                Dns {
                    listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                }
            val client =
                RichEmbedMetadataClient(
                    consentStore = consent,
                    allowLoopbackForTest = false,
                    dnsDelegate = rebindingDns,
                )
            val desc = RichEmbedUrlClassifier.classify("https://rebind.example.com/page")!!
            val res = client.fetchMetadata("acct-1", desc)
            assertTrue("DNS rebinding to 127.0.0.1 must fail safely", res is RichEmbedFetchResult.Failed)
            assertTrue(RichEmbedUrlClassifier.isPrivateOrReservedIpAddress(InetAddress.getByAddress(byteArrayOf(100, 64, 0, 1))))
            assertFalse(RichEmbedUrlClassifier.isPrivateOrReservedIpAddress(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))))
        }

    @Test
    fun embedMetadataFetchRespectsPrivacyConsentGateAndParsesOEmbedAndOpenGraph() =
        runTest {
            val server = MockWebServer()
            server.start()
            try {
                val oembedUrl = server.url("/oembed").toString()
                val ogUrl = server.url("/article").toString()
                val consent = RichEmbedConsentStore(initialMode = RichEmbedPrivacyMode.ASK)
                val client = RichEmbedMetadataClient(consent, allowLoopbackForTest = true)

                val ytDesc =
                    RichUrlEmbedDescriptor(
                        provider = RichEmbedProvider.YOUTUBE,
                        canonicalUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                        host = "youtube.com",
                        resourceId = "dQw4w9WgXcQ",
                        oEmbedEndpoint = oembedUrl,
                    )

                // Default ASK mode MUST NOT make any network request!
                val blocked = client.fetchMetadata("acct-1", ytDesc, explicitOneShotConsent = false)
                assertTrue(blocked is RichEmbedFetchResult.ConsentRequired)
                assertEquals(0, server.requestCount)

                // One-shot consent fetches oEmbed cleanly
                val oembedJson =
                    """{"title":"Demo &amp; Walkthrough","author_name":"Hermes",""" +
                        """"provider_name":"YouTube","thumbnail_url":"https://i.ytimg.com/vi/abc/hq.jpg"}"""
                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody(oembedJson),
                )
                val loaded = client.fetchMetadata("acct-1", ytDesc, explicitOneShotConsent = true) as RichEmbedFetchResult.Loaded
                assertEquals("Demo & Walkthrough", loaded.metadata.title)
                assertEquals("Hermes", loaded.metadata.authorName)
                assertEquals("https://i.ytimg.com/vi/abc/hq.jpg", loaded.metadata.thumbnailUrl)
                assertEquals(1, server.requestCount)

                // Account isolation: acct-2 still requires consent
                val otherAcct = client.fetchMetadata("acct-2", ytDesc, explicitOneShotConsent = false)
                assertTrue(otherAcct is RichEmbedFetchResult.ConsentRequired)

                // Standing allow + immediate revocation
                consent.allowProvider("acct-2", RichEmbedProvider.GENERIC_WEB)
                val ogDesc = RichUrlEmbedDescriptor(RichEmbedProvider.GENERIC_WEB, ogUrl, "127.0.0.1")
                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "text/html; charset=utf-8")
                        .setBody(
                            """<html><head>
                            <meta property="og:title" content="Hermes Notes">
                            <meta property="og:description" content="Fast &amp; local">
                            <meta property="og:image" content="http://insecure.example.com/img.png">
                            </head></html>""",
                        ),
                )
                val ogLoaded = client.fetchMetadata("acct-2", ogDesc) as RichEmbedFetchResult.Loaded
                assertEquals("Hermes Notes", ogLoaded.metadata.title)
                assertEquals("Fast & local", ogLoaded.metadata.description)
                // Non-HTTPS og:image MUST be dropped
                assertNull(ogLoaded.metadata.thumbnailUrl)

                // Revoking provider immediately re-gates fetches
                consent.revokeProvider("acct-2", RichEmbedProvider.GENERIC_WEB)
                client.clearAccountCache("acct-2")
                assertTrue(client.fetchMetadata("acct-2", ogDesc) is RichEmbedFetchResult.ConsentRequired)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun transcriptPlaybackMemoryIsolatesAccountsClampsSpeedAndEvictsOldest() {
        val mem = TranscriptPlaybackMemory(maxEntries = 3)
        assertEquals(1.0f, mem.preferredSpeed("acct-1"), 0.001f)
        assertEquals(2.5f, mem.setPreferredSpeed("acct-1", 9.0f), 0.001f)
        assertEquals(1.0f, mem.preferredSpeed("acct-2"), 0.001f)

        mem.rememberPosition("acct-1", "m1", 12_000L, paused = true)
        mem.rememberPosition("acct-1", "m2", 24_000L, paused = true)
        mem.rememberPosition("acct-1", "m3", 36_000L, paused = true)
        mem.rememberPosition("acct-1", "m4", 48_000L, paused = true)

        assertNull(mem.recall("acct-1", "m1"))
        assertEquals(48_000L, mem.recall("acct-1", "m4")!!.positionMs)
        assertNull(mem.recall("acct-2", "m4"))
        assertEquals("1:05", formatMediaClock(65_000L))
    }

    // -----------------------------------------------------------------------
    // 3. Smart Composer Paste (Clipboard Image Detection + Large Paste Collapse)
    // -----------------------------------------------------------------------

    @Test
    fun smartPasteKeepsShortTextInlineAndCollapsesLargeOrMultilinePastes() {
        val short = SmartPastePolicy.evaluateTextPaste("Hello Hermes!")
        assertTrue(short is SmartPasteDecision.InsertInline)

        // > 4 KB single-line paste collapses into an attachable file pill
        val bigJson = "{\"items\":[" + "\"entry\",".repeat(600) + "\"end\"]}"
        assertTrue(bigJson.toByteArray(Charsets.UTF_8).size > SmartPastePolicy.LARGE_PASTE_BYTE_THRESHOLD)
        val bigDecision = SmartPastePolicy.evaluateTextPaste(bigJson, nowMs = 1700000000L)
        assertTrue(bigDecision is SmartPasteDecision.CollapseAsAttachment)
        val bigAtt = (bigDecision as SmartPasteDecision.CollapseAsAttachment).attachment
        assertTrue(bigAtt.fileName.endsWith(".json"))
        assertTrue(SmartPastePolicy.isPastedContentFileName(bigAtt.fileName))
        assertEquals("application/json", bigAtt.mimeType)

        // Multi-line paste (>= 20 lines, even < 4 KB) collapses too
        val multiLine = (1..25).joinToString("\n") { "line $it" }
        assertTrue(multiLine.length < SmartPastePolicy.LARGE_PASTE_BYTE_THRESHOLD)
        val mlDecision = SmartPastePolicy.evaluateTextPaste(multiLine, nowMs = 1700000001L) as SmartPasteDecision.CollapseAsAttachment
        assertEquals(25, mlDecision.attachment.lineCount)
        assertTrue(mlDecision.attachment.previewExcerpt.endsWith("…"))

        // Exceeding MAX_PASTE_BYTES fails safely without crashing
        val tooBig = SmartPastePolicy.evaluateTextPaste("abcdefghij", maxBytes = 5L)
        assertTrue(tooBig is SmartPasteDecision.TooLarge)
    }

    @Test
    fun smartPasteControllerHandlesImagesPreviewToggleConvertToInlineAndSessionIsolation() {
        val controller = SmartPasteController(clock = { 9000L })
        var inlineInserted = ""
        var attachedImages = emptyList<String>()

        // Clipboard image detection accepts content:// images and rejects file:// & non-image URIs
        val imgPayload =
            SmartPastePolicy.classifyClipboardEntries(
                imageItems =
                    listOf(
                        "content://media/external/images/1" to "image/png",
                        "file:///data/local/tmp/leak.png" to "image/png",
                        "content://bad" to "text/html",
                    ),
                text = null,
            )
        assertTrue(imgPayload is ClipboardPastePayload.Images)
        controller.handleClipboardPayload(
            sessionKey = "sess-1",
            payload = imgPayload,
            onInsertInline = { inlineInserted += it },
            onAttachImageUris = { attachedImages = it },
        )
        assertEquals(listOf("content://media/external/images/1"), attachedImages)
        assertNotNull(controller.noticeFor("sess-1"))
        assertNull(controller.noticeFor("sess-2"))

        // Collapse large text in sess-1 -> isolated from sess-2 (including notices!)
        val bigLines = (1..24).joinToString("\n") { "fun step$it() = $it" }
        controller.handleTextPaste("sess-1", bigLines) { inlineInserted += it }
        assertEquals("", inlineInserted)
        assertEquals(1, controller.pastesFor("sess-1").size)
        assertTrue(controller.pastesFor("sess-2").isEmpty())
        assertNull(controller.noticeFor("sess-2"))

        // Expand preview toggle
        val pasteId = controller.pastesFor("sess-1").single().id
        assertFalse(controller.pastesFor("sess-1").single().expanded)
        controller.togglePreviewExpanded("sess-1", pasteId)
        assertTrue(controller.pastesFor("sess-1").single().expanded)

        // Convert collapsed pill back to inline text & verify clearSession clears notices too
        assertTrue(controller.convertToInlineText("sess-1", pasteId) { inlineInserted += it })
        assertEquals(bigLines, inlineInserted)
        assertTrue(controller.pastesFor("sess-1").isEmpty())
        controller.clearSession("sess-1")
        assertNull(controller.noticeFor("sess-1"))
    }
}
