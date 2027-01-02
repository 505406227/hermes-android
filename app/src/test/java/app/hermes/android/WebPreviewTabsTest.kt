package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.Socket
import java.nio.file.Files

class WebPreviewTabsTest {
    private fun prov(
        server: String = "srv-1",
        account: String = "acct-1",
        bot: String = "bot-main",
        session: String = "sess-a",
    ) = WebPreviewProvenance(
        serverId = server,
        accountKey = account,
        botProfile = bot,
        sessionId = session,
        sourceLabel = "Preview",
    )

    @Test
    fun temporaryHidePreservesTabsScrollAndCommentsWhileTrueCloseRemovesThem() {
        val manager = WebPreviewTabManager(clock = { 2000L })
        val p = prov()

        val t1 = manager.openTab(WebPreviewTarget.RemoteUrl("https://example.com/a", "Page A"), p)
        val t2 = manager.openTab(WebPreviewTarget.RemoteUrl("https://example.com/b", "Page B"), p)
        assertTrue(manager.panelVisible)
        assertEquals(t2.tabId, manager.activeTabId)

        // Update scroll and save a comment pin on t2
        manager.updateScrollPosition(t2.tabId, 45, 780)
        val rect = WebCommentRect(10f, 20f, 100f, 40f)
        val ctx = WebPageContext("https://example.com/b", "Page B", WebCommentViewport(390f, 844f, 45f, 780f), provenance = p)
        manager.commentStore.startDraft(
            t2.commentScope,
            WebCommentDraft(WebCommentPinKind.AREA, rect, rect, null, null, ctx, "Keep me across hide"),
        )
        manager.commentStore.saveDraft(t2.commentScope)
        assertEquals(1, manager.commentStore.pinCount(t2.commentScope))

        // Temporary hide MUST keep tabs, active selection, scroll position, and comments intact!
        manager.hidePanel()
        assertFalse(manager.panelVisible)
        assertEquals(2, manager.visibleTabsFor(p).size)
        assertEquals(t2.tabId, manager.activeTabId)
        assertEquals(780, manager.tabById(t2.tabId)!!.scrollY)
        assertEquals(1, manager.commentStore.pinCount(t2.commentScope))

        // Show panel restores exact state
        val restored = manager.showPanel(p)
        assertTrue(manager.panelVisible)
        assertEquals(t2.tabId, restored!!.tabId)
        assertEquals(780, restored.scrollY)
        assertEquals(1, manager.commentStore.pinCount(t2.commentScope))

        // True close removes t2, purges t2's comments, and falls back to t1
        assertTrue(manager.closeTab(t2.tabId))
        assertNull(manager.tabById(t2.tabId))
        assertEquals(0, manager.commentStore.pinCount(t2.commentScope))
        assertEquals(t1.tabId, manager.activeTabId)
        assertTrue(manager.panelVisible)

        // Closing the final tab hides the panel
        assertTrue(manager.closeTab(t1.tabId))
        assertNull(manager.activeTabId)
        assertFalse(manager.panelVisible)
    }

    @Test
    fun sessionAccountBotServerIsolationAndPinnedTabScoping() {
        val manager = WebPreviewTabManager()
        val sessA = prov("srv-1", "acct-1", "bot-1", "sess-a")
        val sessB = prov("srv-1", "acct-1", "bot-1", "sess-b")
        val otherBot = prov("srv-1", "acct-1", "bot-2", "sess-a")
        val otherServer = prov("srv-2", "acct-1", "bot-1", "sess-a")

        val tabA1 = manager.openTab(WebPreviewTarget.RemoteUrl("https://a1.example.com", "A1"), sessA)
        val tabA2 = manager.openTab(WebPreviewTarget.RemoteUrl("https://a2.example.com", "A2"), sessA)
        val pinned = manager.openTab(WebPreviewTarget.RemoteUrl("https://docs.example.com", "Docs"), sessA, pinned = true)
        manager.selectTab(tabA1.tabId, sessA)

        // Switch to sessB: only pinned tab from same profile is visible
        val activeInB = manager.switchSession(sessB)
        assertEquals(listOf(pinned.tabId), manager.visibleTabsFor(sessB).map { it.tabId })
        assertEquals(pinned.tabId, activeInB!!.tabId)

        val tabB1 = manager.openTab(WebPreviewTarget.RemoteUrl("https://b1.example.com", "B1"), sessB)
        assertEquals(listOf(pinned.tabId, tabB1.tabId), manager.visibleTabsFor(sessB).map { it.tabId })

        // Switch back to sessA: remembers tabA1 as active!
        val backInA = manager.switchSession(sessA)
        assertEquals(tabA1.tabId, backInA!!.tabId)
        assertEquals(listOf(tabA1.tabId, tabA2.tabId, pinned.tabId), manager.visibleTabsFor(sessA).map { it.tabId })

        // Other bot and other server see ZERO tabs (even pinned ones!)
        assertTrue(manager.visibleTabsFor(otherBot).isEmpty())
        assertTrue(manager.visibleTabsFor(otherServer).isEmpty())

        // Cannot select a tab owned by another session/profile
        assertNull(manager.selectTab(tabB1.tabId, sessA))
    }

