package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies saveable state survives recreation and resets cleanly when scope keys change. */
@RunWith(AndroidJUnit4::class)
class RootSaveableIsolationDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun settingsProfileSelectionSurvivesRecreateAndResetsOnOwnerOrProfileChange() {
        val restorationTester = StateRestorationTester(ui)
        val ownerA =
            TaskOwner(
                server = "https://primary.example.invalid",
                account = "acct-a",
                login = 1,
                authentication = 1L,
                profile = "alpha",
                grant = 1L,
                profileEpoch = 1L to 0L,
            )
        val ownerB = ownerA.copy(account = "acct-b", login = 2, authentication = 2L)
        var pageProfile by mutableStateOf("alpha")
        var requestedOwner by mutableStateOf<TaskOwner?>(ownerA)
        lateinit var selection: SettingsProfileSelectionState

        restorationTester.setContent {
            selection =
                rememberSaveable(
                    pageProfile,
                    requestedOwner,
                    saver = SettingsProfileSelectionState.Saver,
                ) {
                    SettingsProfileSelectionState(pageProfile)
                }
        }

        ui.runOnIdle {
            assertEquals("alpha", selection.selectedProfile)
            selection.select("beta")
        }
        restorationTester.emulateSavedInstanceStateRestore()
        ui.runOnIdle {
            assertEquals("beta", selection.selectedProfile)
            selection.select(null)
        }
        restorationTester.emulateSavedInstanceStateRestore()
        ui.runOnIdle {
            assertNull(selection.selectedProfile)
            selection.select("gamma")
            requestedOwner = ownerB
        }
        ui.runOnIdle {
            assertEquals("alpha", selection.selectedProfile)
            selection.select("delta")
            pageProfile = "ops"
        }
        ui.runOnIdle {
            assertEquals("ops", selection.selectedProfile)
        }
    }

    @Test
    fun rootUpdatePanelStateSurvivesRecreateAndResetsOnOriginOrAuthChange() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AndroidUpdates.hasPendingInstallAfterPermission(ctx))

        val restorationTester = StateRestorationTester(ui)
        var originKey by mutableStateOf("https://primary.example.invalid")
        var authGeneration by mutableIntStateOf(1)
        lateinit var panel: RootUpdatePanelState

        restorationTester.setContent {
            panel = rememberRootUpdatePanelState(originKey, authGeneration)
        }

        ui.runOnIdle {
            assertFalse(panel.open)
            panel.show()
            assertTrue(panel.open)
        }
        restorationTester.emulateSavedInstanceStateRestore()
        ui.runOnIdle {
            assertTrue(panel.open)
            originKey = "https://other.example.invalid"
        }
        ui.runOnIdle {
            assertFalse(panel.open)
            panel.show()
            assertTrue(panel.open)
            authGeneration = 2
        }
        ui.runOnIdle {
            assertFalse(panel.open)
        }
    }
}
