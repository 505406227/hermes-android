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
                SessionDisplayStatus.Thinking to
                    mapOf(
                        HermesLocale.ZH_CN to "思考中",
                        HermesLocale.SYSTEM to "思考中",
                        HermesLocale.EN to "Thinking",
                        HermesLocale.AR to "جارٍ التفكير",
                        HermesLocale.DE to "Denkt nach",
                        HermesLocale.ES to "Pensando",
                        HermesLocale.FR to "Réflexion",
                        HermesLocale.JA to "思考中",
                        HermesLocale.KO to "생각 중",
                        HermesLocale.PT_BR to "Pensando",
                    ),
                SessionDisplayStatus.NeedsConfirmation to
                    mapOf(
                        HermesLocale.ZH_CN to "待确认",
                        HermesLocale.SYSTEM to "待确认",
                        HermesLocale.EN to "Needs confirmation",
                        HermesLocale.AR to "بانتظار التأكيد",
                        HermesLocale.DE to "Bestätigung nötig",
                        HermesLocale.ES to "Requiere confirmación",
                        HermesLocale.FR to "Confirmation requise",
                        HermesLocale.JA to "確認待ち",
                        HermesLocale.KO to "확인 필요",
                        HermesLocale.PT_BR to "Aguarda confirmação",
                    ),
                SessionDisplayStatus.Unconfirmed to
                    mapOf(
                        HermesLocale.ZH_CN to "送达待核对",
                        HermesLocale.SYSTEM to "送达待核对",
                        HermesLocale.EN to "Delivery unknown",
                        HermesLocale.AR to "التسليم غير مؤكد",
                        HermesLocale.DE to "Zustellung unklar",
                        HermesLocale.ES to "Entrega sin confirmar",
                        HermesLocale.FR to "Livraison incertaine",
                        HermesLocale.JA to "送信状態未確認",
                        HermesLocale.KO to "전송 확인 필요",
                        HermesLocale.PT_BR to "Entrega incerta",
                    ),
                SessionDisplayStatus.Unsent to
                    mapOf(
                        HermesLocale.ZH_CN to "未发出",
                        HermesLocale.SYSTEM to "未发出",
                        HermesLocale.EN to "Unsent",
                        HermesLocale.AR to "لم يُرسل",
                        HermesLocale.DE to "Nicht gesendet",
                        HermesLocale.ES to "No enviado",
                        HermesLocale.FR to "Non envoyé",
                        HermesLocale.JA to "未送信",
                        HermesLocale.KO to "전송되지 않음",
                        HermesLocale.PT_BR to "Não enviado",
                    ),
                SessionDisplayStatus.Failed to
                    mapOf(
                        HermesLocale.ZH_CN to "失败",
                        HermesLocale.SYSTEM to "失败",
                        HermesLocale.EN to "Failed",
                        HermesLocale.AR to "فشل",
                        HermesLocale.DE to "Fehlgeschlagen",
                        HermesLocale.ES to "Falló",
                        HermesLocale.FR to "Échec",
                        HermesLocale.JA to "失敗",
                        HermesLocale.KO to "실패",
                        HermesLocale.PT_BR to "Falhou",
                    ),
            )
        for ((status, expectedByLocale) in labels) {
            val zh = expectedByLocale.getValue(HermesLocale.ZH_CN)
            assertEquals(zh, status.label)
            for (locale in HermesLocale.entries) {
                val resources = TestXmlResources.resourcesFor(locale)
                val text = expectedByLocale.getValue(locale)
                assertEquals(text, status.localizedLabel(resources))
                assertEquals(text, locale.sidebarLabels(resources).rowStatus(zh))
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
