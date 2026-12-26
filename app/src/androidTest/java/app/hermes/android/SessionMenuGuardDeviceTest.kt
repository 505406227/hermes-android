package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SessionMenuGuardDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val root = profileSessionKey("alpha", "root-1")
    private val tip = profileSessionKey("alpha", "tip-1")
    private val directory =
        DirectorySession(
            sessionId = root,
            aliases = emptySet(),
            title = "合成会话",
            startedAt = 1L,
            running = false,
            storedSessionId = tip,
            source = "gateway",
        )
    private val original =
        SessionSidebarItem(
            key = "session:$root",
            title = directory.title,
            status = null,
            selected = false,
            lastActiveAt = 1L,
            onSelect = { error("Unexpected selection") },
            directoryEntry = directory,
            sessionIds = setOf(root, tip),
            profileName = "alpha",
            sourceChannel = "gateway",
        )
    private var item by mutableStateOf(original)
    private var pending by mutableStateOf(emptySet<String>())
    private var revealed by mutableStateOf(false)
    private val writes = mutableListOf<SessionSidebarItem>()

    private fun mountRow(
        resolve: ((SessionSidebarItem) -> SessionSidebarItem?)? = null,
        rename: (suspend (SessionSidebarItem, String) -> Result<Unit>)? = null,
        delete: suspend () -> Result<Unit> = { Result.success(Unit) },
    ) {
        val actions =
            SidebarMutationCallbacks(
                currentRow = resolve,
                onRename = rename,
                onDelete = {
                    writes += it
                    delete()
                },
            )
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        SidebarSessionRow(
                            palette = LightPalette,
                            row = SidebarRow(original.key, original.title, null),
                            item = item,
                            mutations = actions,
                            pendingApprovalSessionKeys = pending,
                            revealed = revealed,
                            onRevealChanged = { revealed = it },
                        )
                    }
                }
            }
        }
    }

    private fun requestWithAccessibility() {
        val delete =
            ui
                .onNodeWithText(original.title)
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .single { it.label == "删除会话" }
        ui.runOnIdle { assertTrue(delete.action()) }
        ui.onNodeWithText("删除这条会话？").assertIsDisplayed()
        ui.onNodeWithText("确认删除").assertIsEnabled()
    }

    private fun dismissInvalidReview() {
        ui.onNodeWithText("确认删除").assertDoesNotExist()
        ui.onNodeWithText("会话状态已变化").assertIsDisplayed()
        ui.onNodeWithText("知道了").performClick()
        ui.onNodeWithText("会话状态已变化").assertDoesNotExist()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
    }

    @Test
    fun anAttachedDeleteButtonCannotOutrunALiveDraftOrApproval() {
        mountRow(resolve = { item })
        for (next in listOf(original.copy(hasLocalDraft = true), original.copy(hasPendingApproval = true))) {
            requestWithAccessibility()
            val confirm =
                checkNotNull(
                    ui
                        .onNodeWithText("确认删除")
                        .fetchSemanticsNode()
                        .config[SemanticsActions.OnClick]
                        .action,
                )
            ui.runOnIdle {
                item = next
                assertTrue(confirm())
            }
            dismissInvalidReview()
            ui.runOnIdle { item = original }
        }
    }

    @Test
    fun anAttachedRenameButtonMustShowTheCurrentDirectoryTitleBeforeOverwritingIt() {
        val titles = mutableListOf<String>()
        mountRow(
            resolve = { item },
            rename = { row, title ->
                writes += row
                titles += title
                Result.success(Unit)
            },
        )
        ui.onNodeWithText(original.title).performTouchInput { longClick() }
        ui.onNodeWithText("重命名").performClick()
        val field = ui.onNode(hasSetTextAction())
        field.performTextReplacement("修改草稿")
        val save =
            checkNotNull(
                ui
                    .onNodeWithText("保存")
                    .fetchSemanticsNode()
                    .config[SemanticsActions.OnClick]
                    .action,
            )
        ui.runOnIdle {
            item = original.copy(title = "另一台手机的标题")
            assertTrue(save())
        }
        ui.onNodeWithText("当前标题已更新为「另一台手机的标题」。保存会覆盖这个标题。").assertExists()
        assertEquals("修改草稿", field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        ui.onNodeWithText("保存").performClick()
        ui.runOnIdle {
            assertEquals(listOf(item), writes)
            assertEquals(listOf("修改草稿"), titles)
        }
    }

    @Test
    fun longPressCannotTransferConfirmationToAnotherPhysicalTipOnTheSameRow() {
        val replacement = profileSessionKey("alpha", "tip-2")
        // The union of reviewed keys is unchanged. Only the physical mutation target moves.
        item = original.copy(sessionIds = original.sessionIds + replacement)
        mountRow()
        ui.onNodeWithText(original.title).performTouchInput { longClick() }
        ui.onNodeWithText("删除会话").performClick()
        ui.onNodeWithText("确认删除").assertIsEnabled()
        ui.runOnIdle {
            item = item.copy(directoryEntry = directory.copy(storedSessionId = replacement))
            assertEquals("alpha" to "tip-2", resolveSidebarPhysicalSessionId(item))
        }
        dismissInvalidReview()
        requestWithAccessibility()
        ui.onNodeWithText("确认删除").performClick()
        ui.onNodeWithText("删除这条会话？").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(item), writes) }
    }

    @Test
    fun approvalOrPinFlickerCannotReactivateAnOldReview() {
        mountRow()
        requestWithAccessibility()
        ui.runOnIdle { pending = setOf(tip) }
        ui.onNodeWithText("会话状态已变化").assertIsDisplayed()
        ui.runOnIdle { pending = emptySet() }
        dismissInvalidReview()
        requestWithAccessibility()
        ui.runOnIdle { item = original.copy(cloudPinned = true) }
        ui.onNodeWithText("会话状态已变化").assertIsDisplayed()
        ui.runOnIdle { item = original }
        dismissInvalidReview()
    }

    @Test
    fun unchangedTipCannotAuthorizeNewDeletionLineageAliasesOrLocalKeys() {
        mountRow()
        val extra = profileSessionKey("alpha", "middle-1")
        val variants =
            listOf(
                original.copy(directoryEntry = directory.copy(deletionLineage = setOf(extra))),
                original.copy(directoryEntry = directory.copy(aliases = setOf(extra))),
                original.copy(sessionIds = original.sessionIds + extra),
            )
        for (changed in variants) {
            requestWithAccessibility()
            ui.runOnIdle {
                item = changed
                assertEquals("alpha" to "tip-1", resolveSidebarPhysicalSessionId(item))
            }
            dismissInvalidReview()
            ui.runOnIdle { item = original }
        }
    }

    @Test
    fun swipeCancellationDoesNotWrite() {
        mountRow()
        ui.onNodeWithText(original.title).performTouchInput {
            swipeRight(startX = width * 0.25f, endX = width * 0.85f)
        }
        ui.onNodeWithContentDescription("删除会话").assertIsDisplayed().performClick()
        ui.onNodeWithText("删除这条会话？").assertIsDisplayed()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText("确认删除").assertDoesNotExist()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
    }

    @Test
    fun repeatedConfirmationDuringOneRequestDeletesOnlyOnce() {
        val gate = CompletableDeferred<Unit>()
        mountRow {
            gate.await()
            Result.success(Unit)
        }
        requestWithAccessibility()
        val click =
            checkNotNull(
                ui
                    .onNodeWithText("确认删除")
                    .fetchSemanticsNode()
                    .config[SemanticsActions.OnClick]
                    .action,
            )
        try {
            ui.runOnIdle {
                assertTrue(click())
                assertTrue(click())
            }
            ui.runOnIdle { assertEquals(listOf(original), writes) }
        } finally {
            gate.complete(Unit)
        }
        ui.onNodeWithText("删除这条会话？").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(original), writes) }
    }

    @Test
    fun failedDeleteCanBeCancelledWithoutRetry() {
        mountRow { Result.failure(IllegalStateException("synthetic failure")) }
        requestWithAccessibility()
        ui.onNodeWithText("确认删除").performClick()
        ui.onNodeWithText("请先确认会话是否已删除").assertIsDisplayed()
        ui.onNodeWithText("确认删除").assertIsNotEnabled()
        ui.onNodeWithText("取消").assertIsEnabled().performClick()
        ui.onNodeWithText("删除这条会话？").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(original), writes) }
    }

    private fun mountEditor(
        operation: ChatEdit,
        actions: SidebarMutationCallbacks,
        scale: Float = 1f,
    ) {
        var open by mutableStateOf(true)
        val target = item
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                    if (open) {
                        SessionEditDialog(
                            operation = operation,
                            item = target,
                            editingId = resolveSidebarPhysicalSessionId(target),
                            mutations = actions,
                            policy = resolveSidebarRowActionPolicy(target, false, actions, null),
                            dismiss = { open = false },
                        )
                    }
                }
            }
        }
    }

    @Test
    fun thrownRenameKeepsTheEditableDraftAndAllowsCancellation() {
        val titles = mutableListOf<String>()
        val draft = "未保存的新标题"
        mountEditor(
            ChatEdit.Rename,
            SidebarMutationCallbacks(
                onRename = { target, title ->
                    writes += target
                    titles += title
                    error("synthetic failure")
                },
            ),
        )
        val field = ui.onNode(hasSetTextAction())
        field.performTextReplacement(draft)
        ui.onNodeWithText("保存").assertIsEnabled().performClick()
        ui.onNodeWithText("请检查会话标题是否已更改").assertExists()
        assertEquals(
            draft,
            field
                .assertIsEnabled()
                .fetchSemanticsNode()
                .config[SemanticsProperties.EditableText]
                .text,
        )
        ui.onNodeWithText("取消").assertIsEnabled().performClick()
        field.assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf(original), writes)
            assertEquals(listOf(draft), titles)
        }
    }

    @Test
    fun staleConfirmationCallbackCannotWriteAfterCancel() {
        mountRow()
        requestWithAccessibility()
        val cancel =
            checkNotNull(
                ui
                    .onNodeWithText("取消")
                    .fetchSemanticsNode()
                    .config[SemanticsActions.OnClick]
                    .action,
            )
        val confirm =
            checkNotNull(
                ui
                    .onNodeWithText("确认删除")
                    .fetchSemanticsNode()
                    .config[SemanticsActions.OnClick]
                    .action,
            )
        ui.runOnIdle {
            // Invoke both in the same frame while the confirmation button is still attached.
            assertTrue(cancel())
            assertTrue(confirm())
        }
        ui.onNodeWithText("确认删除").assertDoesNotExist()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        requestWithAccessibility()
        ui.onNodeWithText("确认删除").performClick()
        ui.onNodeWithText("删除这条会话？").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(original), writes) }
    }

    @Test
    fun changedServerReviewExpiresUntilTheUserStartsAgain() {
        mountRow { Result.failure(SessionDeletionReviewChanged()) }
        requestWithAccessibility()
        ui.onNodeWithText("确认删除").performClick()
        ui.onNodeWithText("确认删除").assertDoesNotExist()
        ui.onNodeWithText("会话状态已变化").assertIsDisplayed()
        ui.onNodeWithText("知道了").performClick()
        ui.runOnIdle { assertEquals(listOf(original), writes) }
        requestWithAccessibility()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle { assertEquals(listOf(original), writes) }
    }

    @Test
    fun longWarningDoesNotHideTheFailureOrAllowASecondDelete() {
        item = original.copy(title = "很长的会话标题".repeat(120))
        mountEditor(
            ChatEdit.Delete,
            SidebarMutationCallbacks(
                onDelete = {
                    writes += it
                    Result.failure(IllegalStateException("synthetic failure"))
                },
            ),
            scale = 2f,
        )
        val click =
            checkNotNull(
                ui
                    .onNodeWithText("删除")
                    .fetchSemanticsNode()
                    .config[SemanticsActions.OnClick]
                    .action,
            )
        ui.runOnIdle { assertTrue(click()) }
        val error = ui.onNodeWithText("请先确认会话是否已删除").assertIsDisplayed()
        assertEquals(LiveRegionMode.Polite, error.fetchSemanticsNode().config[SemanticsProperties.LiveRegion])
        ui.onNodeWithText("删除").assertIsNotEnabled()
        ui.runOnIdle { click().let { } }
        ui.onNodeWithText("取消").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(listOf(item), writes) }
    }

    @Test
    fun largeTypeDeleteWarningCanActuallyScrollWithoutLosingCancel() {
        item = original.copy(title = "很长的会话标题".repeat(120))
        mountEditor(
            ChatEdit.Delete,
            SidebarMutationCallbacks(
                onDelete = {
                    writes += it
                    Result.success(Unit)
                },
            ),
            scale = 2f,
        )
        val body = ui.onNodeWithTag("session-edit-body").assertIsDisplayed()
        ui.onNodeWithText("已压缩的历史链", substring = true).assertExists()
        val range = body.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val before = ui.runOnIdle { range.value() }
        body.performTouchInput { swipeUp() }
        ui.runOnIdle { assertTrue(range.value() > before) }
        ui.onNodeWithText("取消").assertIsDisplayed().performClick()
        ui.onNodeWithTag("session-edit-body").assertDoesNotExist()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
    }
}