    @Test
    fun physicalHistoryOwnsNewTabsEvenWhenAnotherSessionPinnedTheSameSource() {
        val manager = WebPreviewTabManager()
        val target = WebPreviewTarget.RemoteUrl("https://docs.example.com/report", "Report")
        val first = prov(server = "https://a/", account = "owner|one", bot = "bot", session = "s")
        val other = first.copy(sessionId = "s2")
        val original = manager.openTab(target, first, pinned = true)
        val second = manager.openTab(target, other)
        assertFalse(original.tabId == second.tabId)
        assertEquals(first.sessionScopeKey, first.scopeForTab("a").sessionKey)
        assertEquals(original.tabId, manager.openTab(target, first.copy(serverId = "https://a")).tabId)
        assertTrue(manager.visibleTabsFor(first.copy(accountKey = "owner", botProfile = "one|bot")).isEmpty())
        val changed = manager.notifyAgentUpdatedArtifact(other, target.url)
        assertEquals(listOf(second.tabId), changed.map { it.tabId })
        assertEquals(0, manager.tabById(original.tabId)?.reloadGeneration)
    }

    @Test
    fun agentArtifactUpdateTriggersScrollPreservingReload() {
        val manager = WebPreviewTabManager()
        val p = prov()
        val projectTab =
            manager.openTab(
                WebPreviewTarget.LocalProject("/workspace/demo-app", "index.html", "Demo App"),
                p,
            )
        val inlineTab =
            manager.openTab(
                WebPreviewTarget.InlineDocument("doc-42", WebFormat.HTML, "<h1>v1</h1>", true, "Card"),
                p,
            )
        manager.updateScrollPosition(projectTab.tabId, 16, 540)
        manager.updateScrollPosition(inlineTab.tabId, 0, 310)

        for (other in listOf(prov(server = "srv-2"), prov(account = "acct-2"), prov(bot = "lily"), prov(session = "sess-b"))) {
            assertTrue(manager.notifyAgentUpdatedArtifact(other, "/workspace/demo-app/styles/main.css").isEmpty())
            assertNull(manager.consumePendingScrollRestore(projectTab.tabId))
        }
        // Agent edits styles/main.css inside /workspace/demo-app -> matching tab reloads preserving scroll
        val reloaded = manager.notifyAgentUpdatedArtifact(p, "/workspace/demo-app/styles/main.css")
        assertEquals(listOf(projectTab.tabId), reloaded.map { it.tabId })
        assertEquals(1, reloaded.single().reloadGeneration)
        assertEquals(16 to 540, manager.consumePendingScrollRestore(projectTab.tabId))
        // Consumed once
        assertNull(manager.consumePendingScrollRestore(projectTab.tabId))

        // Updating inline HTML document preserves scroll and updates source in place
        val updatedInline = manager.reloadTabPreservingScroll(inlineTab.tabId, updatedInlineSource = "<h1>v2</h1>")!!
        assertEquals("<h1>v2</h1>", (updatedInline.target as WebPreviewTarget.InlineDocument).source)
        assertEquals(0 to 310, manager.consumePendingScrollRestore(inlineTab.tabId))
    }

    @Test
    fun persistenceRoundTripRedactsUrlsDropsInlineDocsAndRestoresProvenance() {
        val manager = WebPreviewTabManager(clock = { 5000L })
        val p = prov()
        val urlTab =
            manager.openTab(
                WebPreviewTarget.RemoteUrl("https://app.example.com/view?token=secret123&page=2", "App"),
                p,
                pinned = true,
            )
        manager.updateScrollPosition(urlTab.tabId, 10, 420)
        manager.openTab(WebPreviewTarget.LocalProject("/tmp/site", "index.html", "Site"), p)
        manager.openTab(WebPreviewTarget.InlineDocument("inline-1", WebFormat.HTML, "<p>temp</p>"), p)

        val serialized = manager.toJson()
        assertFalse(serialized.toString().contains("secret123"))

        val restored = WebPreviewTabManager()
        val count = restored.restoreFromJson(serialized)
        assertEquals(2, count)
        val restoredUrl = restored.tabById(urlTab.tabId)!!
        assertTrue(restoredUrl.pinned)
        assertEquals(420, restoredUrl.scrollY)
        assertEquals(p.profileScopeKey, restoredUrl.provenance.profileScopeKey)
        assertTrue((restoredUrl.target as WebPreviewTarget.RemoteUrl).url.contains("page=2"))
    }

