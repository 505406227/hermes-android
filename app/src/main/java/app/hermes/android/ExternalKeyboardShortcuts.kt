package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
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
import kotlinx.coroutines.launch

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

@get:StringRes
internal val ExternalShortcutAction.titleRes: Int
    get() =
        when (this) {
            ExternalShortcutAction.OpenCommandPalette -> R.string.parity_setup_search
            ExternalShortcutAction.NewChat -> R.string.parity_chat_new
            ExternalShortcutAction.SendMessage -> R.string.parity_keys_send
            ExternalShortcutAction.DismissOrStop -> R.string.parity_keys_close
            ExternalShortcutAction.SearchInConversation -> R.string.parity_find_title
            ExternalShortcutAction.ToggleSidebar -> R.string.parity_keys_sidebar
            ExternalShortcutAction.OpenWorkspaceFiles -> R.string.parity_keys_files
            ExternalShortcutAction.OpenLiveVoice -> R.string.parity_menu_voice
            ExternalShortcutAction.OpenSettings -> R.string.parity_nav_settings
            ExternalShortcutAction.ToggleShortcutCheatsheet -> R.string.parity_keys_help
            ExternalShortcutAction.PreviousConversation -> R.string.parity_keys_previous
            ExternalShortcutAction.NextConversation -> R.string.parity_keys_next
            is ExternalShortcutAction.SwitchBotIndex -> R.string.parity_keys_bot
        }

internal fun ExternalShortcutAction.shortcutTitle(resources: Resources): String =
    when (this) {
        is ExternalShortcutAction.SwitchBotIndex -> resources.getString(titleRes, index + 1)
        else -> resources.getString(titleRes)
    }

internal fun ExternalShortcutAction.shortcutTitle(
    context: Context,
    locale: HermesLocale,
): String = shortcutTitle(context.forHermesLocale(locale).resources)

