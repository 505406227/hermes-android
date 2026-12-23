package app.hermes.android

import android.content.Context
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * L-05 Real Android 14 (API 34+) GeckoView 162 instrumented acceptance test for multi-file local
 * web projects (`index.html` + `styles.css` + `app.js` + `icon.svg`) served over
 * [LocalProjectOrigin], exercising:
 * - External CSS, JS, and SVG image asset loading inside real GeckoView 162
 * - Live element inspection & monotonic numbered pins (`#1`, `#2`, `#3` -> delete `#2` -> keep `#1`, `#3` -> add `#4`)
 * - CSS selector, DOM path, `<input type="password">` redaction, 27 curated CSS properties,
 *   region grouping, and safe composer draft handoff (`autoSent == false`, saving never sends)
 * - Agent-simulated disk edits (`index.html` + `styles.css`) + scroll-preserving reload
 *   (`WebPreviewHostController.notifyAgentUpdatedArtifact`) + live post-reload re-annotation (`#5`).
 */
@RunWith(AndroidJUnit4::class)
class WebCommentModeDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun writeV1Project(projectDir: File) {
        File(projectDir, "icon.svg").writeText(
            """
            <svg xmlns="http://www.w3.org/2000/svg" width="64" height="64" viewBox="0 0 64 64">
              <rect width="64" height="64" rx="12" fill="#10b981"/>
              <circle cx="32" cy="32" r="18" fill="#ffffff"/>
            </svg>
            """.trimIndent(),
        )

        File(projectDir, "styles.css").writeText(
            """
            html, body {
              margin: 0;
              padding: 0;
              background-color: #235ba5;
              font-family: sans-serif;
            }
            #hero-header {
              position: fixed;
              top: 60px;
              left: 0;
              right: 0;
              height: 68px;
            }
            #hero-header > h1 {
              margin: 4px 12px;
              height: 54px;
              line-height: 30px;
              font-size: 24px;
              font-weight: 700;
              color: #ffffff;
              background-color: rgb(30, 64, 175);
              padding: 12px;
              border-radius: 8px;
              box-shadow: 0 2px 6px rgba(0, 0, 0, 0.25);
              box-sizing: border-box;
            }
            #info-section {
              position: fixed;
              top: 138px;
              left: 0;
              right: 0;
              height: 88px;
            }
            #info-section > div.card {
              margin: 4px 12px;
              height: 76px;
              max-width: 320px;
              display: flex;
              flex-direction: column;
              justify-content: center;
              align-items: flex-start;
              gap: 6px;
              color: rgb(15, 23, 42);
              background-color: rgb(241, 245, 249);
              font-size: 15px;
              font-weight: 600;
              line-height: 20px;
              letter-spacing: 0.4px;
              text-align: left;
              padding: 12px;
              border: 2px solid rgb(59, 130, 246);
              border-radius: 12px;
              box-shadow: 0 4px 10px rgba(15, 23, 42, 0.15);
              opacity: 0.96;
              overflow: hidden;
              z-index: 2;
              box-sizing: border-box;
            }
            #media-section {
              position: fixed;
              top: 236px;
              left: 0;
              right: 0;
              height: 78px;
            }
            #media-section > img.icon {
              display: block;
              margin: 6px 16px;
              width: 64px;
              height: 64px;
              border-radius: 10px;
            }
            #auth-section {
              position: fixed;
              top: 324px;
              left: 0;
              right: 0;
              height: 62px;
            }
            #auth-section > input {
              display: block;
              margin: 6px 16px;
              width: 240px;
              height: 44px;
              padding: 8px 12px;
              font-size: 14px;
              border: 1px solid rgb(148, 163, 184);
              border-radius: 8px;
              box-sizing: border-box;
            }
            """.trimIndent(),
        )