    @Test
    fun sitePermissionPolicyDefaultsToPromptIsolatesAccountsAndRevokesImmediately() {
        val policy = SitePermissionPolicy()
        val url = "https://maps.example.com/explore?q=coffee"

        assertEquals(
            SitePermissionDecision.PROMPT,
            policy.decisionFor("acct-1", url, SitePermissionKind.GEOLOCATION),
        )

        // ALLOW_ONCE never persists
        policy.recordDecision("acct-1", url, SitePermissionKind.GEOLOCATION, SitePermissionDecision.ALLOW_ONCE)
        assertEquals(
            SitePermissionDecision.PROMPT,
            policy.decisionFor("acct-1", url, SitePermissionKind.GEOLOCATION),
        )

        // ALLOW_SITE persists for (acct-1, https://maps.example.com) ONLY
        policy.recordDecision("acct-1", url, SitePermissionKind.GEOLOCATION, SitePermissionDecision.ALLOW_SITE)
        assertEquals(
            SitePermissionDecision.ALLOW_SITE,
            policy.decisionFor("acct-1", "https://maps.example.com/other", SitePermissionKind.GEOLOCATION),
        )
        // Isolated from other account, other origin, other permission, and private tabs
        assertEquals(SitePermissionDecision.PROMPT, policy.decisionFor("acct-2", url, SitePermissionKind.GEOLOCATION))
        assertEquals(
            SitePermissionDecision.PROMPT,
            policy.decisionFor("acct-1", "https://other.example.com", SitePermissionKind.GEOLOCATION),
        )
        assertEquals(SitePermissionDecision.PROMPT, policy.decisionFor("acct-1", url, SitePermissionKind.CAMERA))
        assertEquals(SitePermissionDecision.PROMPT, policy.decisionFor("acct-1", url, SitePermissionKind.GEOLOCATION, isPrivateTab = true))

        // Immediate revocation
        policy.revokeSitePermission("acct-1", url, SitePermissionKind.GEOLOCATION)
        assertEquals(SitePermissionDecision.PROMPT, policy.decisionFor("acct-1", url, SitePermissionKind.GEOLOCATION))

        // DENY_SITE persists on non-private tabs and can be revoked
        policy.recordDecision("acct-1", url, SitePermissionKind.NOTIFICATIONS, SitePermissionDecision.DENY_SITE, isPrivateTab = false)
        assertEquals(
            SitePermissionDecision.DENY_SITE,
            policy.decisionFor("acct-1", url, SitePermissionKind.NOTIFICATIONS, isPrivateTab = false),
        )
        policy.revokeAllForSite("acct-1", url)
        assertEquals(
            SitePermissionDecision.PROMPT,
            policy.decisionFor("acct-1", url, SitePermissionKind.NOTIFICATIONS, isPrivateTab = false),
        )

        // Private tabs never persist ALLOW_SITE or DENY_SITE
        policy.recordDecision("acct-1", url, SitePermissionKind.CAMERA, SitePermissionDecision.ALLOW_SITE, isPrivateTab = true)
        policy.recordDecision("acct-1", url, SitePermissionKind.CAMERA, SitePermissionDecision.DENY_SITE, isPrivateTab = true)
        assertEquals(SitePermissionDecision.PROMPT, policy.decisionFor("acct-1", url, SitePermissionKind.CAMERA, isPrivateTab = false))
    }

