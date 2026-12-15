package app.hermes.android

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DashboardChecklistTest {
    @Test
    fun deploymentChecklistRequiresGroupAuthorityAndTargetBotRoutingEvidence() {
        val readme = listOf(File("README.md"), File("../README.md")).first(File::isFile).readLines()
        val groups = readme.single { it.startsWith("| 群聊 |") }
        assertTrue("gateway.ready.payload.session_authority == true" in groups)
        assertTrue("groups.capabilities" in groups)
        val bots = readme.single { it.startsWith("| Bot、资料和聊天 |") }
        assertTrue("runtime.describe" in bots && "连接初始实例" in bots)
        assertTrue("profiles.describe(name)" in bots && "目标 Bot" in bots && "会话" in bots)
    }
}
