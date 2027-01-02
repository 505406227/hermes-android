package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideVisualTest {
    private val display = GuideVisualBox(0, 0, 1080, 2200)
    private val content = GuideVisualBox(0, 88, 1080, 2100)
    private val panel = GuideVisualBox(20, 130, 1060, 2070)
    private val localPanel = GuideVisualBox(0, 0, 1040, 1940)
    private val selection = GuideVisualBox(50, 180, 240, 320)
    private val geometry = GuideVisualGeometry(display, content, panel, panel, localPanel, 0)
    private val page = GuideWindow("store", 7)
    private val grant = GuideGrant(apps = setOf("store"), controls = setOf("store"))

    @Test
    fun onlyProvenWindowCoordinatesCanProduceAnImage() {
        assertEquals(GuideVisualBox(30, 50, 220, 190), geometry.crop(selection, 1040, 1940))
        assertNull(geometry.crop(selection, 1039, 1940))
        assertNull(geometry.crop(selection, 1080, 2200))
        val edgeToEdge = geometry.copy(window = display, root = display, localRoot = display)
        assertEquals(selection, edgeToEdge.crop(selection, 1080, 2200))
        val behindBars = geometry.copy(window = content, root = content, localRoot = content)
        assertEquals(selection, behindBars.crop(selection, 1080, 2200))
        assertNull(behindBars.crop(selection, 1080, 2012))
        assertNull(geometry.copy(localRoot = localPanel.copy(left = 1)).crop(selection, 1040, 1940))
    }

    @Test
    fun neverClipAFullScreenSystemBarOrOffWindowRequestIntoSomethingElse() {
        val full = geometry.copy(window = display, root = display, localRoot = display)
        assertFalse(full.allows(display))
        assertFalse(full.allows(content))
        assertTrue(full.allows(content, viewport = true))
        assertFalse(full.allows(display, viewport = true))
        assertFalse(full.allows(selection, viewport = true))
        assertEquals(content, full.crop(content, display.width, display.height, viewport = true))
        assertNull(full.crop(content, 100, 100, viewport = true))
        assertFalse(full.allows(selection.copy(top = 87)))
        assertFalse(full.allows(selection.copy(bottom = 2101)))
        assertFalse(geometry.allows(panel))
        assertFalse(geometry.allows(selection.copy(left = 19)))
        assertFalse(geometry.allows(selection.copy(right = Int.MAX_VALUE)))
        assertFalse(geometry.allows(selection.copy(top = Int.MIN_VALUE)))
        assertFalse(geometry.allows(selection.copy(right = 50)))
        assertTrue(geometry.allows(selection.copy(top = 130)))
    }

    @Test
    fun dockedImeShrinksViewportWithoutBlockingScreenshotsOrMovingSafeOrigin() {
        val full = geometry.copy(window = display, root = display, localRoot = display)
        val dockedIme = GuideVisualBox(0, 1400, 1080, 2200)
        val withIme = full.copy(imeBounds = dockedIme)
        val expectedVisible = GuideVisualBox(0, 88, 1080, 1400)
        assertEquals(expectedVisible, withIme.visible)
        assertTrue(withIme.allows(expectedVisible, viewport = true))
        assertEquals(expectedVisible, withIme.crop(expectedVisible, display.width, display.height, viewport = true))
        assertFalse(withIme.allows(GuideVisualBox(50, 1300, 200, 1450)))

        // A floating IME does not trim the bottom edge of the viewport.
        val floatingIme = GuideVisualBox(100, 900, 700, 1300)
        assertEquals(content, full.copy(imeBounds = floatingIme).visible)
    }

    @Test
    fun canvasMayHaveNoLabelsAndChatTextDoesNotFalseBlockWhileProtectedScreensFailClosed() {
        assertFalse(unsafeVisualText(emptyList()))
        assertFalse(unsafeVisualText(listOf("What is the size of the device in the picture?", "规格", "下一页")))
        assertFalse(unsafeVisualText(listOf("聊天记录", "不要把密码发给陌生人", "a".repeat(40))))
        assertFalse(unsafeVisualText(listOf("讨论：提交哈希 ${"a1b2c3d4e5".repeat(4)} 与验证码机制", "查看详情")))
        assertFalse(unsafeVisualText(listOf("a".repeat(32))))
        assertFalse(unsafeVisualText(listOf("登录", "更多")))
        for (words in listOf(
            listOf("验", "证", "码"),
            listOf("支\u200B", " 付"),
            listOf("转", "账"),
            listOf("人", "脸"),
            listOf("信用卡"),
            listOf("验证码", "123456"),
            listOf("验证码", "123 456"),
            listOf("1", "2", "3", "4"),
            listOf("one time password", "123456"),
            listOf("１", "２", "３", "４"),
            listOf("private", "security", "code"),
            listOf("指", "纹"),
            listOf("确认支付"),
            listOf("转账"),
            listOf("生物识别"),
            listOf("sk-1234567890abcdef123456"),
            listOf("4111 1111 1111 1111"),
            listOf("助记词"),
            listOf("账", "户", "余", "额"),
            listOf("付", "款", "码"),
            listOf("收", "款", "碼"),
            listOf("证", "件", "号"),
            listOf("实", "名", "认", "证"),
            listOf("安", "全", "验", "证"),
            listOf("登", "錄", "密", "碼"),
            listOf("支", "付", "方", "式"),
            listOf("付", "款", "方", "式"),
            listOf("面", "容"),
            listOf("护", "照"),
            listOf("check", "out"),
            listOf("pass", "port"),
            listOf("长聊天前缀 ".repeat(30) + "sk-1234567890abcdef123456"),
            listOf("长聊天前缀 ".repeat(30) + "4111 1111 1111 1111"),
        )) {
            assertTrue("Expected unsafeVisualText=true for $words", unsafeVisualText(words))
        }
        assertTrue(unsafeVisualText(listOf("验证码"), hasVisibleEditable = true))
        assertFalse(unsafeVisualText(listOf("验证码"), hasVisibleEditable = false))
        assertTrue(unsafeVisualText(listOf("Enter the 6-digit code"), hasVisibleEditable = true))
        assertFalse(unsafeVisualText(listOf("Enter the 6-digit code"), hasVisibleEditable = false))
        assertTrue(isSensitiveToggleLabel("指纹解锁"))
        assertTrue(isSensitiveToggleLabel("自动续费"))
        assertFalse(
            unsafeVisualText(
                listOf("这里是一段非常长的聊天记录正文，超过一百二十个字符后不会因为偶然提到密码或者验证码或者转账等字眼就被当成系统支付确认横幅或敏感认证界面。".repeat(2)),
                hasVisibleEditable = true,
            ),
        )
    }

    @Test
    fun clipToPreservesPartiallyOffScreenNegativeSensitiveBoxes() {
        val offLeft = GuideVisualBox(-120, 200, 180, 320)
        val offTop = GuideVisualBox(40, -50, 280, 90)
        val completelyOutside = GuideVisualBox(-200, -100, -10, -20)
        assertEquals(GuideVisualBox(0, 200, 180, 320), offLeft.clipTo(display))
        assertEquals(GuideVisualBox(40, 0, 280, 90), offTop.clipTo(display))
        assertNull(completelyOutside.clipTo(display))
        assertNull(GuideVisualBox(100, 100, 100, 200).clipTo(display))
    }

    @Test
    fun tileBoundsProducesExactContiguousPartitionsForNonDivisibleDimensions() {
        for (size in listOf(1, 7, 8, 1081, 2399)) {
            val cols = tileBounds(size, VISUAL_TILE_COLS)
            assertEquals(VISUAL_TILE_COLS + 1, cols.size)
            assertEquals(0, cols.first())
            assertEquals(size, cols.last())
            for (i in 0 until VISUAL_TILE_COLS) {
                assertTrue(cols[i] <= cols[i + 1])
            }
            val rows = tileBounds(size, VISUAL_TILE_ROWS)
            assertEquals(VISUAL_TILE_ROWS + 1, rows.size)
            assertEquals(0, rows.first())
            assertEquals(size, rows.last())
            for (i in 0 until VISUAL_TILE_ROWS) {
                assertTrue(rows[i] <= rows[i + 1])
            }
        }
    }

    @Test
    fun regionMatchesPrefersExactElementDigestsAndFallsBackToTiles() {
        val area = GuideVisualBox(0, 0, 400, 800)
        // Starts inside tile row 0 (y < 800 / 24 = 33) so tile 0 overlaps buttonBox for fallback checks.
        val buttonBox = GuideVisualBox(20, 10, 380, 120)
        val totalTiles = VISUAL_TILE_COLS * VISUAL_TILE_ROWS
        val tilesA = List(totalTiles) { "a" }
        val tilesB = List(totalTiles) { if (it == 0) "b" else "a" }

        val seen = PhonePixels(area, 400, 800, "fullA", emptyList(), tilesA, elementDigests = mapOf(buttonBox to "btn-exact"))
        val siblingTick =
            PhonePixels(area, 400, 800, "fullB", emptyList(), tilesB, elementDigests = mapOf(buttonBox to "btn-exact"))
        val buttonChanged =
            PhonePixels(area, 400, 800, "fullC", emptyList(), tilesA, elementDigests = mapOf(buttonBox to "btn-other"))
        val noExactDigest = PhonePixels(area, 400, 800, "fullB", emptyList(), tilesB)

        // Exact element digest ignores neighboring streaming text that dirtied tile 0.
        assertTrue(seen.regionMatches(siblingTick, buttonBox))
        // Even a single changed pixel inside the button fails closed despite matching tiles.
        assertFalse(seen.regionMatches(buttonChanged, buttonBox))
        // Missing exact digest on either side falls back to tile digests and rejects dirty tile 0.
        assertFalse(seen.regionMatches(noExactDigest, buttonBox))
        assertFalse(noExactDigest.regionMatches(seen, buttonBox))
        assertTrue(seen.regionMatches(PhonePixels(area, 400, 800, "fullA", emptyList(), tilesA), buttonBox))
    }

    @Test
    fun allowDailyClickableLinesWhileBlockingHighRiskTargets() {
        val text = GuideVisualBox(22, 12, 110, 38)
        val button = GuideVisualHit("规格", text)
        val save = GuideVisualHit("保存", text)
        assertSame(button, visualTapTarget(selection, 22, 12, listOf(button)))
        assertSame(button, visualTapTarget(selection, 109, 37, listOf(button)))
        assertSame(save, visualTapTarget(selection, 50, 20, listOf(save)))
        assertNull(visualTapTarget(selection, 110, 12, listOf(button)))
        assertNull(visualTapTarget(selection, -1, 12, listOf(button)))
        assertNull(visualTapTarget(selection, 26, 13, emptyList()))
        assertNull(visualTapTarget(selection, 24, 13, listOf(button, GuideVisualHit("下一页", text))))
        assertNull(visualTapTarget(selection, 24, 13, listOf(GuideVisualHit("规格", text.copy(right = 191)))))
        for (label in listOf("规格", "下一页", "下一 页", "Next Page", "ＳＰＥＣＳ", "保存", "确认", "发送", "分享", "跳过", "启用")) {
            assertTrue(
                "Expected clickable OCR target: $label",
                visualTapTarget(selection, 24, 13, listOf(GuideVisualHit(label, text))) != null,
            )
        }
        for (label in listOf(
            "继续支付",
            "规格 · 购买",
            "删除",
            "Allow",
            "授权",
            "配对",
            "转账",
            "Reset",
            "自动续费",
            "Face ID",
            "USB debugging",
            "Diagnostics",
            "",
        )) {
            assertNull("Expected blocked OCR target: $label", visualTapTarget(selection, 24, 13, listOf(GuideVisualHit(label, text))))
        }
    }

    @Test
    fun evidenceWindowSecurityCheckIgnoresDynamicTreeTextAndChecksBoundsRotationAndRedactedBoxes() {
        val owner = GuideVisualOwner(page, Any())
        val boxB = GuideVisualBox(300, 400, 500, 480)
        val base = GuideVisualEvidence(owner, geometry, "tree-hash-1", viewport = true, redactedBoxes = listOf(selection, boxB))
        val updatedText = base.copy(tree = "tree-hash-2")
        val reorderedRedacted = base.copy(redactedBoxes = listOf(boxB, selection, boxB))
        val addedRedacted = base.copy(redactedBoxes = listOf(selection, boxB, GuideVisualBox(10, 10, 40, 40)))
        val movedRedacted = base.copy(redactedBoxes = listOf(selection.copy(top = selection.top + 1), boxB))
        val rotated = base.copy(geometry = geometry.copy(rotation = 1))
        val differentOwner = base.copy(owner = GuideVisualOwner(page, Any()))
        val resized = base.copy(geometry = geometry.copy(content = content.copy(bottom = 1800)))
        val nonViewport = base.copy(viewport = false)
        val editableChanged = base.copy(hasVisibleEditable = true)
        assertTrue(base.sameWindowAndSecurity(updatedText))
        assertTrue(base.sameWindowAndSecurity(reorderedRedacted))
        assertFalse(base.sameWindowAndSecurity(addedRedacted))
        assertFalse(base.sameWindowAndSecurity(movedRedacted))
        assertFalse(base.sameWindowAndSecurity(rotated))
        assertFalse(base.sameWindowAndSecurity(differentOwner))
        assertFalse(base.sameWindowAndSecurity(resized))
        assertFalse(base.sameWindowAndSecurity(nonViewport))
        assertFalse(base.sameWindowAndSecurity(editableChanged))
        // Innocent >56-char subtitle must not trip containsForbiddenGuideAction (no length cap on descendants/overlaps).
        val longInnocentSubtitle =
            "This is a completely harmless product description sentence that exceeds fifty-six characters comfortably."
        assertFalse(containsForbiddenGuideAction(longInnocentSubtitle))
        // Round 6 audit MEDIUM-1: split password/密码 fragments gated on hasVisibleEditable.
        assertTrue(unsafeVisualText(listOf("密", "码"), hasVisibleEditable = true))
        assertTrue(unsafeVisualText(listOf("Ｐａｓｓ", "ｗｏｒｄ"), hasVisibleEditable = true))
        assertFalse(unsafeVisualText(listOf("密", "码"), hasVisibleEditable = false))
        assertFalse(unsafeVisualText(listOf("Ｐａｓｓ", "ｗｏｒｄ"), hasVisibleEditable = false))
    }

    @Test
    fun allowsOnlyInactiveSmallSystemUiEdgeDockedFloatingButton() {
        val screen = GuideVisualBox(0, 0, 1080, 2400)
        val density = 2.625f
        val rightButton = GuideVisualBox(953, 1710, 1080, 1837)
        val imeShiftedButton = GuideVisualBox(953, 1222, 1080, 1349)
        val leftButton = GuideVisualBox(0, 800, 127, 927)
        assertTrue(isAllowedSystemEdgeFloatingButton(false, false, false, "com.android.systemui", rightButton, screen, density))
        assertTrue(isAllowedSystemEdgeFloatingButton(false, false, false, "com.android.systemui", imeShiftedButton, screen, density))
        assertTrue(isAllowedSystemEdgeFloatingButton(false, false, false, "com.android.systemui", leftButton, screen, density))
        // Reject active, focused, PiP, non-SystemUI overlays, oversized, centered, or narrow split-screen windows.
        assertFalse(isAllowedSystemEdgeFloatingButton(true, false, false, "com.android.systemui", rightButton, screen, density))
        assertFalse(isAllowedSystemEdgeFloatingButton(false, true, false, "com.android.systemui", rightButton, screen, density))
        assertFalse(isAllowedSystemEdgeFloatingButton(false, false, true, "com.android.systemui", rightButton, screen, density))
        assertFalse(isAllowedSystemEdgeFloatingButton(false, false, false, "com.example.overlay", rightButton, screen, density))
        assertFalse(isAllowedSystemEdgeFloatingButton(false, false, false, null, rightButton, screen, density))
        assertFalse(
            isAllowedSystemEdgeFloatingButton(
                false,
                false,
                false,
                "com.android.systemui",
                GuideVisualBox(800, 1000, 1080, 1280),
                screen,
                density,
            ),
        )
        assertFalse(
            isAllowedSystemEdgeFloatingButton(
                false,
                false,
                false,
                "com.android.systemui",
                GuideVisualBox(400, 1000, 527, 1127),
                screen,
                density,
            ),
        )
        assertFalse(
            isAllowedSystemEdgeFloatingButton(
                false,
                false,
                false,
                "com.android.systemui",
                GuideVisualBox(300, 1000, 427, 1127),
                GuideVisualBox(0, 0, 427, 1200),
                density,
            ),
        )
        // Reject when the target split-screen pane is narrower than bounds.width * 4 even on a wide display.
        assertFalse(
            isAllowedSystemEdgeFloatingButton(
                false,
                false,
                false,
                "com.android.systemui",
                rightButton,
                screen,
                density,
                targetWindow = GuideVisualBox(600, 0, 1080, 2400),
            ),
        )
        assertTrue(
            isAllowedSystemEdgeFloatingButton(
                false,
                false,
                false,
                "com.android.systemui",
                rightButton,
                screen,
                density,
                targetWindow = screen,
            ),
        )
    }

    @Test
    fun aNewReadOfTheSamePageHasDistinctVisualAuthority() {
        val page = GuideWindow("shop", 12)
        assertFalse(GuideVisualOwner(page, Any()) == GuideVisualOwner(page, Any()))
    }

    @Test
    fun samePackageSmallNonActiveTooltipAllowedWhileForeignAndLargePopupsBlocked() {
        val screen = GuideVisualBox(0, 0, 1080, 2400)
        val tooltip = GuideVisualBox(480, 160, 1050, 460)
        assertTrue(
            isAllowedSamePackageTooltipPopup(
                isActive = false,
                isFocused = false,
                isInPictureInPictureMode = false,
                popupPackage = "org.wikipedia.alpha",
                targetPackage = "org.wikipedia.alpha",
                popupBounds = tooltip,
                targetWindow = screen,
            ),
        )
        assertFalse(
            isAllowedSamePackageTooltipPopup(
                isActive = false,
                isFocused = false,
                isInPictureInPictureMode = false,
                popupPackage = "com.evil.overlay",
                targetPackage = "org.wikipedia.alpha",
                popupBounds = tooltip,
                targetWindow = screen,
            ),
        )
        assertFalse(
            isAllowedSamePackageTooltipPopup(
                isActive = true,
                isFocused = false,
                isInPictureInPictureMode = false,
                popupPackage = "org.wikipedia.alpha",
                targetPackage = "org.wikipedia.alpha",
                popupBounds = tooltip,
                targetWindow = screen,
            ),
        )
        assertFalse(
            isAllowedSamePackageTooltipPopup(
                isActive = false,
                isFocused = false,
                isInPictureInPictureMode = false,
                popupPackage = "org.wikipedia.alpha",
                targetPackage = "org.wikipedia.alpha",
                popupBounds = GuideVisualBox(0, 0, 1080, 1400),
                targetWindow = screen,
            ),
        )
        assertFalse(
            isAllowedSamePackageTooltipPopup(
                isActive = false,
                isFocused = true,
                isInPictureInPictureMode = false,
                popupPackage = "org.wikipedia.alpha",
                targetPackage = "org.wikipedia.alpha",
                popupBounds = tooltip,
                targetWindow = screen,
            ),
        )
        assertFalse(
            isAllowedSamePackageTooltipPopup(
                isActive = false,
                isFocused = false,
                isInPictureInPictureMode = true,
                popupPackage = "org.wikipedia.alpha",
                targetPackage = "org.wikipedia.alpha",
                popupBounds = tooltip,
                targetWindow = screen,
            ),
        )
        assertFalse(
            isAllowedSamePackageTooltipPopup(
                isActive = false,
                isFocused = false,
                isInPictureInPictureMode = false,
                popupPackage = " ",
                targetPackage = "org.wikipedia.alpha",
                popupBounds = tooltip,
                targetWindow = screen,
            ),
        )
        assertFalse(
            isAllowedSamePackageTooltipPopup(
                isActive = false,
                isFocused = false,
                isInPictureInPictureMode = false,
                popupPackage = "org.wikipedia.alpha",
                targetPackage = "org.wikipedia.alpha",
                popupBounds = GuideVisualBox(0, 0, 1080, 1200),
                targetWindow = screen,
            ),
        )
        assertTrue(isSafeSamePackageTooltipContent(listOf("Customize your toolbar", "Got it"), hasVisibleEditable = false))
        assertFalse(isSafeSamePackageTooltipContent(listOf("Password"), hasVisibleEditable = false))
        assertFalse(isSafeSamePackageTooltipContent(listOf("PIN code"), hasVisibleEditable = false))
        assertFalse(isSafeSamePackageTooltipContent(listOf("验证码"), hasVisibleEditable = false))
        assertFalse(isSafeSamePackageTooltipContent(listOf("验", "证", "码"), hasVisibleEditable = false))
        assertFalse(isSafeSamePackageTooltipContent(listOf("支", "付"), hasVisibleEditable = false))
        assertFalse(isSafeSamePackageTooltipContent(listOf("check", "out"), hasVisibleEditable = false))
        assertFalse(isSafeSamePackageTooltipContent(listOf("密", "码"), hasVisibleEditable = true))
        assertFalse(isSafeSamePackageTooltipContent(listOf("确认删除"), hasVisibleEditable = false))
        assertFalse(isSafeSamePackageTooltipContent(listOf("删除"), hasVisibleEditable = false))
        assertFalse(isSafeSamePackageTooltipContent(listOf("去结算"), hasVisibleEditable = false))
        assertFalse(isSafeSamePackageTooltipContent(listOf("删", "除"), hasVisibleEditable = false))
        assertFalse(isSafeSamePackageTooltipContent(listOf("去", "结", "算"), hasVisibleEditable = false))
        assertFalse(isSafeSamePackageTooltipContent(listOf("P", "I", "N"), hasVisibleEditable = false))
        assertTrue(isWithinTooltipAreaBudget(1080L * 400L, screen))
        assertFalse(isWithinTooltipAreaBudget(1080L * 700L + 1080L * 700L, screen))
        assertFalse(isWithinTooltipAreaBudget(1080L * 1200L, screen))
    }

    @Test
    fun computeOcrInputSizeDownscalesLargeFramesAndPreservesSmallOnes() {
        assertTrue(MAX_OCR_LONG_SIDE >= MAX_PHONE_VIEW_LONG_SIDE)
        assertEquals(MAX_PHONE_VIEW_LONG_SIDE, MAX_OCR_LONG_SIDE)
        assertEquals(655 to 1456, computeOcrInputSize(1080, 2400))
        assertEquals(1456 to 655, computeOcrInputSize(2400, 1080))
        assertEquals(452 to 189, computeOcrInputSize(452, 189))
        assertEquals(1456 to 720, computeOcrInputSize(1456, 720))
        assertEquals(0 to 100, computeOcrInputSize(0, 100))
        assertEquals(100 to 0, computeOcrInputSize(100, 0))
        assertEquals(-10 to 200, computeOcrInputSize(-10, 200))
        assertEquals(1080 to 2400, computeOcrInputSize(1080, 2400, maxLongSide = 0))
        assertEquals(1080 to 2400, computeOcrInputSize(1080, 2400, maxLongSide = -1))
        assertEquals(1456 to 1, computeOcrInputSize(10000, 1))
        assertEquals(576 to 1280, computeOcrInputSize(1080, 2400, maxLongSide = 1280))
    }

    @Test
    fun ocrAndEncodeOutcomeTypesPreserveFailureReasonCodes() {
        val sampleHit = GuideVisualHit("规格", GuideVisualBox(10, 20, 90, 60))
        assertEquals(listOf(sampleHit), VisualOcrOutcome.Lines(listOf(sampleHit)).hits)
        for (reason in listOf("ocr_timeout", "ocr_client_error", "ocr_task_failed", "unsafe_visual_text")) {
            assertEquals(reason, VisualOcrOutcome.Failed(reason).reason)
        }
        val pixels = PhonePixels(GuideVisualBox(0, 0, 1080, 2400), 655, 1456, "digest", listOf(sampleHit))
        val encoded = PhoneViewEncodeResult.Encoded(pixels, "cG5n")
        assertSame(pixels, encoded.pixels)
        assertEquals("cG5n", encoded.png)
        for (reason in listOf("fingerprint_null", "png_encode_null", "unsafe_visual_text", "ocr_timeout")) {
            assertEquals(reason, PhoneViewEncodeResult.Failed(reason).reason)
        }
        val cropFail = SelectedImageResult.Failed("crop_null", retryable = true)
        assertEquals("crop_null", cropFail.reason)
        assertTrue(cropFail.retryable)
        assertEquals(360L, cropFail.retryDelayMs)
        val intervalFail = SelectedImageResult.Failed("screenshot_failed_3", retryable = true, retryDelayMs = 550L)
        assertEquals(550L, intervalFail.retryDelayMs)
        val nonRetryable = SelectedImageResult.Failed("screenshot_failed_2", retryable = false)
        assertFalse(nonRetryable.retryable)
        assertEquals(360L, nonRetryable.retryDelayMs)
    }

    @Test
    fun unsafeVisualTextRequiresContiguousShortFragmentRuns() {
        val prose = "这是一段超过八个字的正文内容用于分隔不相邻的短标签"
        val longProse = "这是一段用于测试超过一百二十字符上限的普通聊天正文内容".repeat(6)
        assertTrue(longProse.length > MAX_PROTECTED_PAGE_LABEL_LENGTH)
        assertFalse(unsafeVisualText(listOf("分支", prose, "附加")))
        assertFalse(unsafeVisualText(listOf("分支", longProse, "附加")))
        assertFalse(unsafeVisualText(listOf("加密", prose, "尺码"), hasVisibleEditable = true))
        assertFalse(unsafeVisualText(listOf("check", "Normal product description exceeding eight characters", "out")))
        assertFalse(unsafeVisualText(listOf("check", "a".repeat(121), "out")))
        assertFalse(unsafeVisualText(listOf("密", "码"), hasVisibleEditable = false))
        assertTrue(unsafeVisualText(listOf("支", "付")))
        assertTrue(unsafeVisualText(listOf("支", "   ", "付")))
        assertTrue(unsafeVisualText(listOf("密", "码"), hasVisibleEditable = true))
        assertTrue(unsafeVisualText(listOf("check", "out")))
        assertTrue(unsafeVisualText(listOf("支", "付", prose, "首页")))
        assertTrue(unsafeVisualText(listOf("首页", prose, "支", "付")))
    }
}
