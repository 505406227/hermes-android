package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.json.JSONObject

internal class GuideOptions(
    val profiles: BotProfileStore,
    val models: Map<String, ModelCatalogSnapshot>,
    val capabilities: Map<String, ProfileCapabilitySnapshot>,
    val prepare: (String) -> Unit,
)

internal val LocalGuideOptions = compositionLocalOf<GuideOptions?> { null }

// These are preferences for the next companion, never authority to start one.
private const val GUIDE_BOT = "companion_profile"
private fun modelKey(bot: String) = "companion_route.$bot"

internal fun readGuideModel(bot: String, raw: String?): FirstTurnModel? {
    if (raw == null) return null
    return runCatching { FirstTurnModel.decode(JSONObject(raw)) }.getOrNull()
        ?.takeIf { it.valid && it.profile == bot } ?: FirstTurnModel("", "", "")
}

internal fun encodeGuideModel(model: FirstTurnModel): String =
    JSONObject().put("profile", model.profile).apply { model.writeTo(this) }.toString()

private fun SharedPreferences.guideModel(bot: String) = readGuideModel(bot, getString(modelKey(bot), null))

internal class GuideSource(
    val account: DashboardAccount,
    val profile: String,
    val model: FirstTurnModel? = null,
    val displayName: String = profile,
) {
    val authentication = account.api.nativeGateway.authenticationGeneration

    // Resolve "follow Bot" once for the visible session. Never write it back as a pinned choice.
    @Volatile var activeModel: FirstTurnModel? = model
        private set

    @Volatile var imageRoute = GuideImageRoute.None

    fun follow(current: FirstTurnModel?) {
        check(model == null && (current == null || current.profile == profile && current.valid))
        activeModel = current
    }

    /** The companion can outlive the settings Activity, but never its login or its selected Bot. */
    fun authorized(): Boolean {
        val gateway = account.api.nativeGateway
        return account.api.hasSession() && authentication == gateway.authenticationGeneration &&
            guideSelectionValid(profile, activeModel, gateway.knownDirectory?.profiles)
    }
}

internal fun guideSelectionValid(profile: String, model: FirstTurnModel?, bots: Collection<String>?): Boolean =
    nativeProfileName.matches(profile) && (bots == null || profile in bots) &&
        (model == null || (model.profile == profile && model.valid))

internal fun guideEffortChoice(
    selected: FirstTurnModel?,
    bot: String,
    state: SessionParameterState,
    level: String?,
): FirstTurnModel? =
    if (level == null) selected?.copy(effort = null) else FirstTurnModel(bot, state.provider, state.model, level)

internal fun guideParameters(
    bot: String,
    caps: FirstTurnCapabilities,
    catalog: ModelCatalogSnapshot?,
    selected: FirstTurnModel?,
    direct: Boolean,
): SessionParameterState {
    // Direct calls send only explicit effort. No effort means the provider's own default.
    val effective = if (direct && selected != null) catalog?.copy(defaultReasoningEffort = null) else catalog
    return firstTurnParameters(bot, caps.copy(reasoning = caps.reasoning && direct), effective, selected)
}

internal fun ModelCatalogSnapshot.guideProviders(bot: String): List<DesensitizedModelProvider> =
    selectableProviders().mapNotNull { provider ->
        val candidates = provider.models.filter { FirstTurnModel(bot, provider.slug, it).valid }
        if (candidates.isEmpty()) null else provider.copy(models = candidates)
    }

internal fun guideSource(context: Context, account: DashboardAccount, profile: String): GuideSource {
    val prefs = account.storage.chatPreferences(context)
    val bot = prefs.getString(GUIDE_BOT, null) ?: profile
    val directory = account.api.nativeGateway.knownDirectory
    val title = directory?.summaries?.get(bot)?.label?.takeIf { it.isNotBlank() } ?: bot
    return GuideSource(account, bot, prefs.guideModel(bot), title)
}