        File(projectDir, "app.js").writeText(
            """
            (function () {
              function markReady() {
                var img = document.querySelector('#media-section > img.icon');
                var card = document.querySelector('#info-section > div.card');
                var h1 = document.querySelector('#hero-header > h1');
                var cssBg = card ? window.getComputedStyle(card).backgroundColor : '';
                var h1Bg = h1 ? window.getComputedStyle(h1).backgroundColor : '';
                var version = document.documentElement.getAttribute('data-version') || 'v1';
                if (!img || !img.complete || img.naturalWidth <= 0) return false;
                if (version === 'v1' && cssBg === 'rgb(241, 245, 249)' && h1Bg === 'rgb(30, 64, 175)') {
                  if (card) card.textContent = '卡片初始文案 · JS+SVG已加载';
                  document.title = 'L05_V1_ALL_LOADED';
                  return true;
                }
                if (version === 'v2' && h1Bg === 'rgb(234, 88, 12)') {
                  if (card) card.textContent = '卡片更新文案 · 热重载生效';
                  document.title = 'L05_V2_ALL_LOADED';
                  return true;
                }
                document.title = 'L05_MISMATCH:' + version + ':' + h1Bg + ':' + cssBg;
                return false;
              }
              function boot() {
                if (markReady()) return;
                var img = document.querySelector('#media-section > img.icon');
                if (img) {
                  img.addEventListener('load', markReady);
                  img.addEventListener('error', function () {
                    document.title = 'L05_IMG_ERROR';
                  });
                }
                window.addEventListener('load', markReady);
              }
              if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', boot);
              } else {
                boot();
              }
            })();
            """.trimIndent(),
        )