    @Test
    fun localProjectOriginServesMultiFileAssetsAndEnforcesStrictSecurityBoundaries() {
        val tempBase = Files.createTempDirectory("hermes-preview-test").toFile()
        val projectRoot = File(tempBase, "site").apply { mkdirs() }
        val outsideSecret = File(tempBase, "secret.txt").apply { writeText("TOP_SECRET_OUTSIDE") }
        File(projectRoot, "index.html").writeText(
            "<!doctype html><html><link rel='stylesheet' href='styles/main.css'><h1>Hi</h1></html>",
        )
        File(projectRoot, "styles").mkdirs()
        File(projectRoot, "styles/main.css").writeText("h1 { color: #2F80ED; }")
        File(projectRoot, "scripts").mkdirs()
        File(projectRoot, "scripts/app.js").writeText("console.log('ok');")
        File(projectRoot, "assets").mkdirs()
        File(projectRoot, "assets/icon.svg").writeText("<svg viewBox='0 0 10 10'></svg>")
        File(projectRoot, "assets/card.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        // Sensitive files inside project root that MUST be blocked
        File(projectRoot, ".env").writeText("API_KEY=leaked")
        File(projectRoot, ".git").mkdirs()
        File(projectRoot, ".git/config").writeText("[core]")
        File(projectRoot, "server.key").writeText("PRIVATE_KEY")
        File(projectRoot, "credentials.json").writeText("{\"secret\":true}")

        val origin = LocalProjectOrigin()
        try {
            // Pure security resolver checks
            assertNotNull(LocalProjectSecurity.resolveAsset(projectRoot, "index.html"))
            assertNotNull(LocalProjectSecurity.resolveAsset(projectRoot, "scripts/app.js?v=2"))
            assertNull(LocalProjectSecurity.resolveAsset(projectRoot, "../secret.txt"))
            assertNull(LocalProjectSecurity.resolveAsset(projectRoot, "%2e%2e/secret.txt"))
            assertNull(LocalProjectSecurity.resolveAsset(projectRoot, ".env"))
            assertNull(LocalProjectSecurity.resolveAsset(projectRoot, ".git/config"))
            assertNull(LocalProjectSecurity.resolveAsset(projectRoot, "server.key"))
            assertNull(LocalProjectSecurity.resolveAsset(projectRoot, "credentials.json"))
            assertTrue(outsideSecret.exists())

            val mount = origin.mount(projectRoot, "index.html")
            val port = origin.port
            assertTrue(port > 0)

            fun httpGet(
                path: String,
                host: String = "127.0.0.1:$port",
                method: String = "GET",
            ): String {
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 3000
                    client.getOutputStream().write("$method $path HTTP/1.1\r\nHost: $host\r\n\r\n".toByteArray())
                    client.getOutputStream().flush()
                    return client.getInputStream().bufferedReader().readText()
                }
            }

            // Allowed multi-file assets served cleanly with safe headers
            val htmlResp = httpGet("/${mount.token}/index.html")
            assertTrue(htmlResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(htmlResp.contains("Content-Type: text/html; charset=utf-8"))
            assertTrue(htmlResp.contains("Cache-Control: no-store"))
            assertTrue(htmlResp.contains("X-Content-Type-Options: nosniff"))
            assertTrue(htmlResp.contains("Content-Security-Policy:"))
            assertTrue(htmlResp.contains("<h1>Hi</h1>"))

            val cssResp = httpGet("/${mount.token}/styles/main.css")
            assertTrue(cssResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(cssResp.contains("Content-Type: text/css; charset=utf-8"))
            assertTrue(cssResp.contains("#2F80ED"))

            val jsResp = httpGet("/${mount.token}/scripts/app.js?v=42")
            assertTrue(jsResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(jsResp.contains("Content-Type: application/javascript; charset=utf-8"))

            val svgResp = httpGet("/${mount.token}/assets/icon.svg")
            assertTrue(svgResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(svgResp.contains("Content-Type: image/svg+xml"))

            // Blocked traversal, dotfiles, credential files, wrong token, wrong Host, POST
            assertTrue(httpGet("/${mount.token}/../secret.txt").startsWith("HTTP/1.1 403"))
            assertTrue(httpGet("/${mount.token}/%2e%2e/secret.txt").startsWith("HTTP/1.1 403"))
            assertTrue(httpGet("/${mount.token}/.env").startsWith("HTTP/1.1 403"))
            assertTrue(httpGet("/${mount.token}/.git/config").startsWith("HTTP/1.1 403"))
            assertTrue(httpGet("/${mount.token}/server.key").startsWith("HTTP/1.1 403"))
            assertTrue(httpGet("/${mount.token}/credentials.json").startsWith("HTTP/1.1 403"))
            assertTrue(httpGet("/wrong-token/index.html").startsWith("HTTP/1.1 404"))
            assertTrue(httpGet("/${mount.token}/index.html", host = "evil.example.com").startsWith("HTTP/1.1 403"))
            assertTrue(httpGet("/${mount.token}/index.html", method = "POST").startsWith("HTTP/1.1 405"))

            // Concurrent idle preconnect socket MUST NOT stall concurrent asset fetches!
            Socket("127.0.0.1", port).use { idlePreconnect ->
                idlePreconnect.soTimeout = 3000
                val startNs = System.nanoTime()
                val concurrentCss = httpGet("/${mount.token}/styles/main.css")
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                assertTrue(concurrentCss.startsWith("HTTP/1.1 200 OK"))
                assertTrue("Idle preconnect stalled asset fetch (${elapsedMs}ms)", elapsedMs < 1500L)
            }

            // Unmounting removes access cleanly
            origin.unmount(mount.mountId)
            assertEquals(0, origin.port)
        } finally {
            origin.stop()
            tempBase.deleteRecursively()
        }
    }

    @Test
    fun promotingInlineHtmlRemoteUrlAndLocalProjectPreservesScriptsIsolationAndNonPersistence() {
        val manager = WebPreviewTabManager(clock = { 3000L })
        val sessA = prov("https://srv-a.example.com", "acct-1", "bot-alpha", "sess-1")
        val sessB = prov("https://srv-a.example.com", "acct-1", "bot-alpha", "sess-2")
        val otherAccount = prov("https://srv-a.example.com", "acct-2", "bot-alpha", "sess-1")
        val otherBot = prov("https://srv-a.example.com", "acct-1", "bot-beta", "sess-1")

        val inlineNoScripts =
            manager.openTab(
                target =
                    WebPreviewTarget.InlineDocument(
                        documentId = "ws:report-1",
                        format = WebFormat.HTML,
                        source = "<h1>Static</h1>",
                        scripts = false,
                        label = "report.html",
                    ),
                provenance = sessA.copy(sourcePath = "/workspace/report.html"),
            )
        // Re-opening the same inline document within the same session must reuse it without escalating scripts.
        val reopened =
            manager.openTab(
                target =
                    WebPreviewTarget.InlineDocument(
                        documentId = "ws:report-1",
                        format = WebFormat.HTML,
                        source = "<h1>Attempted Script</h1>",
                        scripts = true,
                        label = "report.html",
                    ),
                provenance = sessA,
            )
        assertEquals(inlineNoScripts.tabId, reopened.tabId)
        assertFalse((reopened.target as WebPreviewTarget.InlineDocument).scripts)

        val remoteTab =
            manager.openTab(
                target = WebPreviewTarget.RemoteUrl("https://docs.example.com/guide", "Guide"),
                provenance = sessA,
            )
        val projectTab =
            manager.openTab(
                target = WebPreviewTarget.LocalProject("/workspace/site", "index.html", "Site"),
                provenance = sessA,
            )
        assertEquals(3, manager.visibleTabsFor(sessA).size)
        assertEquals(projectTab.tabId, manager.activeTabId)

        // Same inline doc id in a different session creates a distinct isolated tab.
        val sessBInline =
            manager.openTab(
                target =
                    WebPreviewTarget.InlineDocument(
                        documentId = "ws:report-1",
                        format = WebFormat.HTML,
                        source = "<h1>Session B</h1>",
                        scripts = true,
                        label = "report.html",
                    ),
                provenance = sessB,
            )
        assertFalse(sessBInline.tabId == inlineNoScripts.tabId)
        assertTrue((sessBInline.target as WebPreviewTarget.InlineDocument).scripts)

        // Account and bot isolation hold across all three target types.
        assertTrue(manager.visibleTabsFor(otherAccount).isEmpty())
        assertTrue(manager.visibleTabsFor(otherBot).isEmpty())
        assertNull(manager.selectTab(inlineNoScripts.tabId, otherAccount))
        assertNull(manager.selectTab(remoteTab.tabId, otherBot))
        assertNull(manager.selectTab(projectTab.tabId, sessB))

        // Hide preserves all open tabs (including non-persistable inline doc) and active selection.
        manager.hidePanel()
        assertFalse(manager.panelVisible)
        assertEquals(sessBInline.tabId, manager.activeTabId)
        assertEquals(listOf(sessBInline.tabId), manager.visibleTabsFor(sessB).map { it.tabId })
        assertEquals(3, manager.visibleTabsFor(sessA).size)

        // True close deletes only the closed tab and keeps sibling tabs intact.
        assertTrue(manager.closeTab(sessBInline.tabId))
        assertNull(manager.tabById(sessBInline.tabId))
        assertTrue(manager.visibleTabsFor(sessB).isEmpty())
        assertEquals(3, manager.visibleTabsFor(sessA).size)

        // Agent update matching provenance.sourcePath reloads only that session's inline tab.
        val reloaded = manager.notifyAgentUpdatedArtifact(sessA, "/workspace/report.html")
        assertEquals(listOf(inlineNoScripts.tabId), reloaded.map { it.tabId })

        // Persistence drops inline docs while keeping remote URL and local project tabs.
        val restored = WebPreviewTabManager()
        assertEquals(2, restored.restoreFromJson(manager.toJson()))
        assertNull(restored.tabById(inlineNoScripts.tabId))
        assertNotNull(restored.tabById(remoteTab.tabId))
        assertNotNull(restored.tabById(projectTab.tabId))
    }

    @Test
    fun workspaceHtmlDetectionAndEntryValidationRejectTraversalAndNonHtml() {
        assertTrue(isHtmlPreviewPath("index.html"))
        assertTrue(isHtmlPreviewPath("pages/about.htm"))
        assertTrue(isHtmlPreviewPath("/workspace/my site/报告.HTML"))
        assertFalse(isHtmlPreviewPath(""))
        assertFalse(isHtmlPreviewPath("   "))
        assertFalse(isHtmlPreviewPath("../secret.html"))
        assertFalse(isHtmlPreviewPath("a/b/../index.html"))
        assertFalse(isHtmlPreviewPath(".env.html"))
        assertFalse(isHtmlPreviewPath("site/.git/index.html"))
        assertFalse(isHtmlPreviewPath("https://example.com/index.html"))
        assertFalse(isHtmlPreviewPath("scripts/app.js"))
        assertFalse(isHtmlPreviewPath("styles/main.css"))
        assertFalse(isHtmlPreviewPath("README.md"))
        assertFalse(isHtmlPreviewPath("index.html\u0000.png"))

        assertTrue(isSafeHtmlEntryRelativePath("index.html"))
        assertTrue(isSafeHtmlEntryRelativePath("dist/app.htm"))
        assertFalse(isSafeHtmlEntryRelativePath("/index.html"))
        assertFalse(isSafeHtmlEntryRelativePath("sub\\index.html"))
        assertFalse(isSafeHtmlEntryRelativePath("../secret.html"))
        assertFalse(isSafeHtmlEntryRelativePath("%2e%2e/secret.html"))
        assertFalse(isSafeHtmlEntryRelativePath("index.html?v=1"))
        assertFalse(isSafeHtmlEntryRelativePath("index.html#top"))
        assertFalse(isSafeHtmlEntryRelativePath(".hidden/index.html"))
        assertFalse(isSafeHtmlEntryRelativePath("scripts/app.js"))

        val tempBase = Files.createTempDirectory("hermes-html-entry-test").toFile()
        try {
            val siteDir = File(tempBase, "site").apply { mkdirs() }
            val indexHtml = File(siteDir, "index.html").apply { writeText("<h1>Home</h1>") }
            val nestedDir = File(siteDir, "dist").apply { mkdirs() }
            File(nestedDir, "app.html").writeText("<h1>Nested</h1>")
            val cssFile = File(siteDir, "main.css").apply { writeText("body{}") }
            val dotHtml = File(siteDir, ".secret.html").apply { writeText("<h1>No</h1>") }
            val htmOnlyDir = File(tempBase, "htm-only").apply { mkdirs() }
            File(htmOnlyDir, "index.htm").writeText("<h1>HTM</h1>")
            File(tempBase, "outside.html").writeText("<h1>Outside</h1>")

            val fileEntry = resolveWorkspaceHtmlEntry(indexHtml.path)
            assertNotNull(fileEntry)
            assertEquals(siteDir.canonicalFile, fileEntry!!.rootDir)
            assertEquals("index.html", fileEntry.entryRelativePath)

            val dirEntry = resolveWorkspaceHtmlEntry(siteDir.path)
            assertNotNull(dirEntry)
            assertEquals("index.html", dirEntry!!.entryRelativePath)

            val nestedEntry = resolveWorkspaceHtmlEntry(siteDir.path, "dist/app.html")
            assertNotNull(nestedEntry)
            assertEquals("dist/app.html", nestedEntry!!.entryRelativePath)

            val htmFallback = resolveWorkspaceHtmlEntry(htmOnlyDir.path)
            assertNotNull(htmFallback)
            assertEquals("index.htm", htmFallback!!.entryRelativePath)

            // Reject non-HTML, dotfiles, missing files, traversal, and explicit invalid preferred entry.
            assertNull(resolveWorkspaceHtmlEntry(cssFile.path))
            assertNull(resolveWorkspaceHtmlEntry(dotHtml.path))
            assertNull(resolveWorkspaceHtmlEntry(File(siteDir, "missing.html").path))
            assertNull(resolveWorkspaceHtmlEntry(siteDir.path, "../outside.html"))
            assertNull(resolveWorkspaceHtmlEntry(siteDir.path, "%2e%2e/outside.html"))
            assertNull(resolveWorkspaceHtmlEntry(siteDir.path, "main.css"))
            assertNull(resolveWorkspaceHtmlEntry(siteDir.path, "missing.html"))
            assertNull(resolveWorkspaceHtmlEntry(siteDir.path, "   "))
        } finally {
            tempBase.deleteRecursively()
        }
    }

    @Test
    fun securityHardeningBlocksSymlinksOversizeSchemesDoubleEncodingAndPreservesDiskNames() {
        assertTrue(shouldUsePrivateMode(WebPreviewTarget.InlineDocument("doc-no-js", WebFormat.HTML, "<h1>Hi</h1>", scripts = false)))
        assertFalse(shouldUsePrivateMode(WebPreviewTarget.InlineDocument("doc-js", WebFormat.HTML, "<h1>Hi</h1>", scripts = true)))
        assertFalse(shouldUsePrivateMode(WebPreviewTarget.RemoteUrl("https://example.com", "Example")))
        assertFalse(shouldUsePrivateMode(WebPreviewTarget.LocalProject("/workspace/site", "index.html", "Site")))

        // Literal disk filenames with '%', '+', and '%20' stay allowed while dangerous patterns are rejected.
        assertTrue(isSafeHtmlEntryRelativePath("100%.html"))
        assertTrue(isSafeHtmlEntryRelativePath("a+b.html"))
        assertTrue(isSafeHtmlEntryRelativePath("foo%20bar.html"))
        assertFalse(isSafeHtmlEntryRelativePath("file:index.html"))
        assertFalse(isSafeHtmlEntryRelativePath("foo/bar?a=.html"))
        assertFalse(isSafeHtmlEntryRelativePath("%252e%252e/index.html"))
        assertFalse(isSafeHtmlEntryRelativePath("credentials.html"))
        assertFalse(isSafeHtmlEntryRelativePath("secret.html"))
        assertFalse(isSafeHtmlEntryRelativePath("page\u202ehtml.html"))

        assertFalse(isHtmlPreviewPath("file:index.html"))
        assertFalse(isHtmlPreviewPath("foo/bar?a=.html"))
        assertFalse(isHtmlPreviewPath("%252e%252e/index.html"))
        assertFalse(isHtmlPreviewPath("credentials.html"))

        val tempBase = Files.createTempDirectory("hermes-html-hardening-test").toFile()
        val origin = LocalProjectOrigin()
        try {
            val siteDir = File(tempBase, "site").apply { mkdirs() }
            val envFile = File(siteDir, ".env").apply { writeText("SECRET=1") }
            val credsFile = File(siteDir, "credentials.json").apply { writeText("{\"k\":\"v\"}") }
            val keyFile = File(siteDir, "server.key").apply { writeText("PRIVATE") }
            val outsideFile = File(tempBase, "outside.html").apply { writeText("<h1>Out</h1>") }
            val percentFile = File(siteDir, "100%.html").apply { writeText("<h1>Percent</h1>") }
            val plusFile = File(siteDir, "a+b.html").apply { writeText("<h1>Plus</h1>") }
            val literalEncodedSpace = File(siteDir, "foo%20bar.html").apply { writeText("<h1>Encoded</h1>") }
            val oversizedFile = File(siteDir, "huge.html")
            RandomAccessFile(oversizedFile, "rw").use { raf ->
                raf.setLength(LocalProjectSecurity.MAX_TEXT_ASSET_BYTES + 1L)
            }

            // Disk resolution handles literal '%', '+', and '%20' without URL-decoding corruption.
            assertNotNull(resolveWorkspaceHtmlEntry(percentFile.path))
            assertNotNull(resolveWorkspaceHtmlEntry(plusFile.path))
            assertNotNull(resolveWorkspaceHtmlEntry(literalEncodedSpace.path))
            assertNotNull(LocalProjectSecurity.resolveDiskAsset(siteDir, "100%.html"))
            assertNotNull(LocalProjectSecurity.resolveDiskAsset(siteDir, "a+b.html"))
            assertNotNull(LocalProjectSecurity.resolveDiskAsset(siteDir, "foo%20bar.html"))

            // HTTP mount URL-encodes literal '+' and '%' so serveSocket resolves exact disk files.
            val plusMount = origin.mount(siteDir, "a+b.html")
            assertTrue(plusMount.entryUrl.endsWith("/a%2Bb.html"))
            assertNotNull(LocalProjectSecurity.resolveAsset(siteDir, "a%2Bb.html"))
            val percentMount = origin.mount(siteDir, "100%.html")
            assertTrue(percentMount.entryUrl.endsWith("/100%25.html"))
            assertNotNull(LocalProjectSecurity.resolveAsset(siteDir, "100%25.html"))
            val encodedSpaceMount = origin.mount(siteDir, "foo%20bar.html")
            assertTrue(encodedSpaceMount.entryUrl.endsWith("/foo%2520bar.html"))
            assertNotNull(LocalProjectSecurity.resolveAsset(siteDir, "foo%2520bar.html"))

            // Blocked patterns & oversized HTML rejected across HTTP and disk entry resolvers.
            assertNull(LocalProjectSecurity.resolveAsset(siteDir, "file:index.html"))
            assertNull(LocalProjectSecurity.resolveAsset(siteDir, "foo/bar?a=.html"))
            assertNull(LocalProjectSecurity.resolveAsset(siteDir, "foo/bar%3fa=.html"))
            assertNull(LocalProjectSecurity.resolveAsset(siteDir, "%252e%252e/outside.html"))
            assertNull(LocalProjectSecurity.resolveAsset(siteDir, "credentials.html"))
            assertNull(LocalProjectSecurity.resolveDiskAsset(siteDir, "huge.html"))
            assertNull(resolveWorkspaceHtmlEntry(oversizedFile.path))
            assertNull(resolveWorkspaceHtmlEntry(siteDir.path, "credentials.html"))
            assertNull(resolveWorkspaceHtmlEntry(siteDir.path, "file:index.html"))
            assertNull(resolveWorkspaceHtmlEntry(siteDir.path, "%252e%252e/outside.html"))

            // Intra-root symlinks to .env/credentials.json/server.key and escaping symlinks MUST fail closed.
            val symlinks =
                listOf(
                    "link-env.html" to envFile,
                    "link-creds.html" to credsFile,
                    "link-key.html" to keyFile,
                    "escape.html" to outsideFile,
                )
            for ((name, target) in symlinks) {
                val link = File(siteDir, name)
                val created =
                    try {
                        Files.createSymbolicLink(link.toPath(), target.toPath())
                        true
                    } catch (_: UnsupportedOperationException) {
                        false
                    } catch (_: IOException) {
                        false
                    } catch (_: SecurityException) {
                        false
                    }
                if (created) {
                    assertNull("Symlink $name must be blocked by resolveAsset", LocalProjectSecurity.resolveAsset(siteDir, name))
                    assertNull("Symlink $name must be blocked by resolveDiskAsset", LocalProjectSecurity.resolveDiskAsset(siteDir, name))
                    assertNull("Symlink $name must be blocked by resolveWorkspaceHtmlEntry", resolveWorkspaceHtmlEntry(link.path))
                }
            }
        } finally {
            origin.stop()
            tempBase.deleteRecursively()
        }
    }

    @Test
    fun workspacePreviewProvenanceAcceptsMatchingDraftAndRejectsMismatchOrNull() {
        val matchingDraft = prov("https://srv-a.example.com", "acct-1", "bot-alpha", "sess-1")
        val routeKey = prov("https://srv-a.example.com/", "acct-1", "bot-alpha", "sess-1").sessionScopeKey
        val dialogKey = matchingDraft.sessionScopeKey

        assertTrue(
            matchesWorkspacePreviewProvenance(
                routePreviewScopeKey = routeKey,
                activeDialogScopeKey = dialogKey,
                sessionBotProfile = "bot-alpha",
                ownerProfile = "bot-alpha",
                localDraftProvenance = matchingDraft,
            ),
        )

        // Rejects null or incomplete LocalWebDraft provenance (fail-closed)
        assertFalse(
            matchesWorkspacePreviewProvenance(
                routePreviewScopeKey = routeKey,
                activeDialogScopeKey = dialogKey,
                sessionBotProfile = "bot-alpha",
                ownerProfile = "bot-alpha",
                localDraftProvenance = null,
            ),
        )
        assertFalse(
            matchesWorkspacePreviewProvenance(
                routePreviewScopeKey = routeKey,
                activeDialogScopeKey = dialogKey,
                sessionBotProfile = "bot-alpha",
                ownerProfile = "bot-alpha",
                localDraftProvenance = matchingDraft.copy(sessionId = "   "),
            ),
        )

        // Rejects mismatched server, account, bot, session, active dialog, and route key
        val mismatches =
            listOf(
                prov("https://srv-b.example.com", "acct-1", "bot-alpha", "sess-1"),
                prov("https://srv-a.example.com", "acct-2", "bot-alpha", "sess-1"),
                prov("https://srv-a.example.com", "acct-1", "bot-beta", "sess-1"),
                prov("https://srv-a.example.com", "acct-1", "bot-alpha", "sess-2"),
            )
        for (draft in mismatches) {
            assertFalse(
                "Mismatched draft $draft must be rejected",
                matchesWorkspacePreviewProvenance(
                    routePreviewScopeKey = routeKey,
                    activeDialogScopeKey = dialogKey,
                    sessionBotProfile = "bot-alpha",
                    ownerProfile = "bot-alpha",
                    localDraftProvenance = draft,
                ),
            )
        }
        assertFalse(
            matchesWorkspacePreviewProvenance(
                routePreviewScopeKey = null,
                activeDialogScopeKey = dialogKey,
                sessionBotProfile = "bot-alpha",
                ownerProfile = "bot-alpha",
                localDraftProvenance = matchingDraft,
            ),
        )
        assertFalse(
            matchesWorkspacePreviewProvenance(
                routePreviewScopeKey = "",
                activeDialogScopeKey = dialogKey,
                sessionBotProfile = "bot-alpha",
                ownerProfile = "bot-alpha",
                localDraftProvenance = matchingDraft,
            ),
        )
        assertFalse(
            matchesWorkspacePreviewProvenance(
                routePreviewScopeKey = routeKey,
                activeDialogScopeKey = prov("https://srv-a.example.com", "acct-1", "bot-alpha", "sess-other").sessionScopeKey,
                sessionBotProfile = "bot-alpha",
                ownerProfile = "bot-alpha",
                localDraftProvenance = matchingDraft,
            ),
        )
        assertFalse(
            matchesWorkspacePreviewProvenance(
                routePreviewScopeKey = routeKey,
                activeDialogScopeKey = dialogKey,
                sessionBotProfile = "bot-beta",
                ownerProfile = "bot-alpha",
                localDraftProvenance = matchingDraft,
            ),
        )
    }
}
