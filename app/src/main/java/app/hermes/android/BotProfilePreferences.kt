package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.edit
import org.json.JSONArray
import java.time.ZonedDateTime
import java.util.Base64

internal const val MAX_FAVORITE_MODELS = 200

internal fun modelFavoriteKey(
    provider: String,
    model: String,
): String {
    val cleanProvider = provider.trim().lowercase()
    val cleanModel = model.trim()
    require(cleanProvider.isNotEmpty() && cleanModel.isNotEmpty()) { "模型与服务商不能为空" }
    val route = cleanProvider.replace("%", "%25").replace("/", "%2F")
    return "$route/$cleanModel"
}

internal data class PhonePrompts(
    val firstTurn: String = "",
    val everyTurn: String = "",
    val firstEnabled: Boolean = firstTurn.isNotBlank(),
    val mobileReading: Boolean = false,
    val language: Boolean = false,
    val everyEnabled: Boolean = everyTurn.isNotBlank(),
    val time: Boolean = false,
    val timeZone: Boolean = false,
    val deviceState: Boolean = false,
    val location: Boolean = false,
    val reuseMinutes: Int = 5,
    val precision: PhoneLocationPrecision = PhoneLocationPrecision.APPROXIMATE,
    val blocks: List<PromptBlock> = emptyList(),
    val readingOverrides: Map<ReadingPart, String> = emptyMap(),
    val readingDisabled: Set<ReadingPart> = emptySet(),
) {
    fun forTurn(
        first: Boolean,
        now: ZonedDateTime = ZonedDateTime.now(),
    ): String = renderPhonePrompt(this, first, PhoneContextSnapshot(now))
}

internal fun botPreferencePrefix(owner: String): String =
    "bot." + Base64.getUrlEncoder().withoutPadding().encodeToString(owner.trimEnd('/').encodeToByteArray()) + "."

internal data class BotApprovalDefaults(
    val mode: BotApprovalMode = BotApprovalMode.Manual,
    val inheritNew: Boolean = false,
)

