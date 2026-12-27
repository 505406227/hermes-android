package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/** Exercise the production palette dispatcher with a real root and no Bot, login or external service. */
class MenuSearchRoutingDeviceTest {
    @get:Rule val ui = createComposeRule()

    private class Storage : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        val key = "test-menu-routing-" + UUID.randomUUID()
        private val root = File(baseContext.cacheDir, key).apply { check(mkdir()) }
        private val files = mutableSetOf<String>()

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = root

        override fun getNoBackupFilesDir(): File = root

        override fun getCacheDir(): File = root

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            val local = "$key-$name"
            synchronized(files) { files.add(local) }
            return baseContext.getSharedPreferences(local, mode)
        }

        fun close() {
            synchronized(files) { files.toList() }.forEach { baseContext.deleteSharedPreferences(it) }
            check(root.canonicalFile.parentFile == baseContext.cacheDir.canonicalFile && root.canonicalFile.name == key)
            if (root.exists()) check(root.deleteRecursively())
        }
    }

    private fun dispatch(
        root: ParityRootState,
        item: CommandPaletteItem,
        pages: MutableList<String>,
    ) {
        dispatchParityCommandPaletteTarget(
            item = item,
            owner = null,
            onRecord = { _, _ -> error("Unexpected record") },
            onQuick = { _, _ -> error("Unexpected command") },
            onManagementPage = { page, owner ->
                assertNull(owner)
                pages += page
            },
            target = item.target,
            parity = root,
            onRunAction = { error("Unexpected action") },
            onSessionModel = { error("Unexpected model") },
            activeProfile = "default",
            onDraft = { _, _ -> error("Unexpected draft") },
            onOpenScheduledTasks = { error("Unexpected task") },
            onOpenLibrary = { error("Unexpected library") },
        )
    }

    private fun withRoot(
        content: @Composable (ParityRootState) -> Unit = {},
        verify: (ParityRootState, MobileNavigation, CommandPaletteScope) -> Unit,
    ) {
        val storage = Storage()
        val origin = "https://127.0.0.1/".toHttpUrl()
        val http = OkHttpClient.Builder().addInterceptor { error("Unexpected HTTP") }.build()
        val credentials =
            object : NativeCredentialStore {
                override fun read(): NativeCredentials? = null

                override fun write(credentials: NativeCredentials?) = error("Unexpected sign-in")
            }
        val api = Api(origin, http, HermesNativeAuth(origin, http, credentials))
        val navigation = MobileNavigation(HomePage.Chat, storage.key)
        var mounted by mutableStateOf(true)
        lateinit var root: ParityRootState
        try {
            ui.setContent {
                if (mounted) {
                    val host = rememberParityRootState(storage, api, storage.key, navigation)
                    SideEffect { root = host }
                    content(host)
                }
            }
            ui.waitForIdle()
            val scope = CommandPaletteScope(origin.toString(), storage.key, audience = PaletteAudience(1, 2, emptyMap(), null, 1))
            verify(root, navigation, scope)
        } finally {
            ui.runOnIdle { mounted = false }
            ui.waitForIdle()
            api.deactivate()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            storage.close()
        }
    }

    @Test
    fun ownerlessOfflineGuideAndPresetNavigateWhileProviderSettingsAreRejected() {
        withRoot { root, navigation, scope ->
            val pages = mutableListOf<String>()
            ui.runOnIdle {
                root.defaultPage = { route -> route.boundPage("default", true) { error("Unexpected Bot binding") } }
                root.ownerForBot = { error("Unexpected Bot lookup") }
                root.onCommandPaletteTarget = { _, item -> dispatch(root, item, pages) }
                val palette = root.commandPaletteController
                val snapshot = CommandPaletteDataSourceSnapshot(scope = scope, connected = false)
                palette.updateSnapshot(snapshot)
                palette.open("新手教程")
                val old = palette.retainFirstSubmission()
                palette.updateSnapshot(snapshot.copy(scope = scope.copy(accountId = "changed")))
                palette.open("新手教程")
                old()
                assertNull(navigation.overlay)
                assertTrue(palette.visible)
                palette.updateSnapshot(snapshot)
                palette.open("首次使用")
                palette.retainFirstSubmission().invoke()
                val page = navigation.overlay as NavigationOverlay.Page
                assertEquals(ParityRoute.OnboardingReplay, page.route)
                assertNull(page.owner)
                assertNull(page.profile)
                assertNull(page.focus)
                assertFalse(page.awaitingRoster)
                assertFalse(palette.visible)
                assertNull(palette.blockedNotice)
                navigation.overlay = null
                palette.open("会话右上角菜单")
                palette.retainFirstSubmission().invoke()
                assertEquals(listOf("preset"), pages)
                assertNull(navigation.overlay)
                palette.open("模型提供商")
                val provider = palette.currentHits().single { it.item.id == "setting:providers" }.item
                assertTrue(provider.isAvailable)
                assertTrue(palette.submit(provider) is CommandPaletteDispatchResult.BlockedUnavailable)
                assertTrue(palette.visible)
                assertEquals("内容或权限已变化。请重新搜索。", palette.blockedNotice)
                assertNull(navigation.overlay)
                assertEquals(listOf("preset"), pages)
            }
        }
    }

    @Test
    fun findChordUsesTheOpenGroupTranscriptWithoutOpeningAPrivateTimeline() {
        val focus = FocusRequester()
        val session = SessionState("group").apply { hostedRoomKey = "group:5:alpha:one" }
        var readable = true
        var opened: TranscriptRequest? = null
        val target = ConversationTranscriptTarget(session, session.hostedRoomKey) { readable }
        val handled = mutableListOf<Boolean>()
        withRoot(
            content = { root ->
                Box(
                    Modifier
                        .size(64.dp)
                        .testTag("shortcut-target")
                        .hermesExternalKeyboardShortcuts { action ->
                            handleParityExternalShortcut(
                                action = action,
                                parity = root,
                                onRequestStop = { error("Unexpected stop") },
                                authorizedBots = emptyList(),
                                onNewChat = { error("Unexpected chat") },
                                onOpenSettings = { error("Unexpected settings") },
                                onToggleSidebar = { error("Unexpected sidebar") },
                                onSelectBot = { error("Unexpected recipient") },
                                onTranscriptTool = { tool -> target.open(session, opened, tool) { opened = it } },
                                onAdjacent = { error("Unexpected navigation") },
                            ).also { handled += it }
                        }.focusRequester(focus)
                        .focusable(),
                )
                LaunchedEffect(Unit) { focus.requestFocus() }
            },
        ) { root, navigation, _ ->
            fun find(modifier: Key) {
                ui.onNodeWithTag("shortcut-target").assertIsFocused().performKeyInput {
                    keyDown(modifier)
                    keyDown(Key.F)
                    keyUp(Key.F)
                    keyUp(modifier)
                }
            }
            find(Key.CtrlLeft)
            ui.runOnIdle {
                assertEquals(TranscriptRequest(TranscriptTool.Search), opened)
                assertNull(root.activeChatOverlay)
                assertNull(navigation.overlay)
                opened = null
                readable = false
            }
            find(Key.CtrlLeft)
            ui.runOnIdle {
                assertNull(opened)
                readable = true
            }
            find(Key.MetaLeft)
            ui.runOnIdle {
                assertEquals(listOf(true, false, true), handled)
                assertEquals(TranscriptRequest(TranscriptTool.Search), opened)
                assertNull(root.activeChatOverlay)
                assertNull(navigation.overlay)
            }
        }
    }
}
