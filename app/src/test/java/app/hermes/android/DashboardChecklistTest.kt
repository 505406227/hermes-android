package app.hermes.android

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DashboardChecklistTest {
    @Test
    fun deploymentChecklistRequiresGroupAuthorityAndTargetBotRoutingEvidence() {
        val compatibility =
            listOf(File("docs/compatibility.md"), File("../docs/compatibility.md"))
                .first(File::isFile)
                .readLines(Charsets.UTF_8)
        val groups = compatibility.single { it.trimStart().startsWith("| 群聊 |") }
        assertTrue("gateway.ready.payload.session_authority == true" in groups)
        assertTrue("groups.capabilities" in groups)
        val bots = compatibility.single { it.trimStart().startsWith("| Bot、资料和聊天 |") }
        assertTrue("runtime.describe" in bots && "连接初始实例" in bots)
        assertTrue("profiles.describe(name)" in bots && "目标 Bot" in bots && "会话" in bots)
    }
}
