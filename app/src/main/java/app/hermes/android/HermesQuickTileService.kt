package app.hermes.android

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

internal const val ACTION_HERMES_QUICK_TILE: String = "app.hermes.android.QUICK_TILE_LAUNCH"
internal const val EXTRA_QUICK_TILE_MODE: String = "hermes_quick_tile_mode"

internal const val QUICK_TILE_PREFS: String = "hermes_quick_tile_v1"
private const val KEY_TILE_MODE: String = "mode"
private const val KEY_SIGNED_IN: String = "signed_in"
private const val KEY_ACTIVE_RUNS: String = "active_runs"

internal enum class QuickTileActionMode(
    val wireValue: String,
    val label: String,
    val subtitleIdle: String,
) {
    NEW_CHAT("new_chat", "Hermes 对话", "新建对话"),
    LIVE_VOICE("live_voice", "Hermes 语音", "开始实时语音"),
    COMMAND_CENTER("command_center", "Hermes 任务台", "查看运行中任务"),
    LAST_CHAT("last_chat", "Hermes", "回到最近对话"),
    ;

    companion object {
        fun fromWire(raw: String?): QuickTileActionMode =
            entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase() } ?: NEW_CHAT
    }
}

internal data class QuickTilePresentation(
    val tileState: Int,
    val label: String,
    val subtitle: String,
    val mode: QuickTileActionMode,
)

internal fun resolveQuickTilePresentation(
    mode: QuickTileActionMode,
    signedIn: Boolean,
    activeRunCount: Int,
): QuickTilePresentation {
    val safeRuns = activeRunCount.coerceAtLeast(0)
    return when {
        !signedIn ->
            QuickTilePresentation(
                tileState = Tile.STATE_INACTIVE,
                label = "Hermes",
                subtitle = "点击打开并连接",
                mode = mode,
            )
        safeRuns > 0 ->
            QuickTilePresentation(
                tileState = Tile.STATE_ACTIVE,
                label = mode.label,
                subtitle = "$safeRuns 个任务运行中",
                mode = mode,
            )
        else ->
            QuickTilePresentation(
                tileState = Tile.STATE_ACTIVE,
                label = mode.label,
                subtitle = mode.subtitleIdle,
                mode = mode,
            )
    }
}

internal fun requestQuickTileListeningState(context: Context) {
    runCatching {
        val appContext = context.applicationContext
        TileService.requestListeningState(
            appContext,
            ComponentName(appContext, HermesQuickTileService::class.java),
        )
    }
}

internal object HermesQuickTilePrefs {
    fun readMode(prefs: SharedPreferences): QuickTileActionMode =
        QuickTileActionMode.fromWire(prefs.getString(KEY_TILE_MODE, null))

    fun setMode(
        context: Context,
        mode: QuickTileActionMode,
    ) {
        val prefs = context.applicationContext.getSharedPreferences(QUICK_TILE_PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_TILE_MODE, mode.wireValue).apply()
        requestQuickTileListeningState(context)
    }

    fun updateRuntimeStatus(
        context: Context,
        signedIn: Boolean,
        activeRunCount: Int,
    ) {
        val prefs = context.applicationContext.getSharedPreferences(QUICK_TILE_PREFS, Context.MODE_PRIVATE)
        val clampedRuns = if (signedIn) activeRunCount.coerceAtLeast(0) else 0
        val changed =
            !prefs.contains(KEY_SIGNED_IN) ||
                prefs.getBoolean(KEY_SIGNED_IN, false) != signedIn ||
                !prefs.contains(KEY_ACTIVE_RUNS) ||
                prefs.getInt(KEY_ACTIVE_RUNS, 0) != clampedRuns
        if (!changed) return
        prefs
            .edit()
            .putBoolean(KEY_SIGNED_IN, signedIn)
            .putInt(KEY_ACTIVE_RUNS, clampedRuns)
            .apply()
        requestQuickTileListeningState(context)
    }

    fun readPresentation(prefs: SharedPreferences): QuickTilePresentation =
        resolveQuickTilePresentation(
            mode = readMode(prefs),
            signedIn = prefs.getBoolean(KEY_SIGNED_IN, false),
            activeRunCount = prefs.getInt(KEY_ACTIVE_RUNS, 0),
        )
}

internal fun isValidQuickTilePreferencesIntent(
    action: String?,
    componentPackage: String?,
    componentClass: String?,
    hasComponentExtra: Boolean,
    expectedPackage: String,
): Boolean {
    if (action != TileService.ACTION_QS_TILE_PREFERENCES) return false
    if (expectedPackage.isBlank()) return false
    if (!hasComponentExtra) return true
    return componentPackage == expectedPackage &&
        componentClass == HermesQuickTileService::class.java.name
}

internal fun isValidQuickTilePreferencesIntent(
    action: String?,
    component: ComponentName?,
    expectedPackage: String,
): Boolean =
    isValidQuickTilePreferencesIntent(
        action = action,
        componentPackage = component?.packageName,
        componentClass = component?.className,
        hasComponentExtra = component != null,
        expectedPackage = expectedPackage,
    )

internal fun isValidQuickTilePreferencesIntent(
    intent: Intent?,
    expectedPackage: String,
): Boolean {
    if (intent == null || intent.action != TileService.ACTION_QS_TILE_PREFERENCES) return false
    if (expectedPackage.isBlank()) return false
    val hasExtra = runCatching { intent.hasExtra(Intent.EXTRA_COMPONENT_NAME) }.getOrElse { return false }
    if (!hasExtra) return true
    val component =
        runCatching {
            intent.getParcelableExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName::class.java)
        }.getOrNull() ?: return false
    return isValidQuickTilePreferencesIntent(
        action = intent.action,
        component = component,
        expectedPackage = expectedPackage,
    )
}

internal fun parseQuickTileLaunchMode(intent: Intent?): QuickTileActionMode? {
    if (intent?.action != ACTION_HERMES_QUICK_TILE) return null
    return QuickTileActionMode.fromWire(intent.getStringExtra(EXTRA_QUICK_TILE_MODE))
}

/**
 * Android 14+ Quick Settings Tile Service (`TileService`).
 * Uses API 34 `startActivityAndCollapse(PendingIntent)` with explicit `FLAG_IMMUTABLE`.
 */
class HermesQuickTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val prefs = applicationContext.getSharedPreferences(QUICK_TILE_PREFS, Context.MODE_PRIVATE)
        val mode = HermesQuickTilePrefs.readMode(prefs)
        val launchIntent =
            Intent(this, MainActivity::class.java)
                .setAction(ACTION_HERMES_QUICK_TILE)
                .putExtra(EXTRA_QUICK_TILE_MODE, mode.wireValue)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending =
            PendingIntent.getActivity(
                this,
                QUICK_TILE_REQUEST_CODE,
                launchIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        startActivityAndCollapse(pending)
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val prefs = applicationContext.getSharedPreferences(QUICK_TILE_PREFS, Context.MODE_PRIVATE)
        val presentation = HermesQuickTilePrefs.readPresentation(prefs)
        tile.state = presentation.tileState
        tile.label = presentation.label
        tile.subtitle = presentation.subtitle
        tile.updateTile()
    }

    companion object {
        private const val QUICK_TILE_REQUEST_CODE: Int = 44101
    }
}
