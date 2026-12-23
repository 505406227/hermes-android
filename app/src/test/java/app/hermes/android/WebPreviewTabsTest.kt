package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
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
}
