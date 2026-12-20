package app.hermes.android

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream

class LibraryArtifactsDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    @Test
    fun oversizedPrivateFileIsRetainedWithoutOfferingAnUnboundedDownload() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = app.getSharedPreferences("large-delivery-${java.util.UUID.randomUUID()}", 0)
        val allowed = mutableStateOf(true)
        val actions =
            LibraryActions(
                owner = "fixture",
                canRead = { allowed.value },
                jump = { error("no automatic navigation") },
                setKept = { _, _ -> false },
                dismiss = { false },
                undo = { false },
                downloadable = { false },
                download = { error("no full allocation") },
            )
        try {
            val path = "/reports/budget.txt"
            val data = """{"resolved_path":"$path","files_modified":["$path"],"bytes_written":${MAX_MANAGED_SAVE_BYTES + 1}}"""
            val row = Part.Tool("op", "write_file", "completed", "", data, 1L, false, serverMessageId = 9L)
            val file = requireNotNull(ServerDelivery.from(row)?.artifact("rose", "s1", "预算", 1L))
            assertTrue(LibraryArtifactIndex(prefs, "fixture").recordDeliveries(listOf(file)))
            val reopened = LibraryArtifactIndex(prefs, "fixture").all().single()
            ui.setContent {
                HermesTheme { ManagedSaveCard(reopened, actions, { allowed.value }, showTitle = true) }
            }
            ui.onNodeWithText("budget.txt").assertIsDisplayed()
            ui.onNodeWithText("最多另存 256 MiB", substring = true).assertIsDisplayed()
            ui.onNodeWithText("分块另存").assertDoesNotExist()
            ui.runOnIdle { allowed.value = false }
            ui.onNodeWithTag("large-generated-file").assertDoesNotExist()
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun privateScratchIsUnlinkedDuringDownloadAndAfterCancellation() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val directory = java.io.File(context.cacheDir, "large-delivery-${java.util.UUID.randomUUID()}")
            check(directory.mkdir())
            try {
                var checked = false
                val transfer =
                    ManagedSave(
                        directory,
                        MAX_COMPOSER_ATTACHMENT_BYTES + 1L,
                        "test.txt",
                        "text/plain",
                        DeliveryLease { true },
                        recheck = {},
                        fetch = {
                            checked = true
                            assertTrue(directory.list().orEmpty().isEmpty())
                            throw kotlinx.coroutines.CancellationException()
                        },
                        pin = { error("cancelled") },
                    )
                val failure = runCatching { transfer.write({}, { error("no destination expected") }) }.exceptionOrNull()
                assertTrue(checked)
                assertTrue(failure is kotlinx.coroutines.CancellationException)
                assertTrue(directory.list().orEmpty().isEmpty())
            } finally {
                directory.delete()
            }
            Unit
        }

    @Test
    fun committedServerFilesSurviveLibraryReloadWithoutPublishingHostPaths() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("generated-files-test-${java.util.UUID.randomUUID()}", 0)
        try {
            val index = LibraryArtifactIndex(preferences, "synthetic")
            val path = "/opt/data/reports/周报.md"

            fun row(
                id: Long,
                directory: String = "reports",
            ): SessionMessage {
                val file = path.replace("reports", directory)
                val result = """{"resolved_path":"$file","files_modified":["$file"],"bytes_written":5}"""
                val part = Part.Tool("op", "write_file", "completed", "", result, 1L, false, serverMessageId = id)
                return SessionMessage("assistant", "", serverId = id, orderedParts = listOf(part))
            }
            val prose = SessionMessage("assistant", "MEDIA:$path", serverId = 1)
            index.indexSessionMessages("rose", "s1", "更新", listOf(prose, row(3), row(4), row(5, "other")))
            index.indexSessionMessages("rose", "s1", "更新", listOf(row(3)))
            assertFalse(preferences.all.toString().contains("/opt/data"))
            val loaded = LibraryArtifactIndex(preferences, "synthetic").all()
            assertEquals(setOf(4L, 5L), loaded.map { it.messageId }.toSet())
            val older = loaded.single { it.messageId == 4L }
            assertTrue(index.setKept(older, true))
            index.indexSessionMessages("rose", "s1", "更新", listOf(row(6)))
            assertFalse(index.currentReceipt(older))
            assertTrue(index.all().single { it.messageId == 4L }.kept)
            assertFalse(index.all().single { it.messageId == 6L }.kept)
            assertTrue(index.dismiss(index.all().single { it.messageId == 6L }))
            val reopened = LibraryArtifactIndex(preferences, "synthetic")
            assertTrue(reopened.all().single { it.messageId == 4L }.kept)
            assertFalse(reopened.currentReceipt(older))
            assertTrue(reopened.currentReceipt(loaded.single { it.messageId == 5L }))
            assertTrue(loaded.all { it.title == "周报.md" && it.deliveryReference() != null })
            assertTrue(LibraryArtifactIndex(preferences, "another").all().isEmpty())
        } finally {
            preferences.edit().clear().commit()
        }
    }

    private val items = mutableStateOf<List<SafeLibraryArtifact>>(emptyList())
    private var opened: SafeLibraryArtifact? = null
    private val table =
        SafeLibraryArtifact(
            id = "budget",
            kind = LibraryArtifactKind.TABLE,
            title = "秋游预算",
            subtitle = "2 列 · 2 行",
            payloadText = "项目,金额\n住宿,\"1,200\"\n交通,300",
            profile = "planner",
            sessionId = "trip",
            sessionTitle = "周末行程",
            timestampMs = 1_750_000_000_000,
            messageId = 42L,
        )
    private val link =
        table.copy(
            id = "guide",
            kind = LibraryArtifactKind.LINK,
            title = "露营指南",
            subtitle = "example.org",
            payloadText = "",
            safeHttpsUrl = "https://example.org/guide",
        )

    @Test
    fun forwardUsesVerifiedBytesChecksLateDenialsAndNeverReplacesTheDraft() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val store = ComposerAttachmentStore(context)
            val bytes = byteArrayOf(3, 5, 11)
            val file = HostedGroupFile("doc", "线路.pdf", "application/pdf", bytes.size.toLong(), "file")
            val item =
                table.copy(
                    id = "team-doc",
                    title = file.name,
                    kind = LibraryArtifactKind.ATTACHMENT,
                    payloadText = "group:event:doc",
                    sessionId = "group:4:trip:room",
                    messageId = null,
                    group = LibraryGroupSource("event", 14L, "bot", file),
                )
            val draft =
                SessionState("target").apply {
                    botProfile = "writer"
                    appendToDraft("请核对路线")
                }
            var allowed = true
            var loseAccess = true
            val actions =
                LibraryActions(
                    owner = "sample",
                    canRead = { allowed },
                    jump = { error("不能自动打开来源") },
                    setKept = { _, _ -> false },
                    dismiss = { false },
                    undo = { false },
                    downloadable = { true },
                    download = {
                        if (loseAccess) allowed = false
                        bytes
                    },
                )

            fun request() = LibraryDraft(item, requireNotNull(item.transferContent()))

            suspend fun apply(request: LibraryDraft) = request.place(actions, draft, store, { 1 }) { true }
            try {
                assertFalse(apply(request()))
                assertTrue(draft.draftAttachments.isEmpty())
                assertEquals("请核对路线", draft.input)
                allowed = true
                loseAccess = false
                val valid = request()
                assertTrue(apply(valid))
                assertFalse(apply(valid))
                val copy = draft.draftAttachments.single()
                assertEquals("请核对路线", draft.input)
                assertTrue(bytes.contentEquals(store.read(copy)))
                assertEquals(file.mime, copy.mime)
                assertTrue(draft.queue.entries.isEmpty())
                allowed = false
                assertFalse(apply(request()))
                assertTrue(bytes.contentEquals(store.read(copy)))
            } finally {
                draft.draftAttachments.forEach(store::discard)
            }
        }

    @Test
    fun sharingDoesNotPutMarkersOrPrivatePathsInTheIntent() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val web = requireNotNull(link.transferContent()).share(context, null)
        assertEquals("https://example.org/guide", web.intent.getStringExtra(Intent.EXTRA_TEXT))
        assertNull(web.intent.clipData)
        val staged = requireNotNull(table.transferContent()).share(context, null)
        try {
            val intent = staged.intent
            assertEquals(Intent.ACTION_SEND, intent.action)
            assertEquals("text/csv", intent.type)
            assertNull(intent.getStringExtra(Intent.EXTRA_TEXT))
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
            val uri = requireNotNull(intent.clipData?.getItemAt(0)?.uri)
            assertEquals("content", uri.scheme)
            val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
            assertEquals(exportLibraryTableCsv(table), bytes.decodeToString())
        } finally {
            staged.discard()
        }
    }

    private fun show(
        rows: List<SafeLibraryArtifact>,
        load: suspend (SafeLibraryArtifact) -> ByteArray = { error("没有原件") },
    ) {
        items.value = rows
        val actions =
            LibraryActions(
                owner = "device-test",
                canRead = { item -> items.value.any { it.id == item.id } },
                jump = { opened = it },
                setKept = { entry, keep ->
                    items.value = items.value.map { if (it.id == entry.id) it.copy(kept = keep) else it }
                    true
                },
                dismiss = { item ->
                    items.value = items.value.filterNot { it.id == item.id }
                    true
                },
                undo = { item ->
                    items.value = items.value + item
                    true
                },
                downloadable = { it.group?.file != null },
                download = load,
            )
        ui.setContent { HermesTheme { LibraryArtifactsScreen(items.value, actions) } }
    }

    @Test
    fun workbenchPreviewsUseTheActualTableSvgAndFlowchartWithoutDownloadingFiles() {
        val now = System.currentTimeMillis()
        val budget = table.copy(
            title = "周末徒步预算", sessionTitle = "周末徒步", profile = "向导", timestampMs = now,
            payloadText = "项目,人数,预算,实际\n营地,4,¥320,¥280\n交通,4,¥180,¥168\n餐食,4,¥240,¥209",
        )
        val elevation = budget.copy(
            id = "elevation", title = "沿途海拔", kind = LibraryArtifactKind.DIAGRAM, subtitle = "SVG",
            payloadText = """<svg viewBox="0 0 240 124" xmlns="http://www.w3.org/2000/svg">
                <path d="M12 28H230M12 64H230M12 100H230" stroke="#b5cad6" stroke-width="1"/>
                <path d="M12 100L12 87L45 71L78 78L110 47L142 24L172 49L202 43L230 82V100Z" fill="#bee3ed"/>
                <path d="M12 87L45 71L78 78L110 47L142 24L172 49L202 43L230 82" fill="none" stroke="#087ba6" stroke-width="4"/>
                <circle cx="142" cy="24" r="6" fill="#087ba6"/>
                <text x="12" y="118" font-size="14" fill="#567185">0 km</text>
                <text x="195" y="118" font-size="14" fill="#567185">8 km</text>
            </svg>""", timestampMs = now - 1,
        )
        val route = budget.copy(
            id = "route", title = "营地路线", kind = LibraryArtifactKind.DIAGRAM, subtitle = "Mermaid",
            payloadText = "flowchart TD\nA[北门] --> B[山脊]\nA --> C[湖畔]\nB --> D[营地]\nC --> D",
            timestampMs = now - 2,
        )
        show(listOf(budget, elevation, route))
        for (card in listOf("table-budget", "svg-elevation", "graph-route")) {
            try {
                ui.waitUntil(5000) {
                    ui.onAllNodesWithTag("cover-$card", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
            } catch (failure: Throwable) {
                throw AssertionError("missing $card", failure)
            }
        }
        ui.onNodeWithText("¥280").assertIsDisplayed()
        ui.onNodeWithText("营地路线").assertIsDisplayed()
        ui.onNodeWithText("周末徒步预算").performClick()
        ui.onNodeWithText("导出 CSV").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { items.value = emptyList() }
        ui.onNodeWithTag("cover-table-budget", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun linksDoNotCrowdTheDefaultViewAndRevocationClosesAnOpenPreview() {
        show(listOf(table, link))
        ui.onNodeWithText("露营指南").assertDoesNotExist()
        ui.onNodeWithText("图片").assertDoesNotExist()
        ui.onNodeWithText("文件").assertDoesNotExist()
        ui.onNodeWithText("链接").performClick()
        ui.onNodeWithText("露营指南").performTouchInput { longClick() }
        ui.onNodeWithText("保留").performClick()
        ui.onNodeWithText("全部").performClick()
        ui.onNodeWithText("露营指南").assertIsDisplayed()
        ui.onNodeWithText("秋游预算").performClick()
        ui.onNodeWithText("导出 CSV").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("回到原消息").performClick()
        ui.runOnIdle { assertEquals(table, opened) }
        ui.onNodeWithText("秋游预算").performClick()
        ui.onNodeWithText("导出 CSV").assertExists()
        ui.runOnIdle { items.value = emptyList() }
        ui.onNodeWithText("导出 CSV").assertDoesNotExist()
        ui.onNodeWithText("秋游预算").assertDoesNotExist()
        ui.onNodeWithText("全部").assertDoesNotExist()
    }

    @Test
    fun removedDeliveryCanBeRestoredWithoutChangingItsOriginalMessage() {
        show(listOf(table))
        ui.onNodeWithText("秋游预算").performTouchInput { longClick() }
        ui.onNodeWithText("从产物移除").performClick()
        ui.onNodeWithText("秋游预算").assertDoesNotExist()
        ui.onNodeWithText("撤销").performClick()
        ui.onNodeWithText("秋游预算").assertIsDisplayed()
        ui.runOnIdle { assertEquals(listOf(table), items.value) }
    }

    @Test
    fun fourFilesInOneReplyStayOrderedAcrossSummaryGridAndSwiping() {
        val image =
            ByteArrayOutputStream().use { out ->
                val sample = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
                sample.eraseColor(Color.rgb(50, 91, 130))
                sample.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        val rows =
            (1..4).map { number ->
                val file = HostedGroupFile("id$number", "图片$number.png", "image/png", image.size.toLong(), "image")
                table.copy(
                    id = file.id,
                    title = file.name,
                    subtitle = "群附件",
                    kind = LibraryArtifactKind.ATTACHMENT,
                    payloadText = "group:event:${file.id}",
                    sessionId = "group:7:planner:group",
                    messageId = null,
                    group = LibraryGroupSource("event", 5L, "author", file),
                )
            }
        show(rows + table + link) { image }
        ui.onNodeWithText("+1").assertIsDisplayed()
        ui.onNodeWithText("图片").performClick()
        ui.onNodeWithContentDescription("查看图片2.png").performClick()
        ui.onNodeWithText("2 / 4").assertIsDisplayed()
        ui.onNodeWithTag("library-image-pages").performTouchInput { swipeLeft() }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("3 / 4").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("回到原消息").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(rows[2], opened) }
    }
}
