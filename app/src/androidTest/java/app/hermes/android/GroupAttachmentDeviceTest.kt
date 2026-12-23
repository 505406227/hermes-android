package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class GroupAttachmentDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun usersAndBotsHaveTheSameScopedAttachmentMenuAndExcerptsCannotDownload() {
        val file = HostedGroupFile("doc", "notes.txt", "text/plain", 14L, "file")
        val mine = HostedGroupEvent(1, "first", "me", "我", "请查收", true, "", listOf(file))
        val reply = mine.copy(seq = 2, id = "next", memberId = "helper", author = "助手", mine = false, memberReply = true)
        val current = mutableStateOf(mine)
        val downloads = mutableListOf<String>()
        val keeps = mutableListOf<String>()
        val shares = mutableListOf<ShareAnchor>()
        ui.setContent {
            HermesTheme {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    GroupEventRow(
                        p = LocalPalette.current,
                        event = current.value,
                        member = HostedGroupMember("helper").takeUnless { current.value.mine },
                        avatar = null,
                        onMention = {},
                        onMemberApproval = null,
                        onWorkgroupProposal = null,
                        download = { event, selected -> downloads.add(event.id + selected.id) },
                        onKeep = { event, selected -> keeps.add(event.id + requireNotNull(selected).id) },
                        onShare = { shares.add(it) },
                    )
                }
            }
        }
        for (event in listOf(mine, reply)) {
            ui.runOnIdle { current.value = event }
            ui.onNodeWithText("保存 notes.txt").performScrollTo().performClick()
            ui.onNodeWithContentDescription("notes.txt 的附件操作").performScrollTo().performClick()
            ui.onNodeWithText("保留到成果").performClick()
            ui.onNodeWithText("保存 notes.txt").performScrollTo().performTouchInput { longClick() }
            ui.onNodeWithText("选择消息分享").performClick()
        }
        ui.runOnIdle {
            assertEquals(listOf("firstdoc", "nextdoc"), downloads)
            assertEquals(downloads, keeps)
            assertEquals(listOf(ShareAnchor.Group("first"), ShareAnchor.Group("next")), shares)
            current.value = reply.copy(excerptOnly = true)
        }
        ui.onNodeWithText("notes.txt · 打开原消息后保存").performScrollTo().assertExists()
        ui.onAllNodesWithContentDescription("notes.txt 的附件操作").assertCountEquals(0)
    }
}