private enum class PickCompanion { Bot, Model, Effort }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GuidePreferences(account: DashboardAccount, profile: String) {
    // Switching the current chat or Bot never transfers an active companion to that Bot.
    val service = PhoneAssistService.active
    if (service?.guiding == true) {
        val source = service.activeGuideSource?.takeIf { it.account === account } ?: return
        ProfileSettingsRow(
            "谁陪我", source.displayName, iconRes = R.drawable.ic_robot, enabled = false,
            index = 0, count = 3, showChevron = false,
        )
        ProfileSettingsRow(
            "模型", source.activeModel?.let { shortModelDisplayName(it.model) } ?: "跟随 Bot",
            iconRes = R.drawable.ic_sparkle, enabled = false, index = 1, count = 3, showChevron = false,
        )
        ProfileSettingsRow(
            "思考等级", source.activeModel?.effort?.let(::reasoningEffortLabel) ?: "默认",
            iconRes = R.drawable.ic_brain, enabled = false, index = 2, count = 3, showChevron = false,
        )
        return
    }
    val options = LocalGuideOptions.current ?: return
    val context = LocalContext.current
    val prefs = remember(context, account) { account.storage.chatPreferences(context) }
    val store = options.profiles
    val bots = store.directory?.profiles.orEmpty().filter { store.canStartChat(it) }
    var pinned by remember(prefs) { mutableStateOf(prefs.getString(GUIDE_BOT, null)) }
    val bot = pinned ?: profile
    val allowed = bot in bots && store.directoryVerified && !store.loginExpired && !store.directoryDenied
    var selected by remember(prefs, bot) { mutableStateOf(prefs.guideModel(bot)) }
    var open by remember(prefs, bot) { mutableStateOf<PickCompanion?>(null) }
    val catalog = options.models[bot]?.takeIf { allowed }
    val caps = options.capabilities[bot]?.runtimeSummary?.firstTurn ?: FirstTurnCapabilities()
    val phone = account.api.phone
    val provider = selected?.provider ?: catalog?.currentProvider
    var direct by remember(bot, provider, phone, allowed, catalog) { mutableStateOf(false) }
    LaunchedEffect(bot, provider, phone, allowed, catalog) {
        if (allowed && phone != null && provider != null) direct = phone.supportsGuide(bot, provider)
    }
    val state = guideParameters(bot, caps, catalog, selected, direct)
    val providers = remember(catalog, bot) { catalog?.guideProviders(bot).orEmpty() }
    val canPick = allowed && state.canSwitchModel && providers.isNotEmpty()
    LaunchedEffect(bot, allowed) { if (allowed) options.prepare(bot) }
    fun label(id: String) = store.summaries[id]?.label?.takeIf { it.isNotBlank() } ?: id
    fun choose(next: FirstTurnModel?) {
        if (PhoneAssistService.active?.guiding != true && allowed && (next == null || next.allowed(bot, caps, catalog))) {
            prefs.edit().putString(modelKey(bot), next?.let(::encodeGuideModel)).apply()
            selected = next
        }
        open = null
    }
    val botName = if (bot in bots) label(bot) else if (bots.isNotEmpty()) "重新选择" else "当前 Bot"
    ProfileSettingsRow(
        "谁陪我", botName, iconRes = R.drawable.ic_robot, enabled = bots.isNotEmpty(),
        index = 0, count = 3, showChevron = bots.isNotEmpty(),
    ) { open = PickCompanion.Bot }
    ProfileSettingsRow(
        "模型", if (allowed) shortModelDisplayName(state.model) else "跟随 Bot",
        iconRes = R.drawable.ic_sparkle, enabled = canPick || (allowed && selected != null),
        index = 1, count = 3, showChevron = canPick || (allowed && selected != null),
    ) { open = PickCompanion.Model }
    ProfileSettingsRow(
        "思考等级", if (allowed) state.reasoningEffort?.let(::reasoningEffortLabel) ?: "默认" else "默认",
        iconRes = R.drawable.ic_brain, enabled = state.canSwitchReasoning,
        index = 2, count = 3, showChevron = state.canSwitchReasoning,
    ) { open = PickCompanion.Effort }
    if (open == null) return
    ModalBottomSheet(onDismissRequest = { open = null }, dragHandle = { HermesBottomSheetHandle() }) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (open) {
                PickCompanion.Bot -> {
                    Text("谁陪我", style = MaterialTheme.typography.titleMedium)
                    val items = listOf<String?>(null) + bots
                    LazyColumn {
                        itemsIndexed(items) { i, id ->
                            ProfileSettingsRow(
                                id?.let(::label) ?: "跟随当前 Bot",
                                if (id == pinned) "已选" else "",
                                iconRes = R.drawable.ic_robot, showChevron = false, index = i, count = items.size,
                            ) {
                                prefs.edit().putString(GUIDE_BOT, id).apply()
                                pinned = id
                                open = null
                            }
                        }
                    }
                }
                PickCompanion.Model -> {
                    TextButton(onClick = { choose(null) }) { Text("跟随 Bot 的模型") }
                    if (canPick && catalog != null) {
                        ModelCatalogSearchContent(
                            catalog = catalog.copy(providers = providers),
                            selectedProvider = state.provider, selectedModel = state.model,
                            maxListHeight = 380.dp, onSelect = { provider, name ->
                                val current = selected
                                choose(if (current?.model == name && current.provider == provider) current
                                    else FirstTurnModel(bot, provider, name))
                            },
                        )
                    }
                }
                PickCompanion.Effort -> {
                    Text("思考等级", style = MaterialTheme.typography.titleMedium)
                    val items = listOf<String?>(null) + state.supportedReasoningEfforts
                    LazyColumn {
                        itemsIndexed(items) { i, level ->
                            ProfileSettingsRow(
                                level?.let(::reasoningEffortLabel) ?: "默认",
                                if (level == selected?.effort) "已选" else "",
                                iconRes = R.drawable.ic_brain, showChevron = false, index = i, count = items.size,
                            ) {
                                choose(guideEffortChoice(selected, bot, state, level))
                            }
                        }
                    }
                }
                null -> Unit
            }
        }
    }
}
