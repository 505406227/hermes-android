package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesTopBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class TopBarMode { Normal, Search, Rename }

/** Each editor retains the permission that opened it, including across ordinary recomposition. */
private class TitleEdit(
    val retained: () -> Boolean,
)

internal fun shouldShowTopBarSplitButton(
    hasToggleCallback: Boolean,
    splitAllowed: Boolean?,
    barWidthDp: Float,
): Boolean = hasToggleCallback && splitAllowed != false && barWidthDp >= SPLIT_COMPACT_BREAKPOINT_DP

/** Size against the actual pane. The host has already consumed the status bar and cutout insets. */
@Composable
internal fun TopBar(
    title: String,
    instance: String,
    onOpenSidebar: () -> Unit,
    onSearch: () -> Unit,
    onBackToMessages: (() -> Unit)?,
    minimal: Boolean,
    splitOpen: Boolean,
    onToggleSplit: (() -> Unit)?,
    compactHeight: Boolean,
    botLabel: String?,
    execution: SessionDisplayStatus?,
    botIdentity: (@Composable () -> Unit)?,
    otherSessionsAttention: Boolean = false,
    searchController: CommandPaletteController? = null,
    onSearchSubmit: (() -> Unit)? = null,
    onRenameTitle: (suspend (String) -> Result<Unit>)? = null,
    renameSessionKey: Any? = null,
    renameTitle: String? = null,
    renamePause: ControlIssue? = null,
    retainRename: () -> () -> Boolean = { { true } },
    overflow: @Composable (showSplitInMenu: Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val searchExpanded = searchController?.visible == true
    val canRename = onRenameTitle != null
    val keepEditor = canRename || renamePause != null
    val stableRenameKey = renameSessionKey ?: keepEditor
    var editor by remember(stableRenameKey, keepEditor) { mutableStateOf<TitleEdit?>(null) }
    var renameSaving by remember(stableRenameKey, keepEditor) { mutableStateOf(false) }
    val shown = editor
    val latestEditor by rememberUpdatedState(shown)

    val mode =
        when {
            shown != null && keepEditor -> TopBarMode.Rename
            searchExpanded -> TopBarMode.Search
            else -> TopBarMode.Normal
        }

    // An external search must not dispose the editor, including on the same frame as a failed save.
    LaunchedEffect(searchController, searchExpanded, mode) {
        if (mode == TopBarMode.Rename && searchExpanded) searchController?.close()
    }

    // Consume Back while saving so it cannot fall through to the conversation host.
    BackHandler(enabled = mode != TopBarMode.Normal) {
        when (mode) {
            TopBarMode.Search -> searchController?.close()
            TopBarMode.Rename -> if (!renameSaving && editor === shown) editor = null
            TopBarMode.Normal -> Unit
        }
    }

    BoxWithConstraints(
        Modifier
            .zIndex(1f)
            .fillMaxWidth()
            .background(scheme.surface)
            .testTag("chat-header"),
    ) {
        val large = LocalDensity.current.fontScale > 1.45f
        val showSplit = shouldShowTopBarSplitButton(onToggleSplit != null, true, maxWidth.value)
        val showSidebar = onBackToMessages == null || maxWidth >= 430.dp
        val canShowAvatar = !compactHeight && maxWidth >= if (large) 500.dp else 370.dp
        val separateIdentity = !compactHeight && maxWidth < if (large) 480.dp else 354.dp

        AnimatedContent(
            targetState = mode,
            transitionSpec = {
                if (reducedMotion) {
                    fadeIn(snap()) togetherWith fadeOut(snap())
                } else {
                    fadeIn(tween(180)) togetherWith fadeOut(tween(140))
                }
            },
            label = "topBarSearchMorph",
        ) { activeMode ->
            when (activeMode) {
                TopBarMode.Search ->
                    if (searchController != null) {
                        val focusRequester = remember { FocusRequester() }
                        TopBarInlineSearchBar(
                            query = searchController.query,
                            onQueryChange = searchController::onQueryChange,
                            onClose = searchController::close,
                            onSubmitFirst = searchController.retainFirstSubmission(onSearchSubmit),
                            compactHeight = compactHeight,
                            resultCount = searchController.visibleResultCount,
                            focusRequester = focusRequester,
                            autoFocus = true,
                            modifier = Modifier.testTag("topbar-inline-search"),
                        )
                    }
                TopBarMode.Rename ->
                    if (shown != null && keepEditor) {
                        androidx.compose.runtime.key(shown) {
                            TopBarInlineRenameBar(
                                currentTitle = renameTitle ?: title,
                                paused = renamePause,
                                compactHeight = compactHeight,
                                active = { editor === shown && latestEditor === shown },
                                onConfirm = { newTitle ->
                                    if (onRenameTitle != null && shown.retained()) {
                                        onRenameTitle(newTitle)
                                    } else {
                                        Result.failure(ChatTitleProblem(AppStringKey.TOP_ACCESS))
                                    }
                                },
                                onSavingChange = { if (editor === shown) renameSaving = it },
                                onFinished = {
                                    if (editor === shown) {
                                        renameSaving = false
                                        editor = null
                                    }
                                },
                            )
                        }
                    }
                TopBarMode.Normal -> {
                    Column {
                        HermesTopBar(
                            title = title,
                            compactHeight = compactHeight,
                            navigation = {
                                val attentionSuffix =
                                    if (otherSessionsAttention) hermesString(AppStringKey.TOP_ATTENTION) else ""
                                if (onBackToMessages != null) {
                                    Box {
                                        HermesIconButton(
                                            AppIconName.Back,
                                            hermesString(AppStringKey.TOP_BACK) + if (!showSidebar) attentionSuffix else "",
                                            onBackToMessages,
                                        )
                                        if (!showSidebar && otherSessionsAttention) {
                                            Box(
                                                Modifier
                                                    .align(Alignment.TopEnd)
                                                    .padding(top = 9.dp, end = 9.dp)
                                                    .size(7.dp)
                                                    .background(scheme.error, CircleShape),
                                            )
                                        }
                                    }
                                }
                                if (showSidebar) {
                                    Box {
                                        HermesIconButton(
                                            AppIconName.Menu,
                                            hermesString(if (minimal) AppStringKey.TOP_HISTORY else AppStringKey.MENU_RECENTS) +
                                                attentionSuffix,
                                            onOpenSidebar,
                                        )
                                        if (otherSessionsAttention) {
                                            Box(
                                                Modifier
                                                    .align(Alignment.TopEnd)
                                                    .padding(top = 9.dp, end = 9.dp)
                                                    .size(7.dp)
                                                    .background(scheme.error, CircleShape),
                                            )
                                        }
                                    }
                                }
                                if (canShowAvatar) botIdentity?.invoke()
                            },
                            titleContent = {
                                val renameLabel = hermesString(AppStringKey.TOP_RENAME)
                                val titleModifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .then(
                                            if (onRenameTitle != null) {
                                                Modifier
                                                    .clip(RoundedCornerShape(12.dp))
                                                    .clickable(role = Role.Button, onClickLabel = renameLabel) {
                                                        if (editor == null) editor = TitleEdit(retainRename())
                                                    }
                                            } else {
                                                Modifier
                                            },
                                        )
                                TranscriptDisplayTitle(
                                    title = title,
                                    instance = instance,
                                    botLabel = botLabel,
                                    showIdentity = !separateIdentity,
                                    execution = execution,
                                    compactHeight = compactHeight,
                                    modifier = titleModifier,
                                )
                            },
                            trailingExtra = {
                                if (showSplit && onToggleSplit != null) {
                                    HermesIconButton(
                                        icon = AppIconName.SplitV,
                                        contentDescription =
                                            hermesString(if (splitOpen) AppStringKey.MENU_CLOSE_SPLIT else AppStringKey.TOP_OPEN_SPLIT),
                                        selected = splitOpen,
                                        onClick = onToggleSplit,
                                    )
                                }
                                HermesIconButton(
                                    AppIconName.Search,
                                    hermesString(AppStringKey.TOP_SEARCH),
                                    onSearch,
                                    modifier = Modifier.testTag("chat-search"),
                                )
                                overflow(!showSplit)
                            },
                        )
                        if (separateIdentity) {
                            ConversationRecipient(instance, botLabel, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TopBarInlineRenameBar(
    currentTitle: String,
    compactHeight: Boolean,
    active: () -> Boolean,
    paused: ControlIssue?,
    onConfirm: suspend (String) -> Result<Unit>,
    onSavingChange: (Boolean) -> Unit = {},
    onFinished: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val sizes = HermesDesign.dimens.sizes
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    val initialTitle = remember { currentTitle }
    val latestTitle by rememberUpdatedState(currentTitle)
    val latestPause by rememberUpdatedState(paused)
    val pillShape = RoundedCornerShape(22.dp)
    var draft by remember {
        mutableStateOf(TextFieldValue(text = currentTitle, selection = TextRange(currentTitle.length)))
    }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<Throwable?>(null) }
    val errorMessage =
        failure?.let { error ->
            if (error is ChatTitleProblem) {
                hermesString(error.key)
            } else {
                error.message?.takeIf(String::isNotBlank) ?: hermesString(AppStringKey.TOP_FAILED)
            }
        }

    LaunchedEffect(focusRequester) {
        focusRequester.requestFocus()
        keyboard?.show()
    }

    fun cancel() {
        if (saving || !active()) return
        keyboard?.hide()
        onFinished()
    }

    fun submit() {
        if (saving || !active() || latestPause != null) return
        val trimmed = draft.text.trim()
        if (trimmed.isEmpty() || trimmed == currentTitle.trim()) {
            keyboard?.hide()
            onFinished()
            return
        }
        saving = true
        onSavingChange(true)
        failure = null
        scope.launch {
            val result =
                try {
                    // Never substitute another editor or a newly refreshed callback for this tap.
                    if (!active() || latestPause != null || latestTitle != currentTitle) return@launch
                    onConfirm(trimmed)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Result.failure(error)
                } finally {
                    saving = false
                    onSavingChange(false)
                }
            if (!active()) return@launch
            result
                .onSuccess {
                    keyboard?.hide()
                    onFinished()
                }.onFailure { err ->
                    failure = err
                }
        }
    }

    val trimmedDraft = draft.text.trim()
    val canConfirm = !saving && paused == null && trimmedDraft.isNotEmpty()

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(scheme.surface)
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = if (compactHeight) sizes.minTouchTarget else 46.dp)
                    .clip(pillShape)
                    .background(scheme.surfaceContainerHigh, pillShape)
                    .then(
                        if (errorMessage != null) {
                            Modifier.border(1.dp, scheme.error, pillShape)
                        } else {
                            Modifier
                        },
                    ).padding(start = 14.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (draft.text.isEmpty()) {
                    Text(
                        text = hermesString(AppStringKey.TOP_PROMPT),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = {
                        if (!saving) {
                            draft = it
                            if (failure != null) failure = null
                        }
                    },
                    enabled = !saving,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = scheme.onSurface),
                    cursorBrush = SolidColor(if (errorMessage != null) scheme.error else scheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .testTag("topbar-inline-rename"),
                )
            }
            IconButton(
                onClick = ::submit,
                enabled = canConfirm,
                modifier = Modifier.size(48.dp).testTag("topbar-rename-confirm"),
            ) {
                AppIcon(
                    name = AppIconName.Check,
                    size = 18.dp,
                    tint = if (canConfirm) scheme.primary else scheme.onSurfaceVariant.copy(alpha = 0.4f),
                    contentDescription = hermesString(AppStringKey.TOP_CONFIRM),
                )
            }
            IconButton(
                onClick = ::cancel,
                enabled = !saving,
                modifier = Modifier.size(48.dp).testTag("topbar-rename-cancel"),
            ) {
                AppIcon(
                    name = AppIconName.Close,
                    size = 18.dp,
                    tint = if (!saving) scheme.onSurfaceVariant else scheme.onSurfaceVariant.copy(alpha = 0.4f),
                    contentDescription = hermesString(AppStringKey.TOP_CANCEL),
                )
            }
        }
        if (currentTitle != initialTitle && active()) {
            Text(
                text = hermesString(AppStringKey.TOP_OVERWRITE, LocalHermesLocale.current.isolateTitle(currentTitle)),
                color = scheme.onSurface,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier =
                    Modifier
                        .padding(start = 14.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .testTag("topbar-rename-conflict"),
            )
        }
        (paused.renamePauseKey()?.let { hermesString(it) } ?: errorMessage)?.let { msg ->
            Text(
                text = msg,
                color = scheme.error,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 14.dp).testTag("topbar-rename-error"),
            )
        }
    }
}
