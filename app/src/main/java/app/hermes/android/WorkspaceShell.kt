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
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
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

internal fun supportsPersistentRecents(viewportWidth: Int, minimal: Boolean, covered: Boolean): Boolean =
    !minimal && !covered && resolveWindowWidthTier(viewportWidth.toFloat()) == WindowWidthTier.EXPANDED

internal fun canSplitDirectory(widthDp: Float, fontScale: Float): Boolean =
    widthDp >= 500f && (fontScale <= 1.6f || widthDp >= 740f)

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

/** Choose by the current window, including multi-window. Detail views own their IME. */
internal enum class WorkspaceChrome { Hidden, Bar, Rail }

internal fun workspaceChrome(
    widthDp: Float,
    heightDp: Float,
    imeVisible: Boolean,
    root: Boolean,
    conversation: Boolean,
    covered: Boolean,
): WorkspaceChrome =
    when {
        covered || !root && !conversation -> WorkspaceChrome.Hidden
        resolveWindowWidthTier(widthDp) != WindowWidthTier.COMPACT -> WorkspaceChrome.Rail
        !root || imeVisible -> WorkspaceChrome.Hidden
        heightDp < 320f -> WorkspaceChrome.Rail
        else -> WorkspaceChrome.Bar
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
    content: @Composable BoxScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shortcuts =
        Modifier.hermesExternalKeyboardShortcuts { action ->
            if (covered || navigation.overlay != null || !allowShortcuts()) {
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
    AccountSurface(profiles, Modifier.fillMaxSize(), library, mobileActions, guidance) {
        BoxWithConstraints(Modifier.fillMaxSize().background(scheme.surface).then(shortcuts)) {
            val chrome =
                workspaceChrome(
                    maxWidth.value,
                    maxHeight.value,
                    WindowInsets.ime.getBottom(LocalDensity.current) > 0,
                    navigation.atRoot,
                    navigation.workspace == null && navigation.page == HomePage.Chat,
                    covered,
                )
            Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                if (chrome == WorkspaceChrome.Rail) WorkspaceNavigationRail(navigation.tab, onSelect, reads, onSearch)
                Column(Modifier.weight(1f)) {
                    val bottom =
                        if (chrome == WorkspaceChrome.Bar) {
                            Modifier.consumeWindowInsets(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                        } else {
                            Modifier
                        }
                    Box(Modifier.weight(1f).fillMaxSize().then(bottom), content = content)
                    if (chrome == WorkspaceChrome.Bar) {
                        Box(Modifier.navigationBarsPadding()) {
                            HomeNavigationBar(navigation.tab, onSelect, reads, motion)
                        }
                    }
                }
            }
        }
    }
}
