package app.hermes.android

import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type

internal enum class LogicalKey {
    K,
    N,
    F,
    B,
    V,
    W,
    ENTER,
    ESCAPE,
    SLASH,
    COMMA,
    ARROW_UP,
    ARROW_DOWN,
    DIGIT_1,
    DIGIT_2,
    DIGIT_3,
    DIGIT_4,
    DIGIT_5,
    DIGIT_6,
    DIGIT_7,
    DIGIT_8,
    DIGIT_9,
}

@Immutable
internal data class KeyChord(
    val key: LogicalKey,
    val primaryModifier: Boolean = false, // Ctrl or Meta/Cmd
    val shift: Boolean = false,
    val alt: Boolean = false,
) {
    fun displayLabel(): String =
        buildList {
            if (primaryModifier) add("Ctrl/⌘")
            if (shift) add("Shift")
            if (alt) add("Alt")
            add(
                when (key) {
                    LogicalKey.ENTER -> "Enter"
                    LogicalKey.ESCAPE -> "Esc"
                    LogicalKey.SLASH -> "/"
                    LogicalKey.COMMA -> ","
                    LogicalKey.ARROW_UP -> "↑"
                    LogicalKey.ARROW_DOWN -> "↓"
                    LogicalKey.DIGIT_1 -> "1"
                    LogicalKey.DIGIT_2 -> "2"
                    LogicalKey.DIGIT_3 -> "3"
                    LogicalKey.DIGIT_4 -> "4"
                    LogicalKey.DIGIT_5 -> "5"
                    LogicalKey.DIGIT_6 -> "6"
                    LogicalKey.DIGIT_7 -> "7"
                    LogicalKey.DIGIT_8 -> "8"
                    LogicalKey.DIGIT_9 -> "9"
                    else -> key.name
                },
            )
        }.joinToString(" + ")
}

internal sealed interface ExternalShortcutAction {
    data object OpenCommandPalette : ExternalShortcutAction

    data object NewChat : ExternalShortcutAction

    data object SendMessage : ExternalShortcutAction

    data object DismissOrStop : ExternalShortcutAction

    data object SearchInConversation : ExternalShortcutAction

    data object ToggleSidebar : ExternalShortcutAction

    data object OpenWorkspaceFiles : ExternalShortcutAction

    data object OpenLiveVoice : ExternalShortcutAction

    data object OpenSettings : ExternalShortcutAction

    data object ToggleShortcutCheatsheet : ExternalShortcutAction

    data object PreviousConversation : ExternalShortcutAction

    data object NextConversation : ExternalShortcutAction

    data class SwitchBotIndex(
        val index: Int,
    ) : ExternalShortcutAction
}

@Immutable
internal data class ExternalShortcutBinding(
    val chord: KeyChord,
    val action: ExternalShortcutAction,
    val label: String,
    val category: String,
)

/**
 * Hardware/Bluetooth keyboard shortcut registry for tablets, foldables, and desktop-mode Android.
 */
