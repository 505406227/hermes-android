package app.hermes.android

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon

internal const val ACTION_HERMES_LAUNCHER_SHORTCUT: String = "app.hermes.android.LAUNCHER_SHORTCUT"
internal const val EXTRA_SHORTCUT_KIND: String = "hermes_shortcut_kind"
internal const val EXTRA_SHORTCUT_BOT_PROFILE: String = "hermes_shortcut_bot_profile"
internal const val EXTRA_SHORTCUT_ACCOUNT_HASH: String = "hermes_shortcut_account_hash"

internal const val SHORTCUT_ID_NEW_CHAT: String = "hermes_new_chat"
internal const val SHORTCUT_ID_VOICE_INPUT: String = "hermes_voice_input"
internal const val SHORTCUT_BOT_PREFIX: String = "hermes_bot_"
internal const val MAX_LAUNCHER_DYNAMIC_SHORTCUTS: Int = 4

internal enum class LauncherShortcutKind(
    val wireValue: String,
) {
    NEW_CHAT("new_chat"),
    VOICE_INPUT("voice_input"),
    OPEN_BOT("open_bot"),
    ;

    companion object {
        fun fromWire(raw: String?): LauncherShortcutKind? = entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase() }
    }
}

internal data class DynamicShortcutSpec(
    val id: String,
    val kind: LauncherShortcutKind,
    val shortLabel: String,
    val longLabel: String,
    val botProfile: String? = null,
    val accountHash: String? = null,
    val rank: Int,
)

internal data class LauncherShortcutBot(
    val profile: String,
    val displayName: String,
)

internal data class ParsedLauncherShortcut(
    val kind: LauncherShortcutKind,
    val botProfile: String?,
    val accountHash: String?,
)

/**
 * Pure planner building Android launcher dynamic shortcuts:
 * - Always includes "新建对话" & "语音输入" when signed in (or generic entry when signed out).
 * - Fills remaining slots (up to [maxShortcuts], default 4) with top authorized Bots scoped
 *   by [accountIdentityHash] so account switches immediately invalidate stale launcher entries.
 */
internal fun buildDynamicShortcutSpecs(
    accountIdentityHash: String?,
    topBots: List<LauncherShortcutBot>,
    maxShortcuts: Int = MAX_LAUNCHER_DYNAMIC_SHORTCUTS,
): List<DynamicShortcutSpec> {
    val budget = maxShortcuts.coerceIn(2, 5)
    val specs = mutableListOf<DynamicShortcutSpec>()
    specs.add(
        DynamicShortcutSpec(
            id = SHORTCUT_ID_NEW_CHAT,
            kind = LauncherShortcutKind.NEW_CHAT,
            shortLabel = "新建对话",
            longLabel = "新建 Hermes 对话",
            accountHash = accountIdentityHash,
            rank = 0,
        ),
    )
    specs.add(
        DynamicShortcutSpec(
            id = SHORTCUT_ID_VOICE_INPUT,
            kind = LauncherShortcutKind.VOICE_INPUT,
            shortLabel = "语音输入",
            longLabel = "启动 Hermes 语音输入",
            accountHash = accountIdentityHash,
            rank = 1,
        ),
    )
    if (accountIdentityHash.isNullOrBlank()) return specs

    val remaining = (budget - specs.size).coerceAtLeast(0)
    val seenProfiles = HashSet<String>()
    for (bot in topBots) {
        if (specs.size >= 2 + remaining) break
        val cleanProfile = bot.profile.trim()
        if (!nativeProfileName.matches(cleanProfile) || cleanProfile in setOf("all", "current")) continue
        if (!seenProfiles.add(cleanProfile)) continue
        val label =
            bot.displayName
                .trim()
                .ifBlank { cleanProfile }
                .take(24)
        specs.add(
            DynamicShortcutSpec(
                id = SHORTCUT_BOT_PREFIX + cleanProfile,
                kind = LauncherShortcutKind.OPEN_BOT,
                shortLabel = label.take(12),
                longLabel = "与 $label 对话",
                botProfile = cleanProfile,
                accountHash = accountIdentityHash,
                rank = specs.size,
            ),
        )
    }
    return specs
}

