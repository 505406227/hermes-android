package app.hermes.android

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class TopBarRenameRaceDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val writes = mutableListOf<String>()
    private var grant = 1L
    private var issue by mutableStateOf<ControlIssue?>(null)
    private var row by mutableStateOf(
        SessionSidebarItem(
            key = "session:stable",
            title = "起始标题",
            status = null,
            selected = true,
            lastActiveAt = 0L,
            onSelect = {},
            sessionIds = setOf(profileSessionKey("alpha", "tip")),
            profileName = "alpha",
            sourceChannel = "gateway",
        ),
    )
    private val mutations =
        SidebarMutationCallbacks(
            onRename = { item, title ->
                val id = requireNotNull(resolveSidebarPhysicalSessionId(item)).second
                writes += "$id:$title"
                row = item.copy(title = title)
                Result.success(Unit)
            },
            retainEdit = { _, _ ->
                val original = grant
                val current = { grant == original }
                current
            },
        )

    private var displayLocale by mutableStateOf(HermesLocale.ZH_CN)

    private fun mountEditor() {
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = displayLocale) {
                    CompositionLocalProvider(
                        LocalSoftwareKeyboardController provides null,
                    ) {
                        val shown = row
                        TopBar(
                            title = shown.title,
                            instance = "本机",
                            onOpenSidebar = {},
                            onSearch = {},
                            onBackToMessages = null,
                            minimal = false,
                            splitOpen = false,
                            onToggleSplit = null,
                            compactHeight = false,
                            botLabel = "助手",
                            execution = null,
                            botIdentity = null,
                            renameSessionKey = resolveSidebarPhysicalSessionId(shown),
                            renameTitle = shown.title,
                            retainRename = {
                                val owner = ChatMenuTarget(shown, mutations.retainEdit)
                                val retained = { owner.accepts(row) }
                                retained
                            },
                            renamePause = issue.renamePause(),
                            onRenameTitle =
                                if (issue == null) {
                                    { saveChatTitle(shown, row, mutations, it) }
                                } else {
                                    null
                                },
                            overflow = {},
                        )
                    }
                }
            }
        }
        ui.onNodeWithText("起始标题").performClick()
        ui.onNodeWithTag("topbar-inline-rename").performTextReplacement("保留输入")
    }

    private fun click(tag: String): () -> Boolean =
        checkNotNull(
            ui
                .onNodeWithTag(tag)
                .assertIsEnabled()
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action,
        )

    @Test
    fun cancellingAndSavingInTheSameFrameCannotWriteOrAffectTheNextEditor() {
        mountEditor()
        val cancel = click("topbar-rename-cancel")
        val save = click("topbar-rename-confirm")
        ui.runOnIdle {
            assertTrue(cancel())
            assertTrue(save())
        }
        ui.onNodeWithTag("topbar-inline-rename").assertDoesNotExist()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        ui.onNodeWithText("起始标题").performClick()
        ui.onNodeWithTag("topbar-inline-rename").performTextReplacement("手动重开")
        ui.onNodeWithTag("topbar-rename-confirm").performClick()
        ui.runOnIdle { assertEquals(listOf("tip:手动重开"), writes) }
    }

    @Test
    fun anUnseenTitleRefreshRequiresReviewAndAnExplicitSave() {
        mountEditor()
        val save = click("topbar-rename-confirm")
        ui.runOnIdle {
            row = row.copy(title = "服务端新标题")
            assertTrue(save())
        }
        ui.onNodeWithTag("topbar-rename-conflict").assertIsDisplayed().assertTextEquals("标题已更新，保存会覆盖「服务端新标题」。")
        ui.onNodeWithTag("topbar-inline-rename").assertTextEquals("保留输入")
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        ui.onNodeWithTag("topbar-rename-confirm").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(listOf("tip:保留输入"), writes) }
    }

    @Test
    fun aNetworkPauseKeepsTheSameEditorWithoutSavingOnRecovery() {
        mountEditor()
        for (pause in listOf(ControlIssue.Offline, ControlIssue.Restricted, ControlIssue.Unknown)) {
            ui.runOnIdle { issue = pause }
            ui.onNodeWithTag("topbar-inline-rename").assertTextEquals("保留输入").assertIsEnabled()
            ui.onNodeWithTag("topbar-rename-error").assertTextEquals(pause.reason)
            ui.onNodeWithTag("topbar-rename-confirm").assertIsNotEnabled()
        }
        ui.runOnIdle { issue = null }
        ui.onNodeWithTag("topbar-inline-rename").assertTextEquals("保留输入")
        ui.onNodeWithTag("topbar-rename-error").assertDoesNotExist()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        ui.onNodeWithTag("topbar-rename-confirm").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(listOf("tip:保留输入"), writes) }
    }

    @Test
    fun lostAuthorityWhileOfflineClosesTheEditorAndNeverReopensIt() {
        mountEditor()
        ui.runOnIdle { issue = ControlIssue.Offline }
        ui.onNodeWithTag("topbar-inline-rename").assertTextEquals("保留输入")
        ui.runOnIdle { issue = ControlIssue.Denied }
        ui.onNodeWithTag("topbar-inline-rename").assertDoesNotExist()
        ui.runOnIdle { issue = null }
        ui.onNodeWithTag("topbar-inline-rename").assertDoesNotExist()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
    }

    @Test
    fun regrantCannotReviveTheCurrentEditorEvenWhenTitleAndPhysicalIdMatch() {
        mountEditor()
        ui.runOnIdle { grant++ }
        ui.onNodeWithTag("topbar-rename-confirm").performClick()
        ui.onNodeWithTag("topbar-rename-error").assertTextEquals("会话或访问权限已变化，请重新打开。")
        ui.onNodeWithTag("topbar-inline-rename").assertTextEquals("保留输入")
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        ui.onNodeWithTag("topbar-rename-cancel").performClick()
        ui.onNodeWithText("起始标题").performClick()
        ui.onNodeWithTag("topbar-inline-rename").performTextReplacement("新授权")
        ui.onNodeWithTag("topbar-rename-confirm").performClick()
        ui.runOnIdle { assertEquals(listOf("tip:新授权"), writes) }
    }

    @Test
    fun replacingThePhysicalTipCannotSaveAnAttachedEditorIntoTheNewBranch() {
        mountEditor()
        val save = click("topbar-rename-confirm")
        ui.runOnIdle {
            row = row.copy(sessionIds = setOf(profileSessionKey("alpha", "next")))
            assertTrue(save())
        }
        ui.onNodeWithTag("topbar-inline-rename").assertDoesNotExist()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        ui.onNodeWithText("起始标题").performClick()
        ui.onNodeWithTag("topbar-inline-rename").performTextReplacement("新分支")
        ui.onNodeWithTag("topbar-rename-confirm").performClick()
        ui.runOnIdle { assertEquals(listOf("next:新分支"), writes) }
    }

    @Test
    fun savingRetainsDraftAcrossBackAndExternalSearchUntilExplicitRetry() {
        val first = CompletableDeferred<Result<Unit>>()
        val names = mutableListOf<String>()
        val search =
            CommandPaletteController(
                usageTracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
                context =
                    androidx.test.platform.app.InstrumentationRegistry
                        .getInstrumentation()
                        .targetContext,
                onDispatchTarget = { _, _ -> error("Unexpected navigation") },
            )
        var title by mutableStateOf("原始标题")
        var exits = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        ui.setContent {
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            BackHandler { exits++ }
            HermesTheme {
                CompositionLocalProvider(LocalSoftwareKeyboardController provides null) {
                    TopBar(
                        title = title,
                        instance = "本机",
                        onOpenSidebar = {},
                        onSearch = { search.open() },
                        onBackToMessages = null,
                        minimal = false,
                        splitOpen = false,
                        onToggleSplit = null,
                        compactHeight = false,
                        botLabel = "助手",
                        execution = null,
                        botIdentity = null,
                        searchController = search,
                        renameSessionKey = "same-session",
                        onRenameTitle = { next ->
                            names += next
                            if (names.size == 1) {
                                first.await()
                            } else {
                                title = next
                                Result.success(Unit)
                            }
                        },
                        overflow = {},
                    )
                }
            }
        }

        ui.onNodeWithText("原始标题").performClick()
        val editor = ui.onNodeWithTag("topbar-inline-rename")
        val confirm = ui.onNodeWithTag("topbar-rename-confirm")
        editor.performTextReplacement("保留这个草稿")
        confirm.performClick()
        confirm.assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(listOf("保留这个草稿"), names)
            dispatcher.onBackPressed()
            assertEquals(0, exits)
            search.open("外部搜索")
        }
        ui.onNodeWithTag("topbar-inline-search").assertDoesNotExist()
        editor.assertIsDisplayed().assertTextEquals("保留这个草稿")
        ui.runOnIdle {
            assertFalse(search.visible)
            title = "远端更新"
            search.open("同时搜索")
            assertTrue(first.complete(Result.failure(IllegalStateException("保存失败，请重试"))))
        }
        ui.onNodeWithTag("topbar-rename-error").assertIsDisplayed().assertTextEquals("保存失败，请重试")
        ui.onNodeWithTag("topbar-rename-conflict").assertTextEquals("标题已更新，保存会覆盖「远端更新」。")
        editor.assertIsDisplayed().assertTextEquals("保留这个草稿")
        ui.runOnIdle {
            assertFalse(search.visible)
            assertEquals(listOf("保留这个草稿"), names)
            assertEquals(0, exits)
        }

        confirm.assertIsEnabled().performClick()
        editor.assertDoesNotExist()
        ui.onNodeWithText("保留这个草稿").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(listOf("保留这个草稿", "保留这个草稿"), names)
            search.open("正常搜索")
        }
        ui.onNodeWithTag("topbar-inline-search").assertIsDisplayed()
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onNodeWithTag("topbar-inline-search").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(0, exits)
            dispatcher.onBackPressed()
            assertEquals(1, exits)
        }
    }

    @Test
    fun languageChangesPreserveInlineRenameAndRelabelEvenAnExistingFailure() {
        displayLocale = HermesLocale.EN
        mountEditor()
        ui.runOnIdle {
            row = row.copy(title = "Release 20%")
            issue = ControlIssue.Offline
        }
        val error = ui.onNodeWithTag("topbar-rename-error")
        val conflict = ui.onNodeWithTag("topbar-rename-conflict")
        error.assertTextEquals("Connection lost. Reconnect and try again.")
        conflict.assertTextEquals("The title changed. Saving will replace “Release 20%”.")
        val save = ui.onNodeWithTag("topbar-rename-confirm")
        save.assertIsNotEnabled()
        ui.runOnIdle { displayLocale = HermesLocale.AR }
        error.assertTextEquals("انقطع الاتصال. أعد الاتصال ثم حاول مجددا.")
        conflict.assertTextEquals("تغير العنوان. سيحل العنوان الجديد محل «\u2068Release 20%\u2069» عند الحفظ.")
        ui.onNodeWithTag("topbar-inline-rename").assertTextEquals("保留输入")
        ui.runOnIdle {
            issue = null
            grant++
        }
        save.assertIsEnabled().performClick()
        error.assertTextEquals("تغيرت المحادثة أو صلاحية الوصول. افتح المحادثة مجددا.")
        ui.runOnIdle { displayLocale = HermesLocale.EN }
        error.assertTextEquals("Chat or access changed. Reopen the chat.")
        ui.onNodeWithTag("topbar-inline-rename").assertTextEquals("保留输入")
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
    }
}