/** Preferences belong to the signed-in account, independently of the Bot shown in settings. */
internal class BotProfilePreferences(
    private val prefs: SharedPreferences,
    accountKey: String,
) {
    private val scope = botPreferencePrefix(accountKey)
    private val messagePolicy = mutableStateOf(storedRunningInput())

    internal fun storedRunningInput(): RunningInput =
        RunningInput.entries.firstOrNull { it.name == prefs.getString(scope + "runningInput", null) } ?: RunningInput.Queue

    fun usageMode(): UsageMode = if (prefs.getString(scope + "usageMode", null) == "Minimal") UsageMode.Minimal else UsageMode.Standard

    private val visibleMode = mutableStateOf(usageMode())
    val activeMode: UsageMode get() = visibleMode.value

    fun setUsageMode(mode: UsageMode) {
        prefs.withPreferenceWriter<Unit> {
            prefs.edit { putString(scope + "usageMode", mode.name) }
            visibleMode.value = mode
        }
    }

    fun lastMessageTabIsGroups(): Boolean = prefs.getBoolean(scope + "messageGroups", false)

    fun setMessageTab(groups: Boolean) {
        prefs.edit { putBoolean(scope + "messageGroups", groups) }
    }

    fun runningInput(): RunningInput = messagePolicy.value

    fun setRunningInput(value: RunningInput) {
        prefs.withPreferenceWriter {
            prefs.edit { putString(scope + "runningInput", value.name) }
            messagePolicy.value = value
        }
    }

    private val selectedProfile = mutableStateOf(selected())
    val activeProfile: String? get() = selectedProfile.value

    fun selected(): String? = prefs.getString(scope + "selected", null)?.takeIf(String::isNotBlank)

    fun select(profile: String?) {
        require(profile == null || profile.isNotBlank())
        prefs.edit { putString(scope + "selected", profile) }
        selectedProfile.value = profile
    }

    /** Clears only the in-memory active profile without wiping the persisted preference on disk. */
    fun clearActiveProfile() {
        selectedProfile.value = null
    }

    fun selectOrClear(profile: String?) {
        if (profile == null) clearActiveProfile() else select(profile)
    }

    private fun profileScope(profile: String): String {
        require(nativeProfileName.matches(profile)) { "无效的 Bot 名称" }
        return scope + "profile.$profile."
    }

    fun approvalDefaults(): BotApprovalDefaults {
        val saved = BotApprovalMode.entries.singleOrNull { it.wire == prefs.getString(scope + "approvalMode", null) }
        return BotApprovalDefaults(
            mode = saved ?: BotApprovalMode.Manual,
            inheritNew = saved != null && prefs.getBoolean(scope + "followOnCreate", false),
        )
    }

    fun saveApprovalDefaults(
        mode: BotApprovalMode,
        inheritNew: Boolean,
    ) {
        prefs.edit {
            putString(scope + "approvalMode", mode.wire)
            putBoolean(scope + "followOnCreate", inheritNew)
        }
    }

    fun followsApproval(profile: String): Boolean = prefs.getBoolean(profileScope(profile) + "followsApproval", false)

    fun approvalVerified(profile: String): Boolean =
        followsApproval(profile) && prefs.getString(profileScope(profile) + "verifiedMode", null) == approvalDefaults().mode.wire

    fun setApprovalFollow(
        profile: String,
        follow: Boolean,
        verified: BotApprovalMode? = if (follow) approvalDefaults().mode else null,
    ) {
        val prefix = profileScope(profile)
        prefs.edit {
            if (follow) putBoolean(prefix + "followsApproval", true) else remove(prefix + "followsApproval")
            putString(prefix + "verifiedMode", verified?.takeIf { follow }?.wire)
        }
    }

    fun hasUnconfirmedCreation(profile: String): Boolean = prefs.getBoolean(profileScope(profile) + "creationPending", false)

    fun markBotCreation(
        profile: String,
        pending: Boolean,
    ) {
        val key = profileScope(profile) + "creationPending"
        prefs.withPreferenceWriter<Unit> {
            if (pending) {
                if (hasUnconfirmedCreation(profile)) throw BotProfileProblem("此 ID 还在核对中。")
                if (!prefs.commitOrRestore(mapOf(key to true))) throw BotProfileProblem("暂时无法保存本机记录，未提交创建。")
            } else {
                prefs.edit { remove(key) }
            }
        }
    }

    fun favoriteModels(profile: String): Set<String> {
        val raw = prefs.getString(profileScope(profile) + "favoriteModels", null) ?: return emptySet()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptySet()
        val result = LinkedHashSet<String>(array.length())
        for (index in 0 until array.length()) {
            val item = (array.opt(index) as? String)?.trim().orEmpty()
            if (item.isNotEmpty() && '/' in item && result.size < MAX_FAVORITE_MODELS) {
                result.add(item)
            }
        }
        return result
    }

    fun setFavoriteModels(
        profile: String,
        favorites: Set<String>,
    ) {
        val cleaned =
            favorites
                .asSequence()
                .map(String::trim)
                .filter { it.isNotEmpty() && '/' in it }
                .distinct()
                .take(MAX_FAVORITE_MODELS)
                .toList()
        val key = profileScope(profile) + "favoriteModels"
        prefs.edit {
            if (cleaned.isEmpty()) remove(key) else putString(key, JSONArray(cleaned).toString())
        }
    }

    fun toggleFavoriteModel(
        profile: String,
        provider: String,
        model: String,
    ): Set<String> = toggleFavoriteKey(profile, modelFavoriteKey(provider, model))

    internal fun toggleFavoriteKey(
        profile: String,
        entry: String,
    ): Set<String> =
        prefs.withPreferenceWriter {
            val current = LinkedHashSet(favoriteModels(profile))
            if (!current.remove(entry) && current.size < MAX_FAVORITE_MODELS) {
                current.add(entry)
            }
            setFavoriteModels(profile, current)
            current
        }

    fun modelCatalogSort(profile: String): ModelCatalogSort {
        val raw = prefs.getString(profileScope(profile) + "modelCatalogSort", null) ?: return ModelCatalogSort.DEFAULT
        return ModelCatalogSort.entries.firstOrNull { it.name == raw } ?: ModelCatalogSort.DEFAULT
    }

    fun setModelCatalogSort(
        profile: String,
        sort: ModelCatalogSort,
    ) {
        prefs.edit { putString(profileScope(profile) + "modelCatalogSort", sort.name) }
    }

    internal fun portablePrompts(): List<SavedPrompt> =
        prefs.getString(scope + "promptLibrary", null)?.let(::decodePromptLibrary) ?: emptyList()

    internal fun stageTransfer(
        changes: PreferenceChanges,
        before: PersonalSettings,
        after: PersonalSettings,
    ) {
        val keys =
            buildMap {
                if (before.templates != after.templates) put(scope + "promptLibrary", encodePromptLibrary(after.templates))
                if (before.runningInput != after.runningInput) put(scope + "runningInput", after.runningInput.name)
            }
        if (keys.isNotEmpty()) {
            changes.stage(prefs, keys) { messagePolicy.value = storedRunningInput() }
        }
    }

    fun promptLibrary(): List<SavedPrompt> = runCatching { portablePrompts() }.getOrElse { emptyList() }

    internal fun commitTransfer(
        changes: PreferenceChanges,
        current: () -> Boolean,
    ): Boolean = changes.saveIfCurrent(prefs, current)

    internal fun commitTransferDeferred(
        changes: PreferenceChanges,
        current: () -> Boolean,
    ): (() -> Unit)? = changes.saveIfCurrentDeferred(prefs, current)

    fun saveLibrary(
        items: List<SavedPrompt>,
        expected: List<SavedPrompt>,
    ): Boolean {
        val key = scope + "promptLibrary"
        val raw = if (items.isEmpty()) null else encodePromptLibrary(items)
        val changes = PreferenceChanges()
        changes.stage(prefs, mapOf(key to raw))
        return changes.saveIfCurrent(prefs) {
            runCatching { portablePrompts() }.getOrNull() == expected
        }
    }

    fun hasPromptAssignment(profile: String): Boolean = prefs.contains(profileScope(profile) + "prompt.everyEnabled")

    fun assignAccountPrompts(profile: String): PhonePrompts =
        prefs.withPreferenceWriter {
            if (hasPromptAssignment(profile)) throw BotProfileProblem("此 Bot 已有设置，请先核对。")
            prompts().copy(location = false, precision = PhoneLocationPrecision.APPROXIMATE).also { savePrompts(it, profile) }
        }

    private fun promptScope(profile: String?): String = if (profile == null) scope else profileScope(profile) + "prompt."

    fun prompts(profile: String? = null): PhonePrompts {
        val scope = promptScope(profile)
        val first = prefs.getString(scope + "first", "").orEmpty()
        val every = prefs.getString(scope + "every", "").orEmpty()
        if (!prefs.contains(scope + "everyEnabled")) {
            if (profile != null && !prefs.contains(scope + "first") && !prefs.contains(scope + "every")) {
                return PhonePrompts(firstEnabled = true, mobileReading = true)
            }
            return migratePhonePrompts(first, every)
        }
        return PhonePrompts(
            firstTurn = first,
            everyTurn = every,
            firstEnabled = prefs.getBoolean(scope + "firstEnabled", false),
            mobileReading = prefs.getBoolean(scope + "mobileReading", false),
            readingOverrides =
                ReadingPart.entries
                    .mapNotNull { part ->
                        prefs
                            .getString(scope + "reading." + part.name, null)
                            ?.takeIf { it.length <= ReadingTagLimit }
                            ?.let { part to it }
                    }.toMap(),
            readingDisabled =
                ReadingPart.entries.filterTo(mutableSetOf()) {
                    prefs.getBoolean(scope + "reading.off." + it.name, false)
                },
            language = prefs.getBoolean(scope + "language", false),
            everyEnabled = prefs.getBoolean(scope + "everyEnabled", false),
            time = prefs.getBoolean(scope + "time", false),
            timeZone = prefs.getBoolean(scope + "timeZone", false),
            deviceState = prefs.getBoolean(scope + "deviceState", false),
            location = prefs.getBoolean(scope + "location", false),
            reuseMinutes = prefs.getInt(scope + "reuseMinutes", 5).coerceIn(0, 9),
            precision =
                if (prefs.getBoolean(scope + "preciseLocation", false)) {
                    PhoneLocationPrecision.PRECISE
                } else {
                    PhoneLocationPrecision.APPROXIMATE
                },
            blocks =
                try {
                    decodePromptBlocks(JSONArray(prefs.getString(scope + "blocks", null) ?: "[]"))
                } catch (_: Exception) {
                    // Never run an old plan with a missing condition or an unknown field.
                    return PhonePrompts()
                },
        )
    }

    fun savePrompts(
        value: PhonePrompts,
        profile: String? = null,
    ) {
        val scope = promptScope(profile)
        prefs.edit {
            putString(scope + "first", value.firstTurn)
            putString(scope + "every", value.everyTurn)
            putBoolean(scope + "firstEnabled", value.firstEnabled)
            putBoolean(scope + "mobileReading", value.mobileReading)
            for (part in ReadingPart.entries) {
                putString(scope + "reading." + part.name, value.readingOverrides[part])
                putBoolean(scope + "reading.off." + part.name, part in value.readingDisabled)
            }
            putBoolean(scope + "language", value.language)
            putBoolean(scope + "everyEnabled", value.everyEnabled)
            putBoolean(scope + "time", value.time)
            putBoolean(scope + "timeZone", value.timeZone)
            putBoolean(scope + "deviceState", value.deviceState)
            putBoolean(scope + "location", value.location)
            putInt(scope + "reuseMinutes", value.reuseMinutes.coerceIn(0, 9))
            putBoolean(scope + "preciseLocation", value.precision == PhoneLocationPrecision.PRECISE)
            putString(scope + "blocks", encodePromptBlocks(value.blocks).toString())
        }
    }
}
