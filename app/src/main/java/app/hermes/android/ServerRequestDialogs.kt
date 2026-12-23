package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Mounts reactive dialogs for all server-initiated WebSocket prompts routed by [router].
 * Automatically binds [router] to [ServerRequestBridge] and toggles `uiAttached` so background
 * or detached sockets fail fast with JSON-RPC error `4404` instead of hanging 120-300s.
 */
@Composable
internal fun ServerRequestDialogHost(
    router: ServerRequestRouter,
    activeAccountIdentity: String?,
) {
    val cleanAccount = activeAccountIdentity?.trim()?.takeIf(String::isNotEmpty)
    DisposableEffect(router, cleanAccount) {
        if (cleanAccount != null) {
            router.setUiAttached(true)
            ServerRequestBridge.bind(cleanAccount, router)
        } else {
            ServerRequestBridge.unbind(router)
            router.setUiAttached(false)
        }
        onDispose {
            ServerRequestBridge.unbind(router)
            router.setUiAttached(false)
        }
    }
    val pending by router.pendingRequests.collectAsState()
    val visible =
        remember(pending, cleanAccount) {
            if (cleanAccount == null) {
                emptyList()
            } else {
                pending.filter { it.accountIdentity == cleanAccount }
            }
        }
    val current = visible.priorityPrompt() ?: return
    key(current.accountIdentity, current.profile, current.connectionGeneration, current.requestIdKey, current.receivedAtMs) {
        ServerRequestPromptDialog(
            prompt = current,
            queueCount = visible.size,
            onReply = { reply -> router.respond(current, reply) },
        )
    }
}

