package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PhoneAssistPreview(
    page: PhoneAssistPage.Preview,
    onBack: () -> Unit,
    onUse: (String) -> Unit,
) {
    var text by remember(page) { mutableStateOf(page.edited) }
    var action by remember(page) { mutableStateOf(page.action) }
    ProfileSettingsLayout("处理页面", onBack) {
        Text("${page.draft.appLabel} · ${page.draft.pages} 屏", color = LocalPalette.current.ink, fontWeight = FontWeight.SemiBold)
        if (page.draft.truncated) Text("仅摘录了部分内容")
        SettingsChoiceLine(PageTask.entries, action, { it.label }) {
            action = it
            page.action = it
        }
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it
                page.edited = it
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("页面文字") },
            minLines = 6,
            maxLines = 14,
        )
        Button(onClick = { onUse(text) }, enabled = text.isNotBlank()) { Text("加入私聊草稿") }
    }
}

@Composable
internal fun PhoneAssistPicker(
    resumeVersion: Int,
    fill: Boolean,
    onBack: () -> Unit,
    onSettings: () -> Unit,
    onPick: (PhoneAssistTarget) -> Unit,
) {
    val context = LocalContext.current
    val enabled = rememberPhoneAssistEnabled(resumeVersion)
    if (!enabled) {
        ProfileSettingsLayout("自动化", onBack) {
            Button(onClick = onSettings) { Text("开启「${stringResource(R.string.phone_assist_label)}」") }
        }
        return
    }
    val targets =
        rememberAssistTargets(resumeVersion, true) {
            withContext(Dispatchers.IO) { phoneAssistTargets(context) }
        }
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        HermesPageTopBar(if (fill) "选择填入回复的应用" else "选择要读取的应用", onBack)
        AssistApplicationList(targets, null, onPick)
    }
}

@Composable
internal fun rememberAssistTargets(
    resumeVersion: Int,
    needed: Boolean,
    load: suspend () -> List<PhoneAssistTarget>,
): List<PhoneAssistTarget>? {
    var targets by remember(resumeVersion) { mutableStateOf<List<PhoneAssistTarget>?>(null) }
    LaunchedEffect(resumeVersion, needed) {
        if (needed && targets == null) {
            targets =
                try {
                    load()
                } catch (_: SecurityException) {
                    emptyList()
                }
        }
    }
    return targets
}

@Composable
internal fun GuideAppNames(
    selected: List<String>,
    targets: List<PhoneAssistTarget>?,
    edit: () -> Unit,
) {
    val names = selected.take(2).mapNotNull { pkg -> targets?.firstOrNull { it.pkg == pkg }?.label }
    val title =
        when {
            names.isEmpty() -> "已选 ${selected.size} 个应用"
            selected.size > names.size -> names.joinToString("、") + "等 ${selected.size} 个"
            else -> names.joinToString("、")
        }
    HermesListRow(title, trailingContent = { AppIcon(AppIconName.Edit, contentDescription = "修改应用") }, onClick = edit)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GuideAppsSheet(
    title: String,
    targets: List<PhoneAssistTarget>?,
    selected: List<String>,
    dismiss: () -> Unit,
    apply: (List<String>) -> Unit,
) {
    var pending by rememberSaveable { mutableStateOf(selected) }
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(.8f)
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(
                    enabled = targets != null && (pending.isNotEmpty() || selected.isNotEmpty()),
                    onClick = { apply(pending.filter { pkg -> targets?.any { it.pkg == pkg } == true }) },
                ) { Text("完成") }
            }
            AssistApplicationList(targets, pending) { entry ->
                pending = if (entry.pkg in pending) pending - entry.pkg else pending + entry.pkg
            }
        }
    }
}

@Composable
private fun AssistApplicationList(
    targets: List<PhoneAssistTarget>?,
    selected: List<String>?,
    onPick: (PhoneAssistTarget) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val choices =
        remember(targets, query) {
            targets.orEmpty().filter {
                it.label.contains(query.trim(), true) || it.pkg.contains(query.trim(), true)
            }
        }
    val duplicates =
        remember(targets) {
            targets
                .orEmpty()
                .groupingBy { it.label }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        }
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("搜索应用") },
            singleLine = true,
        )
        when {
            targets == null -> ResponseWaitingDots(LocalPalette.current, "读取应用列表")
            choices.isEmpty() -> Text(if (query.isBlank()) "没有可选应用" else "没有匹配的应用", Modifier.padding(top = 12.dp))
            else ->
                LazyColumn(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    items(choices, key = { it.pkg }) { entry ->
                        val detail = entry.pkg.takeIf { entry.label in duplicates }.orEmpty()
                        if (selected == null) {
                            ProfileSettingsRow(entry.label, detail) { onPick(entry) }
                        } else {
                            val checked = entry.pkg in selected
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp)
                                    .toggleable(checked, role = Role.Checkbox) { onPick(entry) }
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(entry.label, style = MaterialTheme.typography.bodyLarge)
                                    if (detail.isNotEmpty()) {
                                        Text(
                                            detail,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                Checkbox(checked, onCheckedChange = null)
                            }
                        }
                    }
                }
        }
    }
}
