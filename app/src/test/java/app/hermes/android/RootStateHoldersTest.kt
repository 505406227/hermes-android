package app.hermes.android

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RootStateHoldersTest {
    private val stringSaverScope =
        object : SaverScope {
            override fun canBeSaved(value: Any): Boolean = value is String
        }

    private val booleanSaverScope =
        object : SaverScope {
            override fun canBeSaved(value: Any): Boolean = value is Boolean
        }

    @Test
    fun settingsProfileSelectionSaverRoundTripsNonNullAndExplicitNull() {
        val selected = SettingsProfileSelectionState("alpha")
        assertEquals("alpha", selected.selectedProfile)

        selected.select("beta")
        val savedBeta = with(SettingsProfileSelectionState.Saver) { stringSaverScope.save(selected) }
        assertNotNull(savedBeta)
        assertTrue(savedBeta is List<*>)
        assertEquals(listOf("beta"), savedBeta)
        val restoredBeta = requireNotNull(SettingsProfileSelectionState.Saver.restore(requireNotNull(savedBeta)))
        assertEquals("beta", restoredBeta.selectedProfile)

        restoredBeta.select(null)
        val savedNull = with(SettingsProfileSelectionState.Saver) { stringSaverScope.save(restoredBeta) }
        assertNotNull(savedNull)
        assertTrue(savedNull is List<*>)
        assertEquals(listOf<String?>(null), savedNull)
        val restoredNull = requireNotNull(SettingsProfileSelectionState.Saver.restore(requireNotNull(savedNull)))
        assertNull(restoredNull.selectedProfile)
    }

    @Test
    fun rootUpdatePanelStateSaverRoundTripsAndTogglesVisibility() {
        val panel = RootUpdatePanelState()
        assertFalse(panel.open)

        val savedClosed = with(RootUpdatePanelState.Saver) { booleanSaverScope.save(panel) }
        assertEquals(false, savedClosed)
        val restoredClosed = requireNotNull(RootUpdatePanelState.Saver.restore(requireNotNull(savedClosed)))
        assertFalse(restoredClosed.open)

        panel.show()
        assertTrue(panel.open)
        val savedOpen = with(RootUpdatePanelState.Saver) { booleanSaverScope.save(panel) }
        assertEquals(true, savedOpen)
        val restoredOpen = requireNotNull(RootUpdatePanelState.Saver.restore(requireNotNull(savedOpen)))
        assertTrue(restoredOpen.open)

        restoredOpen.dismiss()
        assertFalse(restoredOpen.open)
    }

    @Test
    fun serverHealthNetworkTrackerReportsOnlyRealTransitions() {
        val tracker = ServerHealthNetworkTracker(initialRevision = 3)
        assertFalse(tracker.consumeChanged(3))
        assertTrue(tracker.consumeChanged(4))
        assertFalse(tracker.consumeChanged(4))
        assertTrue(tracker.consumeChanged(3))
        assertFalse(tracker.consumeChanged(3))
    }

    @Test
    fun nativeChatContractStorePreservesContractsMapIdentity() {
        val store = NativeChatContractStore()
        val initialMap = store.contracts
        assertNull(store.contractFor(null))
        assertNull(store.contractFor("alpha"))

        store.record("alpha", NativeChatContract.SessionAuthority)
        store.record("beta", NativeChatContract.PlainDesktop)
        assertSame(initialMap, store.contracts)
        assertEquals(NativeChatContract.SessionAuthority, store.contractFor("alpha"))
        assertEquals(NativeChatContract.PlainDesktop, store.contracts["beta"])

        store.clear()
        assertSame(initialMap, store.contracts)
        assertTrue(store.contracts.isEmpty())
        assertNull(store.contractFor("alpha"))
    }

    @Test
    fun sessionParameterMenuStateSwitchesAndDismissesCleanly() {
        val menuState = SessionParameterMenuState()
        assertNull(menuState.activeMenu)

        menuState.openModels()
        assertEquals(SessionMenu.Models, menuState.activeMenu)

        menuState.openReasoning()
        assertEquals(SessionMenu.Reasoning, menuState.activeMenu)

        menuState.openContextUsage()
        assertEquals(SessionMenu.Usage, menuState.activeMenu)

        menuState.open(SessionMenu.Models)
        assertEquals(SessionMenu.Models, menuState.activeMenu)

        menuState.dismiss()
        assertNull(menuState.activeMenu)
    }

    @Test
    fun parallelBranchCounterStateUpdatesAndResets() {
        val counter = ParallelBranchCounterState()
        assertEquals(0, counter.count)

        counter.update(4)
        assertEquals(4, counter.count)

        counter.update(1)
        assertEquals(1, counter.count)

        counter.reset()
        assertEquals(0, counter.count)
    }

    @Test
    fun connectionStatusHoldersAndSecondaryConstructorShareState() {
        val accountIdentity = AccountIdentityStatusState()
        val serverHealth = ServerConnectionHealthState()
        val scheduleCache = ScheduleCacheRevisionState()
        val account = AuthAccountInfo(authenticated = true, displayName = "Sample User", subject = "acct-1")

        assertNull(accountIdentity.accountInfo)
        assertEquals(ServerHealthState.CHECKING, serverHealth.status)
        assertEquals(0, scheduleCache.revision)

        val primary = RootConnectionStatusState(accountIdentity, serverHealth, scheduleCache)
        primary.accountInfo = account
        primary.connectionStatus = ServerHealthState.HEALTHY
        primary.scheduleCacheRevision++
        assertEquals(account, accountIdentity.accountInfo)
        assertEquals(ServerHealthState.HEALTHY, serverHealth.status)
        assertEquals(1, scheduleCache.revision)

        accountIdentity.reset()
        serverHealth.reset()
        scheduleCache.bump()
        scheduleCache.reset()
        assertNull(primary.accountInfo)
        assertEquals(ServerHealthState.CHECKING, primary.connectionStatus)
        assertEquals(0, primary.scheduleCacheRevision)

        val rawAccount = mutableStateOf<AuthAccountInfo?>(null)
        val rawHealth = mutableStateOf(ServerHealthState.CHECKING)
        val rawRevision = mutableIntStateOf(0)
        val compat =
            RootConnectionStatusState(
                accountInfoState = rawAccount,
                connectionStatusState = rawHealth,
                scheduleCacheRevisionState = rawRevision,
            )
        compat.accountInfo = account
        compat.connectionStatus = ServerHealthState.UNREACHABLE
        compat.scheduleCacheRevision = 7
        assertEquals(account, rawAccount.value)
        assertEquals(ServerHealthState.UNREACHABLE, rawHealth.value)
        assertEquals(7, rawRevision.intValue)

        rawHealth.value = ServerHealthState.DEGRADED
        rawRevision.intValue = 9
        assertEquals(ServerHealthState.DEGRADED, compat.serverHealth.status)
        assertEquals(9, compat.scheduleCache.revision)
    }

    @Test
    fun activeProfileDirectoryStatePreservesTriStateAndMapIdentity() {
        val state = ActiveProfileDirectoryState()
        val initialMap = state.activeByProfile
        assertFalse(state.isActive("alpha"))
        assertNull(state.activeByProfile["alpha"])

        state.markActive("alpha", true)
        state.markActive("beta", false)
        assertSame(initialMap, state.activeByProfile)
        assertTrue(state.isActive("alpha"))
        assertEquals(true, state.activeByProfile["alpha"])
        assertFalse(state.isActive("beta"))
        assertEquals(false, state.activeByProfile["beta"])

        assertEquals(false, state.remove("beta"))
        assertNull(state.activeByProfile["beta"])
        assertSame(initialMap, state.activeByProfile)

        state.clear()
        assertSame(initialMap, state.activeByProfile)
        assertTrue(state.activeByProfile.isEmpty())
    }
}