internal fun List<ServerRequestPrompt>.priorityPrompt(): ServerRequestPrompt? =
    firstOrNull {
        it !is ServerRequestPrompt.SetupBeat &&
            it !is ServerRequestPrompt.Tour &&
            it !is ServerRequestPrompt.ThemePick &&
            it !is ServerRequestPrompt.TipShow
    } ?: firstOrNull()

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SetupRequest(
    prompt: ServerRequestPrompt.SetupBeat,
    queueTag: String,
    onReply: (ServerRequestReply) -> Unit,
) {
    var selected by remember(prompt) { mutableStateOf(emptySet<String>()) }
    var name by remember(prompt) { mutableStateOf("") }
    var mode by remember(prompt) { mutableStateOf<String?>(null) }
    var none by remember(prompt) { mutableStateOf(false) }
    val multiple = prompt.beat == "connectors" || prompt.beat == "plugins"
    val response = prompt.answer(selected, name, mode, none)
    val skip = { onReply(ServerRequestReply.closeSetupCard()) }
    AlertDialog(
        onDismissRequest = skip,
        title = { Text("Hermes 设置 · ${prompt.profile}$queueTag") },
        text = {
            Column(
                Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(prompt.question)
                if (prompt.beat == "name") {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        singleLine = true,
                        label = { Text("发送给 Agent 的称呼") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    prompt.suggestedName?.let { suggestion ->
                        TextButton(onClick = { name = suggestion }) { Text("使用建议称呼") }
                    }
                }
                if (prompt.beat == "theme" || prompt.beat == "layout") {
                    Text("这项偏好将发送给 Agent。手机外观保持不变。")
                }
                if (multiple) {
                    Text(if (prompt.beat == "connectors") "只报告已连接的服务。不会发起授权。" else "只报告已安装的插件。不会安装插件。")
                }
                if (prompt.options.isNotEmpty() || multiple) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        prompt.options.forEach { option ->
                            HermesFilterChip(
                                label = option.label,
                                selected = option.id in selected,
                                onClick = {
                                    none = false
                                    selected =
                                        when {
                                            option.id in selected -> selected - option.id
                                            multiple -> selected + option.id
                                            else -> setOf(option.id)
                                        }
                                },
                            )
                        }
                        if (multiple) {
                            HermesFilterChip(
                                label = if (prompt.beat == "plugins") "都未安装" else "都未连接",
                                selected = none,
                                onClick = {
                                    selected = emptySet()
                                    none = !none
                                },
                            )
                        }
                    }
                } else if (prompt.beat != "name") {
                    Text("没有可选项。可以跳过这一步。")
                }
                if (prompt.beat == "theme") {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        desktopModes.forEach { choice ->
                            HermesFilterChip(
                                label = choice.label,
                                selected = mode == choice.id,
                                onClick = { mode = choice.id.takeUnless { it == mode } },
                            )
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = skip) { Text("跳过") } },
        confirmButton = {
            TextButton(enabled = response != null, onClick = { response?.let(onReply) }) {
                Text(if (prompt.beat == "name") "发送称呼" else "提交选择")
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ServerRequestPromptDialog(
    prompt: ServerRequestPrompt,
    queueCount: Int = 1,
    onReply: (ServerRequestReply) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val queueTag = if (queueCount > 1) "（还有 ${queueCount - 1} 项等待处理）" else ""

    when (prompt) {
        is ServerRequestPrompt.Sudo -> {
            var secret by remember(prompt.requestIdKey) { mutableStateOf("") }
            var showSecret by remember(prompt.requestIdKey) { mutableStateOf(false) }
            val title = if (prompt.isDisplayInstall) "Bot 虚拟桌面安装授权" else "管理员密码验证（sudo）"
            AlertDialog(
                onDismissRequest = {
                    secret = ""
                    onReply(ServerRequestReply.cancelledValue())
                },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(24.dp),
                title = { Text("$title$queueTag", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Bot：${prompt.profile}", color = scheme.onSurfaceVariant, fontSize = 12.sp)
                        if (prompt.command.isNotBlank()) {
                            Text(
                                text = prompt.command,
                                style = HermesCodeTextStyle,
                                color = scheme.onSurface,
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(scheme.surfaceContainerLowest)
                                        .padding(10.dp),
                            )
                        }
                        OutlinedTextField(
                            value = secret,
                            onValueChange = { secret = it },
                            singleLine = true,
                            label = { Text("sudo 密码") },
                            visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            trailingIcon = {
                                TextButton(onClick = { showSecret = !showSecret }) {
                                    Text(if (showSecret) "隐藏" else "显示", fontSize = 12.sp)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            secret = ""
                            onReply(ServerRequestReply.cancelledValue())
                        },
                    ) { Text("取消") }
                },
                confirmButton = {
                    TextButton(
                        enabled = secret.isNotEmpty(),
                        onClick = {
                            val submitted = secret
                            secret = ""
                            onReply(ServerRequestReply.value(submitted))
                        },
                    ) { Text("授权执行") }
                },
            )
        }
        is ServerRequestPrompt.Secret -> {
            var value by remember(prompt.requestIdKey) { mutableStateOf("") }
            var visible by remember(prompt.requestIdKey) { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = {
                    value = ""
                    onReply(ServerRequestReply.cancelledValue())
                },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(24.dp),
                title = { Text("输入机密凭据$queueTag", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("${prompt.envVar} · Bot ${prompt.profile}", color = scheme.onSurfaceVariant, fontSize = 12.sp)
                        if (prompt.promptText.isNotBlank()) Text(prompt.promptText, color = scheme.onSurface)
                        if (prompt.description.isNotBlank()) Text(prompt.description, color = scheme.onSurfaceVariant, fontSize = 12.sp)
                        OutlinedTextField(
                            value = value,
                            onValueChange = { value = it },
                            singleLine = true,
                            label = { Text(prompt.envVar) },
                            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            trailingIcon = {
                                TextButton(onClick = { visible = !visible }) {
                                    Text(if (visible) "隐藏" else "显示", fontSize = 12.sp)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            value = ""
                            onReply(ServerRequestReply.cancelledValue())
                        },
                    ) { Text("跳过") }
                },
                confirmButton = {
                    TextButton(
                        enabled = value.isNotEmpty(),
                        onClick = {
                            val submitted = value
                            value = ""
                            onReply(ServerRequestReply.value(submitted))
                        },
                    ) { Text("提交") }
                },
            )
        }
        is ServerRequestPrompt.VaultUnlock -> {
            var passphrase by remember(prompt.requestIdKey) { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = {
                    passphrase = ""
                    onReply(ServerRequestReply.cancelledValue())
                },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(24.dp),
                title = { Text("解锁保管库$queueTag", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "需要解锁「${prompt.displayName}」（${prompt.backend}）以供本次会话使用。",
                            color = scheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = passphrase,
                            onValueChange = { passphrase = it },
                            singleLine = true,
                            label = { Text("主密码") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            passphrase = ""
                            onReply(ServerRequestReply.cancelledValue())
                        },
                    ) { Text("取消") }
                },
                confirmButton = {
                    TextButton(
                        enabled = passphrase.isNotEmpty(),
                        onClick = {
                            val submitted = passphrase
                            passphrase = ""
                            onReply(ServerRequestReply.value(submitted))
                        },
                    ) { Text("解锁") }
                },
            )
        }
        is ServerRequestPrompt.VaultSaveLogin -> {
            var identifier by remember(prompt.requestIdKey) { mutableStateOf("") }
            var password by remember(prompt.requestIdKey) { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = {
                    identifier = ""
                    password = ""
                    onReply(ServerRequestReply.cancelledValue())
                },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(24.dp),
                title = { Text("保存登录信息到保管库$queueTag", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("站点：${prompt.site}（${prompt.origin}）", color = scheme.onSurfaceVariant, fontSize = 12.sp)
                        OutlinedTextField(
                            value = identifier,
                            onValueChange = { identifier = it },
                            singleLine = true,
                            label = { Text("账号 / 邮箱") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            singleLine = true,
                            label = { Text("密码") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            identifier = ""
                            password = ""
                            onReply(ServerRequestReply.cancelledValue())
                        },
                    ) { Text("不保存") }
                },
                confirmButton = {
                    TextButton(
                        enabled = identifier.isNotBlank() && password.isNotEmpty(),
                        onClick = {
                            val id = identifier.trim()
                            val pw = password
                            identifier = ""
                            password = ""
                            onReply(ServerRequestReply.saveLogin(id, pw))
                        },
                    ) { Text("保存到保管库") }
                },
            )
        }
        is ServerRequestPrompt.VaultCode -> {
            var code by remember(prompt.requestIdKey) { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = {
                    code = ""
                    onReply(ServerRequestReply.cancelledValue())
                },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(24.dp),
                title = { Text("输入一次性验证码$queueTag", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        prompt.site?.let { Text("站点：$it", color = scheme.onSurfaceVariant, fontSize = 12.sp) }
                        prompt.hint?.let { Text(it, color = scheme.onSurface) }
                        OutlinedTextField(
                            value = code,
                            onValueChange = { code = it },
                            singleLine = true,
                            label = { Text("验证码 / 2FA") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            code = ""
                            onReply(ServerRequestReply.cancelledValue())
                        },
                    ) { Text("取消") }
                },
                confirmButton = {
                    TextButton(
                        enabled = code.isNotBlank(),
                        onClick = {
                            val submitted = code.trim()
                            code = ""
                            onReply(ServerRequestReply.value(submitted))
                        },
                    ) { Text("提交") }
                },
            )
        }
        is ServerRequestPrompt.ConnectionRequest -> {
            var denialReason by remember(prompt) { mutableStateOf("") }
            val denialIssue = remember(denialReason) { denialReason.trim().denialReasonIssue() }
            AlertDialog(
                onDismissRequest = { onReply(ServerRequestReply.connectionDecision(approved = false)) },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(24.dp),
                title = { Text("外部连接授权请求$queueTag", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(
                        Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("${prompt.connectorName}（${prompt.provider}）", fontWeight = FontWeight.Medium)
                        Text(prompt.reason, color = scheme.onSurfaceVariant)
                        if (prompt.scopes.isNotEmpty()) {
                            Text("请求权限：${prompt.scopes.joinToString("、")}", color = scheme.onSurfaceVariant, fontSize = 12.sp)
                        }
                        DenialReasonInput(denialReason, denialIssue) { denialReason = it }
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = denialIssue == null,
                        onClick = { onReply(ServerRequestReply.connectionDecision(approved = false, reason = denialReason)) },
                    ) { Text("拒绝") }
                },
                confirmButton = {
                    TextButton(
                        onClick = { onReply(ServerRequestReply.connectionDecision(approved = true)) },
                    ) { Text("允许连接") }
                },
            )
        }
        is ServerRequestPrompt.SetupBeat -> SetupRequest(prompt, queueTag, onReply)
        is ServerRequestPrompt.ThemePick -> {
            var preference by remember(prompt) { mutableStateOf("") }
            val cancel = { onReply(ServerRequestReply.desktopPreference(null)) }
            AlertDialog(
                onDismissRequest = cancel,
                title = { Text("桌面端外观 · ${prompt.profile}$queueTag") },
                text = {
                    Column(
                        Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("将偏好发给 Agent。请在桌面端查看结果，手机外观保持不变。")
                        OutlinedTextField(
                            value = preference,
                            onValueChange = { preference = it },
                            singleLine = true,
                            label = { Text(if (prompt.picker == "accent") "偏好的强调色" else "偏好的桌面布局") },
                            modifier = Modifier.fillMaxWidth().testTag("desktop-preference-input"),
                        )
                    }
                },
                dismissButton = { TextButton(onClick = cancel) { Text("取消") } },
                confirmButton = {
                    TextButton(
                        enabled = preference.isNotBlank(),
                        onClick = { onReply(ServerRequestReply.desktopPreference(preference)) },
                    ) { Text("转达偏好") }
                },
            )
        }
        is ServerRequestPrompt.Tour -> {
            var index by remember(prompt.requestIdKey) {
                mutableIntStateOf(prompt.initialStepIndex.coerceIn(0, (prompt.steps.size - 1).coerceAtLeast(0)))
            }
            val currentStep = prompt.steps.getOrNull(index)
            val isLast = prompt.steps.isEmpty() || index >= prompt.steps.lastIndex
            AlertDialog(
                onDismissRequest = { onReply(prompt.readingResult(read = false)) },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(24.dp),
                title = {
                    val stepHeader = if (prompt.steps.size > 1) " (${index + 1}/${prompt.steps.size})" else ""
                    Text("${currentStep?.title ?: prompt.title}$stepHeader$queueTag", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                },
                text = {
                    Column(
                        Modifier.heightIn(max = 360.dp).verticalScroll(key(index) { rememberScrollState() }),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (prompt.hasDesktopTarget) Text("手机只显示说明。请在桌面端查看对应控件。")
                        Text(currentStep?.text?.ifBlank { prompt.text } ?: prompt.text, color = scheme.onSurfaceVariant)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { onReply(prompt.readingResult(read = false)) }) { Text("跳过") }
                },
                confirmButton = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (index > 0) {
                            TextButton(onClick = { index-- }) { Text("上一步") }
                        }
                        TextButton(
                            onClick = {
                                if (isLast) {
                                    onReply(prompt.readingResult(read = true))
                                } else {
                                    index++
                                }
                            },
                        ) { Text(if (isLast) "已阅读" else "下一步") }
                    }
                },
            )
        }
        is ServerRequestPrompt.TipShow -> {
            AlertDialog(
                onDismissRequest = { onReply(ServerRequestReply.value("dismissed")) },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(24.dp),
                title = { Text("${prompt.title}$queueTag", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
                text = { Text(prompt.body, color = scheme.onSurfaceVariant) },
                dismissButton =
                    prompt.actionLabel?.let { label ->
                        { TextButton(onClick = { onReply(ServerRequestReply.value("action")) }) { Text(label) } }
                    },
                confirmButton = {
                    TextButton(onClick = { onReply(ServerRequestReply.value("dismissed")) }) { Text(prompt.dismissLabel) }
                },
            )
        }
        is ServerRequestPrompt.VoiceLiveGrant -> {
            AlertDialog(
                onDismissRequest = { onReply(ServerRequestReply.voiceLiveGrant(granted = false)) },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(24.dp),
                title = { Text("实时语音会话授权$queueTag", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(prompt.reason, color = scheme.onSurface)
                        Text("模式：${prompt.engine}", color = scheme.onSurfaceVariant, fontSize = 12.sp)
                        if (prompt.capabilities.isNotEmpty()) {
                            Text("能力：${prompt.capabilities.joinToString("、")}", color = scheme.onSurfaceVariant, fontSize = 12.sp)
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { onReply(ServerRequestReply.voiceLiveGrant(granted = false)) }) { Text("拒绝") }
                },
                confirmButton = {
                    TextButton(onClick = { onReply(ServerRequestReply.voiceLiveGrant(granted = true)) }) { Text("允许") }
                },
            )
        }
    }
}
