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
    ProfileSettingsLayout("问 ${appDisplayName()} 当前页", onBack) {
        Text("来自 " + page.draft.appLabel, color = LocalPalette.current.ink, fontWeight = FontWeight.SemiBold)
        Text(
            if (page.draft.truncated) {
                "此页较长，只摘取了部分文字，已跳过识别出的输入框。请检查内容，再选择私聊。"
            } else {
                "已跳过识别出的输入框。请检查或删改摘录，再选择私聊。"
            },
            color = LocalPalette.current.ink2,
        )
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
    val enabled = remember(context, resumeVersion) { PhoneAssist.isEnabled(context) }
    if (!enabled) {
        ProfileSettingsLayout("自动化", onBack) {
            Text("在系统的无障碍设置中开启「${stringResource(R.string.phone_assist_label)}」，然后返回选择本次要使用的应用。")
            Button(onClick = onSettings) { Text("打开系统无障碍设置") }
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
        HermesPageTopBar(if (fill) "选择填入回复的应用" else "选择要读取的应用", onBack)
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
            Text(
                if (fill) {
                    "打开目标页，点选输入框，再点「填入此处」。"
                } else {
                    "打开要提问的页面，再点「读取本页」。"
                },
                color = LocalPalette.current.ink2,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("搜索应用") },
                singleLine = true,
            )
            when {
                targets == null -> Text("正在读取应用列表", Modifier.padding(top = 12.dp))
                choices.isEmpty() -> Text("没有匹配的应用", Modifier.padding(top = 12.dp))
                else ->
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        items(choices, key = { it.pkg }) { entry ->
                            ProfileSettingsRow(entry.label, entry.pkg) { onPick(entry) }
                        }
                    }
            }
        }
    }
}
