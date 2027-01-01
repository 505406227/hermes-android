package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootStartupAndHandoffHostTest {
    @Before
    fun setUpMainDispatcher() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDownMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun savePhoneEditorEnforcesEveryPhoneRoomDirectoryEpochAndDraftGuard() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val state =
            ChatState(ComposerDraftStore(prefs)).apply {
                logged = true
                queueRestoreReady = true
            }
        val editor = state.composerFor("alpha")
        state.openComposer()

        fun attempt(
            isPhone: Boolean = true,
            knownProfiles: Collection<String> = listOf("alpha"),
            denied: (String) -> Boolean = { false },
            hasRoom: (String) -> Boolean = { false },
            canEdit: (SessionState) -> Boolean = { true },
            epoch: (String) -> String? = { "epoch-1" },
        ): Boolean =
            savePhoneEditorIfAllowed(
                isPhone = isPhone,
                prefs = prefs,
                accountKey = "acct-1",
                state = state,
                knownDirectoryProfiles = knownProfiles,
                isDirectoryDenied = denied,
                hasDraftGroupRoom = hasRoom,
                canEditTarget = canEdit,
                previewEpoch = epoch,
            )

        assertFalse(attempt(isPhone = false))
        assertFalse(attempt(knownProfiles = emptyList()))
        assertFalse(attempt(denied = { it == "alpha" }))
        assertFalse(attempt(hasRoom = { true }))
        assertFalse(attempt(canEdit = { false }))
        assertFalse(attempt(epoch = { null }))

        state.queueRestoreReady = false
        assertFalse(attempt())
        state.queueRestoreReady = true

        state.logged = false
        assertFalse(attempt())
        state.logged = true

        val other = state.trackSession("sid-other", "alpha")
        state.currentKey = other.key
        assertFalse(attempt())
        state.openComposer()
        assertNull(prefs.getString("mo_current_editor:acct-1", null))

        assertTrue(attempt())
        assertEquals(newComposerSlot("alpha"), prefs.getString("mo_current_editor:acct-1", null))
        assertEquals("epoch-1", prefs.getString("mo_phone_preview_owner:${editor.composerSlot}", null))
    }

    @Test
    fun onStopFlushOrdersEditorDraftBeforeSavePhoneEditorAndReadingPosition() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
        val editor = state.composerFor("alpha")
        val events = mutableListOf<String>()

        // Empty draft skips savePhoneEditor but still flushes reading position.
        flushPhoneEditorAndReadingPositionOnStop(
            isPhone = true,
            logged = true,
            current = editor,
            savePhoneEditor = { events += "saveEditor" },
            saveReadingPositionNow = { events += "saveReading:${it.key}" },
        )
        assertEquals(listOf("saveReading:${editor.key}"), events)

        // Non-empty draft on phone saves editor strictly before reading position.
        events.clear()
        editor.composerEditor.edit { append("hello") }
        flushPhoneEditorAndReadingPositionOnStop(
            isPhone = true,
            logged = true,
            current = editor,
            savePhoneEditor = {
                assertTrue(editor.hasComposerDraft)
                events += "saveEditor"
            },
            saveReadingPositionNow = { events += "saveReading:${it.key}" },
        )
        assertEquals(listOf("saveEditor", "saveReading:${editor.key}"), events)

        // Logged out or non-phone skips savePhoneEditor even when draft exists.
        events.clear()
        flushPhoneEditorAndReadingPositionOnStop(
            isPhone = false,
            logged = true,
            current = editor,
            savePhoneEditor = { events += "saveEditor" },
            saveReadingPositionNow = { events += "saveReading:${it.key}" },
        )
        assertEquals(listOf("saveReading:${editor.key}"), events)

        events.clear()
        flushPhoneEditorAndReadingPositionOnStop(
            isPhone = true,
            logged = false,
            current = editor,
            savePhoneEditor = { events += "saveEditor" },
            saveReadingPositionNow = { events += "saveReading:${it.key}" },
        )
        assertEquals(listOf("saveReading:${editor.key}"), events)
    }

    @Test
    fun handoffAccountReadyAndPrivateChatFenceEveryCondition() =
        runBlocking {
            withDashboardTestApi { _, api ->
                val scope = AccountStorageScope.forAccount(api.origin, requireNotNull(api.identity))
                val account = DashboardAccount(api, scope, "test-owner")
                val otherAccount = DashboardAccount(api, scope, "other-owner")

                fun ready(
                    dashboardAccount: DashboardAccount? = account,
                    currentDashboardAccount: DashboardAccount? = account,
                    authGeneration: Int = 4,
                    uiAuth: Int = 4,
                    queueRestoreReady: Boolean = true,
                    taskAccessActive: Boolean = true,
                    directoryVerified: Boolean = true,
                    directoryDenied: Boolean = false,
                ): Boolean =
                    isHandoffAccountReady(
                        dashboardAccount = dashboardAccount,
                        api = api,
                        currentDashboardAccount = currentDashboardAccount,
                        authGeneration = authGeneration,
                        uiAuth = uiAuth,
                        queueRestoreReady = queueRestoreReady,
                        taskAccessActive = taskAccessActive,
                        directoryVerified = directoryVerified,
                        directoryDenied = directoryDenied,
                    )

                assertTrue(ready())
                assertFalse(ready(dashboardAccount = null))
                assertFalse(ready(currentDashboardAccount = otherAccount))
                assertFalse(ready(authGeneration = 3, uiAuth = 4))
                assertFalse(ready(queueRestoreReady = false))
                assertFalse(ready(taskAccessActive = false))
                assertFalse(ready(directoryVerified = false))
                assertFalse(ready(directoryDenied = true))

                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                val state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
                val navigation = MobileNavigation(HomePage.Chat)
                val composer = state.composerFor("alpha")
                state.openComposer()
                val room =
                    HostedGroupRoom(
                        profile = "alpha",
                        id = "room-1",
                        name = "Group",
                        members = listOf(HostedGroupMember("alpha", "m1")),
                        created = true,
                        updatedAt = 1L,
                    )

                assertTrue(canHostHandoffPrivateChat(state, composer, navigation, null) { true })
                assertFalse(canHostHandoffPrivateChat(state, composer, navigation, room) { true })
                assertFalse(canHostHandoffPrivateChat(state, composer, navigation, null) { false })

                navigation.workspace = HermesWorkspace.Directory(HomeTab.Activity)
                assertFalse(canHostHandoffPrivateChat(state, composer, navigation, null) { true })
            }
        }
}
