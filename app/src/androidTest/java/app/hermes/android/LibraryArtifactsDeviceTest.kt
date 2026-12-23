package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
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
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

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
            val data = """{"resolved_path":"$path","files_modified":["$path"],"bytes_written":${Long.MAX_VALUE}}"""
            val row = Part.Tool("op", "write_file", "completed", "", data, 1L, false, serverMessageId = 9L)
            val file = requireNotNull(ServerDelivery.from(row)?.artifact("rose", "s1", "预算", 1L))
            assertTrue(LibraryArtifactIndex(prefs, "fixture").recordDeliveries(listOf(file)))
            val reopened = LibraryArtifactIndex(prefs, "fixture").all().single()
            ui.setContent {
                HermesTheme { ManagedSaveCard(reopened, actions, { allowed.value }, showTitle = true) }
            }
            ui.onNodeWithText("budget.txt").assertIsDisplayed()
            ui.onNodeWithText("无法在手机上安全暂存", substring = true).assertIsDisplayed()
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
    fun narrowPreviewLabelsMatchWhatWillBePlacedInTheDraftAtDoubleTextSize() {
        val file = HostedGroupFile("doc", "线路.pdf", "application/pdf", 3L, "file")
        val attachment =
            table.copy(
                id = "team-doc",
                title = file.name,
                kind = LibraryArtifactKind.ATTACHMENT,
                payloadText = "group:event:doc",
                sessionId = "group:4:trip:room",
                messageId = null,
                group = LibraryGroupSource("event", 14L, "bot", file),
            )
        val selected = mutableStateOf(attachment)
        val grants = DeliveryRevocations()
        val requests = mutableListOf<LibraryDraft>()
        val actions =
            LibraryActions(
                owner = "fixture",
                canRead = { true },
                jump = { error("Unexpected jump") },
                setKept = { _, _ -> false },
                dismiss = { false },
                undo = { false },
                capture = { profile, sid -> grants.capture(profile, setOf(sid)) },
                downloadable = { it == attachment },
                download = { error("No destination chosen") },
                forward = { requests.add(it) },
            )
        ui.setContent {
            val density = Density(LocalDensity.current.density, fontScale = 2f)
            CompositionLocalProvider(LocalDensity provides density) {
                HermesTheme {
                    Box(Modifier.width(320.dp)) {
                        val item = selected.value
                        val commands = rememberLibraryCommands(item, actions, {})
                        LibraryPreviewToolbar(item, commands, {}, {})
                    }
                }
            }
        }
        for (label in listOf("回到原消息", "更多操作", "关闭预览")) {
            ui.onNodeWithContentDescription(label).assertHasClickAction().assertIsDisplayed()
        }
        ui.onNodeWithText("加入草稿").assertDoesNotExist()
        ui
            .onNodeWithText("添加附件")
            .assertHasClickAction()
            .assertIsDisplayed()
            .performClick()
        ui.runOnIdle {
            val request = requests.single()
            assertEquals(attachment, request.source)
            assertNull(request.content.draftText)
            assertEquals(AppIconName.Paperclip, request.content.draftAction.icon)
            assertEquals("将附件加入草稿", request.content.draftAction.destination)
            selected.value = table
        }
        ui.onNodeWithText("添加附件").assertDoesNotExist()
        ui
            .onNodeWithText("加入草稿")
            .assertHasClickAction()
            .assertIsDisplayed()
            .performClick()
        ui.runOnIdle {
            assertEquals(2, requests.size)
            val request = requests.last()
            assertEquals(table, request.source)
            assertTrue(
                request.content.draftText
                    .orEmpty()
                    .contains("住宿"),
            )
            assertEquals("将文字加入草稿", request.content.draftAction.destination)
        }
    }

    @Test
    fun aRecreatedSourceCanAddItsOwnAttachmentWithoutReplacingAnAlreadyChosenCopy() =
        runBlocking {
            val store = ComposerAttachmentStore(InstrumentationRegistry.getInstrumentation().targetContext)
            val file = HostedGroupFile("doc", "线路.pdf", "application/pdf", 3L, "file")
            val prior =
                table.copy(
                    id = "team-doc",
                    title = file.name,
                    kind = LibraryArtifactKind.ATTACHMENT,
                    payloadText = "group:event:doc",
                    sessionId = "group:4:trip:room",
                    messageId = null,
                    group = LibraryGroupSource("event", 14L, "bot", file),
                )
            val next = prior.copy(indexOwner = "replacement")
            val target =
                SessionState("unchanged-target").apply {
                    botProfile = "writer"
                    check(appendToDraft("保留原文"))
                }
            val grants = DeliveryRevocations()
            var source = prior
            val first = byteArrayOf(3, 5, 11)
            val second = byteArrayOf(4, 6, 12)
            var downloads = 0
            val actions =
                LibraryActions(
                    owner = "fixture",
                    canRead = { it == source },
                    jump = { error("Unexpected jump") },
                    setKept = { _, _ -> false },
                    dismiss = { false },
                    undo = { false },
                    capture = { profile, sid -> grants.capture(profile, setOf(sid)) },
                    downloadable = { it == source },
                    download = { item ->
                        check(item == source)
                        downloads++
                        if (item == prior) first else second
                    },
                )

            fun request() = LibraryDraft(source, requireNotNull(source.transferContent()), actions)

            suspend fun place(draft: LibraryDraft) = draft.place(actions, target, store, { 1 }) { true }

            try {
                val late = request()
                assertTrue(place(request()))
                val original = target.draftAttachments.single()
                assertFalse(place(request()))
                assertEquals(1, downloads)
                grants.revoke(source.profile)
                source = next
                assertFalse(place(late))
                assertEquals(listOf(original), target.draftAttachments)
                assertTrue(first.contentEquals(store.read(original)))
                assertTrue(place(request()))
                assertFalse(place(request()))
                assertEquals(2, downloads)
                val copies = target.draftAttachments
                assertEquals(2, copies.size)
                assertEquals(original, copies.first())
                assertFalse(copies.first().sourceUri == copies.last().sourceUri)
                assertTrue(first.contentEquals(store.read(copies.first())))
                assertTrue(second.contentEquals(store.read(copies.last())))
                assertEquals("保留原文", target.input)
                assertTrue(target.queue.entries.isEmpty())
            } finally {
                target.draftAttachments.forEach(store::discard)
            }
        }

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
            val grants = DeliveryRevocations()
            val actions =
                LibraryActions(
                    owner = "sample",
                    canRead = { allowed },
                    capture = { profile, sid -> grants.capture(profile, setOf(sid)) },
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

            fun request() = LibraryDraft(item, requireNotNull(item.transferContent()), actions)

            suspend fun apply(request: LibraryDraft) = request.place(actions, draft, store, { 1 }) { true }
            try {
                assertFalse(apply(request()))
                assertTrue(draft.draftAttachments.isEmpty())
                assertEquals("请核对路线", draft.input)
                allowed = true
                loseAccess = false
                val prior = request()
                grants.revoke(item.profile, item.sessionId)
                assertFalse(apply(prior))
                assertTrue(draft.draftAttachments.isEmpty())
                assertEquals("请核对路线", draft.input)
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
    fun replyAndLibraryOpenTheSameVersionWithActionsAboveScrollableText() {
        val allowed = mutableStateOf(true)
        val chat = mutableStateOf(true)
        val grants = DeliveryRevocations()
        val original = "本次核对\n" + "步骤和结果\n".repeat(480) + "正文末行"
        val bytes = original.encodeToByteArray()
        val path = "/work/notes.txt"
        val proof = """{"resolved_path":"$path","files_modified":["$path"],"bytes_written":${bytes.size}}"""
        val row = Part.Tool("op", "write_file", "completed", "", proof, 1L, false, serverMessageId = 8L)
        val reply = requireNotNull(ServerDelivery.from(row)?.artifact("rose", "s1", "", 1L))
        val item = reply.copy(sessionTitle = "核对记录", writeDigest = phoneTextDigest(original))
        val transport = OkHttpClient.Builder().addInterceptor { error("no external network") }.build()
        val client =
            ServerDeliveryClient(
                "https://fixture.invalid".toHttpUrl(),
                transport,
                expand = { _, _, _, _ -> error("not a save") },
                permission = { profile, sid -> grants.capture(profile, setOf(sid)) },
                versions = DeliveryVersions({ null }) { _, _ -> true },
                currentReceipt = { it == item && allowed.value },
            )
        val downloads = mutableListOf<SafeLibraryArtifact>()
        val permitPreview = CompletableDeferred<Unit>()
        var transfer: LibraryDraft? = null
        val actions =
            LibraryActions(
                owner = "fixture",
                canRead = { it == item && allowed.value },
                jump = { opened = it },
                setKept = { _, _ -> false },
                dismiss = { false },
                undo = { false },
                downloadable = { it == item && allowed.value },
                download = {
                    downloads.add(it)
                    permitPreview.await()
                    bytes
                },
                forward = { transfer = it },
                current = { allowed.value },
                deliveries = client,
                resolveGenerated = { item.takeIf { approved -> approved.sameDeliveryAs(it) && allowed.value } },
                editor = { source ->
                    if (source == item) LibraryFileLink(false, { allowed.value }) { error("no automatic edit") } else null
                },
                capture = { profile, sid -> grants.capture(profile, setOf(sid)) },
            )

        fun readPreview() {
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("library-text-body").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("编辑原文件").assertIsDisplayed()
            ui.onNodeWithText("添加附件").assertIsDisplayed()
            ui.onNodeWithText("正文末行", substring = true).performScrollTo().assertIsDisplayed()
            ui.onNodeWithTag("library-preview-actions").assertIsDisplayed()
            ui.onNodeWithContentDescription("更多操作").assertIsDisplayed()
        }

        try {
            ui.setContent {
                HermesTheme(darkTheme = !chat.value) {
                    if (chat.value) {
                        GeneratedFileCard(reply, actions) { allowed.value }
                    } else {
                        LibraryArtifactsScreen(if (allowed.value) listOf(item) else emptyList(), actions)
                    }
                }
            }
            ui.onNodeWithText("保存到下载").assertIsDisplayed()
            ui.onNodeWithText("另存").assertIsDisplayed()
            ui.onNodeWithTag("generated-file").performClick()
            ui.onNodeWithText("编辑原文件").assertDoesNotExist()
            permitPreview.complete(Unit)
            readPreview()
            ui.onNode(hasText("回到原消息") or hasContentDescription("回到原消息")).assertIsDisplayed().performClick()
            ui.runOnIdle {
                assertEquals(item, opened)
                assertNull(transfer)
                chat.value = false
            }
            ui.onNodeWithText("notes.txt").performClick()
            readPreview()
            ui.onNodeWithText("添加附件").assertIsDisplayed().performClick()
            ui.runOnIdle {
                val draft = requireNotNull(transfer)
                assertEquals(item, draft.source)
                assertNull(draft.content.draftText)
                assertEquals("将附件加入草稿", draft.content.draftAction.destination)
                assertTrue(draft.available(actions))
                assertEquals(listOf(item, item), downloads)
            }
            ui.onNodeWithText("notes.txt").performClick()
            readPreview()
            ui.runOnIdle {
                grants.revoke(item.profile, item.sessionId)
                allowed.value = false
            }
            ui.onNodeWithTag("library-text-body").assertDoesNotExist()
            ui.runOnIdle {
                allowed.value = true
                assertFalse(requireNotNull(transfer).available(actions))
            }
            ui.onNodeWithTag("library-preview-actions").assertDoesNotExist()
            assertEquals(3, downloads.size)
        } finally {
            transport.dispatcher.executorService.shutdown()
            transport.connectionPool.evictAll()
        }
    }

    @Test
    fun generatedImageUsesItsVerifiedBytesForBothShareAndDraftWithoutAutoSending() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val store = ComposerAttachmentStore(context)
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            val bytes =
                ByteArrayOutputStream().use { output ->
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.toByteArray()
                }
            bitmap.recycle()
            val tool =
                Part.Tool(
                    "generate",
                    "image_generate",
                    "completed",
                    "",
                    """{"success":true,"image":"/work/images/test.png"}""",
                    1L,
                    false,
                    serverMessageId = 8L,
                )
            val item = requireNotNull(ServerDelivery.from(tool)?.artifact("rose", "s1", "", 1L))
            val grants = DeliveryRevocations()
            val transport = OkHttpClient.Builder().addInterceptor { error("no external network") }.build()
            val client =
                ServerDeliveryClient(
                    "https://fixture.invalid".toHttpUrl(),
                    transport,
                    expand = { _, _, _, _ -> error("no external expansion") },
                    permission = { profile, sid -> grants.capture(profile, setOf(sid)) },
                    versions = DeliveryVersions({ null }) { _, _ -> true },
                )
            val actions =
                LibraryActions(
                    owner = "synthetic",
                    canRead = { it == item },
                    jump = {},
                    setKept = { _, _ -> false },
                    dismiss = { false },
                    undo = { false },
                    downloadable = { it == item },
                    download = { bytes },
                    deliveries = client,
                    capture = { profile, sid -> grants.capture(profile, setOf(sid)) },
                )
            val content = requireNotNull(item.transferContent())
            val target = SessionState("target").apply { botProfile = "tester" }
            val staged = content.share(context, bytes)
            try {
                val original =
                    requireNotNull(
                        staged.intent.clipData
                            ?.getItemAt(0)
                            ?.uri,
                    )
                assertTrue(requireNotNull(context.contentResolver.openInputStream(original)).use { it.readBytes() }.contentEquals(bytes))
                val transfer = LibraryDraft(item, content, actions)
                assertTrue(transfer.place(actions, target, store, { 1 }) { true })
                val attachment = target.draftAttachments.single()
                assertTrue(store.read(attachment).contentEquals(bytes))
                assertEquals("image/png", attachment.mime)
                assertTrue(target.queue.entries.isEmpty())
            } finally {
                target.draftAttachments.forEach(store::discard)
                staged.discard()
                transport.dispatcher.executorService.shutdown()
                transport.connectionPool.evictAll()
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
                capture = { _, _ -> { true } },
            )
        ui.setContent { HermesTheme { LibraryArtifactsScreen(items.value, actions) } }
    }

    @Test
    fun workbenchPreviewsUseTheActualTableSvgAndFlowchartWithoutDownloadingFiles() {
        val now = System.currentTimeMillis()
        val budget =
            table.copy(
                title = "周末徒步预算",
                sessionTitle = "周末徒步",
                profile = "向导",
                timestampMs = now,
                payloadText = "项目,人数,预算,实际\n营地,4,¥320,¥280\n交通,4,¥180,¥168\n餐食,4,¥240,¥209",
            )
        val elevation =
            budget.copy(
                id = "elevation",
                title = "沿途海拔",
                kind = LibraryArtifactKind.DIAGRAM,
                subtitle = "SVG",
                payloadText = """<svg viewBox="0 0 240 124" xmlns="http://www.w3.org/2000/svg">
                <path d="M12 28H230M12 64H230M12 100H230" stroke="#b5cad6" stroke-width="1"/>
                <path d="M12 100L12 87L45 71L78 78L110 47L142 24L172 49L202 43L230 82V100Z" fill="#bee3ed"/>
                <path d="M12 87L45 71L78 78L110 47L142 24L172 49L202 43L230 82" fill="none" stroke="#087ba6" stroke-width="4"/>
                <circle cx="142" cy="24" r="6" fill="#087ba6"/>
                <text x="12" y="118" font-size="14" fill="#567185">0 km</text>
                <text x="195" y="118" font-size="14" fill="#567185">8 km</text>
            </svg>""",
                timestampMs = now - 1,
            )
        val route =
            budget.copy(
                id = "route",
                title = "营地路线",
                kind = LibraryArtifactKind.DIAGRAM,
                subtitle = "Mermaid",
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
        ui.onNodeWithText("从成果移除").performClick()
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
        ui.onNodeWithText("回到原消息").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(rows[2], opened) }
    }

    private class DeviceSandbox : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        val prefix = "library-owner-" + UUID.randomUUID()
        private val root = File(baseContext.cacheDir, prefix).apply { check(mkdir()) }
        private val names = mutableSetOf<String>()
        val searchDb = "$prefix-search.db"

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = root

        override fun getCacheDir(): File = root

        override fun getNoBackupFilesDir(): File = root

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            val isolated = "$prefix-$name"
            synchronized(names) { names.add(isolated) }
            return baseContext.getSharedPreferences(isolated, mode)
        }

        fun finish() {
            synchronized(names) { names.toList() }.forEach { baseContext.deleteSharedPreferences(it) }
            runCatching { baseContext.deleteDatabase(searchDb) }
            check(root.canonicalFile.parentFile == baseContext.cacheDir.canonicalFile && root.canonicalFile.name == prefix)
            if (root.exists()) check(root.deleteRecursively())
        }
    }

    private inner class SameNameHarness : AutoCloseable {
        val app = DeviceSandbox()
        val profile = "rose"
        val sid = "s1"
        val smallPath = "/work/notes.txt"
        val smallBody = "新一代核对结果\n第二行"
        val answerBody = "新一代正文"
        val smallReceipt =
            """{"resolved_path":"$smallPath","files_modified":["$smallPath"],"bytes_written":${smallBody.encodeToByteArray().size}}"""
        val smallTool = Part.Tool("call", "write_file", "completed", "", smallReceipt, 1L, false, serverMessageId = 9L)
        val downloads = AtomicInteger()
        val historyReads = AtomicInteger()
        val active = mutableStateOf(true)

        private fun respond(request: Request): Response {
            verifyNativeWriteGuard(request)
            val url = request.url
            check(url.host == "127.0.0.1" && url.queryParameter("profile") == profile && request.method == "GET")
            val response =
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("fixture")
            val length = smallBody.encodeToByteArray().size
            val data =
                when (url.encodedPath) {
                    "/api/sessions/$sid/messages" -> {
                        historyReads.incrementAndGet()
                        val limit = url.queryParameter("limit")?.toInt() ?: PAGE_SIZE
                        val offset = url.queryParameter("offset")?.toInt() ?: 0
                        val callArgs = JSONObject().put("path", smallPath).put("content", smallBody).toString()
                        val toolCall =
                            JSONObject()
                                .put("id", "call")
                                .put("type", "function")
                                .put("function", JSONObject().put("name", "write_file").put("arguments", callArgs))
                        val rows =
                            JSONArray()
                                .put(JSONObject().put("id", 7L).put("role", "user").put("content", "写周报"))
                                .put(JSONObject().put("id", 8L).put("role", "assistant").put("tool_calls", JSONArray().put(toolCall)))
                                .put(
                                    JSONObject()
                                        .put("id", 9L)
                                        .put("role", "tool")
                                        .put("tool_name", "write_file")
                                        .put("tool_call_id", "call")
                                        .put("content", smallReceipt),
                                ).put(JSONObject().put("id", 10L).put("role", "assistant").put("content", answerBody))
                        val pagination =
                            JSONObject()
                                .put("order", "latest")
                                .put("limit", limit)
                                .put("offset", offset)
                                .put("returned", rows.length())
                                .put("has_more", false)
                        JSONObject()
                            .put("profile", profile)
                            .put("session_id", sid)
                            .put("pagination", pagination)
                            .put("messages", rows)
                            .toString()
                    }
                    "/api/sessions/$sid/messages/9" -> {
                        val message =
                            JSONObject()
                                .put("id", 9L)
                                .put("role", "tool")
                                .put("tool_name", "write_file")
                                .put("tool_call_id", "call")
                                .put("content", smallReceipt)
                        JSONObject()
                            .put("profile", profile)
                            .put("session_id", sid)
                            .put("message", message)
                            .toString()
                    }
                    "/api/files" -> """{"path":"/work","locked_root":"/work","root":"/work","can_change_path":false,"entries":[]}"""
                    "/api/fs/stat" -> {
                        check(url.queryParameter("path") == smallPath && url.queryParameter("session_id") == sid)
                        """{"path":"$smallPath","size":$length,"stamp":"1"}"""
                    }
                    "/api/fs/download" -> {
                        check(url.queryParameter("path") == smallPath && url.queryParameter("session_id") == sid)
                        downloads.incrementAndGet()
                        return response
                            .header("Content-Disposition", "attachment; filename=\"notes.txt\"")
                            .body(smallBody.toResponseBody("text/plain".toMediaType()))
                            .build()
                    }
                    else -> error("Unexpected request ${url.encodedPath}")
                }
            return response.body(data.toResponseBody("application/json".toMediaType())).build()
        }

        val origin = "https://127.0.0.1/".toHttpUrl()
        val transport = OkHttpClient.Builder().addInterceptor { respond(it.request()) }.build()
        private val credentials = NativeCredentials("synthetic", "fixture", 4_000_000_000L, UUID.randomUUID().toString())
        val api =
            Api(
                origin,
                transport,
                HermesNativeAuth(
                    origin,
                    transport,
                    object : NativeCredentialStore {
                        override fun read() = credentials

                        override fun write(credentials: NativeCredentials?) = error("Unexpected sign-in")
                    },
                ),
            )
        val key = requireNotNull(api.taskAccountKey())
        val state =
            ChatState(ComposerDraftStore(app.getSharedPreferences("chat", 0))).apply {
                logged = true
                queueRestoreReady = true
            }
        val conversation =
            state.trackSession(sid, profile, fromNativeCreate = true).apply {
                sessionId = sid
                storedSessionId = sid
                confirmedRealSid = sid
            }
        val recipient =
            state.trackSession("target", "dawn", fromNativeCreate = true).apply {
                check(appendToDraft("保留草稿"))
            }
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("Unexpected profile request") },
                loadDirectory = { NativeProfileDirectory(profile, listOf(profile, "dawn")) },
            )
        val sprint =
            SprintWorkspaceController(
                app,
                api,
                key,
                state.appScope,
                { state.authGeneration },
                { state.logged },
            )
        val access = TaskAccess(api, state, profiles, sprint)
        val controller =
            Wave2WorkspaceController(
                app,
                api,
                sprint,
                key,
                state.appScope,
                { state.authGeneration },
                { state.logged },
                { access.owner(it) != null },
                profiles::avatarGrant,
            )
        val groups = HostedGroups(app, key, api.nativeGateway::withProfile)
        val library =
            AccountLibrary(
                controller,
                groups,
                { access.active },
                { access.owner(it) != null },
                sprint::isPhysicalSessionDenied,
                { _, _ -> emptySet() },
            )
        val loader =
            SessionHistoryLoader(
                api = api,
                state = state,
                scope = state.appScope,
                authGeneration = state.authGeneration,
                localSearch = LocalSessionSearch(app, app.searchDb).asHistorySearch(),
                canDisplayProfile = { it != null && access.owner(it) != null },
                onUnauthorized = { error("Unexpected 401") },
                readGrant = profiles::avatarGrant,
                sourceOwner = controller.libraryIndex::sourceOwner,
            )
        val nav = MobileNavigation(HomePage.Chat, key)

        init {
            state.currentKey = conversation.key
            runBlocking { profiles.refreshDirectory() }
        }

        fun replaceOwner(): String {
            val roster = setOf("dawn", profile)
            val artifacts = ProfileArtifacts(app, key, api.origin.toString())
            val previous = controller.libraryIndex.sourceOwner(profile)
            artifacts.restrict(setOf("dawn"), roster)
            artifacts.verified(roster)
            return requireNotNull(controller.libraryIndex.sourceOwner(profile)).also {
                assertTrue(it.isNotEmpty() && it != previous)
            }
        }

        fun publish(
            host: ParityRootState,
            live: Boolean = false,
        ) {
            val rows = conversation.messages
            val target = access.locate(conversation)
            controller.indexSessionMessages(
                profile,
                sid,
                conversation.displayTitle,
                rows,
                host.receiveVerifiedTools(api, access, conversation, controller.libraryIndex, live),
            )
            state.appScope.launch {
                host.observeArtifacts(api, access, target, conversation, rows, controller.libraryIndex, live)
            }
        }

        override fun close() {
            ui.runOnIdle { active.value = false }
            ui.waitForIdle()
            groups.close()
            groups.resultInbox.deactivate()
            profiles.close()
            state.appScope.cancel()
            api.deactivate()
            transport.dispatcher.executorService.shutdown()
            transport.connectionPool.evictAll()
            app.finish()
        }
    }

    @Test
    fun recreatedSameNameBotWorksFromVerifiedOriginalMessagesWhileRejectingCachedRows() {
        SameNameHarness().use { h ->
            val u2 = h.replaceOwner()
            assertTrue(u2.isNotEmpty())

            for (staleOwner in listOf<String?>(null, "")) {
                val staleTool =
                    ChatMsg(
                        "assistant",
                        listOf(h.smallTool.copy(sourceOwner = staleOwner)),
                        serverId = 9L,
                        sourceOwner = staleOwner,
                    )
                val staleText =
                    ChatMsg(
                        "assistant",
                        listOf(Part.Text("旧缓存正文")),
                        serverId = 10L,
                        sentAt = 10L,
                        sourceOwner = staleOwner,
                    )
                h.conversation.messages = listOf(staleTool, staleText)
                assertFalse(h.library.keep(h.profile, h.sid, h.conversation, staleText, "旧缓存正文", null))
            }
            assertTrue(
                h.controller.libraryIndex
                    .query(kind = LibraryArtifactKind.TEXT, profile = h.profile)
                    .isEmpty(),
            )

            val staleReply =
                privateReplyRows(h.conversation.messages, null, h.profile, h.sid, local = false)
                    .getValue(1)
                    .generated
                    .single()
            val shown = mutableStateOf(staleReply)
            lateinit var parity: ParityRootState
            var forwarded: LibraryDraft? = null
            lateinit var actions: LibraryActions

            ui.setContent {
                if (!h.active.value) return@setContent
                val host = rememberParityRootState(h.app, h.api, h.key, h.nav)
                parity = host
                host.ownerForBot = h.access::owner
                actions =
                    remember(host) {
                        h.library.actions(
                            fileLink = { host.fileLink(it, h.access) },
                            forward = { forwarded = it },
                        ) {}
                    }
                HermesTheme {
                    GeneratedFileCard(shown.value, actions) { h.active.value }
                }
            }

            ui.onNodeWithText("无法核对文件来源", substring = true).assertIsDisplayed()
            ui.onNodeWithTag("generated-file").assertDoesNotExist()
            ui.onNodeWithText("保存到下载").assertDoesNotExist()

            ui.runOnIdle {
                h.publish(parity)
                assertTrue(
                    h.controller.libraryIndex
                        .all()
                        .isEmpty(),
                )
                assertTrue(
                    parity.artifactTracker.artifactsForSession(requireNotNull(h.access.owner(h.profile)).artifactScope(h.sid)).isEmpty(),
                )
                assertEquals(0, h.historyReads.get())
            }

            val qualified = profileSessionKey(h.profile, h.sid)
            val outcome = runBlocking { h.loader.fetchHistory(qualified, 0, manual = true) } as SessionMessagesOutcome.Success
            ui.runOnIdle {
                h.loader.applyHistory(
                    h.conversation,
                    h.loader.fingerprint(qualified),
                    HistoryPage(outcome.messages, outcome.hasMore),
                    replaceExisting = true,
                )
                assertTrue(h.conversation.messages.all { it.matchesArtifactSource(qualified, u2) })
                h.publish(parity)
                val verifiedText = h.conversation.messages.last { it.serverId == 10L }
                assertTrue(h.library.keep(h.profile, h.sid, h.conversation, verifiedText, h.answerBody, null))
                assertEquals(
                    u2,
                    h.controller.libraryIndex
                        .query(kind = LibraryArtifactKind.TEXT, profile = h.profile)
                        .single()
                        .indexOwner,
                )
                val verifiedReply =
                    privateReplyRows(h.conversation.messages, null, h.profile, h.sid, local = false)
                        .values
                        .single()
                        .generated
                        .single()
                assertEquals(u2, verifiedReply.indexOwner)
                shown.value = verifiedReply
            }
            ui.waitUntil(10_000) {
                val item = actions.resolveGenerated(shown.value)
                item != null && actions.editor(item)?.edited == false
            }
            assertEquals(1, h.historyReads.get())
            val current = requireNotNull(actions.resolveGenerated(shown.value))
            assertEquals(phoneTextDigest(h.smallBody), current.writeDigest)
            val detail = requireNotNull(h.library.detailFor(current, h.access))
            assertEquals(h.access.owner(h.profile), detail.requestedOwner)
            assertEquals(current, detail.requestedArtifact)
            val old = current.copy(indexOwner = "")
            assertNull(h.library.detailFor(old, h.access))
            assertNull(parity.fileLink(LibraryEditProof(old, h.controller.serverDeliveries) { true }, h.access))
            ui.onNodeWithText("无法核对文件来源", substring = true).assertDoesNotExist()
            ui.onNodeWithText("notes.txt").assertIsDisplayed()
            ui.onNodeWithText("保存到下载").assertIsDisplayed()
            ui.onNodeWithText("另存").assertIsDisplayed()
            ui.onNodeWithTag("generated-file").performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("library-text-body").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("新一代核对结果", substring = true).assertIsDisplayed()
            ui.onNodeWithText("添加附件").assertIsDisplayed().performClick()

            val store = ComposerAttachmentStore(h.app)
            try {
                val draft = requireNotNull(forwarded)
                assertTrue(runBlocking { draft.place(actions, h.recipient, store, { 1 }) { true } })
                val placed = h.recipient.draftAttachments.single()
                assertEquals(h.smallBody, store.read(placed).decodeToString())
                assertEquals("保留草稿", h.recipient.input)
                assertEquals(2, h.downloads.get())
            } finally {
                h.recipient.draftAttachments.forEach(store::discard)
            }
        }
    }

    @Test
    fun sameNameGroupKeepsItsCachedTextButOnlyNewlyReadEventsCanBeSaved() =
        runBlocking {
            SameNameHarness().use { h ->
                val initial = HostedGroupRoom(h.profile, "team", "周报", listOf(HostedGroupMember("dawn")), true, 1000L)
                val file = HostedGroupFile("f1", "notes.txt", "text/plain", 8L, "file")
                val offsets = mutableListOf<Long>()
                var shift = false
                var body = "原群聊汇总"
                val read: GroupRpc = { method, params ->
                    assertEquals(initial.id, params.getString("room_id"))
                    when (method) {
                        "groups.state" -> {
                            if (shift) h.replaceOwner()
                            JSONObject()
                                .put("room", initial.saved().put("latest_seq", 1))
                                .put("driver_status", JSONObject().put("working", false))
                        }
                        "groups.log" -> {
                            offsets += params.getLong("since_seq")
                            val event =
                                JSONObject()
                                    .put("room_id", initial.id)
                                    .put("seq", 1)
                                    .put("event_id", "e1")
                                    .put("source_owner", "ignored-wire-value")
                                    .put("kind", "message.member")
                                    .put("actor", JSONObject().put("id", "dawn").put("kind", "member"))
                                    .put("payload", JSONObject().put("text", body).put("attachments", JSONArray().put(file.wire())))
                            JSONObject().put("events", JSONArray().put(event)).put("cursor", 1).put("has_more", false)
                        }
                        else -> error("unexpected group method")
                    }
                }
                val original = requireNotNull(h.groups.refreshHistory(initial, read, warm = false)).events.single()
                val room = h.groups.rooms.single { it.key == initial.key }
                assertNull(original.sourceOwner)
                assertTrue(h.library.keepGroup(room, original, null))
                assertTrue(h.library.keepGroup(room, original, file))
                val next = h.replaceOwner()
                assertFalse(h.groups.ownsDelivery(room, original))
                assertFalse(h.library.keepGroup(room, original, null))
                assertFalse(h.library.keepGroup(room, original, file))
                assertNull(h.groups.refreshHistory(room, read, warm = true))
                assertEquals(
                    original,
                    h.groups
                        .history(room)
                        .events
                        .single(),
                )
                assertEquals(listOf(0L), offsets)
                body = "新群聊汇总"
                val updated = requireNotNull(h.groups.refreshHistory(room, read, warm = false))
                val event = updated.events.single()
                assertEquals(next, event.sourceOwner)
                assertEquals(body, event.text)
                assertEquals(listOf(0L, 0L), offsets)
                assertTrue(h.groups.ownsDelivery(room, event))
                assertFalse(h.library.keepGroup(room, original, file))
                val currentRoom = h.groups.rooms.single { it.key == initial.key }
                val restored = readGroupHistorySnapshot(currentRoom, JSONObject(groupHistorySnapshot(currentRoom, updated)))
                assertEquals(event, restored.events.single())
                assertTrue(h.library.keepGroup(currentRoom, event, null))
                assertTrue(h.library.keepGroup(currentRoom, event, file))
                assertTrue(
                    h.controller.libraryIndex
                        .all()
                        .all { it.indexOwner == next },
                )
                assertEquals(event, h.groups.sourceEvent(currentRoom, GroupEventLocation(currentRoom.key, event.id), event.seq))
                assertEquals(listOf(0L, 0L), offsets)
                shift = true
                assertNull(h.groups.refreshHistory(currentRoom, read, warm = false))
                assertEquals(listOf(0L, 0L), offsets)
                assertEquals(
                    event,
                    h.groups
                        .history(currentRoom)
                        .events
                        .single(),
                )
                assertFalse(h.groups.ownsDelivery(currentRoom, event))
                assertFalse(h.library.keepGroup(currentRoom, event, null))
                assertTrue(
                    h.controller.libraryIndex
                        .all()
                        .isEmpty(),
                )
            }
        }

    @Test
    fun streamedToolRequiresTheCapturedTurnAndItsOwnPhysicalHistoryRead() {
        SameNameHarness().use { h ->
            lateinit var parity: ParityRootState
            ui.setContent {
                if (!h.active.value) return@setContent
                parity = rememberParityRootState(h.app, h.api, h.key, h.nav)
                parity.ownerForBot = h.access::owner
            }
            val library = h.controller.libraryIndex
            val row =
                ChatMsg(
                    "assistant",
                    listOf(h.smallTool.copy(serverMessageId = null), Part.Text(h.answerBody)),
                    serverId = 10L,
                    nativeAdmissionId = "test-admission",
                )
            val source = requireNotNull(h.access.owner(h.profile)).artifactScope(h.sid)
            val owner = h.replaceOwner()
            val late = requireNotNull(ReplyArtifactSource.capture(h.conversation, h.access, library))
            val old = requireNotNull(late.verified(h.conversation, h.access, library))(row)
            assertEquals(owner, old.sourceOwner)
            val next = h.replaceOwner()
            assertNull(late.verified(h.conversation, h.access, library))
            ui.runOnIdle {
                for (cached in listOf(old, row)) {
                    h.conversation.messages = listOf(cached)
                    h.publish(parity)
                }
                assertEquals(0, h.historyReads.get())
                assertTrue(library.all().isEmpty())
                val fresh = requireNotNull(ReplyArtifactSource.capture(h.conversation, h.access, library))
                h.conversation.storedSessionId = "other"
                assertNull(fresh.verified(h.conversation, h.access, library))
                h.conversation.storedSessionId = h.sid
                val current = requireNotNull(ReplyArtifactSource.capture(h.conversation, h.access, library))
                h.conversation.messages = listOf(requireNotNull(current.verified(h.conversation, h.access, library))(row))
                h.publish(parity, live = true)
            }
            ui.waitUntil(10_000) {
                library.all().any { it.messageId == 9L && it.indexOwner == next } &&
                    parity.artifactTracker.artifactsForSession(source).any { it.latest.messageId == 9L }
            }
            val read = h.controller.confirmedDeliveries::get
            val fresh = privateReplyRows(h.conversation.messages, null, h.profile, h.sid, false, read)
            assertEquals(
                next,
                fresh
                    .getValue(0)
                    .generated
                    .single()
                    .indexOwner,
            )
            assertTrue(privateReplyRows(listOf(old), null, h.profile, h.sid, false, read).isEmpty())
            assertTrue(privateReplyRows(listOf(row), null, h.profile, h.sid, false, read).isEmpty())
            assertEquals(1, h.historyReads.get())
            assertEquals(0, h.downloads.get())
        }
    }

    @Test
    fun editedEightMiBMarkdownHidesOriginalDirectSaveInReplyPreviewAndAfterDismissal() {
        SameNameHarness().use { h ->
            val u2 = h.replaceOwner()

            val reportPath = "/work/report.md"
            val reportReceipt =
                """{"resolved_path":"$reportPath","files_modified":["$reportPath"],"bytes_written":$MAX_REPORT_SOURCE_BYTES}"""
            val reportTool =
                Part.Tool(
                    "report",
                    "write_file",
                    "completed",
                    "",
                    reportReceipt,
                    1L,
                    false,
                    serverMessageId = 15L,
                    sourceOwner = u2,
                    sourceHistory = profileSessionKey(h.profile, h.sid),
                )
            val reportItem =
                requireNotNull(ServerDelivery.from(reportTool)?.artifact(h.profile, h.sid, "大报告", 2L))
                    .copy(indexOwner = u2)
            assertTrue(h.controller.libraryIndex.recordDeliveries(listOf(reportItem)))
            h.controller.refreshLibraryArtifacts()

            val replyRow =
                ChatMsg(
                    "assistant",
                    listOf(reportTool, Part.Text("报告已写入")),
                    serverId = 15L,
                    sourceOwner = u2,
                    sourceHistory = profileSessionKey(h.profile, h.sid),
                )
            val replyFile =
                privateReplyRows(listOf(replyRow), null, h.profile, h.sid, local = false)
                    .getValue(0)
                    .generated
                    .single()
            lateinit var parity: ParityRootState
            lateinit var proof: TrackedArtifact
            lateinit var actions: LibraryActions

            ui.setContent {
                if (!h.active.value) return@setContent
                val host = rememberParityRootState(h.app, h.api, h.key, h.nav)
                parity = host
                host.ownerForBot = h.access::owner
                val owner = requireNotNull(h.access.owner(h.profile))
                actions =
                    remember(host) {
                        proof = host.artifactTracker.recordVerifiedTools(owner.artifactScope(h.sid), "合成", listOf(reportTool)).single()
                        h.library.actions(fileLink = { host.fileLink(it, h.access) }) {}
                    }
                HermesTheme {
                    GeneratedFileCard(replyFile, actions) { h.active.value }
                }
            }

            ui.onNodeWithTag("large-generated-file").assertIsDisplayed()
            ui.onNodeWithText("report.md").assertIsDisplayed()
            ui.onNodeWithText("保存原件需另留 32 MiB 空间", substring = true).assertIsDisplayed()
            ui.onNodeWithText("保存到下载").assertIsDisplayed()
            ui.onNodeWithText("分块另存").assertIsDisplayed()

            ui.runOnIdle {
                assertEquals(u2, proof.indexOwner)
                assertNotNull(parity.artifactTracker.recordEdit(proof, phoneTextDigest("# 修改后\n"), 11L, "2"))
                assertFalse(actions.downloadable(reportItem))
                assertFalse(actions.captureItem(reportItem, transfer = true)())
            }

            ui.onNodeWithText("已在手机上编辑").assertIsDisplayed()
            ui.onNodeWithText("保存原件需另留 32 MiB 空间", substring = true).assertDoesNotExist()
            ui.onNodeWithText("保存到下载").assertDoesNotExist()
            ui.onNodeWithText("分块另存").assertDoesNotExist()

            ui.onNodeWithTag("large-generated-file").performClick()
            ui.onNodeWithText("查看已保存的版本").assertIsDisplayed()
            ui.onNodeWithText("原文件已更新", substring = true).assertIsDisplayed()
            ui.onNodeWithText("保存到下载").assertDoesNotExist()
            ui.onNodeWithText("分块另存").assertDoesNotExist()
            ui.onNodeWithText("另存").assertDoesNotExist()
            ui.onNodeWithText("添加附件").assertDoesNotExist()
            ui.onNodeWithTag("report-export-md").assertDoesNotExist()
            ui.onNodeWithTag("report-export-docx").assertDoesNotExist()
            ui.onNodeWithTag("report-export-pdf").assertDoesNotExist()
            ui.onNodeWithContentDescription("关闭预览").performClick()

            ui.runOnIdle {
                assertTrue(actions.dismiss(reportItem))
                assertNull(actions.resolveGenerated(replyFile))
            }
            ui.onNodeWithText("已在手机上编辑").assertIsDisplayed()
            ui.onNodeWithText("保存到下载").assertDoesNotExist()
            ui.onNodeWithText("分块另存").assertDoesNotExist()
            assertEquals(0, h.downloads.get())
        }
    }
}