        File(projectDir, "index.html").writeText(
            """
            <!doctype html>
            <html lang="zh-CN" data-version="v1">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
              <title>L05_LOADING</title>
              <link rel="stylesheet" href="styles.css">
              <script defer src="app.js"></script>
            </head>
            <body>
              <header id="hero-header">
                <h1>初始仪表盘标题</h1>
              </header>
              <section id="info-section">
                <div class="card">卡片初始文案</div>
              </section>
              <section id="media-section">
                <img class="icon" src="icon.svg" alt="项目图标" width="64" height="64">
              </section>
              <section id="auth-section">
                <input type="password" name="api_password" value="SuperSecretPass_998877" autocomplete="current-password">
              </section>
            </body>
            </html>
            """.trimIndent(),
        )
    }

    private fun applyAgentV2Edits(projectDir: File) {
        val updatedCss =
            File(projectDir, "styles.css")
                .readText()
                .replace("font-size: 24px;", "font-size: 30px;")
                .replace("background-color: rgb(30, 64, 175);", "background-color: rgb(234, 88, 12);")
        File(projectDir, "styles.css").writeText(updatedCss)

        val updatedHtml =
            File(projectDir, "index.html")
                .readText()
                .replace("data-version=\"v1\"", "data-version=\"v2\"")
                .replace("<h1>初始仪表盘标题</h1>", "<h1>更新后的暖橙主标题</h1>")
        File(projectDir, "index.html").writeText(updatedHtml)
    }

    @Test
    fun multiFileLocalProjectLiveElementCommentRedactionGroupingAndHotReloadIterateEndToEnd() {
        val secretPassword = "SuperSecretPass_998877"
        val projectDir = File(context.cacheDir, "l05-web-comment-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val handedOffPayloads = mutableListOf<WebCommentHandoffPayload>()
        val acceptedCallbacks = mutableListOf<WebCommentHandoffPayload>()
        val host =
            WebPreviewHostController(
                composerPorts =
                    WebCommentComposerPorts { payload ->
                        handedOffPayloads += payload
                        true
                    },
            )
        val provenance =
            WebPreviewProvenance(
                serverId = "https://hermes.invalid",
                accountKey = "acct-l05",
                botProfile = "default",
                sessionId = "sess-l05",
                sourceLabel = "L05 多文件项目",
                sourcePath = projectDir.canonicalPath,
            )

        try {
            writeV1Project(projectDir)
            lateinit var tabState: WebPreviewTabState
            lateinit var liveTab: BrowserTab
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                tabState =
                    host.openLocalProject(
                        rootDir = projectDir,
                        entryRelativePath = "index.html",
                        provenance = provenance,
                        label = "L05 多文件预览",
                    )
                liveTab = host.ensureLiveTab(tabState)
                // Ensure built-in WebExtension installs as soon as GeckoSession opens.
                liveTab.ensureCommentBridge()
            }
            val scope = tabState.commentScope

            ui.setContent {
                HermesTheme {
                    WebPreviewWorkspaceDialog(
                        controller = host,
                        p = LocalPalette.current,
                        provenance = provenance,
                        onHandoffAccepted = { acceptedCallbacks += it },
                    )
                }
            }

            ui.onNodeWithTag("web-preview-workspace").assertIsDisplayed()

            // 1. Verify external CSS, JS, and SVG assets all loaded cleanly in real GeckoView 162
            ui.waitUntil(timeoutMillis = 35_000L) {
                liveTab.pageTitle == "L05_V1_ALL_LOADED"
            }
            assertFalse("LocalProjectOrigin page must not fail to load", liveTab.failed)

            // Enable Comment Mode via toolbar and ensure WebExtension port connects (reloading once if cold install raced)
            ui.onNodeWithContentDescription("元素批注").performClick()
            val bridgeDeadline = SystemClock.elapsedRealtime() + 4_000L
            while (!host.commentStore.stateFor(scope).overlayReady && SystemClock.elapsedRealtime() < bridgeDeadline) {
                SystemClock.sleep(150L)
            }
            if (!host.commentStore.stateFor(scope).overlayReady) {
                ui.runOnIdle { liveTab.reload() }
            }
            ui.waitUntil(timeoutMillis = 25_000L) {
                host.commentStore.stateFor(scope).overlayReady
            }
            ui.onNodeWithTag("web-comment-toolbar").assertIsDisplayed()

            fun pickAndSavePin(
                cssX: Float,
                cssY: Float,
                expectedTag: String,
                note: String,
            ): WebCommentPin {
                val countBefore = host.commentStore.pinCount(scope)
                ui.runOnIdle { liveTab.inspectPoint(cssX, cssY) }
                ui.waitUntil(timeoutMillis = 15_000L) {
                    host.commentStore.stateFor(scope).draft != null
                }
                val draft = requireNotNull(host.commentStore.stateFor(scope).draft)
                assertEquals("Expected picked tag <$expectedTag> at ($cssX,$cssY)", expectedTag, draft.identity?.tag)
                ui.onNodeWithTag("web-comment-draft-bar").assertIsDisplayed()
                ui.onNodeWithTag("web-comment-note-input").performTextReplacement(note)
                ui.onNodeWithTag("web-comment-save-pin").performClick()
                ui.waitUntil(timeoutMillis = 15_000L) {
                    host.commentStore.stateFor(scope).draft == null &&
                        host.commentStore.pinCount(scope) == countBefore + 1
                }
                return host.commentStore
                    .stateFor(scope)
                    .stack.pins
                    .last()
            }

            // 2. Add 3 numbered comments on <h1> (#1), .card (#2), and .icon (#3)
            val pin1 = pickAndSavePin(100f, 90f, "h1", "放大主标题并改暖橙色")
            val pin2 = pickAndSavePin(100f, 180f, "div", "卡片增加柔和边框")
            val pin3 = pickAndSavePin(48f, 278f, "img", "图标换高对比配色")

            assertEquals(listOf(1, 2, 3), listOf(pin1.number, pin2.number, pin3.number))
            assertTrue("Saving pins must NEVER auto-handoff or auto-send", handedOffPayloads.isEmpty())
            assertTrue("Saving pins must NEVER auto-trigger handoff callback", acceptedCallbacks.isEmpty())

            // Verify selector, DOM path, and 27 curated computed CSS styles on real GeckoView DOM
            val curatedKeys = WebCommentTokens.CURATED_CSS_KEYS.toSet()
            assertEquals(27, curatedKeys.size)
            val id1 = requireNotNull(pin1.identity)
            assertEquals("#hero-header>h1", id1.selector)
            assertTrue("DOM path should include header#hero-header: ${id1.domPath}", id1.domPath.contains("header#hero-header"))
            assertEquals("rgb(30, 64, 175)", id1.css["background-color"])
            assertEquals("24px", id1.css["font-size"])
            assertTrue(id1.css.keys.isNotEmpty() && id1.css.keys.all { it in curatedKeys })

            val id2 = requireNotNull(pin2.identity)
            assertEquals("#info-section>div.card", id2.selector)
            assertEquals("rgb(241, 245, 249)", id2.css["background-color"])
            assertTrue("Expected rich curated styles captured on .card, got ${id2.css.keys}", id2.css.size >= 10)
            assertTrue(id2.css.keys.all { it in curatedKeys })
            assertTrue("JS should have updated .card text: ${id2.text}", id2.text.contains("JS+SVG已加载"))

            val id3 = requireNotNull(pin3.identity)
            assertEquals("#media-section>img.icon", id3.selector)
            assertTrue("Captured img HTML should reference icon.svg: ${id3.html}", id3.html.contains("icon.svg"))

            // 3. Delete #2 via real WebCommentReviewSheet -> verify remaining pins stay #1 and #3
            ui.onNodeWithText("批注 (3)").performScrollTo().performClick()
            ui.onNodeWithTag("web-comment-review-sheet").assertIsDisplayed()
            ui.onNodeWithContentDescription("删除批注 #2").performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                host.commentStore
                    .stateFor(scope)
                    .stack.pins
                    .map { it.number } == listOf(1, 3)
            }
            ui.onNodeWithContentDescription("关闭批注清单").performClick()

            // Add comment #4 on sensitive <input type="password"> -> verify #4 numbering & strict redaction
            val pin4 = pickAndSavePin(100f, 358f, "input", "密码框增加显隐切换")
            assertEquals(4, pin4.number)
            assertEquals(
                listOf(1, 3, 4),
                host.commentStore
                    .stateFor(scope)
                    .stack.pins
                    .map { it.number },
            )
            val id4 = requireNotNull(pin4.identity)
            assertEquals("#auth-section>input", id4.selector)
            assertFalse("Password value must NEVER leak in HTML", id4.html.contains(secretPassword))
            assertFalse("Password value must NEVER leak in text", id4.text.contains(secretPassword))
            assertTrue("Password input HTML must be redacted: ${id4.html}", id4.html.contains("[redacted]"))
            assertTrue("Saving #4 must still never auto-send", handedOffPayloads.isEmpty())

            // Handoff pins [#1, #3, #4] into composer draft -> verify grouping, redaction, and autoSent == false
            ui.onNodeWithTag("web-comment-handoff-btn").performScrollTo().performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                handedOffPayloads.size == 1 && acceptedCallbacks.size == 1 && !host.tabManager.panelVisible
            }
            val firstHandoff = handedOffPayloads.single()
            assertFalse("Composer draft handoff must NEVER auto-send", firstHandoff.autoSent)
            assertEquals(3, firstHandoff.pinCount)
            assertEquals(
                listOf("#hero-header", "#media-section", "#auth-section"),
                firstHandoff.groups.map { it.label },
            )
            assertTrue(firstHandoff.promptText.contains("Comment 1"))
            assertFalse(firstHandoff.promptText.contains("Comment 2"))
            assertTrue(firstHandoff.promptText.contains("Comment 3"))
            assertTrue(firstHandoff.promptText.contains("Comment 4"))
            assertFalse("Handoff prompt must NEVER contain password secret", firstHandoff.promptText.contains(secretPassword))

            // 4. Simulate Agent editing index.html + styles.css on disk, re-open hidden preview, and hot-reload
            applyAgentV2Edits(projectDir)
            ui.runOnIdle { host.showPanel(provenance) }
            ui.onNodeWithTag("web-preview-workspace").assertIsDisplayed()
            ui.runOnIdle {
                host.commentStore.setOverlayReady(scope, false)
                host.notifyAgentUpdatedArtifact(provenance, File(projectDir, "index.html").canonicalPath)
            }
            ui.waitUntil(timeoutMillis = 30_000L) {
                liveTab.pageTitle == "L05_V2_ALL_LOADED" && host.commentStore.stateFor(scope).overlayReady
            }

            // Re-annotate updated <h1> after reload -> verify new title, new warm-orange CSS, and pin #5!
            val pin5 = pickAndSavePin(100f, 90f, "h1", "新暖橙标题确认生效，再微调圆角")
            assertEquals(5, pin5.number)
            val id5 = requireNotNull(pin5.identity)
            assertEquals("#hero-header>h1", id5.selector)
            assertTrue("Reloaded H1 text must reflect V2 disk edit: ${id5.text}", id5.text.contains("更新后的暖橙主标题"))
            assertEquals("rgb(234, 88, 12)", id5.css["background-color"])
            assertEquals("30px", id5.css["font-size"])

            // Second-round safe draft handoff
            ui.onNodeWithTag("web-comment-handoff-btn").performScrollTo().performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                handedOffPayloads.size == 2 && acceptedCallbacks.size == 2 && !host.tabManager.panelVisible
            }
            val secondHandoff = handedOffPayloads.last()
            assertFalse(secondHandoff.autoSent)
            assertEquals(1, secondHandoff.pinCount)
            assertTrue(secondHandoff.promptText.contains("Comment 5"))
            assertTrue(secondHandoff.promptText.contains("更新后的暖橙主标题"))
            assertTrue(secondHandoff.promptText.contains("rgb(234, 88, 12)"))
            assertNotNull(secondHandoff.provenance)
        } finally {
            try {
                InstrumentationRegistry.getInstrumentation().runOnMainSync { host.dispose() }
            } finally {
                projectDir.deleteRecursively()
                assertFalse("Temporary multi-file project dir must be cleaned up", projectDir.exists())
            }
        }
    }
}