internal fun parseLauncherShortcutIntent(
    intent: Intent?,
    expectedAccountHash: String?,
): ParsedLauncherShortcut? {
    if (intent?.action != ACTION_HERMES_LAUNCHER_SHORTCUT) return null
    val kind = LauncherShortcutKind.fromWire(intent.getStringExtra(EXTRA_SHORTCUT_KIND)) ?: return null
    val hash = intent.getStringExtra(EXTRA_SHORTCUT_ACCOUNT_HASH)?.trim()?.takeIf { it.isNotEmpty() }
    if (intent.hasExtra(EXTRA_SHORTCUT_ACCOUNT_HASH) && (hash == null || hash != expectedAccountHash)) return null
    val profile =
        intent
            .getStringExtra(EXTRA_SHORTCUT_BOT_PROFILE)
            ?.trim()
            ?.takeIf { nativeProfileName.matches(it) && it !in setOf("all", "current") }
    if (kind == LauncherShortcutKind.OPEN_BOT) {
        if (profile == null || expectedAccountHash.isNullOrBlank() || hash != expectedAccountHash) {
            return null
        }
    }
    return ParsedLauncherShortcut(kind = kind, botProfile = profile, accountHash = hash)
}

/** Android 14+ native `ShortcutManager` publisher for dynamic launcher shortcuts. */
internal object SystemIntegrationShortcuts {
    fun publish(
        context: Context,
        accountIdentityHash: String?,
        topBots: List<LauncherShortcutBot>,
    ): List<DynamicShortcutSpec> {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return emptyList()
        val limit = minOf(MAX_LAUNCHER_DYNAMIC_SHORTCUTS, manager.maxShortcutCountPerActivity.coerceAtLeast(2))
        val specs = buildDynamicShortcutSpecs(accountIdentityHash, topBots, maxShortcuts = limit)
        val infos = specs.map { spec -> buildShortcutInfo(context, spec) }
        runCatching {
            val existingBotIds =
                manager.dynamicShortcuts
                    .map { it.id }
                    .filter { it.startsWith(SHORTCUT_BOT_PREFIX) && specs.none { spec -> spec.id == it } }
            if (existingBotIds.isNotEmpty()) {
                manager.disableShortcuts(existingBotIds, "账号或 Agent 已更新")
            }
            manager.dynamicShortcuts = infos
        }
        return specs
    }

    /** Clears all account-scoped bot shortcuts immediately on sign-out or account switch. */
    fun clearAccountShortcuts(context: Context) {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        runCatching {
            val botIds = manager.dynamicShortcuts.map { it.id }.filter { it.startsWith(SHORTCUT_BOT_PREFIX) }
            if (botIds.isNotEmpty()) {
                manager.disableShortcuts(botIds, "当前未登录原账号")
            }
            val generic = buildDynamicShortcutSpecs(accountIdentityHash = null, topBots = emptyList())
            manager.dynamicShortcuts = generic.map { buildShortcutInfo(context, it) }
        }
    }

    fun reportUsed(
        context: Context,
        shortcutId: String,
    ) {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        runCatching { manager.reportShortcutUsed(shortcutId) }
    }

    private fun buildShortcutInfo(
        context: Context,
        spec: DynamicShortcutSpec,
    ): ShortcutInfo {
        val iconRes =
            when (spec.kind) {
                LauncherShortcutKind.NEW_CHAT -> R.drawable.ic_add
                LauncherShortcutKind.VOICE_INPUT -> R.drawable.ic_mic
                LauncherShortcutKind.OPEN_BOT -> R.drawable.ic_robot
            }
        val launchIntent =
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_HERMES_LAUNCHER_SHORTCUT)
                .putExtra(EXTRA_SHORTCUT_KIND, spec.kind.wireValue)
                .apply {
                    spec.botProfile?.let { putExtra(EXTRA_SHORTCUT_BOT_PROFILE, it) }
                    spec.accountHash?.let { putExtra(EXTRA_SHORTCUT_ACCOUNT_HASH, it) }
                }.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return ShortcutInfo
            .Builder(context, spec.id)
            .setShortLabel(spec.shortLabel)
            .setLongLabel(spec.longLabel)
            .setIcon(Icon.createWithResource(context, iconRes))
            .setRank(spec.rank)
            .setIntent(launchIntent)
            .build()
    }
}
