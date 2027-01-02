package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebCommentModeTest {
    private val defaultViewport = WebCommentViewport(width = 390f, height = 844f, scrollX = 0f, scrollY = 120f, devicePixelRatio = 3f)

    private fun provenance(
        server: String = "srv-a",
        account: String = "acct-1",
        bot: String = "bot-alpha",
        session: String = "sess-1",
    ) = WebPreviewProvenance(
        serverId = server,
        accountKey = account,
        botProfile = bot,
        sessionId = session,
        sourceLabel = "Landing Preview",
        sourcePath = "/workspace/site/index.html",
    )

    private fun pageContext(
        url: String = "https://preview.example.com/app",
        prov: WebPreviewProvenance = provenance(),
    ) = WebPageContext(
        url = url,
        title = "Landing Page",
        viewport = defaultViewport,
        origin = "https://preview.example.com",
        isLocalProject = false,
        provenance = prov,
    )

    private fun elementDraft(
        selector: String,
        tag: String = "h1",
        text: String = "Hero Title",
        note: String = "Tighten heading spacing",
        rect: WebCommentRect = WebCommentRect(16f, 48f, 320f, 52f),
        cropBytes: ByteArray? = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47),
        css: Map<String, String> = mapOf("font-size" to "28px", "margin" to "16px 0"),
    ): WebCommentDraft {
        val ctx = pageContext()
        val id =
            WebCommentRedactor.compactIdentity(
                WebElementSnapshot(
                    tag = tag,
                    selector = selector,
                    domPath = "body > main > $selector",
                    html = "<$tag class=\"title\">$text</$tag>",
                    text = text,
                    css = css,
                ),
            )
        return WebCommentDraft(
            kind = WebCommentPinKind.ELEMENT,
            rect = rect,
            pageRect = defaultViewport.toPageRect(rect),
            identity = id,
            crop =
                cropBytes?.let {
                    WebCommentCropMetadata(
                        rect = rect,
                        paddedRect = rect.padded(),
                        viewport = defaultViewport,
                        cropWidthPx = 344,
                        cropHeightPx = 76,
                        imageBytes = it,
                    )
                },
            pageContext = ctx,
            note = note,
        )
    }

    @Test
    fun addingAndDeletingPinsPreservesRemainingNumbersWithoutRenumbering() {
        val store = WebCommentSessionStore(clock = { 1000L })
        val scope = provenance().scopeForTab("tab-1")

        store.startDraft(scope, elementDraft("header>h1", note = "Fix title"))
        val p1 = store.saveDraft(scope)!!
        store.startDraft(scope, elementDraft("main>section.card>p", tag = "p", text = "Body", note = "Increase contrast"))
        val p2 = store.saveDraft(scope)!!
        store.startDraft(scope, elementDraft("footer>a", tag = "a", text = "Docs", note = "Fix link color"))
        val p3 = store.saveDraft(scope)!!

        assertEquals(
            listOf(1, 2, 3),
            store
                .stateFor(scope)
                .stack.pins
                .map { it.number },
        )
        assertEquals(4, store.stateFor(scope).stack.nextNumber)

        // Delete pin #2 — pins #1 and #3 MUST retain their exact numbers!
        store.deletePin(scope, p2.id)
        val afterDelete = store.stateFor(scope).stack
        assertEquals(listOf(1, 3), afterDelete.pins.map { it.number })
        assertEquals(4, afterDelete.nextNumber)

        // Next pin gets #4, never reuses #2
        store.startDraft(scope, elementDraft("main>button.cta", tag = "button", text = "Buy", note = "Round corners"))
        val p4 = store.saveDraft(scope)!!
        assertEquals(4, p4.number)
        assertEquals(
            listOf(1, 3, 4),
            store
                .stateFor(scope)
                .stack.pins
                .map { it.number },
        )

        // Editing pin #3 preserves its number #3
        store.beginEditPin(scope, p3.id)
        val updatedP3 = store.saveDraft(scope, noteOverride = "Use accent color for footer link")!!
        assertEquals(3, updatedP3.number)
        assertEquals("Use accent color for footer link", updatedP3.note)
        assertEquals(
            listOf(1, 3, 4),
            store
                .stateFor(scope)
                .stack.pins
                .map { it.number },
        )

        // Flushing pins to composer clears active pins while keeping nextNumber monotonic
        var handedOff: WebCommentHandoffPayload? = null
        val ports =
            WebCommentComposerPorts { payload ->
                handedOff = payload
                true
            }
        val result = store.handoffToComposer(scope, ports)
        assertNotNull(result)
        assertFalse(result!!.autoSent)
        assertEquals(listOf(1, 3, 4), handedOff!!.attachments.map { it.pinNumber })
        assertTrue(
            store
                .stateFor(scope)
                .stack.pins
                .isEmpty(),
        )
        assertEquals(5, store.stateFor(scope).stack.nextNumber)

        // New pin after flush gets #5
        store.startDraft(scope, elementDraft("header>img", tag = "img", text = "", note = "Align logo"))
        val p5 = store.saveDraft(scope)!!
        assertEquals(5, p5.number)
        assertEquals(1, p1.number)
    }

    @Test
    fun annotationsAreStrictlyIsolatedAcrossSessionsTabsBotsAccountsAndServers() {
        val store = WebCommentSessionStore()
        val s1t1 = provenance("srv-a", "acct-1", "bot-1", "sess-1").scopeForTab("tab-1")
        val s1t2 = provenance("srv-a", "acct-1", "bot-1", "sess-1").scopeForTab("tab-2")
        val s2t1 = provenance("srv-a", "acct-1", "bot-1", "sess-2").scopeForTab("tab-1")
        val otherBot = provenance("srv-a", "acct-1", "bot-2", "sess-1").scopeForTab("tab-1")
        val otherAcct = provenance("srv-a", "acct-2", "bot-1", "sess-1").scopeForTab("tab-1")
        val otherSrv = provenance("srv-b", "acct-1", "bot-1", "sess-1").scopeForTab("tab-1")

        store.startDraft(s1t1, elementDraft("h1", note = "Session 1 Tab 1"))
        store.saveDraft(s1t1)
        store.startDraft(s1t2, elementDraft("h2", note = "Session 1 Tab 2"))
        store.saveDraft(s1t2)
        store.startDraft(s2t1, elementDraft("h3", note = "Session 2 Tab 1"))
        store.saveDraft(s2t1)

        assertEquals(1, store.pinCount(s1t1))
        assertEquals(1, store.pinCount(s1t2))
        assertEquals(1, store.pinCount(s2t1))
        assertEquals(0, store.pinCount(otherBot))
        assertEquals(0, store.pinCount(otherAcct))
        assertEquals(0, store.pinCount(otherSrv))

        // Clearing session 1 removes s1t1 and s1t2, leaving s2t1 intact
        store.clearSession(provenance("srv-a", "acct-1", "bot-1", "sess-1"))
        assertEquals(0, store.pinCount(s1t1))
        assertEquals(0, store.pinCount(s1t2))
        assertEquals(1, store.pinCount(s2t1))
    }

    @Test
    fun redactsPasswordsHiddenInputsTokensSecretAttrsAndTiedPasswordEchoes() {
        // 1. Password box
        val pwSnapshot =
            WebElementSnapshot(
                tag = "input",
                selector = "form>input#pw",
                inputType = "password",
                html = """<input id="pw" type="password" value="Hunter2!" autocomplete="current-password">""",
                text = "Hunter2!",
                attributes = mapOf("type" to "password", "value" to "Hunter2!", "autocomplete" to "current-password"),
            )
        val pwId = WebCommentRedactor.compactIdentity(pwSnapshot)
        assertFalse(pwId.html.contains("Hunter2!"))
        assertTrue(pwId.html.contains("[redacted]"))
        assertEquals("[redacted]", pwId.text)

        // 2. Show-password toggle turned input into type="text", remembered via wasPassword
        val toggledPw =
            WebElementSnapshot(
                tag = "input",
                selector = "form>input#pw",
                inputType = "text",
                wasPassword = true,
                html = """<input id="pw" type="text" value="MyVisiblePass99" data-preview="MyVisiblePass99">""",
                text = "MyVisiblePass99",
                attributes = mapOf("type" to "text"),
            )
        val toggledId = WebCommentRedactor.compactIdentity(toggledPw)
        assertEquals("[redacted]", toggledId.text)
        assertFalse("Toggled password value leaked in HTML: ${toggledId.html}", toggledId.html.contains("MyVisiblePass99"))
        assertTrue(toggledId.html.contains("[redacted]"))

        // 2b. Nested & truncated data-secret elements MUST redact entire subtree
        val nestedSecret =
            """<section><div data-secret><span>pub</span>NESTED_SECRET<div>DEEP_SECRET</div></div><p>ok</p></section>"""
        val redactedNested = WebCommentRedactor.redactHtmlMarkup(nestedSecret)
        assertFalse(redactedNested.contains("NESTED_SECRET"))
        assertFalse(redactedNested.contains("DEEP_SECRET"))
        assertFalse(redactedNested.contains("pub"))
        assertTrue(redactedNested.contains("<p>ok</p>"))

        val truncatedSecret = """<div data-secret><span>part</span>TRUNCATED_TAIL_SECRET"""
        val redactedTruncated = WebCommentRedactor.redactHtmlMarkup(truncatedSecret)
        assertFalse(redactedTruncated.contains("TRUNCATED_TAIL_SECRET"))
        assertTrue(redactedTruncated.contains("[redacted]"))

        // 3. Hidden CSRF token + data-api-key + secret textarea + secret select + inline bearer
        val containerHtml =
            """<form data-api-key="sk_live_abcdefghijklmno" data-secret="true">
                <input type="hidden" name="csrf_token" value="csrf_secret_987">
                <input name="userPassword" value="camelPass77">
                <input name="user_token" value="tok_live_112233">
                <textarea id="private_key">-----BEGIN RSA PRIVATE KEY-----
MIIEowIBAAKCAQEA
-----END RSA PRIVATE KEY-----</textarea>
                <select name="auth_session"><option>sess_secret_xyz</option></select>
                <span class="hint" data-authToken="camelTok88">Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig</span>
            </form>"""
        val redactedHtml = WebCommentRedactor.redactHtmlMarkup(containerHtml, tiedSecrets = listOf("Hunter2!"))
        val expectedLeaks =
            listOf(
                "sk_live_abcdefghijklmno",
                "csrf_secret_987",
                "camelPass77",
                "camelTok88",
                "tok_live_112233",
                "MIIEowIBAAKCAQEA",
                "sess_secret_xyz",
                "eyJhbGciOiJIUzI1NiJ9",
            )
        for (secret in expectedLeaks) {
            assertFalse("Secret leaked: $secret in $redactedHtml", redactedHtml.contains(secret))
        }
        assertTrue(redactedHtml.contains("[redacted]"))

        // 4. Tied label mirroring password field
        val labelText = WebCommentRedactor.redactText("Entered password: Hunter2!", tiedSecrets = listOf("Hunter2!"))
        assertFalse(labelText.contains("Hunter2!"))
        assertTrue(labelText.contains("[redacted]"))
    }

    @Test
    fun redactsUrlCredentialsAndSecretQueryParametersWhilePreservingSafeParams() {
        val raw = "https://alice:topsecret@app.example.com/dashboard?tab=metrics&token=abc123&api_key=sk_999&sort=asc#access_token=xyz"
        val clean = WebCommentRedactor.redactUrl(raw)
        assertFalse(clean.contains("alice:topsecret"))
        assertFalse(clean.contains("abc123"))
        assertFalse(clean.contains("sk_999"))
        assertFalse(clean.contains("access_token=xyz"))
        assertTrue(clean.contains("tab=metrics"))
        assertTrue(clean.contains("sort=asc"))
        assertTrue(clean.contains("token=[redacted]"))
        assertTrue(clean.contains("api_key=[redacted]"))
    }

    @Test
    fun compactIdentityCuratesLayoutStylesAndBoundsMarkupTo600Chars() {
        val longHtml = "<div class=\"card\">" + "<span>item</span>".repeat(80) + "</div>"
        val snap =
            WebElementSnapshot(
                tag = "DIV",
                selector = "main>section.grid>div.card",
                html = longHtml,
                text = "   Hello    World   ",
                css =
                    mapOf(
                        "display" to "flex",
                        "flexDirection" to "column",
                        "gap" to "12px",
                        "margin" to "0px",
                        "transform" to "none",
                        "line-height" to "normal",
                        "width" to "auto",
                        "cursor" to "pointer",
                        "animation-name" to "fade",
                    ),
            )
        val id = WebCommentRedactor.compactIdentity(snap)
        assertEquals("div", id.tag)
        assertEquals("Hello World", id.text)
        assertTrue(id.html.length <= WebCommentTokens.HTML_BUDGET)
        assertTrue(id.html.startsWith("<div class=\"card\">"))
        assertTrue(id.html.endsWith("…"))
        assertEquals(mapOf("display" to "flex", "flex-direction" to "column", "gap" to "12px"), id.css)
    }

    @Test
    fun structuralRegionGroupingSplitsDisjointRegionsRefinesDeepMainFlattensNestedAndSeparatesAreas() {
        val store = WebCommentSessionStore()
        val scope = provenance().scopeForTab("tab-group")

        // 1. Two items inside hero (parent + child) -> should stay grouped together
        store.startDraft(scope, elementDraft("body>main>section.hero", tag = "section", text = "Hero", note = "Add top padding"))
        store.saveDraft(scope)
        store.startDraft(scope, elementDraft("body>main>section.hero>h1", tag = "h1", text = "Welcome", note = "Larger font"))
        store.saveDraft(scope)
        // 2. Two items inside pricing
        store.startDraft(scope, elementDraft("body>main>section.pricing>div.card>h2", tag = "h2", text = "Pro", note = "Bold price"))
        store.saveDraft(scope)
        store.startDraft(
            scope,
            elementDraft("body>main>section.pricing>div.card>button", tag = "button", text = "Start", note = "Accent bg"),
        )
        store.saveDraft(scope)
        // 3. One item in footer
        store.startDraft(scope, elementDraft("body>footer>nav>a", tag = "a", text = "Privacy", note = "Fix alignment"))
        store.saveDraft(scope)
        // 4. One unanchored area pick (no element identity)
        val areaRect = WebCommentRect(20f, 300f, 200f, 120f)
        store.startDraft(
            scope,
            WebCommentDraft(
                kind = WebCommentPinKind.AREA,
                rect = areaRect,
                pageRect = defaultViewport.toPageRect(areaRect),
                identity = null,
                crop = null,
                pageContext = pageContext(),
                note = "Whole empty gap feels too tall",
            ),
        )
        store.saveDraft(scope)

        val payload = store.prepareComposerHandoff(scope, pageContext())!!
        assertEquals(6, payload.pinCount)
        assertFalse(payload.autoSent)
        // Expect 4 distinct region groups: section.hero (#1,#2), section.pricing (#3,#4), footer (#5), unanchored (#6)
        assertEquals(4, payload.groups.size)
        assertEquals(listOf(1, 2), payload.groups[0].items.map { it.number })
        assertEquals(listOf(3, 4), payload.groups[1].items.map { it.number })
        assertEquals(listOf(5), payload.groups[2].items.map { it.number })
        assertEquals(listOf(6), payload.groups[3].items.map { it.number })
        assertEquals("", payload.groups[3].label)

        // Verify prompt contains region headings and structured metadata
        assertTrue(payload.promptText.contains("Group 1 —"))
        assertTrue(payload.promptText.contains("Group 4 — Unanchored (dragged areas)"))
        assertTrue(payload.promptText.contains("Comment 1"))
        assertTrue(payload.promptText.contains("Selector: body>main>section.hero>h1"))
        assertTrue(payload.promptText.contains("Styles: font-size: 28px; margin: 16px 0"))
        assertTrue(payload.promptText.contains("Note: Whole empty gap feels too tall"))
        assertTrue(payload.promptText.contains("Source: /workspace/site/index.html"))
    }

    @Test
    fun savingAndComposerHandoffNeverAutoSendAndPreservePinsIfRejected() {
        val store = WebCommentSessionStore()
        val scope = provenance().scopeForTab("tab-safe")
        var autoSendCounter = 0

        store.startDraft(scope, elementDraft("main>h1", note = "Change title"))
        val pin = store.saveDraft(scope)
        assertNotNull(pin)
        assertEquals(0, autoSendCounter)

        // Rejected handoff must NOT lose pins
        val rejected =
            store.handoffToComposer(
                scope,
                WebCommentComposerPorts { false },
            )
        assertNull(rejected)
        assertEquals(1, store.pinCount(scope))

        // Accepted handoff inserts prompt + crop attachment without sending
        var attachedPrompt = ""
        var attachedNames = emptyList<String>()
        val accepted =
            store.handoffToComposer(
                scope,
                WebCommentComposerPorts { payload ->
                    attachedPrompt = payload.promptText
                    attachedNames = payload.attachments.map { it.fileName }
                    true
                },
            )
        assertNotNull(accepted)
        assertFalse(accepted!!.autoSent)
        assertEquals(0, autoSendCounter)
        assertEquals(listOf("Comment_1.png"), attachedNames)
        assertTrue(attachedPrompt.contains("Comment 1"))
        assertTrue(attachedPrompt.contains("Image 1 marks the target in blue."))
        assertEquals(0, store.pinCount(scope))
        assertEquals(2, store.stateFor(scope).stack.nextNumber)
    }

    @Test
    fun pinchAndDragRangeAdjustmentClampsWithinViewportBounds() {
        val rect = WebCommentRect(100f, 200f, 120f, 80f)
        val expanded = rect.adjustedByPinchAndDrag(panX = 20f, panY = -10f, scale = 1.5f, viewportWidth = 390f, viewportHeight = 844f)
        assertEquals(180f, expanded.width, 0.1f)
        assertEquals(120f, expanded.height, 0.1f)
        assertEquals(90f, expanded.x, 0.1f)
        assertEquals(170f, expanded.y, 0.1f)

        // Dragging past left/top clamps cleanly inside [0, viewport]
        val clamped = rect.adjustedByPinchAndDrag(panX = -500f, panY = -500f, scale = 1f, viewportWidth = 390f, viewportHeight = 844f)
        assertEquals(0f, clamped.x, 0.01f)
        assertEquals(0f, clamped.y, 0.01f)
    }

    @Test
    fun bridgeProtocolDecodesAndHostRedactsEventsAndComputesCropPixelBounds() {
        val eventJson =
            JSONObject()
                .put("type", "pick-element")
                .put("pageTitle", "Login")
                .put("pageUrl", "https://demo.example.com/login?token=secret99&view=compact")
                .put(
                    "viewport",
                    JSONObject()
                        .put("width", 400.0)
                        .put("height", 800.0)
                        .put("scrollX", 0.0)
                        .put("scrollY", 50.0)
                        .put("devicePixelRatio", 3.0),
                ).put(
                    "rect",
                    JSONObject()
                        .put("x", 20.0)
                        .put("y", 40.0)
                        .put("width", 200.0)
                        .put("height", 50.0),
                ).put(
                    "identity",
                    JSONObject()
                        .put("tag", "input")
                        .put("selector", "form>input#pass")
                        .put("domPath", "body > main > form > input#pass")
                        .put("html", """<input id="pass" type="password" value="raw_pw_leak">""")
                        .put("text", "raw_pw_leak")
                        .put("wasPassword", true)
                        .put("css", JSONObject().put("font-size", "16px").put("margin", "0px")),
                )

        val decoded = WebCommentBridgeProtocol.decodeEvent(eventJson) as WebCommentBridgeEvent.PickElement
        assertFalse(decoded.pageUrl.contains("secret99"))
        assertTrue(decoded.pageUrl.contains("view=compact"))
        assertFalse(decoded.identity.html.contains("raw_pw_leak"))
        assertEquals("[redacted]", decoded.identity.text)
        assertEquals(mapOf("font-size" to "16px"), decoded.identity.css)

        // Reposition decoding
        val repoJson =
            JSONObject()
                .put("type", "reposition")
                .put("viewport", JSONObject().put("width", 400.0).put("height", 800.0))
                .put(
                    "pins",
                    JSONArray().put(
                        JSONObject()
                            .put("number", 3)
                            .put(
                                "rect",
                                JSONObject()
                                    .put("x", 10.0)
                                    .put("y", 25.0)
                                    .put("width", 100.0)
                                    .put("height", 40.0),
                            ),
                    ),
                )
        val repo = WebCommentBridgeProtocol.decodeEvent(repoJson) as WebCommentBridgeEvent.Reposition
        assertEquals(25f, repo.pinPositions[3]!!.first.y, 0.01f)

        // Crop bounds calculation on 1200x2400 bitmap (3x scale of 400x800 viewport)
        val crop =
            WebCommentBridgeProtocol.computeCropBoundsPx(
                rect = WebCommentRect(20f, 40f, 200f, 50f),
                viewport = WebCommentViewport(400f, 800f, devicePixelRatio = 3f),
                bitmapWidth = 1200,
                bitmapHeight = 2400,
                padCssPx = 12f,
            )!!
        assertEquals(24, crop.left) // (20 - 12) * 3
        assertEquals(84, crop.top) // (40 - 12) * 3
        assertEquals(672, crop.width) // (200 + 24) * 3
        assertEquals(222, crop.height) // (50 + 24) * 3
        assertEquals(36f, crop.highlightLeft, 0.5f)
        assertEquals(36f, crop.highlightTop, 0.5f)
    }

    @Test
    fun staleAsyncCropCannotOverwriteUserAdjustmentAndParentExpandPreservesEditState() {
        val store = WebCommentSessionStore(clock = { 3000L })
        val scope = provenance().scopeForTab("tab-race")
        val initialRect = WebCommentRect(10f, 20f, 100f, 40f)
        val adjustedRect = WebCommentRect(30f, 50f, 160f, 80f)
        val staleCrop =
            WebCommentCropMetadata(
                rect = initialRect,
                paddedRect = initialRect.padded(),
                viewport = defaultViewport,
                imageBytes = byteArrayOf(1, 2, 3),
            )
        val freshCrop =
            WebCommentCropMetadata(
                rect = adjustedRect,
                paddedRect = adjustedRect.padded(),
                viewport = defaultViewport,
                imageBytes = byteArrayOf(4, 5, 6),
            )

        // Start draft, then user pinch/drags rect before async crop finishes
        val s1 = store.startDraft(scope, elementDraft("main>h1", note = "Title note", rect = initialRect, cropBytes = null))
        val draftId = s1.draft!!.draftId
        store.adjustDraftRect(scope, adjustedRect, defaultViewport.toPageRect(adjustedRect))
        // Stale crop for initialRect MUST be rejected
        assertFalse(store.attachDraftCropIfMatching(scope, draftId, initialRect, staleCrop))
        assertEquals(adjustedRect, store.stateFor(scope).draft!!.rect)
        assertNull(store.stateFor(scope).draft!!.crop)
        // Matching crop for adjustedRect succeeds
        assertTrue(store.attachDraftCropIfMatching(scope, draftId, adjustedRect, freshCrop))
        assertEquals(freshCrop, store.stateFor(scope).draft!!.crop)

        // Save pin #1, begin editing it, then expand to parent element -> note & editingPinId preserved!
        val pin1 = store.saveDraft(scope)!!
        assertEquals(1, pin1.number)
        store.beginEditPin(scope, pin1.id)
        val parentRect = WebCommentRect(0f, 10f, 360f, 120f)
        val parentIdentity =
            WebCommentRedactor.compactIdentity(
                WebElementSnapshot(tag = "header", selector = "body>header", text = "Header"),
            )
        store.replaceDraftTarget(
            scope = scope,
            kind = WebCommentPinKind.ELEMENT,
            rect = parentRect,
            pageRect = defaultViewport.toPageRect(parentRect),
            identity = parentIdentity,
            pageContext = pageContext(),
        )
        val editedDraft = store.stateFor(scope).draft!!
        assertEquals(pin1.id, editedDraft.editingPinId)
        assertEquals("Title note", editedDraft.note)
        assertEquals("body>header", editedDraft.identity!!.selector)

        val savedEdit = store.saveDraft(scope)!!
        assertEquals(1, savedEdit.number)
        assertEquals(1, store.pinCount(scope))
        assertEquals("Title note", savedEdit.note)
    }

    @Test
    fun unverifiedPreviewsNeverTouchHostStoreAndNeverCollideAcrossInstances() {
        val hostStore = WebCommentSessionStore()
        val fallbackA = WebCommentSessionStore()
        val fallbackB = WebCommentSessionStore()
        val sameUrlDigest = phoneTextDigest("https://preview.example.com/shared")

        val scopeA =
            resolvePreviewCommentScope(
                verifiedProvenance = null,
                hostStore = hostStore,
                fallbackStore = fallbackA,
                instanceNonce = "nonce-a",
                tabPrefix = "dialog",
                targetDigest = sameUrlDigest,
                sourceLabel = "Shared URL",
            )
        val scopeB =
            resolvePreviewCommentScope(
                verifiedProvenance = null,
                hostStore = hostStore,
                fallbackStore = fallbackB,
                instanceNonce = "nonce-b",
                tabPrefix = "dialog",
                targetDigest = sameUrlDigest,
                sourceLabel = "Shared URL",
            )

        assertFalse(scopeA.verified)
        assertFalse(scopeB.verified)
        assertTrue(scopeA.store === fallbackA)
        assertTrue(scopeB.store === fallbackB)
        assertFalse(scopeA.store === hostStore)
        assertFalse(scopeB.store === hostStore)
        assertFalse(scopeA.scope == scopeB.scope)
        assertFalse(scopeA.provenance.sessionScopeKey == scopeB.provenance.sessionScopeKey)

        scopeA.store.startDraft(scopeA.scope, elementDraft("h1", note = "Instance A note"))
        scopeA.store.saveDraft(scopeA.scope)
        scopeB.store.startDraft(scopeB.scope, elementDraft("h1", note = "Instance B note"))
        scopeB.store.saveDraft(scopeB.scope)

        assertEquals(0, hostStore.pinCount(scopeA.scope))
        assertEquals(0, hostStore.pinCount(scopeB.scope))
        assertEquals(1, fallbackA.pinCount(scopeA.scope))
        assertEquals(0, fallbackA.pinCount(scopeB.scope))
        assertEquals(1, fallbackB.pinCount(scopeB.scope))
        assertEquals(0, fallbackB.pinCount(scopeA.scope))

        // Even if two unverified instances share a single fallback store, instanceNonce isolates them.
        val sharedFallback = WebCommentSessionStore()
        val sharedA =
            resolvePreviewCommentScope(
                verifiedProvenance = WebPreviewProvenance("srv-a", "acct-1", "", "sess-1"),
                hostStore = hostStore,
                fallbackStore = sharedFallback,
                instanceNonce = "nonce-blank-a",
                tabPrefix = "web",
                targetDigest = sameUrlDigest,
            )
        val sharedB =
            resolvePreviewCommentScope(
                verifiedProvenance = WebPreviewProvenance("srv-a", "acct-1", "bot-alpha", "   "),
                hostStore = hostStore,
                fallbackStore = sharedFallback,
                instanceNonce = "nonce-blank-b",
                tabPrefix = "web",
                targetDigest = sameUrlDigest,
            )
        assertFalse(sharedA.verified)
        assertFalse(sharedB.verified)
        assertTrue(sharedA.store === sharedFallback)
        assertTrue(sharedB.store === sharedFallback)
        assertFalse(sharedA.scope == sharedB.scope)
        sharedFallback.startDraft(sharedA.scope, elementDraft("p", note = "Blank A"))
        sharedFallback.saveDraft(sharedA.scope)
        assertEquals(1, sharedFallback.pinCount(sharedA.scope))
        assertEquals(0, sharedFallback.pinCount(sharedB.scope))
        assertEquals(0, hostStore.pinCount(sharedA.scope))
    }

    @Test
    fun verifiedPreviewsForDistinctBotsAndSessionsStayIsolatedInHostStore() {
        val hostStore = WebCommentSessionStore()
        val fallback = WebCommentSessionStore()
        val sameUrlDigest = phoneTextDigest("https://preview.example.com/shared")

        val botAlphaSess1 =
            resolvePreviewCommentScope(
                verifiedProvenance = provenance(server = "https://srv-a/", account = "acct-1", bot = "bot-alpha", session = "sess-1"),
                hostStore = hostStore,
                fallbackStore = fallback,
                instanceNonce = "nonce-1",
                tabPrefix = "web",
                targetDigest = sameUrlDigest,
            )
        val botBetaSess1 =
            resolvePreviewCommentScope(
                verifiedProvenance = provenance(server = "https://srv-a", account = "acct-1", bot = "bot-beta", session = "sess-1"),
                hostStore = hostStore,
                fallbackStore = fallback,
                instanceNonce = "nonce-2",
                tabPrefix = "web",
                targetDigest = sameUrlDigest,
            )
        val botAlphaSess2 =
            resolvePreviewCommentScope(
                verifiedProvenance = provenance(server = "https://srv-a", account = "acct-1", bot = "bot-alpha", session = "sess-2"),
                hostStore = hostStore,
                fallbackStore = fallback,
                instanceNonce = "nonce-3",
                tabPrefix = "web",
                targetDigest = sameUrlDigest,
            )

        assertTrue(botAlphaSess1.verified && botBetaSess1.verified && botAlphaSess2.verified)
        assertTrue(botAlphaSess1.store === hostStore)
        assertTrue(botBetaSess1.store === hostStore)
        assertTrue(botAlphaSess2.store === hostStore)

        hostStore.startDraft(botAlphaSess1.scope, elementDraft("h1", note = "Alpha S1"))
        hostStore.saveDraft(botAlphaSess1.scope)
        hostStore.startDraft(botBetaSess1.scope, elementDraft("h1", note = "Beta S1"))
        hostStore.saveDraft(botBetaSess1.scope)

        assertEquals(1, hostStore.pinCount(botAlphaSess1.scope))
        assertEquals(
            "Alpha S1",
            hostStore
                .stateFor(botAlphaSess1.scope)
                .stack.pins
                .single()
                .note,
        )
        assertEquals(1, hostStore.pinCount(botBetaSess1.scope))
        assertEquals(
            "Beta S1",
            hostStore
                .stateFor(botBetaSess1.scope)
                .stack.pins
                .single()
                .note,
        )
        assertEquals(0, hostStore.pinCount(botAlphaSess2.scope))
        assertEquals(0, fallback.pinCount(botAlphaSess1.scope))

        // Re-resolving the same verified server/account/bot/session without trailing slash hits the exact same scope.
        val botAlphaSess1Reopened =
            resolvePreviewCommentScope(
                verifiedProvenance = provenance(server = "https://srv-a", account = "acct-1", bot = "bot-alpha", session = "sess-1"),
                hostStore = hostStore,
                fallbackStore = fallback,
                instanceNonce = "nonce-4",
                tabPrefix = "web",
                targetDigest = sameUrlDigest,
            )
        assertEquals(botAlphaSess1.scope, botAlphaSess1Reopened.scope)
        assertEquals(1, hostStore.pinCount(botAlphaSess1Reopened.scope))
    }
}
