package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
    guide: Boolean = false,
    onPick: (PhoneAssistTarget) -> Unit,
) {
    val context = LocalContext.current
    val enabled = remember(context, resumeVersion) { PhoneAssist.isEnabled(context) }
    if (!enabled) {
        ProfileSettingsLayout("自动化", onBack) {
            Button(onClick = onSettings) { Text("开启「${stringResource(R.string.phone_assist_label)}」") }
        }
        return
    }
    val targets by produceState<List<PhoneAssistTarget>?>(null, resumeVersion) {
        value = withContext(Dispatchers.IO) { phoneAssistTargets(context) }
    }
    var query by remember { mutableStateOf("") }
    val choices =
        remember(targets, query) {
            targets.orEmpty().filter { it.label.contains(query, true) || it.pkg.contains(query, true) }
        }
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        HermesPageTopBar(if (guide) "选择协助的应用" else if (fill) "选择填入回复的应用" else "选择要读取的应用", onBack)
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
                choices.isEmpty() -> Text("没有匹配的应用", Modifier.padding(top = 12.dp))
                else ->
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        items(choices, key = { it.pkg }) { entry ->
                            ProfileSettingsRow(entry.label, "") { onPick(entry) }
                        }
                    }
            }
        }
    }
}
