package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesFeatureAvailabilityTest {
    @Test fun legacyUnknownOfflineAndLiveRemainDistinctAcrossAServiceSwitch() {
        val versions = listOf("1.0.8", "1.0.0", null, "1.0.8")
        val services =
            versions.map {
                HermesFeatures.fromHealth(ServerHealthSnapshot("host", ServerHealthState.HEALTHY, it))
            }
        assertEquals(
            listOf(true, false, false, true),
            services.map {
                it.goalEdit &&
                    it.projectSharing &&
                    it.mediaInput &&
                    it.providerUsage &&
                    it.targetedReplacement
            },
        )
        assertTrue(services[1].unavailable.contains("版本不支持"))
        assertTrue(services[2].unavailable.contains("无法核实"))
        for (state in listOf(
            ServerHealthState.UNREACHABLE,
            ServerHealthState.GATEWAY_STOPPED,
            ServerHealthState.CHECKING,
        )) {
            val feature = HermesFeatures.fromHealth(ServerHealthSnapshot("host", state, "1.0.8"))
            assertFalse(
                feature.goalEdit ||
                    feature.projectSharing ||
                    feature.mediaInput ||
                    feature.providerUsage ||
                    feature.targetedReplacement,
            )
            assertNotEquals(services[1].unavailable, feature.unavailable)
            assertNotEquals(services[2].unavailable, feature.unavailable)
        }
    }

    @Test fun versionSupportDoesNotReplaceIdentityOrCurrentTaskChecks() {
        val live = HermesFeatures.parse("1.0.8")
        val old = HermesFeatures.parse("1.0.0")
        assertTrue(live.sharingIssue(false)!!.contains("身份"))
        assertNull(live.sharingIssue(true))
        assertEquals(old.unavailable, old.sharingIssue(true))
        assertTrue(live.replacementIssue(false, true, true)!!.contains("无权"))
        assertTrue(live.replacementIssue(true, false, true)!!.contains("连接"))
        assertTrue(live.replacementIssue(true, true, false)!!.contains("任务不允许"))
        assertNull(live.replacementIssue(true, true, true))
        assertEquals(old.unavailable, old.replacementIssue(true, true, true))
    }
}