internal object ExternalKeyboardShortcutRegistry {
    val bindings: List<ExternalShortcutBinding> =
        listOf(
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.K, primaryModifier = true),
                action = ExternalShortcutAction.OpenCommandPalette,
                label = "打开命令面板",
                category = "导航",
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.N, primaryModifier = true),
                action = ExternalShortcutAction.NewChat,
                label = "新建对话",
                category = "对话",
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.ENTER, primaryModifier = true),
                action = ExternalShortcutAction.SendMessage,
                label = "发送消息",
                category = "对话",
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.ESCAPE),
                action = ExternalShortcutAction.DismissOrStop,
                label = "关闭浮层或停止生成",
                category = "对话",
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.F, primaryModifier = true),
                action = ExternalShortcutAction.SearchInConversation,
                label = "搜索消息",
                category = "导航",
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.B, primaryModifier = true),
                action = ExternalShortcutAction.ToggleSidebar,
                label = "展开/收起侧边栏",
                category = "导航",
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.F, primaryModifier = true, shift = true),
                action = ExternalShortcutAction.OpenWorkspaceFiles,
                label = "打开工作区文件",
                category = "工具",
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.V, primaryModifier = true, shift = true),
                action = ExternalShortcutAction.OpenLiveVoice,
                label = "进入实时语音",
                category = "工具",
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.COMMA, primaryModifier = true),
                action = ExternalShortcutAction.OpenSettings,
                label = "打开设置",
                category = "导航",
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.SLASH, primaryModifier = true),
                action = ExternalShortcutAction.ToggleShortcutCheatsheet,
                label = "快捷键说明",
                category = "帮助",
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.ARROW_UP, alt = true),
                action = ExternalShortcutAction.PreviousConversation,
                label = "上一个对话",
                category = "导航",
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.ARROW_DOWN, alt = true),
                action = ExternalShortcutAction.NextConversation,
                label = "下一个对话",
                category = "导航",
            ),
        ) +
            listOf(
                LogicalKey.DIGIT_1,
                LogicalKey.DIGIT_2,
                LogicalKey.DIGIT_3,
                LogicalKey.DIGIT_4,
                LogicalKey.DIGIT_5,
                LogicalKey.DIGIT_6,
                LogicalKey.DIGIT_7,
                LogicalKey.DIGIT_8,
                LogicalKey.DIGIT_9,
            ).mapIndexed { idx, digit ->
                ExternalShortcutBinding(
                    chord = KeyChord(digit, primaryModifier = true),
                    action = ExternalShortcutAction.SwitchBotIndex(idx),
                    label = "切换到第 ${idx + 1} 个 Agent",
                    category = "Agent",
                )
            }

    private val lookup: Map<KeyChord, ExternalShortcutAction> =
        bindings.associate { it.chord to it.action }

    fun resolve(
        chord: KeyChord,
        composerFocused: Boolean = false,
        enterToSend: Boolean = false,
    ): ExternalShortcutAction? {
        if (chord.key == LogicalKey.ENTER && !chord.primaryModifier && !chord.alt && !chord.shift) {
            return if (composerFocused && enterToSend) ExternalShortcutAction.SendMessage else null
        }
        return lookup[chord]
    }
}

private fun Key.toLogicalKeyOrNull(): LogicalKey? =
    when (this) {
        Key.K -> LogicalKey.K
        Key.N -> LogicalKey.N
        Key.F -> LogicalKey.F
        Key.B -> LogicalKey.B
        Key.V -> LogicalKey.V
        Key.W -> LogicalKey.W
        Key.Enter, Key.NumPadEnter -> LogicalKey.ENTER
        Key.Escape -> LogicalKey.ESCAPE
        Key.Slash -> LogicalKey.SLASH
        Key.Comma -> LogicalKey.COMMA
        Key.DirectionUp -> LogicalKey.ARROW_UP
        Key.DirectionDown -> LogicalKey.ARROW_DOWN
        Key.One -> LogicalKey.DIGIT_1
        Key.Two -> LogicalKey.DIGIT_2
        Key.Three -> LogicalKey.DIGIT_3
        Key.Four -> LogicalKey.DIGIT_4
        Key.Five -> LogicalKey.DIGIT_5
        Key.Six -> LogicalKey.DIGIT_6
        Key.Seven -> LogicalKey.DIGIT_7
        Key.Eight -> LogicalKey.DIGIT_8
        Key.Nine -> LogicalKey.DIGIT_9
        else -> null
    }

internal fun Modifier.hermesExternalKeyboardShortcuts(
    composerFocused: Boolean = false,
    enterToSend: Boolean = false,
    onAction: (ExternalShortcutAction) -> Boolean,
): Modifier =
    onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        val logical = event.key.toLogicalKeyOrNull() ?: return@onPreviewKeyEvent false
        val chord =
            KeyChord(
                key = logical,
                primaryModifier = event.isCtrlPressed || event.isMetaPressed,
                shift = event.isShiftPressed,
                alt = event.isAltPressed,
            )
        val action = ExternalKeyboardShortcutRegistry.resolve(chord, composerFocused, enterToSend)
            ?: return@onPreviewKeyEvent false
        onAction(action)
    }
