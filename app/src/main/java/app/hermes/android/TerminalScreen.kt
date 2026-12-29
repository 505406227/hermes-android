package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesEmptyStateArt
import app.hermes.android.designsystem.LocalHermesSemanticColors
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

internal data class TerminalTabDraftState(
    val inputText: String = "",
    val sentConsoleDraft: String? = null,
    val historyCursor: Int = -1,
    val selectionStartLine: Int? = null,
    val selectionEndLine: Int? = null,
)

internal fun encodeTerminalTabDrafts(drafts: Map<String, TerminalTabDraftState>): String {
    val array = JSONArray()
    drafts.forEach { (tabId, draft) ->
        array.put(
            JSONObject()
                .put("tabId", tabId)
                .put("inputText", draft.inputText)
                .put("sentConsoleDraft", draft.sentConsoleDraft ?: JSONObject.NULL)
                .put("historyCursor", draft.historyCursor)
                .put("selectionStartLine", draft.selectionStartLine ?: JSONObject.NULL)
                .put("selectionEndLine", draft.selectionEndLine ?: JSONObject.NULL),
        )
    }
    return array.toString()
}

internal fun decodeTerminalTabDrafts(raw: String): Map<String, TerminalTabDraftState> =
    runCatching {
        val array = StrictJsonReader(raw).read() as? JSONArray ?: return emptyMap()
        buildMap {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val tabId = (obj.opt("tabId") as? String)?.takeIf(String::isNotEmpty) ?: continue
                val sent = obj.opt("sentConsoleDraft") as? String
                val selStart = (obj.opt("selectionStartLine") as? Number)?.toInt()
                val selEnd = (obj.opt("selectionEndLine") as? Number)?.toInt()
                put(
                    tabId,
                    TerminalTabDraftState(
                        inputText = (obj.opt("inputText") as? String).orEmpty(),
                        sentConsoleDraft = sent,
                        historyCursor = (obj.opt("historyCursor") as? Number)?.toInt() ?: -1,
                        selectionStartLine = selStart,
                        selectionEndLine = selEnd,
                    ),
                )
            }
        }
    }.getOrDefault(emptyMap())

private val terminalTabDraftsSaver =
    listSaver<SnapshotStateMap<String, TerminalTabDraftState>, String>(
        save = { listOf(encodeTerminalTabDrafts(it)) },
        restore = { saved ->
            mutableStateMapOf<String, TerminalTabDraftState>().apply {
                saved.firstOrNull()?.let { putAll(decodeTerminalTabDrafts(it)) }
            }
        },
    )