@Immutable
internal data class ExternalShortcutBinding(
    val chord: KeyChord,
    val action: ExternalShortcutAction,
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
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.N, primaryModifier = true),
                action = ExternalShortcutAction.NewChat,
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.ENTER, primaryModifier = true),
                action = ExternalShortcutAction.SendMessage,
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.ESCAPE),
                action = ExternalShortcutAction.DismissOrStop,
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.F, primaryModifier = true),
                action = ExternalShortcutAction.SearchInConversation,
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.B, primaryModifier = true),
                action = ExternalShortcutAction.ToggleSidebar,
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.F, primaryModifier = true, shift = true),
                action = ExternalShortcutAction.OpenWorkspaceFiles,
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.V, primaryModifier = true, shift = true),
                action = ExternalShortcutAction.OpenLiveVoice,
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.COMMA, primaryModifier = true),
                action = ExternalShortcutAction.OpenSettings,
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.SLASH, primaryModifier = true),
                action = ExternalShortcutAction.ToggleShortcutCheatsheet,
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.ARROW_UP, alt = true),
                action = ExternalShortcutAction.PreviousConversation,
            ),
            ExternalShortcutBinding(
                chord = KeyChord(LogicalKey.ARROW_DOWN, alt = true),
                action = ExternalShortcutAction.NextConversation,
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
                )
            }

    private val lookup: Map<KeyChord, ExternalShortcutAction> =
        bindings.associate { it.chord to it.action }

    fun resolve(
        chord: KeyChord,
        composerFocused: Boolean = false,
        enterToSend: Boolean = false,
    ): ExternalShortcutAction? {
        if (chord.key == LogicalKey.ENTER && !composerFocused) return null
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

internal fun androidx.compose.ui.input.key.KeyEvent.hermesShortcut(
    composerFocused: Boolean,
    enterToSend: Boolean = false,
): ExternalShortcutAction? {
    if (type != KeyEventType.KeyDown || isCtrlPressed && isMetaPressed) return null
    val logical = key.toLogicalKeyOrNull() ?: return null
    return ExternalKeyboardShortcutRegistry.resolve(
        KeyChord(
            key = logical,
            primaryModifier = isCtrlPressed || isMetaPressed,
            shift = isShiftPressed,
            alt = isAltPressed,
        ),
        composerFocused,
        enterToSend,
    )
}

internal fun Modifier.hermesExternalKeyboardShortcuts(
    composerFocused: Boolean = false,
    enterToSend: Boolean = false,
    onAction: (ExternalShortcutAction) -> Boolean,
): Modifier =
    onPreviewKeyEvent { event ->
        val action = event.hermesShortcut(composerFocused, enterToSend) ?: return@onPreviewKeyEvent false
        // Holding a chord must never repeat a send, change recipients again or
        // dismiss a confirmation opened on the initial key-down.
        if (event.nativeKeyEvent.repeatCount > 0 || event.nativeKeyEvent.isCanceled) return@onPreviewKeyEvent true
        onAction(action)
    }

internal val ExternalShortcutAction.requiresStandardMode: Boolean
    get() =
        when (this) {
            ExternalShortcutAction.DismissOrStop, ExternalShortcutAction.SendMessage,
            ExternalShortcutAction.NewChat, ExternalShortcutAction.OpenSettings,
            ExternalShortcutAction.ToggleSidebar,
            -> false
            else -> true
        }

/** Move in the visible, authorized recent feed. Do not guess the current item
 * from a title or default to another recipient if the source has vanished. */
internal fun List<MessageFeedRow>.adjacentConversation(
    session: SessionState,
    step: Int,
): MessageFeedRow? {
    if (step != -1 && step != 1 || session.stale || session.previewUnavailable) return null
    val rows = filter(ConversationFilter.Recent::includes)
    val index = rows.indices.singleOrNull { rows[it].namesDestination(session) } ?: return null
    return rows.getOrNull(index + step)
}

private fun compactKeyChord(text: String): String =
    CommandPaletteSearchEngine
        .normalizeText(text)
        .filterNot { it.isWhitespace() || it == '+' }
        .replace("ctrl/⌘", "ctrl")
        .replace("control", "ctrl")
        .replace("command", "ctrl")
        .replace("cmd", "ctrl")
        .replace("⌘", "ctrl")
        .replace("⇧", "shift")
        .replace("⌥", "alt")

internal fun KeyChord.matchesDisplayQuery(query: String): Boolean = compactKeyChord(displayLabel()) == compactKeyChord(query)

private val shortcutsByChord by lazy {
    ExternalKeyboardShortcutRegistry.bindings.associateBy { compactKeyChord(it.chord.displayLabel()) }
}

private val SHORTCUT_STATIC_HEADINGS =
    setOf("键盘", "快捷键", "キーボード", "ショートカット", "لوحة المفاتيح", "shortcut", "tasten", "kürzel")

private fun shortcutHeadings(context: Context): Set<String> =
    buildSet {
        for (locale in HermesLocale.entries) {
            val heading =
                CommandPaletteSearchEngine.normalizeText(
                    context.forHermesLocale(locale).resources.getString(R.string.parity_setup_shortcuts),
                )
            add(heading)
            // For example, "Atajos de teclado" is searchable by either noun, never by "de".
            add(heading.substringBefore(' '))
            add(heading.substringAfterLast(' '))
        }
        addAll(SHORTCUT_STATIC_HEADINGS)
    }

private fun shortcutCaptions(context: Context): Map<ExternalShortcutBinding, List<String>> {
    val localizedResources = HermesLocale.entries.map { context.forHermesLocale(it).resources }
    return ExternalKeyboardShortcutRegistry.bindings.associateWith { binding ->
        localizedResources.map { CommandPaletteSearchEngine.normalizeText(binding.action.shortcutTitle(it)) }.distinct()
    }
}

/** Lookup only. In particular, searching for a send or stop shortcut must never run it. */
internal fun keyboardHelpBindings(
    query: String,
    context: Context,
): List<ExternalShortcutBinding> {
    val clean = CommandPaletteSearchEngine.normalizeText(query)
    val bindings = ExternalKeyboardShortcutRegistry.bindings
    if (clean.isEmpty()) return bindings
    val exact = shortcutsByChord[compactKeyChord(clean)]
    if (exact != null) return listOf(exact)
    if (clean in shortcutHeadings(context)) return bindings
    val captions = shortcutCaptions(context)
    return bindings.filter { binding -> captions.getValue(binding).any { clean in it } }
}

/** A dialog must not resolve an old number to whoever occupies that slot at confirmation time. */
@StringRes
internal fun ExternalShortcutAction.shortcutIssue(
    selected: TaskOwner?,
    profiles: List<String>,
    availableOwner: (String) -> TaskOwner?,
    canOpenSearch: () -> Boolean,
): Int? =
    when (this) {
        is ExternalShortcutAction.SwitchBotIndex ->
            if (selected == null || profiles.getOrNull(index) != selected.profile || availableOwner(selected.profile) != selected) {
                R.string.parity_start_unavailable
            } else {
                null
            }
        ExternalShortcutAction.SearchInConversation -> if (canOpenSearch()) null else R.string.parity_tools_unavailable
        else -> null
    }

internal enum class ExternalShortcutGuard {
    Ignore,
    CloseDrawer,
    Dispatch,
}

internal fun authorizedBotPairs(
    verifiedRoutes: List<String>,
    summaries: Map<String, BotProfileSummary>,
): List<Pair<String, String>> =
    verifiedRoutes.map { profile ->
        val label = summaries[profile]?.label?.takeIf(String::isNotBlank) ?: profile
        profile to label
    }

internal fun resolveSelectedBot(
    action: ExternalShortcutAction,
    authorizedBots: List<Pair<String, String>>,
    taskAccess: TaskAccess,
): TaskOwner? =
    (action as? ExternalShortcutAction.SwitchBotIndex)?.let {
        authorizedBots.getOrNull(it.index)?.first?.let(taskAccess::owner)
    }

internal fun evaluateExternalShortcutGuard(
    action: ExternalShortcutAction,
    hasPendingReview: Boolean,
    hasComposition: Boolean,
    drawerOpen: Boolean,
    chatOwnsKeyboard: Boolean,
): ExternalShortcutGuard {
    if (action == ExternalShortcutAction.SendMessage) return ExternalShortcutGuard.Ignore
    if (hasPendingReview || hasComposition) return ExternalShortcutGuard.Ignore
    if (action == ExternalShortcutAction.DismissOrStop && drawerOpen) {
        return ExternalShortcutGuard.CloseDrawer
    }
    if (!chatOwnsKeyboard &&
        action != ExternalShortcutAction.DismissOrStop &&
        !(action == ExternalShortcutAction.ToggleSidebar && drawerOpen)
    ) {
        return ExternalShortcutGuard.Ignore
    }
    return ExternalShortcutGuard.Dispatch
}

internal fun handleChatExternalShortcut(
    action: ExternalShortcutAction,
    context: Context,
    shortcutLocale: HermesLocale,
    state: ChatState,
    session: SessionState,
    uiAuth: Int,
    minimal: Boolean,
    drawerOpen: Boolean,
    hasPendingReview: Boolean,
    chatOwnsKeyboard: Boolean,
    authorizedBots: List<Pair<String, String>>,
    profiles: BotProfileStore,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    navigation: MobileNavigation,
    transcriptTools: TranscriptToolController,
    onCloseDrawer: () -> Unit,
    onToggleSidebar: () -> Unit,
    onNewChat: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBotDraft: (String, Int) -> Unit,
    inStandardMode: ((Resources) -> String, NavigationOrigin?, () -> Boolean, () -> Unit) -> Unit,
): Boolean {
    when (
        evaluateExternalShortcutGuard(
            action = action,
            hasPendingReview = hasPendingReview,
            hasComposition = state.current.composerEditor.composition != null,
            drawerOpen = drawerOpen,
            chatOwnsKeyboard = chatOwnsKeyboard,
        )
    ) {
        ExternalShortcutGuard.Ignore -> return false
        ExternalShortcutGuard.CloseDrawer -> {
            onCloseDrawer()
            return true
        }
        ExternalShortcutGuard.Dispatch -> Unit
    }
    val source = navigation.captureOrigin(session)
    val selectedBot = resolveSelectedBot(action, authorizedBots, taskAccess)

    fun ready(): Boolean {
        val issue =
            action.shortcutIssue(
                selectedBot,
                profiles.directory?.profiles.orEmpty(),
                { profile -> if (profiles.canStartChat(profile)) taskAccess.owner(profile) else null },
            ) {
                transcriptTools.canOpen()
            }
        if (issue == null) return true
        state.hint = context.forHermesLocale(shortcutLocale).resources.getString(issue)
        return false
    }
    if (!ready()) return true

    fun performAction(): Boolean =
        handleParityExternalShortcut(
            action = action,
            parity = parity,
            authorizedBots = authorizedBots,
            onRequestStop = {
                if (chatOwnsKeyboard && session.live?.finished == false) {
                    parity.chooseStop(session, taskAccess.locate(session))
                }
            },
            onNewChat = onNewChat,
            onOpenSettings = onOpenSettings,
            onToggleSidebar = onToggleSidebar,
            onSelectBot = { target ->
                if (selectedBot != null &&
                    selectedBot.profile == target &&
                    taskAccess.retains(selectedBot)
                ) {
                    onOpenBotDraft(target, uiAuth)
                } else {
                    state.hint =
                        context
                            .forHermesLocale(shortcutLocale)
                            .resources
                            .getString(R.string.parity_start_unavailable)
                }
            },
            onTranscriptTool = transcriptTools::open,
            onAdjacent = { navigation.requestAdjacent(session, it) },
        )
    return if (minimal && action.requiresStandardMode) {
        inStandardMode(action::shortcutTitle, source, ::ready) { performAction() }
        true
    } else {
        performAction()
    }
}

@Composable
internal fun Modifier.chatExternalKeyboardShortcuts(
    target: ActiveChatSessionTarget,
    activity: MainActivity,
    homeNav: RootHomeNavigationOwner,
    profiles: BotProfileStore,
    transcriptTools: TranscriptToolController,
    authorizedBots: List<Pair<String, String>>,
    openSidebar: () -> Unit,
    hasPendingReview: () -> Boolean,
): Modifier {
    val shortcutLocale by rememberUpdatedState(LocalHermesLocale.current)
    val latestAuthorizedBots by rememberUpdatedState(authorizedBots)
    val latestOpenSidebar by rememberUpdatedState(openSidebar)
    val latestHasPendingReview by rememberUpdatedState(hasPendingReview)
    val latestProfiles by rememberUpdatedState(profiles)
    return hermesExternalKeyboardShortcuts(
        onAction = { action ->
            handleChatExternalShortcut(
                action = action,
                context = activity,
                shortcutLocale = shortcutLocale,
                state = homeNav.state,
                session = target.session,
                uiAuth = target.capturedAuth,
                minimal = target.minimal,
                drawerOpen = homeNav.drawer.isOpen,
                hasPendingReview = latestHasPendingReview(),
                chatOwnsKeyboard =
                    homeNav.chatOwnsKeyboard(
                        target.capturedAuth,
                        target.session,
                        latestHasPendingReview,
                    ),
                authorizedBots = latestAuthorizedBots,
                profiles = latestProfiles,
                parity = homeNav.parity,
                taskAccess = homeNav.taskAccess,
                navigation = homeNav.navigation,
                transcriptTools = transcriptTools,
                onCloseDrawer = {
                    if (target.isAuthCurrent()) {
                        homeNav.scope.launch { homeNav.drawer.close() }
                    }
                },
                onToggleSidebar = { homeNav.toggleSidebar(latestOpenSidebar) },
                onNewChat = homeNav.sessionNavigation::newChat,
                onOpenSettings = { homeNav.navigateTab(HomeTab.Management) },
                onOpenBotDraft = { botProfile, auth ->
                    if (target.isAuthCurrent() && auth == target.capturedAuth) {
                        homeNav.sessionNavigation.openBotDraft(botProfile, auth)
                    }
                },
                inStandardMode = homeNav::inStandardMode,
            )
        },
    )
}
