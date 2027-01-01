package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class TranscriptVisualRenderDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val richAssistantBody =
        """
        Result check: inline value $0$ and framed derivation below.

        $$
        \boxed{\,x^{x}=e^{x\ln x}\,}
        $$

        ```svg
        <svg width="240" height="96" viewBox="0 0 240 96">
          <rect x="4" y="4" width="232" height="88" rx="16" fill="#E8F0FE" stroke="#2962FF" stroke-width="3"/>
          <circle cx="52" cy="48" r="26" fill="#2962FF"/>
          <circle cx="120" cy="48" r="20" fill="#00897B"/>
          <rect x="162" y="28" width="48" height="40" rx="8" fill="#F57C00"/>
        </svg>
        ```

        ```html
        <!doctype html>
        <html>
          <body style="font-family:sans-serif;padding:16px;background:#f7f9fc;">
            <div style="border:2px solid #2962ff;border-radius:14px;padding:14px;background:#ffffff;">
              <div style="display:inline-block;background:#2962ff;color:#ffffff;padding:4px 10px;border-radius:999px;font-size:13px;font-weight:bold;">HTML CARD</div>
              <h2 style="margin:10px 0 6px;color:#111827;font-size:20px;">Rendered Offline Summary</h2>
              <p style="margin:0;color:#4b5563;font-size:14px;">Air-gapped preview without raw tags.</p>
              <img src="https://blocked.invalid/pixel.png" alt="blocked"/>
            </div>
            <script>document.body.innerHTML='PWNED';</script>
          </body>
        </html>
        ```
        """.trimIndent()

    private fun shouldCaptureShots(): Boolean = InstrumentationRegistry.getArguments().getString("capture_shots") == "true"

    private fun shotsDir(): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "ui_preview_shots")
        check(dir.isDirectory || dir.mkdirs())
        return dir
    }

    private fun verifyPng(
        file: File,
        source: Bitmap,
    ) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        assertEquals(file.name, "image/png", bounds.outMimeType)
        assertEquals(file.name, source.width, bounds.outWidth)
        assertEquals(file.name, source.height, bounds.outHeight)
    }

    private fun captureNode(
        name: String,
        node: SemanticsNodeInteraction,
    ) {
        if (!shouldCaptureShots()) return
        val file = File(shotsDir(), name)
        check(!file.exists() || file.delete())
        val image = node.captureToImage().asAndroidBitmap()
        try {
            file.outputStream().buffered().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            verifyPng(file, image)
        } finally {
            image.recycle()
        }
    }

    private fun nonWhiteRatio(
        bitmap: Bitmap,
        startYFrac: Float = 0f,
        endYFrac: Float = 1f,
    ): Double {
        val y0 = (bitmap.height * startYFrac).toInt().coerceIn(0, bitmap.height - 1)
        val y1 = (bitmap.height * endYFrac).toInt().coerceIn(y0 + 1, bitmap.height)
        var nonWhite = 0L
        var total = 0L
        val stepX = (bitmap.width / 120).coerceAtLeast(1)
        val stepY = ((y1 - y0) / 160).coerceAtLeast(1)
        var y = y0
        while (y < y1) {
            var x = 0
            while (x < bitmap.width) {
                val px = bitmap.getPixel(x, y)
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                if (r < 245 || g < 245 || b < 245) nonWhite++
                total++
                x += stepX
            }
            y += stepY
        }
        return if (total == 0L) 0.0 else nonWhite.toDouble() / total.toDouble()
    }

    @Test
    fun offlineHtmlRasterizerRendersStyledPixelsAndBlocksScripts() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val htmlOnly =
            """
            <!doctype html>
            <html>
              <body style="margin:0;padding:16px;background:#ffffff;">
                <div style="background:#2962ff;color:#ffffff;padding:24px;border-radius:12px;font-family:sans-serif;font-size:22px;">
                  Offline HTML Verified
                </div>
                <script>document.body.innerHTML='PWNED';</script>
              </body>
            </html>
            """.trimIndent()
        val bitmap =
            runBlocking {
                renderOfflineDocumentBitmap(context, WebFormat.HTML, htmlOnly, widthPx = 928)
            }
        assertNotNull("Expected non-null offline HTML bitmap", bitmap)
        val bmp = checkNotNull(bitmap)
        try {
            assertEquals(928, bmp.width)
            assertTrue("Expected rendered height > 120, got ${bmp.height}", bmp.height > 120)
            var bluePixels = 0
            val stepX = (bmp.width / 80).coerceAtLeast(1)
            val stepY = (bmp.height / 40).coerceAtLeast(1)
            var y = 0
            while (y < bmp.height) {
                var x = 0
                while (x < bmp.width) {
                    val px = bmp.getPixel(x, y)
                    if (Color.blue(px) > 200 && Color.red(px) < 90 && Color.green(px) in 70..130) {
                        bluePixels++
                    }
                    x += stepX
                }
                y += stepY
            }
            assertTrue(
                "Expected #2962ff badge pixels proving HTML rendered and <script> was blocked (found $bluePixels)",
                bluePixels >= 10,
            )
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun defaultPicturePreviewRendersSvgHtmlAndLatexWithoutNetworkOrRawCode() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val flow = TranscriptShareState()
        assertEquals(TranscriptFormat.Picture, flow.format)
        val entry = TranscriptEntry("m-rich", "Hermes", false, richAssistantBody, body = richAssistantBody)
        val selection = ExcerptSelection("Visual Share Check", listOf(TranscriptRound(listOf(entry))))
        val enResources = context.forHermesLocale(HermesLocale.EN).resources
        val excerpt =
            transcriptExcerpt(
                selection.title,
                selection.rounds,
                hideNames = false,
                locale = HermesLocale.EN,
                strings = TranscriptExcerptStrings.from(enResources),
            )

        // Direct offscreen export check (real AndroidSVG + real air-gapped WebView + real Math Canvas).
        assertNull(
            "Zero-sized viewBox must be rejected by parseAssistantSvg",
            parseAssistantSvg("""<svg viewBox="0 0 0 0"><rect width="10" height="10"/></svg>""", darkInk = null),
        )
        parseAssistantSvg("""<svg viewBox="0 0 1e40 1e40"><rect width="10" height="10"/></svg>""", darkInk = null)?.let { parsedSvg ->
            assertTrue("Expected finite positive SVG aspect ratio", parsedSvg.aspectRatio().isFinite() && parsedSvg.aspectRatio() > 0f)
            parsedSvg.documentViewBox?.let { vb ->
                assertTrue("Expected finite viewBox width", vb.width().isFinite())
                assertTrue("Expected finite viewBox height", vb.height().isFinite())
            }
        }
        parseAssistantSvg("""<svg width="1e40" height="1e40"><rect width="10" height="10"/></svg>""", darkInk = null)?.let { parsedSvg ->
            assertNull("Expected overflowing width/height without viewBox not to install non-finite viewBox", parsedSvg.documentViewBox)
            assertEquals(1f, parsedSvg.aspectRatio(), 0.0001f)
            val piece = TranscriptInk.svgPiece(parsedSvg, 200, enResources, HermesLocale.EN)
            assertTrue("Expected bounded SVG piece height", piece.height in 1..3996)
            val bmp = createBitmap(200, 240, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.WHITE)
                piece.paint(canvas)
            } finally {
                bmp.recycle()
            }
        }
        val tempFiles = mutableListOf<File>()
        try {
            val pages =
                runBlocking {
                    renderTranscript(
                        context = context,
                        excerpt = excerpt,
                        selected = emptyMap(),
                        reserve = {
                            val dir = File(context.cacheDir, "transcript-visual-test")
                            dir.mkdirs()
                            File(dir, "page-${UUID.randomUUID()}.png").also(tempFiles::add)
                        },
                    )
                }
            assertTrue("Expected at least one rendered PNG page", pages.isNotEmpty())
            val firstPage = pages.first().file
            val decoded = checkNotNull(BitmapFactory.decodeFile(firstPage.path))
            try {
                assertTrue("Expected non-white rendered content across exported page", nonWhiteRatio(decoded) > 0.05)
                // Also verify lower half (SVG + HTML area) actually painted visible pixels instead of staying blank white.
                assertTrue(
                    "Expected visible rendered pixels in lower half (SVG/HTML region)",
                    nonWhiteRatio(decoded, startYFrac = 0.45f, endYFrac = 0.98f) > 0.03,
                )
                var blueAccent = 0
                var tealAccent = 0
                val stepX = (decoded.width / 120).coerceAtLeast(1)
                val stepY = (decoded.height / 180).coerceAtLeast(1)
                var y = 0
                while (y < decoded.height) {
                    var x = 0
                    while (x < decoded.width) {
                        val px = decoded.getPixel(x, y)
                        val r = Color.red(px)
                        val g = Color.green(px)
                        val b = Color.blue(px)
                        if (b > 200 && r < 90 && g in 70..130) blueAccent++
                        if (g > 110 && b > 100 && r < 40) tealAccent++
                        x += stepX
                    }
                    y += stepY
                }
                assertTrue("Expected #2962FF blue SVG/HTML accent pixels (found $blueAccent)", blueAccent >= 10)
                assertTrue("Expected #00897B teal SVG circle pixels (found $tealAccent)", tealAccent >= 5)
                // Also verify the bottom HTML card region rendered visible non-white content independently of SVG.
                assertTrue(
                    "Expected visible rendered HTML pixels in bottom card region",
                    nonWhiteRatio(decoded, startYFrac = 0.74f, endYFrac = 0.96f) > 0.04,
                )
                if (shouldCaptureShots()) {
                    val copy = firstPage.copyTo(File(shotsDir(), "share_export_page_01.png"), overwrite = true)
                    verifyPng(copy, decoded)
                }
            } finally {
                decoded.recycle()
            }
        } finally {
            tempFiles.forEach { it.delete() }
        }

        // Compose default TranscriptPreview lands directly on Picture mode and shows excerpt-page-1.
        flow.review(selection) { true }
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                    Box(
                        Modifier
                            .width(360.dp)
                            .fillMaxHeight(0.84f)
                            .padding(12.dp)
                            .testTag("share-preview-root"),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            TranscriptPreview(selection, flow, null, flow.outputFor(selection))
                        }
                    }
                }
            }
        }
        ui.waitUntil(timeoutMillis = 15_000) {
            ui.onAllNodesWithTag("excerpt-page-1").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("excerpt-page-1").assertIsDisplayed()
        captureNode("share_preview_picture_default.png", ui.onNodeWithTag("share-preview-root"))
    }

    @Test
    fun sharePickerHidesRawSvgAndHtmlSourceWhileShowingVisualSummary() {
        val flow = TranscriptShareState()
        val entry = TranscriptEntry("m-picker", "Hermes", false, richAssistantBody, body = richAssistantBody)
        val pick = TranscriptPick(listOf(entry), flow, { true }) { true }
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                    Box(Modifier.width(360.dp).padding(12.dp).testTag("share-picker-root")) {
                        ShareMessage(pick, entry)
                    }
                }
            }
        }
        ui.onNodeWithTag("share-picker-svg-0", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithTag("share-picker-doc-1", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("Result check:", substring = true, useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("x^x=e^(x ln x)", substring = true, useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("<svg", substring = true, useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("<!doctype", substring = true, useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("<script", substring = true, useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("\\boxed", substring = true, useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("$$", substring = true, useUnmergedTree = true).assertDoesNotExist()
        captureNode("share_picker_rendered.png", ui.onNodeWithTag("share-picker-root"))
    }

    @Test
    fun documentPreviewRestoresTheOriginalClipExactlyOnceBeforeDrawingAFailureLabel() {
        val image = createBitmap(32, 24)
        try {
            val canvas =
                object : Canvas(image) {
                    var restores = 0

                    override fun restoreToCount(saveCount: Int) {
                        restores++
                        super.restoreToCount(saveCount)
                    }
                }
            canvas.clipRect(0, 0, 24, 24)
            val before = canvas.saveCount
            val rendered =
                TranscriptInk.renderDocument(canvas) {
                    canvas.save()
                    canvas.translate(12f, 8f)
                    canvas.clipRect(0, 0, 1, 1)
                    error("synthetic rendering failure")
                }
            assertFalse(rendered)
            assertEquals(1, canvas.restores)
            assertEquals(before, canvas.saveCount)
            canvas.drawColor(Color.BLUE)
            assertEquals(Color.BLUE, image.getPixel(1, 1))
            assertEquals(Color.TRANSPARENT, image.getPixel(28, 1))
            assertTrue(TranscriptInk.renderDocument(canvas) { canvas.drawColor(Color.GREEN) })
            assertEquals(2, canvas.restores)
            assertEquals(before, canvas.saveCount)
            assertEquals(Color.GREEN, image.getPixel(1, 1))
            assertEquals(Color.TRANSPARENT, image.getPixel(28, 1))
        } finally {
            image.recycle()
        }
    }

    @Test
    fun sharePickerKeepsTheSvgBadgeOutsideTheDrawingAndReadsTheSelectedLanguage() {
        val entry = TranscriptEntry("label", "Hermes", false, richAssistantBody, body = richAssistantBody)
        val pick = TranscriptPick(listOf(entry), TranscriptShareState(), { true }) { true }
        var language by mutableStateOf(HermesLocale.ZH_CN)
        val labels =
            mapOf(
                HermesLocale.ZH_CN to ("SVG 图" to "HTML 网页预览"),
                HermesLocale.EN to ("SVG graphic" to "HTML preview"),
                HermesLocale.AR to ("رسم SVG" to "معاينة HTML"),
                HermesLocale.JA to ("SVG 画像" to "HTML プレビュー"),
                HermesLocale.KO to ("SVG 이미지" to "HTML 미리보기"),
                HermesLocale.DE to ("SVG-Grafik" to "HTML-Vorschau"),
                HermesLocale.FR to ("Image SVG" to "Aperçu HTML"),
                HermesLocale.ES to ("Imagen SVG" to "Vista previa HTML"),
                HermesLocale.PT_BR to ("Imagem SVG" to "Prévia de HTML"),
            )
        assertEquals(HermesLocale.explicitLocales.toSet(), labels.keys)
        ui.setContent {
            ProvideHermesLocaleLayoutDirection(effectiveLocale = language) {
                HermesTheme {
                    Column(Modifier.width(300.dp).verticalScroll(rememberScrollState())) {
                        ShareMessage(pick, entry)
                    }
                }
            }
        }
        for ((locale, captions) in labels) {
            ui.runOnIdle { language = locale }
            val art = ui.onNodeWithContentDescription(captions.first, useUnmergedTree = true)
            art.performScrollTo().assertIsDisplayed()
            val badge = ui.onNodeWithTag("share-picker-badge-0", useUnmergedTree = true)
            badge.performScrollTo().assertIsDisplayed()
            val image = art.fetchSemanticsNode()
            val mark = badge.fetchSemanticsNode()
            assertTrue(locale.name, image.positionInRoot.y + image.size.height <= mark.positionInRoot.y + 1f)
            ui.onNodeWithText(captions.second, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            ui.runOnIdle { assertTrue(pick.flow.selected.isEmpty()) }
        }
    }

    @Test
    fun tallMathBlockAndDeepFractionTowerRenderWithinPaginationBounds() {
        val alignedRows = (1..60).joinToString(" \\\\ ") { i -> "x_{$i}&=\\frac{1}{$i}" }
        val tallRaw = "\\begin{aligned}\n$alignedRows\n\\end{aligned}"
        assertTrue("tallRaw must stay within LATEX_MAX_LENGTH (was ${tallRaw.length})", tallRaw.length <= LATEX_MAX_LENGTH)
        val tallAligned = LatexBlockExpression(rawLatex = tallRaw, closed = true, result = parseLatexExpression(tallRaw))
        assertTrue("Expected tallAligned to parse instead of TooComplex fallback", tallAligned.result is LatexParseResult.Parsed)
        val alignedPieces = renderMathBlockPieces(tallAligned, width = 952)
        assertTrue("Expected multi-piece pagination for 60-row aligned block", alignedPieces.size > 1)
        assertTrue(alignedPieces.all { it.height in 1..3996 })
        assertTrue(transcriptPages(listOf(TranscriptMeasure(100, alignedPieces.map { it.height })), 4096, 32).isNotEmpty())

        val parsedTower = (1..20).fold("x") { acc, _ -> "\\frac{1}{$acc}" }
        val parsedTowerResult = parseLatexExpression(parsedTower)
        assertTrue(parsedTowerResult is LatexParseResult.Parsed)
        val towerPieces = renderMathBlockPieces(LatexBlockExpression(parsedTower, true, parsedTowerResult), width = 952)
        assertTrue(towerPieces.isNotEmpty())
        assertTrue(towerPieces.all { it.height in 1..3996 })
        assertTrue(transcriptPages(listOf(TranscriptMeasure(100, towerPieces.map { it.height })), 4096, 32).isNotEmpty())

        val tooDeep = (1..35).fold("x") { acc, _ -> "\\frac{1}{$acc}" }
        val fallbackResult = parseLatexExpression(tooDeep)
        assertTrue(fallbackResult is LatexParseResult.Fallback)
        val fallbackPieces = renderMathBlockPieces(LatexBlockExpression(tooDeep, true, fallbackResult), width = 952)
        assertTrue(fallbackPieces.isNotEmpty())
        assertTrue(fallbackPieces.all { it.height in 1..3996 })
        assertTrue(transcriptPages(listOf(TranscriptMeasure(100, fallbackPieces.map { it.height })), 4096, 32).isNotEmpty())
    }

    /** Verifies Simple/Advanced/Full preset layouts and captures real UI preview PNGs when `-e capture_shots true`. */
    @Test
    fun menuPresetLayoutCaptureWhenRequested() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "preset-capture-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        try {
            var showDialog by mutableStateOf(false)
            ui.setContent {
                HermesTheme {
                    ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                        CompositionLocalProvider(LocalInterfacePreferences provides prefs) {
                            if (showDialog) {
                                InterfacePresetDialog {}
                            } else {
                                Box(Modifier.width(360.dp).padding(8.dp).testTag("settings-preset-root")) {
                                    ManagementOverview(
                                        server = "本机",
                                        profile = "测试伙伴",
                                        mode = UsageMode.Standard,
                                        scroll = rememberScrollState(),
                                        showCapabilities = true,
                                        showStorage = true,
                                        showUsage = true,
                                        changeMode = true,
                                        status = {},
                                        onOpenLocal = {},
                                        onBack = {},
                                        onOpenArchive = {},
                                        onSearch = {},
                                        onOpenModule = {},
                                    )
                                }
                            }
                        }
                    }
                }
            }

            fun group(
                tag: String,
                present: Boolean,
            ) {
                val row = ui.onNodeWithTag(tag)
                if (present) row.performScrollTo().assertIsDisplayed() else row.assertDoesNotExist()
            }

            val overview = ui.onNodeWithTag("settings-preset-root")
            for (mode in InterfaceMode.entries) {
                ui.runOnIdle {
                    assertTrue(prefs.edit().putString("standard_menu_preset", mode.name).commit())
                }
                val label = context.forHermesLocale(HermesLocale.ZH_CN).getString(mode.labelKey)
                val stem = "settings_${mode.name.lowercase()}"
                ui.onNodeWithTag("manage-ServersAndConnections").performScrollTo()
                ui.onNodeWithTag("interface-preset").performScrollTo().assertIsDisplayed()
                ui.onNodeWithText(label, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
                captureNode("$stem.png", overview)

                group("manage-MemoryAndSkills", mode != InterfaceMode.Simple)
                group("manage-Channels", mode == InterfaceMode.Full)
                group("advanced-settings", mode != InterfaceMode.Full)
                group("manage-SystemAndData", mode == InterfaceMode.Full)
                captureNode("${stem}_groups.png", overview)
            }
            ui.runOnIdle { showDialog = true }
            for (mode in InterfaceMode.entries) {
                val choice = ui.onNodeWithTag("preset-" + mode.name)
                if (!choice.isDisplayed()) choice.performScrollTo()
                choice.assertIsDisplayed()
                if (mode == InterfaceMode.Full) choice.assertIsSelected() else choice.assertIsNotSelected()
            }
            assertEquals("Full", prefs.getString("standard_menu_preset", null))
            val title = ui.onNodeWithText("菜单布局", useUnmergedTree = true)
            if (!title.isDisplayed()) title.performScrollTo()
            title.assertIsDisplayed()
            captureNode("preset_dialog.png", ui.onNode(isDialog()))
        } finally {
            context.deleteSharedPreferences(prefsName)
        }
    }

    /** Captures decluttered Welcome screen when `-e capture_shots true`. */
    @Test
    fun welcomeStaysCleanWithoutTutorialOrPreset() {
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                    Box(Modifier.width(360.dp).fillMaxHeight().testTag("welcome-clean-root")) {
                        ProjectWelcome(sharedCount = 0, onContinue = {})
                    }
                }
            }
        }
        ui.onNodeWithTag("project-disclosure").assertIsDisplayed()
        ui.onNodeWithTag("welcome-local").assertIsDisplayed()
        ui.onNodeWithTag("welcome-remote").assertIsDisplayed()
        ui.onNodeWithTag("welcome-tutorial").assertDoesNotExist()
        ui.onNodeWithTag("interface-preset").assertDoesNotExist()
        captureNode("welcome_clean.png", ui.onNodeWithTag("welcome-clean-root"))
    }

    /** Captures decluttered Local Connection screen when `-e capture_shots true`. */
    @Test
    fun connectionHeaderStaysCleanWithoutInlineGuide() {
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                    Box(Modifier.width(360.dp).padding(16.dp).testTag("connection-clean-root")) {
                        Column(Modifier.fillMaxWidth()) {
                            ConnectionHeader(local = true, enabled = true, onAbout = {}, switch = {})
                            LocalModelChoice(model = "", models = emptyList(), loading = false) {}
                        }
                    }
                }
            }
        }
        ui.onNodeWithTag("connection-mode").assertIsDisplayed()
        ui.onNodeWithTag("connection-guide").assertDoesNotExist()
        captureNode("connection_local_clean.png", ui.onNodeWithTag("connection-clean-root"))
    }
}
