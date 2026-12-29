package app.hermes.android

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BotApprovalModeTest {
    @Test
    fun riskWarningsAreUnifiedAcrossSmartOffAndManual() {
        assertNull(BotApprovalMode.Manual.riskWarning(multiple = false))
        assertNull(BotApprovalMode.Manual.riskWarning(multiple = true))

        val singleSmart = BotApprovalMode.Smart.riskWarning(multiple = false)
        val multiSmart = BotApprovalMode.Smart.riskWarning(multiple = true)
        assertNotNull(singleSmart)
        assertNotNull(multiSmart)
        assertTrue(singleSmart.orEmpty().contains("低风险操作将自动获批"))
        assertTrue(singleSmart.orEmpty().contains("设备权限和服务器限制仍生效"))
        assertTrue(multiSmart.orEmpty().contains("低风险操作将自动获批"))
        assertTrue(multiSmart.orEmpty().contains("设备权限和服务器限制仍生效"))

        val singleOff = BotApprovalMode.Off.riskWarning(multiple = false)
        val multiOff = BotApprovalMode.Off.riskWarning(multiple = true)
        assertNotNull(singleOff)
        assertNotNull(multiOff)
        assertTrue(singleOff.orEmpty().contains("跳过"))
        assertTrue(singleOff.orEmpty().contains("设备权限和服务器限制仍生效"))
        assertTrue(multiOff.orEmpty().contains("跳过"))
        assertTrue(multiOff.orEmpty().contains("设备权限和服务器限制仍生效"))
        assertFalse(singleSmart == singleOff)
    }

    @Test
    fun batchApplyAcceptsExpectedDefaultModeWithoutMutatingDiskDefaultOnPartialFailure() =
        runTest {
            val modes = mutableMapOf("alpha" to BotApprovalMode.Manual, "beta" to BotApprovalMode.Manual)
            val observedDefaults = mutableListOf<BotApprovalMode>()
            val prefs = BotProfilePreferences(ChatReadingPositionStoreTest.InMemoryReadingPrefs(), "acct")
            prefs.saveApprovalDefaults(BotApprovalMode.Manual, inheritNew = true)
            prefs.setApprovalFollow("alpha", true)
            prefs.setApprovalFollow("beta", true)
            val store =
                BotProfileStore(
                    client =
                        BotProfileClient { profile, method, params ->
                            when (method) {
                                "config.get" -> JSONObject().put("value", modes.getValue(profile).wire)
                                "config.set" -> {
                                    observedDefaults.add(prefs.approvalDefaults().mode)
                                    if (profile == "beta") throw ApiException("offline", 503)
                                    val next = BotApprovalMode.entries.first { it.wire == params.getString("value") }
                                    modes[profile] = next
                                    JSONObject()
                                }
                                else -> JSONObject()
                            }
                        },
                    loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha", "beta")) },
                    cache = null,
                    dispatcher = StandardTestDispatcher(testScheduler),
                )
            val batch = BotApprovalBatch(store, prefs)
            try {
                store.refreshDirectory()
                val targets = batch.targets(includeIndependent = false)
                assertEquals(setOf("alpha", "beta"), targets.keys)

                val partial = batch.apply(targets, BotApprovalMode.Off, expectedDefaultMode = BotApprovalMode.Manual)
                assertEquals(setOf("alpha"), partial.confirmed)
                assertEquals(setOf("beta"), partial.failed.keys)
                assertTrue(observedDefaults.isNotEmpty() && observedDefaults.all { it == BotApprovalMode.Manual })
                assertEquals(BotApprovalMode.Manual, prefs.approvalDefaults().mode)

                val mismatched = batch.apply(partial.failed, BotApprovalMode.Off, expectedDefaultMode = BotApprovalMode.Smart)
                assertTrue(mismatched.confirmed.isEmpty())
                assertEquals(setOf("beta"), mismatched.failed.keys)
                assertEquals(BotApprovalMode.Manual, prefs.approvalDefaults().mode)
            } finally {
                store.close()
            }
        }
}
