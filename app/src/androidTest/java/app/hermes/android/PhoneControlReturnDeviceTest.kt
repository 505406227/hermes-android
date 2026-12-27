package app.hermes.android

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Only restores synthetic UI state. No service or actual permissions. */
@RunWith(AndroidJUnit4::class)
class PhoneControlReturnDeviceTest {
    @get:Rule val ui = createComposeRule()

    private class TestOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    @Test
    fun theLifecycleObserverConsumesOnlyTheMatchingTripOnceAcrossRecreation() {
        val host = ui.runOnUiThread { TestOwner().apply { lifecycle.currentState = Lifecycle.State.RESUMED } }
        val restoration = StateRestorationTester(ui)
        val ready = mutableListOf<String>()
        var owner = "first"
        var enabled = false
        lateinit var current: PhoneControlReturn
        restoration.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides host) {
                val target = owner
                current = rememberPhoneControlReturn(target, 1)
                ObservePhoneControlReturn(current, enabled = { enabled }) { ready.add(target) }
            }
        }

        fun returnFromSettings(
            next: String,
            granted: Boolean,
        ) {
            ui.runOnIdle {
                current.begin(System.currentTimeMillis())
                host.lifecycle.currentState = Lifecycle.State.STARTED
                owner = next
                enabled = granted
            }
            restoration.emulateSavedInstanceStateRestore()
            ui.runOnIdle { host.lifecycle.currentState = Lifecycle.State.RESUMED }
            ui.runOnIdle {
                host.lifecycle.currentState = Lifecycle.State.STARTED
                host.lifecycle.currentState = Lifecycle.State.RESUMED
            }
        }
        ui.runOnIdle { assertTrue(ready.isEmpty()) }
        returnFromSettings("first", true)
        ui.runOnIdle { assertEquals(listOf("first"), ready) }
        returnFromSettings("second", true)
        ui.runOnIdle { assertEquals(listOf("first"), ready) }
        returnFromSettings("second", false)
        ui.runOnIdle {
            assertTrue(current.returnedWithoutAccessibility)
            assertEquals(listOf("first"), ready)
        }
    }

    @Test
    fun theFirstFrameAfterRestorationChecksTheSavedOwnerEvenWithoutARecomposition() {
        val restoration = StateRestorationTester(ui)
        var owner = "first"
        var revision = 1
        lateinit var current: PhoneControlReturn
        restoration.setContent { current = rememberPhoneControlReturn(owner, revision) }

        fun recreate(
            next: String,
            nextRevision: Int,
            expected: Boolean,
        ) {
            val old =
                ui.runOnIdle {
                    current.begin(100L)
                    current.onPause()
                    owner = next
                    revision = nextRevision
                    current
                }
            restoration.emulateSavedInstanceStateRestore()
            ui.runOnIdle {
                assertNotSame(old, current)
                if (expected) {
                    assertTrue(current.resume(true, 101L))
                } else {
                    assertFalse(current.resume(true, 101L))
                }
                assertFalse(current.resume(true, 102L))
            }
        }
        recreate("first", 1, true)
        recreate("second", 1, false)
        recreate("second", 2, false)
        recreate("second", 2, true)
    }

    @Test
    fun anotherWindowRevokingTheFallbackInvalidatesARealPendingLifecycleReturn() {
        val memory = InMemoryMobileGrantStorage()
        val window = MobileGrantStore(memory)
        val peer = MobileGrantStore(memory)
        val primary = MobileGrantSubject("https://example.test", "demo", "paired", "writer")
        val local = primary.copy(deviceId = "local")
        val devices = listOf(primary, local)
        val host = ui.runOnUiThread { TestOwner().apply { lifecycle.currentState = Lifecycle.State.RESUMED } }
        val restoration = StateRestorationTester(ui)
        var calls = 0
        lateinit var current: PhoneControlReturn
        restoration.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides host) {
                val proof = window.phoneControlReviewKey(primary, devices)
                current = rememberPhoneControlReturn(proof, 7)
                ObservePhoneControlReturn(current, enabled = { true }) { calls++ }
            }
        }

        fun trip(change: () -> Unit) {
            ui.runOnIdle {
                current.begin(System.currentTimeMillis())
                host.lifecycle.currentState = Lifecycle.State.STARTED
                change()
            }
            restoration.emulateSavedInstanceStateRestore()
            ui.runOnIdle { host.lifecycle.currentState = Lifecycle.State.RESUMED }
        }
        trip { peer.revokeCapability(local, MobileCapability.CALENDAR) }
        ui.runOnIdle { assertEquals(1, calls) }
        trip { peer.revokeCapability(local, MobileCapability.DEVICE_EXECUTION) }
        ui.runOnIdle { assertEquals(1, calls) }
        trip { peer.revokeSubject(primary) }
        ui.runOnIdle { assertEquals(1, calls) }
        trip {}
        ui.runOnIdle { assertEquals(2, calls) }
    }
}
