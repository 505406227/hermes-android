package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal val LocalRecentPane = staticCompositionLocalOf { false }

internal val LocalWorkspaceChrome = staticCompositionLocalOf { WorkspaceChrome.Hidden }

internal fun supportsPersistentRecents(
    viewportWidth: Int,
    minimal: Boolean,
    covered: Boolean,
): Boolean = !minimal && !covered && resolveWindowWidthTier(viewportWidth.toFloat()) == WindowWidthTier.EXPANDED

internal fun canSplitDirectory(
    widthDp: Float,
    fontScale: Float,
): Boolean = widthDp >= 500f && (fontScale <= 1.6f || widthDp >= 740f)

internal data class DirectoryViewportPolicy(
    val splitColumns: Boolean,
    val inlineHeader: Boolean,
    val compactChrome: Boolean,
)

/** Resolve narrow/wide, short-height and scaled-font workspace layout from the live window bounds. */
internal fun resolveDirectoryViewportPolicy(
    widthDp: Float,
    heightDp: Float,
    fontScale: Float,
): DirectoryViewportPolicy {
    val split = canSplitDirectory(widthDp, fontScale)
    val short = heightDp < 360f
    return DirectoryViewportPolicy(
        splitColumns = split,
        inlineHeader = short || fontScale > 1.5f,
        compactChrome = short || fontScale > 1.4f || widthDp < 340f,
    )
}

@Composable
internal fun ConversationPanes(
    recentList: (@Composable () -> Unit)?,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val showRecents = recentList != null && maxWidth >= 704.dp && maxHeight >= 300.dp
        val listWidth = (maxWidth * 0.36f).coerceIn(284.dp, 364.dp)
        Row(Modifier.fillMaxSize()) {
            if (showRecents) {
                Box(
                    Modifier
                        .width(listWidth)
                        .fillMaxHeight()
                        .systemBarsPadding()
                        .testTag("persistent-recents")
                        .semantics { paneTitle = "最近对话" }
                        .focusGroup(),
                ) {
                    CompositionLocalProvider(LocalRecentPane provides true) { recentList() }
                }
                VerticalDivider()
            }
            Box(Modifier.weight(1f).fillMaxHeight().focusGroup()) { content() }
        }
    }
}

/** Choose by the current window, including multi-window. Compact (<600dp) is Chat-First (D-02) with zero bottom bar. */
internal enum class WorkspaceChrome { Hidden, Rail }

internal fun workspaceChrome(
    widthDp: Float,
    heightDp: Float,
    imeVisible: Boolean,
    root: Boolean,
    conversation: Boolean,
    covered: Boolean,
    signedIn: Boolean = true,
): WorkspaceChrome =
    when {
        covered || !signedIn || !root && !conversation -> WorkspaceChrome.Hidden
        resolveWindowWidthTier(widthDp) != WindowWidthTier.COMPACT -> WorkspaceChrome.Rail
        else -> WorkspaceChrome.Hidden
    }

/**
 * One content call site across widths. Changing the chrome must not recreate the
 * conversation, detach a text editor or replace a scrolling list with a second copy.
 */
@Composable
internal fun WorkspaceShell(
    profiles: BotProfileStore,
    library: AccountLibrary?,
    mobileActions: MobileActionChat?,
    guidance: GuidanceHost,
    navigation: MobileNavigation,
    reads: ConversationReads,
    motion: SlidingMotion,
    covered: Boolean,
    onSelect: (HomeTab) -> Unit,
    onSearch: () -> Unit,
    onDirectory: () -> Unit,
    allowShortcuts: () -> Boolean = { true },
    signedIn: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shortcuts =
        Modifier.hermesExternalKeyboardShortcuts { action ->
            if (!signedIn || covered || navigation.overlay != null || !allowShortcuts()) {
                false
            } else {
                when (action) {
                    ExternalShortcutAction.OpenCommandPalette -> {
                        onSearch()
                        true
                    }
                    ExternalShortcutAction.ToggleShortcutCheatsheet -> {
                        onDirectory()
                        true
                    }
                    else -> false
                }
            }
        }
    // The account owns the navigation controls and detail alike. One observer sees
    // input on both, so touching another column cancels the previous gesture hint.
    AccountSurface(
        profiles = profiles,
        modifier = Modifier.fillMaxSize(),
        library = library.takeIf { signedIn },
        mobileActions = mobileActions.takeIf { signedIn },
        guidance = guidance.takeIf { signedIn },
    ) {
        BoxWithConstraints(Modifier.fillMaxSize().background(scheme.surface).then(shortcuts)) {
            val chrome =
                workspaceChrome(
                    maxWidth.value,
                    maxHeight.value,
                    WindowInsets.ime.getBottom(LocalDensity.current) > 0,
                    navigation.atRoot,
                    navigation.workspace == null && navigation.page == HomePage.Chat,
                    covered,
                    signedIn = signedIn,
                )
            Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                if (chrome == WorkspaceChrome.Rail) {
                    Box(Modifier.fillMaxHeight().focusGroup()) {
                        WorkspaceNavigationRail(navigation.tab, onSelect, reads, onSearch)
                    }
                    VerticalDivider(color = scheme.outlineVariant.copy(alpha = 0.55f))
                }
                Column(Modifier.weight(1f).focusGroup()) {
                    CompositionLocalProvider(LocalWorkspaceChrome provides chrome) {
                        Box(Modifier.weight(1f).fillMaxSize()) {
                            if (signedIn) content()
                        }
                    }
                }
            }
        }
    }
}
