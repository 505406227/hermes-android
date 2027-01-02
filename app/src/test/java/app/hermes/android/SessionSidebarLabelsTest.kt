package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionSidebarLabelsTest {
    @Test
    fun statusTextMatchesTheTranscriptAndPreservesDeliveryMeaning() {
        val labels =
            mapOf(
                SessionDisplayStatus.Thinking to Triple("思考中", "Thinking", "جارٍ التفكير"),
                SessionDisplayStatus.NeedsConfirmation to Triple("待确认", "Needs confirmation", "بانتظار التأكيد"),
                SessionDisplayStatus.Unconfirmed to Triple("送达待核对", "Delivery unknown", "التسليم غير مؤكد"),
                SessionDisplayStatus.Unsent to Triple("未发出", "Unsent", "لم يُرسل"),
                SessionDisplayStatus.Failed to Triple("失败", "Failed", "فشل"),
            )
        val resIds =
            mapOf(
                SessionDisplayStatus.Thinking to R.string.chat_misc_status_thinking,
                SessionDisplayStatus.NeedsConfirmation to R.string.chat_misc_status_needs_confirmation,
                SessionDisplayStatus.Unconfirmed to R.string.chat_misc_status_unconfirmed,
                SessionDisplayStatus.Unsent to R.string.chat_misc_status_unsent,
                SessionDisplayStatus.Failed to R.string.chat_misc_status_failed,
            )
        for ((status, expected) in labels) {
            assertEquals(expected.first, status.label)
            for (locale in HermesLocale.entries) {
                val resources = TestXmlResources.resourcesFor(locale)
                val text =
                    when (locale) {
                        HermesLocale.ZH_CN, HermesLocale.SYSTEM -> expected.first
                        HermesLocale.EN -> expected.second
                        HermesLocale.AR -> expected.third
                        else -> TestXmlResources.getString(locale, resIds.getValue(status))
                    }
                assertEquals(text, status.localizedLabel(resources))
                assertEquals(text, locale.sidebarLabels(resources).rowStatus(expected.first))
            }
        }
        for (status in listOf(SessionDisplayStatus.Syncing, SessionDisplayStatus.Idle, SessionDisplayStatus.ReadOnly)) {
            for (locale in HermesLocale.entries) {
                assertNull(status.localizedLabel(TestXmlResources.resourcesFor(locale)))
            }
        }
    }

    @Test
    fun tabsAndSearchUseTheSameLocaleAndKeepTheChineseLabels() {
        val zh = HermesLocale.ZH_CN.sidebarLabels(TestXmlResources.resourcesFor(HermesLocale.ZH_CN))
        assertEquals(listOf("私聊", "群聊", "项目"), zh.tabs)
        assertEquals("实例搜索范围 · alpha · 私聊，含已归档", zh.scope("alpha", emptyMap(), 1, false))
        assertEquals("实例搜索范围 · 2 个 Bot · 私聊和外部渠道，含已归档", zh.scope(null, emptyMap(), 2, true))
        assertEquals("查找更早消息", zh.findEarlier)
        assertEquals("已读「A」更早 15 条（命中 2 条），本机搜索已更新。", zh.earlierResult("A", 15, 2, false))
        assertEquals("已归档会话（14）", zh.archiveCount(14))
        assertEquals("搜索本机会话", zh.searchDevice)
    }

    @Test
    fun englishScopeDistinguishesOneNamedAssistantFromAllAndKeepsCounts() {
        val en = HermesLocale.EN.sidebarLabels(TestXmlResources.resourcesFor(HermesLocale.EN))
        assertEquals(listOf("Private", "Groups", "Projects"), en.tabs)
        val label = "Maia 100% · 演示"
        assertEquals(
            "Server search · $label · private chats, including archived chats",
            en.scope("alpha", mapOf("alpha" to label), 5, false),
        )
        assertEquals("Server search · 1 assistant · private chats, including archived chats", en.scope(null, emptyMap(), 1, false))
        assertEquals(
            "Server search · 3 assistants · private chats and other channels, including archived chats",
            en.scope(null, emptyMap(), 3, true),
        )
        assertEquals("Find older messages", en.findEarlier)
        assertEquals("Search device or server", en.searchBoth)
        assertEquals("View only", en.rowStatus("仅查看"))
        assertEquals("Maia · 123", en.rowStatus("Maia · 123"))
        assertEquals("Messages · 37", en.messages(37))
        assertTrue(en.limit.contains("200"))
    }

    @Test
    fun arabicSeparatesMixedNamesAndNumbersFromLabels() {
        val ar = HermesLocale.AR.sidebarLabels(TestXmlResources.resourcesFor(HermesLocale.AR))
        assertEquals(listOf("خاص", "مجموعات", "مشاريع"), ar.tabs)
        val name = "A-77 · مكتب"
        val scoped = ar.scope("alpha", mapOf("alpha" to name), 9, false)
        assertEquals("البحث على الخادم · \u2068$name\u2069 · المحادثات الخاصة، بما فيها المؤرشفة", scoped)
        assertTrue(ar.scope("alpha", emptyMap(), 1, false).contains("\u2068alpha\u2069"))
        assertTrue(ar.scope(null, emptyMap(), 12, true).contains("\u206612\u2069 · المحادثات الخاصة والقنوات الأخرى"))
        assertEquals("فتح المشروع \u2068$name\u2069", ar.openProject(name))
        assertEquals("البحث في الرسائل الأقدم", ar.findEarlier)
        assertEquals("محادثة جماعية", ar.rowStatus("群聊"))
        assertEquals("الرسائل · \u206637\u2069", ar.messages(37))
        assertTrue(ar.limit.contains("200"))
        val older = ar.earlierResult(name, 15, 2, true)
        assertTrue(older.contains("\u2068$name\u2069"))
        assertTrue(older.contains("\u206615\u2069"))
        assertTrue(older.contains("\u20662\u2069"))
        assertFalse(older.contains("条"))
    }
}