internal fun stepTerminalHistory(
    history: List<String>,
    cursor: Int,
    currentInput: String,
    directionUp: Boolean,
): Pair<Int, String>? {
    if (history.isEmpty()) return null
    return if (directionUp) {
        if (currentInput.isNotEmpty() && cursor < 0) return null
        val nextIdx = if (cursor < 0) history.lastIndex else (cursor - 1).coerceAtLeast(0)
        nextIdx to history[nextIdx]
    } else {
        if (cursor < 0) return null
        if (cursor < history.lastIndex) {
            val nextIdx = cursor + 1
            nextIdx to history[nextIdx]
        } else {
            -1 to ""
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TerminalScreen(
    tabs: List<TerminalTabSnapshot>,
    activeTabId: String?,
    isSplitPane: Boolean = false,
    onSelectTab: (String) -> Unit = {},
    onNewTab: (TerminalChannelMode) -> Unit = {},
    onCloseTab: (String) -> Unit = {},
    onTerminateRemoteTerminal: (String) -> Unit = {},
    onReconnectTab: (String) -> Unit = {},
    onSendInput: (tabId: String, payload: String, recordCommand: Boolean) -> Boolean = { _, _, _ -> false },
    onConfirmConsole: (tabId: String) -> Unit = {},
    onConfirmConsoleVerified: ((tabId: String, expectedConfirmId: String?, expectedCommand: String?) -> Unit)? = null,
    onCancelConsole: (tabId: String) -> Unit = {},
    onClearBuffer: (tabId: String) -> Unit = {},
    onCopyText: (String) -> Unit = {},
    onSendSelectionToAgent: (formattedDraft: String) -> Unit = {},
    onBack: () -> Unit = {},
) {
    SelfAppControlGuard.ProtectScreen()
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    BackHandler(enabled = !isSplitPane, onBack = onBack)

    val activeTab = tabs.firstOrNull { it.tabId == activeTabId } ?: tabs.firstOrNull()
    var themePreset by rememberSaveable { mutableStateOf(TerminalThemePreset.DARK) }
    var fontSizeSp by rememberSaveable { mutableFloatStateOf(12.5f) }
    var ctrlSticky by rememberSaveable { mutableStateOf(false) }
    val tabDrafts = rememberSaveable(saver = terminalTabDraftsSaver) { mutableStateMapOf() }
    val seenTabIds = remember { mutableSetOf<String>() }
    val tabIds = tabs.map { it.tabId }
    LaunchedEffect(tabIds) {
        seenTabIds.addAll(tabIds)
        val liveIds = tabIds.toSet()
        tabDrafts.keys.removeAll { it in seenTabIds && it !in liveIds }
    }
    val currentDraft = activeTab?.tabId?.let { tabDrafts[it] } ?: TerminalTabDraftState()
    val inputText = currentDraft.inputText
    val sentConsoleDraft = currentDraft.sentConsoleDraft
    val historyCursor = currentDraft.historyCursor
    val selectionStartLine = currentDraft.selectionStartLine
    val selectionEndLine = currentDraft.selectionEndLine

    fun updateActiveDraft(transform: (TerminalTabDraftState) -> TerminalTabDraftState) {
        val tabId = activeTab?.tabId ?: return
        tabDrafts[tabId] = transform(tabDrafts[tabId] ?: TerminalTabDraftState())
    }

    var showNewTabDialog by rememberSaveable { mutableStateOf(false) }
    var showAppearanceDialog by rememberSaveable { mutableStateOf(false) }
    var pendingCloseHostTab by remember { mutableStateOf<TerminalTabSnapshot?>(null) }

    val termBg =
        when (themePreset) {
            TerminalThemePreset.DARK -> Color(0xFF14161A)
            TerminalThemePreset.LIGHT -> Color(0xFFFAF8F5)
            TerminalThemePreset.HIGH_CONTRAST -> Color(0xFF000000)
            TerminalThemePreset.FOLLOW_APP ->
                if (scheme.surface.luminance() <
                    0.5f
                ) {
                    scheme.surfaceContainerHigh
                } else {
                    scheme.surfaceContainerLowest
                }
        }
    val termFg =
        when (themePreset) {
            TerminalThemePreset.DARK -> Color(0xFFE6EDF3)
            TerminalThemePreset.LIGHT -> Color(0xFF1F2328)
            TerminalThemePreset.HIGH_CONTRAST -> Color(0xFFFFFFFF)
            TerminalThemePreset.FOLLOW_APP -> scheme.onSurface
        }

    val listState = rememberLazyListState()
    LaunchedEffect(activeTab?.tabId, activeTab?.lines?.size) {
        val count = activeTab?.lines?.size ?: 0
        if (count > 0 && selectionStartLine == null) {
            listState.scrollToItem(count - 1)
        }
    }
    LaunchedEffect(activeTab?.tabId, activeTab?.pendingDraft, activeTab?.pendingDraftInFlight) {
        val tab = activeTab ?: return@LaunchedEffect
        val draft = tabDrafts[tab.tabId] ?: return@LaunchedEffect
        val tracked = draft.sentConsoleDraft ?: return@LaunchedEffect
        if (tab.mode == TerminalChannelMode.CONSOLE_EXEC &&
            tab.pendingDraft == null &&
            !tab.pendingDraftInFlight &&
            draft.inputText.trim() == tracked
        ) {
            tabDrafts[tab.tabId] =
                draft.copy(
                    inputText = "",
                    historyCursor = -1,
                    sentConsoleDraft = null,
                )
            ctrlSticky = false
        }
    }

    val rootModifier =
        if (isSplitPane) {
            Modifier.fillMaxSize().background(scheme.surface).imePadding()
        } else {
            Modifier
                .fillMaxSize()
                .background(scheme.surface)
                .statusBarsPadding()
                .navigationBarsPadding()
                .displayCutoutPadding()
                .imePadding()
        }

    Column(modifier = rootModifier) {
        if (!isSplitPane) {
            HermesPageTopBar(
                title = "内置终端",
                onBack = onBack,
                action = {
                    Row {
                        HermesIconButton(
                            icon = AppIconName.Settings,
                            contentDescription = "终端字号与主题",
                            compact = true,
                            onClick = { showAppearanceDialog = true },
                        )
                        HermesIconButton(
                            icon = AppIconName.Add,
                            contentDescription = "新建终端标签",
                            compact = true,
                            onClick = { showNewTabDialog = true },
                        )
                    }
                },
            )
        }

        // Multi-session tab bar
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { tab ->
                val isSelected = tab.tabId == activeTab?.tabId
                val dotColor =
                    when (tab.connectionState) {
                        TerminalConnectionState.CONNECTED -> semantic.success
                        TerminalConnectionState.CONNECTING,
                        TerminalConnectionState.RECONNECTING,
                        -> semantic.warning
                        TerminalConnectionState.DENIED,
                        TerminalConnectionState.EXPIRED,
                        TerminalConnectionState.DISCONNECTED,
                        -> semantic.danger
                        else -> scheme.onSurfaceVariant
                    }
                Row(
                    modifier =
                        Modifier
                            .clip(CircleShape)
                            .background(if (isSelected) scheme.primaryContainer else scheme.surfaceContainerLow, CircleShape)
                            .clickable { onSelectTab(tab.tabId) }
                            .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor, CircleShape))
                    Text(
                        text = tab.title + (tab.profile?.takeIf(String::isNotBlank)?.let { " @$it" } ?: ""),
                        color = if (isSelected) scheme.onPrimaryContainer else scheme.onSurface,
                        fontSize = 12.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(
                        modifier =
                            Modifier
                                .clip(CircleShape)
                                .clickable {
                                    if (tab.mode == TerminalChannelMode.HOST_TERMINAL && !tab.terminalId.isNullOrBlank()) {
                                        pendingCloseHostTab = tab
                                    } else {
                                        tabDrafts.remove(tab.tabId)
                                        onCloseTab(tab.tabId)
                                    }
                                }.padding(4.dp),
                    ) {
                        AppIcon(
                            name = AppIconName.Close,
                            size = 14.dp,
                            tint = if (isSelected) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
                        )
                    }
                }
            }
            HermesFilterChip(
                label = "+ 新建",
                selected = false,
                onClick = { showNewTabDialog = true },
            )
        }

        if (activeTab == null) {
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            ) {
                HermesEmptyStateArt(size = 96.dp)
                Text("还没有打开的终端会话", color = scheme.onSurfaceVariant)
                HermesButton(
                    text = "新建终端",
                    leadingIcon = AppIconName.Terminal,
                    onClick = { showNewTabDialog = true },
                )
            }
        } else {
            // Remote CWD & connection status strip
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .background(scheme.surfaceContainerLow)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text =
                            "${activeTab.serverLabel} · ${activeTab.mode.label}" +
                                (activeTab.profile?.takeIf(String::isNotBlank)?.let { " · @$it" } ?: "") +
                                if (activeTab.shell.isNotBlank()) " (${activeTab.shell})" else "",
                        color = scheme.onSurface,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = activeTab.cwd.ifBlank { "~" },
                        color = scheme.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = activeTab.connectionState.label,
                        color =
                            when (activeTab.connectionState) {
                                TerminalConnectionState.CONNECTED -> semantic.success
                                TerminalConnectionState.RECONNECTING,
                                TerminalConnectionState.CONNECTING,
                                -> semantic.warning
                                else -> semantic.danger
                            },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (activeTab.connectionState != TerminalConnectionState.CONNECTED &&
                        activeTab.connectionState != TerminalConnectionState.CONNECTING
                    ) {
                        val reconnectLabel =
                            if (!activeTab.profile.isNullOrBlank()) "重连 @${activeTab.profile}" else "重连"
                        HermesButton(
                            text = reconnectLabel,
                            style = HermesButtonStyle.Tonal,
                            onClick = { onReconnectTab(activeTab.tabId) },
                        )
                    }
                }
            }

            if (!activeTab.lastError.isNullOrBlank()) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(semantic.dangerContainer)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(activeTab.lastError, color = semantic.onDangerContainer, fontSize = 11.5.sp)
                }
            }

            if (!activeTab.pendingConfirmCommand.isNullOrBlank()) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(semantic.warningContainer)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "确认执行: ${activeTab.pendingConfirmCommand}",
                            color = semantic.onWarningContainer,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (!activeTab.pendingConfirmMessage.isNullOrBlank()) {
                            Text(
                                text = activeTab.pendingConfirmMessage,
                                color = semantic.onWarningContainer,
                                fontSize = 11.5.sp,
                            )
                        }
                    }
                    HermesButton(
                        text = "允许",
                        style = HermesButtonStyle.Primary,
                        enabled =
                            activeTab.connectionState == TerminalConnectionState.CONNECTED &&
                                !activeTab.consoleConfirmSent &&
                                !activeTab.consoleCancelInFlight,
                        onClick = {
                            val confirmId = activeTab.pendingConfirmId
                            val confirmCommand = activeTab.pendingConfirmCommand
                            onConfirmConsoleVerified?.invoke(activeTab.tabId, confirmId, confirmCommand)
                                ?: onConfirmConsole(activeTab.tabId)
                        },
                    )
                    HermesButton(
                        text = "取消",
                        style = HermesButtonStyle.Text,
                        onClick = { onCancelConsole(activeTab.tabId) },
                    )
                }
            }

            // Selection action toolbar ("Send selection to Agent" + Copy)
            if (selectionStartLine != null) {
                val from = minOf(selectionStartLine!!, selectionEndLine ?: selectionStartLine!!)
                val to = maxOf(selectionStartLine!!, selectionEndLine ?: selectionStartLine!!)
                val selectedText =
                    activeTab.lines
                        .filter { it.lineIndex in from..to }
                        .joinToString("\n") { it.plainText }
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(scheme.primaryContainer)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "已选 ${to - from + 1} 行",
                        color = scheme.onPrimaryContainer,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = "复制",
                        style = HermesButtonStyle.Tonal,
                        onClick = {
                            onCopyText(selectedText)
                            updateActiveDraft { it.copy(selectionStartLine = null, selectionEndLine = null) }
                        },
                    )
                    HermesButton(
                        text = "发给 Agent",
                        style = HermesButtonStyle.Primary,
                        leadingIcon = AppIconName.Sparkle,
                        onClick = {
                            val draft =
                                formatTerminalSelectionForAgent(
                                    selectedText = selectedText,
                                    cwd = activeTab.cwd,
                                    serverLabel = activeTab.serverLabel,
                                    mode = activeTab.mode,
                                    lastCommand = activeTab.lastCommand,
                                )
                            onSendSelectionToAgent(draft)
                            updateActiveDraft { it.copy(selectionStartLine = null, selectionEndLine = null) }
                        },
                    )
                    HermesIconButton(
                        icon = AppIconName.Close,
                        contentDescription = "取消选择",
                        compact = true,
                        onClick = {
                            updateActiveDraft { it.copy(selectionStartLine = null, selectionEndLine = null) }
                        },
                    )
                }
            }

            // ANSI rendered scrollback viewport
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(termBg),
            ) {
                SelectionContainer {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        items(items = activeTab.lines, key = { it.lineIndex }) { line ->
                            val isLineSelected =
                                selectionStartLine != null &&
                                    line.lineIndex in
                                    minOf(
                                        selectionStartLine!!,
                                        selectionEndLine ?: selectionStartLine!!,
                                    )..maxOf(selectionStartLine!!, selectionEndLine ?: selectionStartLine!!)
                            val styled =
                                remember(line, termFg, termBg) {
                                    buildTerminalAnnotatedString(line, defaultFg = termFg, defaultBg = termBg)
                                }
                            Text(
                                text = styled,
                                fontFamily = FontFamily.Monospace,
                                fontSize = fontSizeSp.sp,
                                lineHeight = (fontSizeSp * 1.38f).sp,
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .background(if (isLineSelected) scheme.primary.copy(alpha = 0.28f) else Color.Transparent)
                                        .clickable {
                                            if (selectionStartLine == null) {
                                                updateActiveDraft {
                                                    it.copy(selectionStartLine = line.lineIndex, selectionEndLine = line.lineIndex)
                                                }
                                            } else {
                                                updateActiveDraft { it.copy(selectionEndLine = line.lineIndex) }
                                            }
                                        }.padding(vertical = 0.5.dp),
                            )
                        }
                    }
                }
            }

            // Mobile extended key bar (Ctrl, Esc, Tab, Arrows, Pipe, Slash, etc.)
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .background(scheme.surfaceContainer)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TerminalKeyCap(
                    label = "Ctrl",
                    active = ctrlSticky,
                    onClick = { ctrlSticky = !ctrlSticky },
                )
                listOf(
                    TerminalSpecialKey.ESC,
                    TerminalSpecialKey.TAB,
                    TerminalSpecialKey.UP,
                    TerminalSpecialKey.DOWN,
                    TerminalSpecialKey.LEFT,
                    TerminalSpecialKey.RIGHT,
                    TerminalSpecialKey.PIPE,
                    TerminalSpecialKey.SLASH,
                    TerminalSpecialKey.TILDE,
                    TerminalSpecialKey.DASH,
                    TerminalSpecialKey.CTRL_C,
                    TerminalSpecialKey.CTRL_D,
                    TerminalSpecialKey.CTRL_L,
                ).forEach { key ->
                    TerminalKeyCap(
                        label = key.label,
                        active = false,
                        onClick = {
                            val historyStep =
                                when (key) {
                                    TerminalSpecialKey.UP ->
                                        stepTerminalHistory(activeTab.commandHistory, historyCursor, inputText, directionUp = true)
                                    TerminalSpecialKey.DOWN ->
                                        stepTerminalHistory(activeTab.commandHistory, historyCursor, inputText, directionUp = false)
                                    else -> null
                                }
                            if (historyStep != null) {
                                updateActiveDraft {
                                    it.copy(historyCursor = historyStep.first, inputText = historyStep.second)
                                }
                            } else if (activeTab.connectionState == TerminalConnectionState.CONNECTED &&
                                onSendInput(activeTab.tabId, key.wireSequence, false)
                            ) {
                                ctrlSticky = false
                            }
                        },
                    )
                }
                TerminalKeyCap(
                    label = "清屏",
                    active = false,
                    onClick = { onClearBuffer(activeTab.tabId) },
                )
            }

            // Command input bar
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .background(scheme.surface)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { next ->
                        updateActiveDraft { it.copy(inputText = next, historyCursor = -1) }
                    },
                    placeholder = {
                        Text(
                            if (ctrlSticky) "Ctrl 组合键模式：输入单个字母…" else "输入命令并回车发送…",
                            fontSize = 12.sp,
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions =
                        KeyboardActions(
                            onSend = {
                                val trimmedInput = inputText.trim()
                                val duplicateConsolePending =
                                    activeTab.mode == TerminalChannelMode.CONSOLE_EXEC &&
                                        !ctrlSticky &&
                                        trimmedInput.isNotEmpty() &&
                                        activeTab.pendingDraftInFlight &&
                                        activeTab.pendingDraft == trimmedInput
                                if (duplicateConsolePending) return@KeyboardActions
                                val payload =
                                    if (ctrlSticky) {
                                        encodeTerminalKey(inputText, ctrlActive = true)
                                    } else if (activeTab.mode == TerminalChannelMode.CONSOLE_EXEC) {
                                        inputText
                                    } else {
                                        "$inputText\r"
                                    }
                                val sent =
                                    activeTab.connectionState == TerminalConnectionState.CONNECTED &&
                                        onSendInput(activeTab.tabId, payload, !ctrlSticky)
                                if (sent) {
                                    if (activeTab.mode == TerminalChannelMode.CONSOLE_EXEC) {
                                        if (payload == "\u0003") {
                                            ctrlSticky = false
                                        } else if (payload.trim().isNotEmpty()) {
                                            updateActiveDraft { it.copy(sentConsoleDraft = payload.trim()) }
                                        }
                                    } else {
                                        updateActiveDraft { it.copy(inputText = "", historyCursor = -1) }
                                        ctrlSticky = false
                                    }
                                }
                            },
                        ),
                )
                HermesSendFab(
                    onClick = {
                        val trimmedInput = inputText.trim()
                        val duplicateConsolePending =
                            activeTab.mode == TerminalChannelMode.CONSOLE_EXEC &&
                                !ctrlSticky &&
                                trimmedInput.isNotEmpty() &&
                                activeTab.pendingDraftInFlight &&
                                activeTab.pendingDraft == trimmedInput
                        if (duplicateConsolePending) return@HermesSendFab
                        val payload =
                            if (ctrlSticky) {
                                encodeTerminalKey(inputText, ctrlActive = true)
                            } else if (activeTab.mode == TerminalChannelMode.CONSOLE_EXEC) {
                                inputText
                            } else {
                                "$inputText\r"
                            }
                        val sent =
                            activeTab.connectionState == TerminalConnectionState.CONNECTED &&
                                onSendInput(activeTab.tabId, payload, !ctrlSticky)
                        if (sent) {
                            if (activeTab.mode == TerminalChannelMode.CONSOLE_EXEC) {
                                if (payload == "\u0003") {
                                    ctrlSticky = false
                                } else if (payload.trim().isNotEmpty()) {
                                    updateActiveDraft { it.copy(sentConsoleDraft = payload.trim()) }
                                }
                            } else {
                                updateActiveDraft { it.copy(inputText = "", historyCursor = -1) }
                                ctrlSticky = false
                            }
                        }
                    },
                )
            }
        }
    }

    pendingCloseHostTab?.let { closingTab ->
        val targetInfo =
            buildList {
                add("主机：${closingTab.serverLabel}")
                if (!closingTab.profile.isNullOrBlank()) add("Bot：@${closingTab.profile}")
                if (closingTab.cwd.isNotBlank()) add("目录：${closingTab.cwd}")
            }.joinToString(" · ")
        AlertDialog(
            onDismissRequest = { pendingCloseHostTab = null },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("关闭宿主机终端标签页？", style = MaterialTheme.typography.titleMedium, color = scheme.onSurface) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(targetInfo, fontSize = 12.5.sp, color = scheme.onSurfaceVariant)
                    Text(
                        "关闭标签页会从手机端移除此标签（不再从本页直接重连），远端进程将按服务器保留策略继续运行或超时回收；" +
                            "结束远端终端将立即终止该 shell 进程。如只需暂时离开以保留重连入口，直接返回即可（重连会回放输出缓存，不代表重跑命令）。",
                        fontSize = 13.sp,
                        color = scheme.onSurface,
                    )
                    HermesButton(
                        text = "仅关闭标签页",
                        style = HermesButtonStyle.Tonal,
                        onClick = {
                            pendingCloseHostTab = null
                            tabDrafts.remove(closingTab.tabId)
                            onCloseTab(closingTab.tabId)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    HermesButton(
                        text = "结束远端终端",
                        style = HermesButtonStyle.Danger,
                        onClick = {
                            pendingCloseHostTab = null
                            onTerminateRemoteTerminal(closingTab.tabId)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                HermesButton(text = "取消", style = HermesButtonStyle.Text, onClick = { pendingCloseHostTab = null })
            },
        )
    }

    if (showNewTabDialog) {
        AlertDialog(
            onDismissRequest = { showNewTabDialog = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("新建终端会话", style = MaterialTheme.typography.titleMedium, color = scheme.onSurface) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TerminalChannelMode.entries.forEach { mode ->
                        HermesListRow(
                            title = mode.label,
                            subtitle = mode.wsPath,
                            icon = AppIconName.Terminal,
                            onClick = {
                                showNewTabDialog = false
                                onNewTab(mode)
                            },
                        )
                    }
                }
            },
            confirmButton = {
                HermesButton(text = "取消", style = HermesButtonStyle.Text, onClick = { showNewTabDialog = false })
            },
        )
    }

    if (showAppearanceDialog) {
        AlertDialog(
            onDismissRequest = { showAppearanceDialog = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("终端显示设置", style = MaterialTheme.typography.titleMedium, color = scheme.onSurface) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("字号: ${fontSizeSp.roundToInt()} sp", fontSize = 13.sp)
                    Slider(
                        value = fontSizeSp,
                        onValueChange = { fontSizeSp = it },
                        valueRange = 10f..20f,
                    )
                    Text("配色主题", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        TerminalThemePreset.entries.forEach { preset ->
                            HermesListRow(
                                title = preset.label,
                                selected = preset == themePreset,
                                onClick = { themePreset = preset },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                HermesButton(text = "完成", onClick = { showAppearanceDialog = false })
            },
        )
    }
}

@Composable
private fun TerminalKeyCap(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier =
            Modifier
                .clip(shape)
                .background(if (active) scheme.primary else scheme.surfaceContainerHigh, shape)
                .border(1.dp, if (active) scheme.primary else scheme.outlineVariant, shape)
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (active) scheme.onPrimary else scheme.onSurface,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

private fun buildTerminalAnnotatedString(
    line: TerminalStyledLine,
    defaultFg: Color,
    defaultBg: Color,
) = buildAnnotatedString {
    if (line.spans.isEmpty()) {
        append(" ")
        return@buildAnnotatedString
    }
    for (span in line.spans) {
        val rawFg = span.style.fgArgb?.let { Color(it) } ?: defaultFg
        val rawBg = span.style.bgArgb?.let { Color(it) } ?: Color.Transparent
        val fg =
            when {
                span.style.inverse -> if (rawBg == Color.Transparent) defaultBg else rawBg
                span.style.dim -> rawFg.copy(alpha = 0.6f)
                else -> rawFg
            }
        val bg = if (span.style.inverse) rawFg else rawBg
        val decoration =
            when {
                span.style.underline && span.style.strikethrough ->
                    TextDecoration.combine(
                        listOf(TextDecoration.Underline, TextDecoration.LineThrough),
                    )
                span.style.underline -> TextDecoration.Underline
                span.style.strikethrough -> TextDecoration.LineThrough
                else -> TextDecoration.None
            }
        withStyle(
            SpanStyle(
                color = fg,
                background = bg,
                fontWeight = if (span.style.bold) FontWeight.Bold else FontWeight.Normal,
                fontStyle = if (span.style.italic) FontStyle.Italic else FontStyle.Normal,
                textDecoration = decoration,
            ),
        ) {
            append(span.text)
        }
    }
}
