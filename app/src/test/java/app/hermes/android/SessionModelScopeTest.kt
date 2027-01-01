package app.hermes.android

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionModelScopeTest {
    private val catalog =
        ModelCatalogSnapshot(
            listOf(
                DesensitizedModelProvider("a", "同名", listOf("shared", "Shared", "shared") + (1..250).map { "model-$it" }),
                DesensitizedModelProvider("b", "同名", listOf("shared", "vision"), efforts = mapOf("shared" to listOf("low", "high"))),
                DesensitizedModelProvider("none", "未配置", listOf("shared"), authenticated = false),
            ),
            currentProvider = "a",
            currentModel = "shared",
        )

    @Test
    fun searchTopDoesNotMoveDuringFoldsAndImeResize() {
        val anchor = IntRect(24, 1250, 180, 1360)
        val window = IntSize(720, 1440)
        for ((ime, height) in listOf(1440 to 1159, 743 to 652, 682 to 589, 1440 to 939)) {
            val place = AboveControlPosition(16, 42, ime, pinnedSearch = true)
            val offset = place.calculatePosition(anchor, window, LayoutDirection.Ltr, IntSize(620, height))
            assertEquals(58, offset.y)
            assertTrue(offset.y + height <= minOf(anchor.top, ime))
        }
        val usage = AboveControlPosition(16, 42, 743)
        assertEquals(627, usage.calculatePosition(anchor, window, LayoutDirection.Rtl, IntSize(300, 100)).y)
    }

    @Test
    fun routeIdIsDistinctFromDisplayNameModelCaseAndProviderPrefix() {
        assertNull(catalog.selectedRoute("", "shared"))
        assertEquals("b", catalog.selectedRoute("", "vision"))
        assertEquals("b", catalog.selectedRoute("B", "shared"))
        assertNotEquals(modelFavoriteKey("a", "b/c"), modelFavoriteKey("a/b", "c"))
        assertNotEquals(ModelPreferencesStore.canonicalKey("a", "b::c"), ModelPreferencesStore.canonicalKey("a::b", "c"))
        val rows = sortAndFilterModelCatalog(catalog, "SHARED", setOf("a/shared"), authenticatedOnly = true)
        assertEquals(3, rows.size)
        assertEquals("a/shared", rows.single { it.isFavorite }.favoriteKey)
        assertEquals(listOf("同名 · a", "同名 · b"), rows.map { it.providerName }.distinct())
        val collision = catalog.copy(providers = catalog.providers + catalog.providers[1].copy(slug = "B"))
        assertFalse(collision.offers("b", "vision"))
        assertTrue(collision.paletteModels("", "", emptySet()).none { it.providerSlug.equals("b", true) })
    }

    @Test
    fun fullPaletteFindsLastEntryAndDistinguishesDefaultFromSession() {
        val models = catalog.paletteModels("B", "shared", setOf("a/model-250"))
        assertEquals(255, models.size)
        assertEquals("b", models.single { it.isCurrent }.providerSlug)
        assertEquals("a", models.single { it.isDefault }.providerSlug)
        assertEquals("model-250", models.single { it.isFavorite }.modelId)
        val ctx = TestXmlResources.multiLocaleContext()
        val items = CommandPaletteIndexBuilder.buildItems(CommandPaletteDataSourceSnapshot(models = models), ctx)
        val hits = CommandPaletteSearchEngine().search(items, "model-250")
        assertTrue(hits.any { (it.item.target as? CommandPaletteTarget.SelectModel)?.modelId == "model-250" })
    }

    @Test
    fun paletteRequiresOriginalOwnerEvenWhenDraftSessionIdsAreBothNull() {
        val dispatched = mutableListOf<CommandPaletteTarget>()
        val controller =
            CommandPaletteController(
                CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
                context = TestXmlResources.multiLocaleContext(),
                onDispatchTarget = { target, _ -> dispatched.add(target) },
            )

        fun snapshot() =
            CommandPaletteDataSourceSnapshot(
                scope = CommandPaletteScope("https://instance.example", "account", "p", null, SessionModelOwner()),
                models = catalog.paletteModels("a", "shared", emptySet()),
            )
        controller.updateSnapshot(snapshot())

        fun select() = controller.currentHits(500).single { it.item.id == "model:b:shared" }.item
        val old = select()
        assertTrue(controller.submit(old) is CommandPaletteDispatchResult.NeedsConfirmation)
        controller.updateSnapshot(snapshot())
        assertNull(controller.confirmPending(old))
        assertTrue(controller.submit(old) is CommandPaletteDispatchResult.BlockedUnavailable)
        assertTrue(dispatched.isEmpty())
        controller.submit(select())
        controller.confirmPending()
        assertEquals("b", (dispatched.single() as CommandPaletteTarget.SelectModel).providerSlug)
    }

    @Test
    fun modelCommandUsesOriginalProviderAndNeverChangesBotDefaults() {
        val calls = mutableListOf<String>()
        val controls =
            SessionChoiceControls(
                state = SessionParameterState(visible = true, provider = "a", model = "shared", canSwitchModel = true),
                menu = null,
                catalog = catalog,
                summary = null,
                busy = false,
                open = { calls.add(it.name) },
                dismiss = {},
                selectEffort = {},
                selectModel = { provider, model -> calls.add("$provider/$model") },
            )
        var live: SessionChoiceControls? = controls
        val binding = SessionModelCommands { live }
        val owner = CommandPaletteScope(modelOwner = binding.owner)
        val wanted = CommandPaletteTarget.SelectModel("shared", "b")
        assertNotNull(binding.execute(owner.copy(modelOwner = SessionModelOwner()), wanted))
        assertNotNull(binding.execute(owner, wanted.copy(scope = CommandPaletteModelScope.GLOBAL_DEFAULT)))
        assertNotNull(binding.execute(owner, wanted.copy(providerSlug = "none")))
        assertNull(binding.execute(owner, null))
        assertNull(binding.execute(owner, wanted))
        live = controls.copy(busy = true)
        assertNotNull(binding.execute(owner, wanted))
        live = null
        assertNotNull(binding.execute(owner, wanted))
        assertEquals(listOf("Models", "b/shared"), calls)
    }

    @Test
    fun unavailableNetworkAllowsCachedBrowseOnlyWhileProfileGrantRemains() {
        val current = SessionParameterState(visible = true, canSwitchModel = true)

        fun access(issue: ControlIssue) =
            SessionChoiceControls(
                state = current.withRestrictions(issue, null),
                menu = null,
                catalog = catalog,
                summary = null,
                busy = false,
                open = {},
                dismiss = {},
                selectModel = { _, _ -> error("offline write") },
                selectEffort = {},
            )
        for (issue in listOf(ControlIssue.Offline, ControlIssue.Restricted, ControlIssue.Unknown, ControlIssue.Checking)) {
            assertTrue(access(issue).canShow(SessionMenu.Models))
            assertFalse(access(issue).accepts(SessionMenu.Models))
        }
        assertFalse(access(ControlIssue.Denied).canShow(SessionMenu.Models))
        assertFalse(access(ControlIssue.Unsupported).canShow(SessionMenu.Models))
        assertFalse(access(ControlIssue.Offline).copy(catalog = null).canShow(SessionMenu.Models))
    }

    @Test
    fun endpointDiscoveryIsNotInferenceOrAuthorizationToSwitchOrigin() {
        val directory = EndpointValidationResult(true, true, "", listOf("m"), transportChecked = "anthropic_messages")
        assertTrue(directory.discoverySummary().contains("尚未确认对话"))
        assertTrue(directory.copy(reachable = false).discoverySummary().contains("无法核对"))
        assertTrue(directory.copy(reachable = false).credentialSummary().contains("未提供在线校验"))
        assertTrue(directory.copy(ok = false).discoverySummary().contains("协议未通过"))
        val base = "https://node.example"
        assertEquals("$base/v1", resolvedDiscoveryBase(base, "$base/v1/"))
        assertEquals(base, resolvedDiscoveryBase("$base/v1", base))
        for (invalid in listOf("https://other.example", "http://node.example", "$base:8999", "$base/next", "$base/v1?q=123")) {
            assertNull(resolvedDiscoveryBase(base, invalid))
        }
    }

    @Test
    fun returnToModelRestoresOnlyAdvertisedParametersWithoutCrossingDraftOrProvider() {
        val defaults = ModelPreferencesStore(InMemoryModelPreferencesBacking())
        defaults.rememberBoth("b", "shared", "low", "normal")

        fun session(slot: String) = SessionModelPreferences(defaults, "p", null, slot, 1L to 2L, 3L)
        val first = session("first")
        val second = session("second")
        first.selected("b", "shared", "high", "fast")
        first.selected("a", "shared", "low", "normal")
        val levels = catalog.effortsFor("b", "shared")
        val modes = listOf("normal", "fast")
        val restored = first.restore("B", "shared", levels, modes)
        assertEquals("high", restored.reasoningEffort)
        assertEquals("fast", restored.fastMode)
        assertEquals("normal", second.restore("b", "shared", levels, modes).fastMode)
        assertEquals("low", second.restore("b", "shared", levels, modes).reasoningEffort)
        assertNull(first.restore("b", "shared").reasoningEffort)
        assertNull(first.restore("b", "shared").fastMode)
        assertNull(first.restore("b", "shared", listOf("new_level"), listOf("new_tier")).fastMode)
        assertNull(first.restore("b", "Shared", levels, modes).reasoningEffort)
        val chosen = FirstTurnModel("p", "b", "shared", first.restore("b", "shared", levels).reasoningEffort)
        assertTrue(chosen.allowed("p", FirstTurnCapabilities(true, true), catalog))
        assertFalse(chosen.allowed("p", FirstTurnCapabilities(true, false), catalog))
        val params = JSONObject().also(chosen::writeTo)
        assertEquals("high", params.getString("reasoning"))
        assertEquals("shared", params.getString("model"))
        assertEquals("b", params.getString("provider"))
        assertFalse(params.has("service_tier"))
        assertEquals("low", defaults.get("b", "shared")?.reasoningEffort)
    }
}
