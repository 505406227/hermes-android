package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class WorkspaceWidgetTest {
    private val labels = linkedMapOf("one" to "一", "two" to "二", "three" to "三")

    private fun row(
        key: String,
        bot: String = "one",
        time: Long = 10L,
        reason: WidgetReason? = null,
        group: Boolean = false,
        archived: Boolean = false,
    ) = WidgetConversation(key, bot, time, 1, reason, group, archived)

    @Test
    fun emptyOrRevokedScopeShowsOnlyGenericLaunchers() {
        val rows = listOf(row("private", reason = WidgetReason.Approval))
        assertEquals(WorkspaceWidgetState(), workspaceWidgetState("", "one", labels, rows, false))
        assertEquals(WorkspaceWidgetState(), workspaceWidgetState("a", "one", emptyMap(), rows, false, 18))
        val empty = workspaceWidgetState("a", null, labels, emptyList(), false)
        assertTrue(empty.items.isEmpty())
        assertEquals(0, empty.unread)
        assertEquals(widgetToken("a", "one"), empty.newChat)
    }

    @Test
    fun preferredThenFrequentBotsOpenTheirLatestPrivateConversation() {
        val rows =
            listOf(
                row("recent", "two", 20),
                row("earlier", "two", 10),
                row("group", "two", 40, group = true),
                row("archived", "two", 60, archived = true),
                row("other", "one", 30),
            )
        val state = workspaceWidgetState("a", "three", labels, rows, false)
        assertEquals(listOf("三", "二"), state.bots.map { it.label })
        assertEquals(widgetToken("a", "three"), state.newChat)
        assertEquals(state.newChat, state.bots.first().token)
        assertEquals(widgetToken("a", "two", "recent"), state.bots.last().token)
    }

    @Test
    fun waitingBeatsNewerResultsAndResolvingItImmediatelyChangesTheShortcuts() {
        val action = row("urgent", time = 2, reason = WidgetReason.Approval)
        val question = row("question", time = 3, reason = WidgetReason.Input)
        val results =
            listOf(
                row("new", time = 8, reason = WidgetReason.Result),
                row("failed", time = 7, reason = WidgetReason.Failed),
                row("old", time = 6, reason = WidgetReason.Result),
            )
        val before = workspaceWidgetState("a", null, labels, results + question + action, false, 13)
        assertEquals(listOf(WidgetReason.Approval, WidgetReason.Input), before.items.map { it.reason })
        assertEquals(widgetToken("a", "one", "urgent"), before.items.first().token)
        assertEquals(13, before.unread)
        val after = workspaceWidgetState("a", null, labels, results, false)
        assertEquals(listOf(WidgetReason.Result, WidgetReason.Failed), after.items.map { it.reason })
        assertEquals(3, after.unread)
    }

    @Test
    fun minimalModeAndRevocationsCannotLeakHiddenRowsOrCounts() {
        val rows =
            listOf(
                row("room", group = true, reason = WidgetReason.Approval),
                row("expired", "retired", reason = WidgetReason.Approval),
                row("allowed", reason = WidgetReason.Result),
                row("allowed", reason = WidgetReason.Result),
            )
        val state = workspaceWidgetState("a", null, labels, rows, true, 12)
        assertEquals(1, state.unread)
        assertEquals(widgetToken("a", "one", "allowed"), state.items.single().token)
    }

    @Test
    fun tokensAreOpaqueAccountBoundAndNeverDependOnListPosition() {
        val key = widgetToken("account", "bot", "conversation")
        assertEquals(64, key.length)
        assertTrue(key.startsWith(widgetOwner("account")))
        assertFalse(key.contains("conversation"))
        assertNotEquals(widgetToken("other", "bot", "conversation"), key)
        assertNotEquals(widgetToken("account", "bot"), key)
        assertNotEquals(widgetToken("account", "b", "otconversation"), key)
        assertNotEquals(widgetToken("account", "different", "conversation"), key)
    }

    @Test
    fun syncingAndUnsentStatusesNeverYieldWidgetFailedReason() {
        val unreadResult = UnreadSnapshot(results = setOf("r1"))

        fun feedRow(
            status: MessageStatus,
            unread: UnreadSnapshot = UnreadSnapshot(),
        ) = MessageFeedRow(
            item =
                SessionSidebarItem(
                    key = "session:one:s",
                    title = "Chat",
                    status = null,
                    selected = false,
                    lastActiveAt = 10L,
                    onSelect = {},
                    profileName = "one",
                ),
            summary = MessageSummary("preview", 10L, unread.results.size, status, unreadItems = unread),
            shelf = null,
        )
        assertEquals(null, widgetReasonForRow(feedRow(MessageStatus.Unsent), emptySet(), emptySet()))
        assertEquals(WidgetReason.Result, widgetReasonForRow(feedRow(MessageStatus.Unsent, unreadResult), emptySet(), emptySet()))
        assertEquals(WidgetReason.Result, widgetReasonForRow(feedRow(MessageStatus.Syncing, unreadResult), emptySet(), emptySet()))
        assertEquals(WidgetReason.Result, widgetReasonForRow(feedRow(MessageStatus.Idle, unreadResult), emptySet(), emptySet()))
        assertEquals(WidgetReason.Failed, widgetReasonForRow(feedRow(MessageStatus.Failed, unreadResult), emptySet(), emptySet()))
        assertEquals(null, widgetReasonForRow(feedRow(MessageStatus.Failed), emptySet(), emptySet()))
    }

    @Test
    fun shortcutLabelsCannotInjectNewLinesOrOverrideDirection() {
        val raw = "\nA\u202E\t" + "😀".repeat(40)
        val state = workspaceWidgetState("a", null, mapOf("bot" to raw), emptyList(), false)
        assertEquals("A" + "😀".repeat(31), state.bots.single().label)
        assertFalse(
            state.bots
                .single()
                .toString()
                .contains("😀"),
        )
        assertFalse(state.toString().contains(state.newChat))
    }

    @Test
    fun widgetPluralsAndReasonStringsExistWithCleanLocalesAndInvariance() {
        val resDir =
            listOf(File("src/main/res"), File("app/src/main/res")).firstOrNull(File::isDirectory)
                ?: error("Could not locate app/src/main/res")
        val files =
            listOf(
                Triple("values/workspace_widget.xml", "en", setOf("one", "other")),
                Triple("values-en/strings.xml", "en", setOf("one", "other")),
                Triple("values-b+zh+Hans/workspace_widget.xml", "zh", setOf("other")),
                Triple("values-ar/strings.xml", "ar", setOf("zero", "one", "two", "few", "many", "other")),
                Triple("values-de/workspace_widget.xml", "de", setOf("one", "other")),
                Triple("values-es/workspace_widget.xml", "es", setOf("one", "many", "other")),
                Triple("values-fr/workspace_widget.xml", "fr", setOf("one", "many", "other")),
                Triple("values-ja/workspace_widget.xml", "ja", setOf("other")),
                Triple("values-ko/workspace_widget.xml", "ko", setOf("other")),
                Triple("values-pt-rBR/workspace_widget.xml", "pt-rBR", setOf("one", "many", "other")),
            )
        val requiredStrings =
            listOf(
                "workspace_widget_messages",
                "workspace_widget_new",
                "workspace_widget_reason_approval",
                "workspace_widget_reason_input",
                "workspace_widget_reason_result",
                "workspace_widget_reason_failed",
                "workspace_widget_item_title",
                "workspace_widget_item_cd",
            )
        for ((rel, lang, expectedQuantities) in files) {
            val file = File(resDir, rel)
            assertTrue("Missing $rel", file.isFile)
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val stringMap =
                buildMap {
                    val nodes = doc.getElementsByTagName("string")
                    for (i in 0 until nodes.length) {
                        val el = nodes.item(i) as Element
                        put(el.getAttribute("name"), el.textContent.orEmpty())
                    }
                }
            for (key in requiredStrings) {
                val value = stringMap[key]
                assertTrue("Missing $key in $rel", !value.isNullOrBlank())
                if (lang != "zh" && lang != "ja") {
                    assertFalse("Han leak in $rel:$key=$value", value.orEmpty().any { it in '一'..'龥' })
                }
            }
            assertTrue(stringMap["workspace_widget_item_title"].orEmpty().contains("%1\$s"))
            assertTrue(stringMap["workspace_widget_item_title"].orEmpty().contains("%2\$s"))
            assertTrue(stringMap["workspace_widget_item_cd"].orEmpty().contains("%1\$s"))
            assertTrue(stringMap["workspace_widget_item_cd"].orEmpty().contains("%2\$s"))
            val formattedTitle = String.format(Locale.ROOT, stringMap.getValue("workspace_widget_item_title"), "Approval", "Helper")
            val formattedCd = String.format(Locale.ROOT, stringMap.getValue("workspace_widget_item_cd"), "Helper", "Approval")
            assertTrue("Bad item title format in $rel: $formattedTitle", "Approval" in formattedTitle && "Helper" in formattedTitle)
            assertTrue("Bad item cd format in $rel: $formattedCd", "Approval" in formattedCd && "Helper" in formattedCd)

            val pluralNodes = doc.getElementsByTagName("plurals")
            var quantities: Map<String, String>? = null
            for (i in 0 until pluralNodes.length) {
                val el = pluralNodes.item(i) as Element
                if (el.getAttribute("name") == "workspace_widget_messages_unread") {
                    quantities =
                        buildMap {
                            val items = el.getElementsByTagName("item")
                            for (j in 0 until items.length) {
                                val item = items.item(j) as Element
                                put(item.getAttribute("quantity"), item.textContent.orEmpty())
                            }
                        }
                }
            }
            assertEquals("Plural quantities in $rel", expectedQuantities, quantities?.keys)
            val quantityMap = requireNotNull(quantities)
            val otherText = requireNotNull(quantityMap["other"])
            assertTrue("Missing %1\$d in $rel other plural", "%1\$d" in otherText)
            for ((qty, text) in quantityMap) {
                assertTrue("Empty plural $rel[$qty]", text.isNotBlank())
                if (lang != "ar") {
                    assertTrue("Missing %1\$d in $rel[$qty]", "%1\$d" in text)
                }
                if (lang != "zh" && lang != "ja") {
                    assertFalse("Han leak in $rel plural[$qty]=$text", text.any { it in '一'..'龥' })
                }
            }
            assertTrue("Missing 7 in $rel other plural", "7" in String.format(Locale.ROOT, otherText, 7))
            if (lang != "ar") {
                quantityMap["one"]?.let { oneText ->
                    assertTrue("Missing 1 in $rel one plural", "1" in String.format(Locale.ROOT, oneText, 1))
                }
                quantityMap["many"]?.let { manyText ->
                    assertTrue(
                        "Missing 1000000 in $rel many plural",
                        "1000000" in String.format(Locale.ROOT, manyText, 1_000_000),
                    )
                }
            }
        }
    }
}
