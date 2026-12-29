package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import kotlinx.coroutines.delay

/**
 * Mounts reactive prompts for all server-initiated WebSocket requests routed by [router].
 * Automatically binds [router] to [ServerRequestBridge], prunes expired requests on deadline,
 * surfaces delivery failures without retrying on reconnect, and renders non-essential tips
 * without stealing focus.
 */
@Composable
internal fun ServerRequestDialogHost(
    router: ServerRequestRouter,
    activeAccountIdentity: String?,
    authorizedProfiles: Set<String>? = null,
) {
    val cleanAccount = activeAccountIdentity?.trim()?.takeIf(String::isNotEmpty)
    DisposableEffect(router, cleanAccount, authorizedProfiles) {
        router.replaceAuthorizedProfiles(cleanAccount, authorizedProfiles)
        onDispose {}
    }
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
    val deliveryNotice by router.deliveryNotice.collectAsState()
    val visible =
        remember(pending, cleanAccount, authorizedProfiles) {
            if (cleanAccount == null) {
                emptyList()
            } else {
                pending.filter {
                    it.accountIdentity == cleanAccount && (authorizedProfiles == null || it.profile in authorizedProfiles)
                }
            }
        }
    LaunchedEffect(router, visible) {
        while (true) {
            val nextDeadline = visible.mapNotNull { it.expiresAtMs }.minOrNull() ?: break
            val waitMs = nextDeadline - router.nowMs()
            if (waitMs > 0L) {
                delay(waitMs)
            }
            if (router.pruneExpired() > 0) break
            val remaining = nextDeadline - router.nowMs()
            if (remaining > 0L) delay(remaining.coerceAtMost(1_000L)) else break
        }
    }
    val activeNotice =
        remember(deliveryNotice, cleanAccount, authorizedProfiles) {
            deliveryNotice?.takeIf {
                cleanAccount != null &&
                    it.accountIdentity == cleanAccount &&
                    (authorizedProfiles == null || it.profile in authorizedProfiles)
            }
        }
    val current = visible.priorityPrompt()
    if (current != null && (activeNotice == null || !current.isNonEssential())) {
        key(current.accountIdentity, current.profile, current.connectionGeneration, current.requestIdKey, current.receivedAtMs) {
            ServerRequestPromptDialog(
                prompt = current,
                queueCount = visible.size,
                onReply = { reply -> router.respondDetailed(current, reply) },
            )
        }
    } else if (activeNotice != null) {
        ServerRequestNonFocusableBanner(
            title = if (activeNotice.outcome == ServerRequestRespondOutcome.SEND_FAILED) "答复未送达" else "答复未提交",
            body = activeNotice.message,
            tone = HermesBadgeTone.Danger,
            dismissLabel = "知道了",
            onDismiss = { router.dismissDeliveryNotice(activeNotice.id) },
            tag = "server-request-delivery-notice",
        )
    }
}

internal fun List<ServerRequestPrompt>.priorityPrompt(): ServerRequestPrompt? =
    firstOrNull {
        it !is ServerRequestPrompt.SetupBeat &&
            it !is ServerRequestPrompt.Tour &&
            it !is ServerRequestPrompt.ThemePick &&
            it !is ServerRequestPrompt.TipShow
    } ?: firstOrNull { it !is ServerRequestPrompt.TipShow } ?: firstOrNull()

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SetupRequest(
    prompt: ServerRequestPrompt.SetupBeat,
    queueCount: Int,
    onReply: (ServerRequestReply) -> Unit,
) {
    val colors = HermesDesign.colors
    val typography = HermesDesign.typography
    var selected by remember(prompt) { mutableStateOf(emptySet<String>()) }
    var name by remember(prompt) { mutableStateOf("") }
    var mode by remember(prompt) { mutableStateOf<String?>(null) }
    var none by remember(prompt) { mutableStateOf(false) }
    val multiple = prompt.beat == "connectors" || prompt.beat == "plugins"
    val response = prompt.answer(selected, name, mode, none)
    val skip = { onReply(ServerRequestReply.closeSetupCard()) }

    ServerRequestDialogSurface(
        title = "Hermes 设置 · ${prompt.profile}",
        icon = AppIconName.Settings,
        queueCount = queueCount,
        testTag = "server-request-setup-beat",
        onDismissRequest = skip,
        actions = {
            ServerRequestActionBar(
                primaryLabel = if (prompt.beat == "name") "发送称呼" else "提交选择",
                primaryEnabled = response != null,
                onPrimary = { response?.let(onReply) },
                secondaryLabel = "跳过",
                onSecondary = skip,
            )
        },
    ) {
        prompt.sessionId?.let { Text("会话 $it", style = typography.bodySmall, color = colors.onSurfaceVariant) }
        Text(text = prompt.question, style = typography.bodyMedium, color = colors.onSurface)
        if (prompt.beat == "name") {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text("发送给 Agent 的称呼") },
                modifier = Modifier.fillMaxWidth().testTag("setup-name-input"),
            )
            prompt.suggestedName?.let { suggestion ->
                Text(
                    text = "建议称呼：$suggestion",
                    style = typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                TextButton(onClick = { name = suggestion }) { Text("使用建议称呼") }
            }
        }
        if (prompt.beat == "theme" || prompt.beat == "layout") {
            Text(
                text = "这项偏好将发送给 Agent。手机外观保持不变。",
                style = typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        if (multiple) {
            Text(
                text = if (prompt.beat == "connectors") "只报告已连接的服务。不会发起授权。" else "只报告已安装的插件。不会安装插件。",
                style = typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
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
            Text(
                text = "没有可选项。可以跳过这一步。",
                style = typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        if (prompt.beat == "theme") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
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
}

@Composable
internal fun ServerRequestPromptDialog(
    prompt: ServerRequestPrompt,
    queueCount: Int = 1,
    onReply: (ServerRequestReply) -> Unit,
) {
    val colors = HermesDesign.colors
    val typography = HermesDesign.typography

    when (prompt) {
        is ServerRequestPrompt.Sudo -> {
            var secret by remember(prompt.requestIdKey) { mutableStateOf("") }
            var showSecret by remember(prompt.requestIdKey) { mutableStateOf(false) }
            DisposableEffect(prompt.requestIdKey) {
                onDispose { secret = "" }
            }
            val cancel = {
                secret = ""
                onReply(ServerRequestReply.cancelledValue())
            }
            val facts =
                remember(prompt) {
                    buildList {
                        add(ServerRequestReviewFact("Bot", prompt.profile))
                        prompt.sessionId?.let { add(ServerRequestReviewFact("会话", it, monospace = true)) }
                        prompt.profileKey?.let { add(ServerRequestReviewFact("安装目标", it)) }
                    }
                }
            ServerRequestDialogSurface(
                title = if (prompt.isDisplayInstall) "Bot 虚拟桌面安装授权" else "管理员密码验证（sudo）",
                icon = if (prompt.isDisplayInstall) AppIconName.Shield else AppIconName.Terminal,
                riskBadge = "高风险" to HermesBadgeTone.Danger,
                queueCount = queueCount,
                testTag = "server-request-sudo",
                sensitive = true,
                onDismissRequest = cancel,
                actions = {
                    ServerRequestActionBar(
                        primaryLabel = "授权执行",
                        primaryEnabled = secret.isNotEmpty(),
                        primaryStyle = HermesButtonStyle.Danger,
                        onPrimary = {
                            val submitted = secret
                            secret = ""
                            onReply(ServerRequestReply.value(submitted))
                        },
                        secondaryLabel = "取消",
                        onSecondary = cancel,
                        primaryTestTag = "sudo-submit",
                        secondaryTestTag = "sudo-cancel",
                    )
                },
            ) {
                ServerRequestFactList(facts)
                ServerRequestCodePreview(
                    label = if (prompt.isDisplayInstall) "安装说明" else "执行命令",
                    text = prompt.command,
                    emptyWarning =
                        if (prompt.isDisplayInstall) {
                            "安装 Bot 虚拟桌面组件需要管理员密码。"
                        } else {
                            "服务端未提供具体命令，请核对来源后再输入密码。"
                        },
                )
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    singleLine = true,
                    label = { Text("sudo 密码") },
                    visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    trailingIcon = {
                        TextButton(
                            onClick = { showSecret = !showSecret },
                            modifier =
                                Modifier.semantics {
                                    stateDescription = if (showSecret) "密码可见" else "密码已隐藏"
                                },
                        ) {
                            Text(if (showSecret) "隐藏" else "显示", style = typography.labelMedium)
                        }
                    },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag("server-request-sudo-input")
                            .then(if (!showSecret) Modifier.semantics { password() } else Modifier)
                            .blockSecretCopyCut(active = !showSecret),
                )
                Text(
                    text = "密码仅发送给本次请求，不保存到本地或日志。",
                    style = typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        is ServerRequestPrompt.Secret -> {
            var value by remember(prompt.requestIdKey) { mutableStateOf("") }
            var visible by remember(prompt.requestIdKey) { mutableStateOf(false) }
            DisposableEffect(prompt.requestIdKey) {
                onDispose { value = "" }
            }
            val skip = {
                value = ""
                onReply(ServerRequestReply.cancelledValue())
            }
            val facts =
                remember(prompt) {
                    buildList {
                        add(ServerRequestReviewFact("环境变量", prompt.envVar, monospace = true))
                        add(ServerRequestReviewFact("Bot", prompt.profile))
                        prompt.sessionId?.let { add(ServerRequestReviewFact("会话", it, monospace = true)) }
                        addAll(prompt.details)
                    }
                }
            ServerRequestDialogSurface(
                title = "输入机密凭据",
                icon = AppIconName.Shield,
                queueCount = queueCount,
                testTag = "server-request-secret",
                sensitive = true,
                onDismissRequest = skip,
                actions = {
                    ServerRequestActionBar(
                        primaryLabel = "提交",
                        primaryEnabled = value.isNotEmpty(),
                        onPrimary = {
                            val submitted = value
                            value = ""
                            onReply(ServerRequestReply.value(submitted))
                        },
                        secondaryLabel = "跳过",
                        onSecondary = skip,
                        primaryTestTag = "secret-submit",
                        secondaryTestTag = "secret-skip",
                    )
                },
            ) {
                ServerRequestFactList(facts)
                if (prompt.promptText.isNotBlank()) {
                    Text(text = prompt.promptText, style = typography.bodyMedium, color = colors.onSurface)
                }
                if (prompt.description.isNotBlank()) {
                    Text(text = prompt.description, style = typography.bodySmall, color = colors.onSurfaceVariant)
                }
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    label = { Text(prompt.envVar) },
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    trailingIcon = {
                        TextButton(
                            onClick = { visible = !visible },
                            modifier =
                                Modifier.semantics {
                                    stateDescription = if (visible) "凭据可见" else "凭据已隐藏"
                                },
                        ) {
                            Text(if (visible) "隐藏" else "显示", style = typography.labelMedium)
                        }
                    },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag("server-request-secret-input")
                            .then(if (!visible) Modifier.semantics { password() } else Modifier)
                            .blockSecretCopyCut(active = !visible),
                )
            }
        }
        is ServerRequestPrompt.VaultUnlock -> {
            var passphrase by remember(prompt.requestIdKey) { mutableStateOf("") }
            var showPassphrase by remember(prompt.requestIdKey) { mutableStateOf(false) }
            DisposableEffect(prompt.requestIdKey) {
                onDispose { passphrase = "" }
            }
            val cancel = {
                passphrase = ""
                onReply(ServerRequestReply.cancelledValue())
            }
            val facts =
                remember(prompt) {
                    buildList {
                        add(ServerRequestReviewFact("保管库", prompt.displayName))
                        add(ServerRequestReviewFact("后端", prompt.backend, monospace = true))
                        add(ServerRequestReviewFact("Bot", prompt.profile))
                        prompt.sessionId?.let { add(ServerRequestReviewFact("会话", it, monospace = true)) }
                    }
                }
            ServerRequestDialogSurface(
                title = "解锁保管库",
                icon = AppIconName.Shield,
                riskBadge = "高风险" to HermesBadgeTone.Warning,
                queueCount = queueCount,
                testTag = "server-request-vault-unlock",
                sensitive = true,
                onDismissRequest = cancel,
                actions = {
                    ServerRequestActionBar(
                        primaryLabel = "解锁",
                        primaryEnabled = passphrase.isNotEmpty(),
                        onPrimary = {
                            val submitted = passphrase
                            passphrase = ""
                            onReply(ServerRequestReply.value(submitted))
                        },
                        secondaryLabel = "取消",
                        onSecondary = cancel,
                    )
                },
            ) {
                ServerRequestFactList(facts)
                Text(
                    text = "解锁后仅用于本次会话。",
                    style = typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    singleLine = true,
                    label = { Text("主密码") },
                    visualTransformation = if (showPassphrase) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    trailingIcon = {
                        TextButton(
                            onClick = { showPassphrase = !showPassphrase },
                            modifier =
                                Modifier.semantics {
                                    stateDescription = if (showPassphrase) "主密码可见" else "主密码已隐藏"
                                },
                        ) {
                            Text(if (showPassphrase) "隐藏" else "显示", style = typography.labelMedium)
                        }
                    },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag("server-request-vault-unlock-input")
                            .then(if (!showPassphrase) Modifier.semantics { password() } else Modifier)
                            .blockSecretCopyCut(active = !showPassphrase),
                )
            }
        }
        is ServerRequestPrompt.VaultSaveLogin -> {
            var identifier by remember(prompt.requestIdKey) { mutableStateOf("") }
            var password by remember(prompt.requestIdKey) { mutableStateOf("") }
            var showPassword by remember(prompt.requestIdKey) { mutableStateOf(false) }
            DisposableEffect(prompt.requestIdKey) {
                onDispose {
                    identifier = ""
                    password = ""
                }
            }
            val cancel = {
                identifier = ""
                password = ""
                onReply(ServerRequestReply.cancelledValue())
            }
            val facts =
                remember(prompt) {
                    buildList {
                        add(ServerRequestReviewFact("站点", prompt.site))
                        add(ServerRequestReviewFact("来源", prompt.origin, monospace = true))
                        add(ServerRequestReviewFact("Bot", prompt.profile))
                        prompt.sessionId?.let { add(ServerRequestReviewFact("会话", it, monospace = true)) }
                    }
                }
            ServerRequestDialogSurface(
                title = "保存登录信息到保管库",
                icon = AppIconName.Shield,
                riskBadge = "高风险" to HermesBadgeTone.Warning,
                queueCount = queueCount,
                testTag = "server-request-vault-save",
                sensitive = true,
                onDismissRequest = cancel,
                actions = {
                    ServerRequestActionBar(
                        primaryLabel = "保存到保管库",
                        primaryEnabled = identifier.isNotBlank() && password.isNotEmpty(),
                        onPrimary = {
                            val id = identifier.trim()
                            val pw = password
                            identifier = ""
                            password = ""
                            onReply(ServerRequestReply.saveLogin(id, pw))
                        },
                        secondaryLabel = "不保存",
                        onSecondary = cancel,
                    )
                },
            ) {
                ServerRequestFactList(facts)
                OutlinedTextField(
                    value = identifier,
                    onValueChange = { identifier = it },
                    singleLine = true,
                    label = { Text("账号 / 邮箱") },
                    modifier = Modifier.fillMaxWidth().testTag("server-request-vault-id-input"),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    label = { Text("密码") },
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    trailingIcon = {
                        TextButton(
                            onClick = { showPassword = !showPassword },
                            modifier =
                                Modifier.semantics {
                                    stateDescription = if (showPassword) "密码可见" else "密码已隐藏"
                                },
                        ) {
                            Text(if (showPassword) "隐藏" else "显示", style = typography.labelMedium)
                        }
                    },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag("server-request-vault-pw-input")
                            .then(if (!showPassword) Modifier.semantics { password() } else Modifier)
                            .blockSecretCopyCut(active = !showPassword),
                )
            }
        }
        is ServerRequestPrompt.VaultCode -> {
            var code by remember(prompt.requestIdKey) { mutableStateOf("") }
            DisposableEffect(prompt.requestIdKey) {
                onDispose { code = "" }
            }
            val cancel = {
                code = ""
                onReply(ServerRequestReply.cancelledValue())
            }
            val facts =
                remember(prompt) {
                    buildList {
                        add(ServerRequestReviewFact("站点", prompt.site ?: "未提供站点"))
                        add(ServerRequestReviewFact("Bot", prompt.profile))
                        prompt.sessionId?.let { add(ServerRequestReviewFact("会话", it, monospace = true)) }
                    }
                }
            ServerRequestDialogSurface(
                title = "输入一次性验证码",
                icon = AppIconName.Shield,
                queueCount = queueCount,
                testTag = "server-request-vault-code",
                sensitive = true,
                onDismissRequest = cancel,
                actions = {
                    ServerRequestActionBar(
                        primaryLabel = "提交",
                        primaryEnabled = code.isNotBlank(),
                        onPrimary = {
                            val submitted = code.trim()
                            code = ""
                            onReply(ServerRequestReply.value(submitted))
                        },
                        secondaryLabel = "取消",
                        onSecondary = cancel,
                    )
                },
            ) {
                ServerRequestFactList(facts)
                prompt.hint?.let { Text(text = it, style = typography.bodyMedium, color = colors.onSurface) }
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    singleLine = true,
                    label = { Text("验证码 / 2FA") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag("server-request-vault-code-input")
                            .semantics { password() }
                            .blockSecretCopyCut(),
                )
            }
        }
        is ServerRequestPrompt.ConnectionRequest -> {
            var denialReason by remember(prompt) { mutableStateOf("") }
            var showReasonInput by remember(prompt) { mutableStateOf(false) }
            var confirmingAllow by remember(prompt) { mutableStateOf(false) }
            val denialIssue = remember(denialReason) { denialReason.trim().denialReasonIssue() }
            val cancel = { onReply(ServerRequestReply.connectionDecision(approved = false)) }
            val facts =
                remember(prompt) {
                    buildList {
                        add(ServerRequestReviewFact("目标服务", prompt.connectorName))
                        if (prompt.connectorId != prompt.connectorName) {
                            add(ServerRequestReviewFact("服务标识", prompt.connectorId, monospace = true))
                        }
                        if (prompt.provider.isNotBlank() && prompt.provider != prompt.connectorName) {
                            add(ServerRequestReviewFact("提供方", prompt.provider))
                        }
                        prompt.targetUrl?.let { add(ServerRequestReviewFact("目标地址", it, monospace = true)) }
                        add(ServerRequestReviewFact("Bot", prompt.profile))
                        prompt.sessionId?.let { add(ServerRequestReviewFact("会话", it, monospace = true)) }
                    }
                }
            ServerRequestDialogSurface(
                title = "外部连接授权请求",
                icon = AppIconName.Shield,
                riskBadge = "高风险授权" to HermesBadgeTone.Danger,
                queueCount = queueCount,
                testTag = "server-request-connection",
                onDismissRequest = cancel,
                actions = {
                    if (confirmingAllow) {
                        ServerRequestActionBar(
                            primaryLabel = "确认允许连接",
                            primaryEnabled = true,
                            primaryStyle = HermesButtonStyle.Danger,
                            onPrimary = { onReply(ServerRequestReply.connectionDecision(approved = true)) },
                            secondaryLabel = "拒绝",
                            onSecondary = cancel,
                            tertiaryLabel = "返回检查",
                            onTertiary = { confirmingAllow = false },
                            primaryTestTag = "connection-confirm-allow",
                            secondaryTestTag = "connection-deny",
                            tertiaryTestTag = "connection-back",
                        )
                    } else {
                        ServerRequestActionBar(
                            primaryLabel = "允许连接",
                            primaryEnabled = true,
                            primaryStyle = HermesButtonStyle.Primary,
                            onPrimary = { confirmingAllow = true },
                            secondaryLabel = "拒绝",
                            secondaryEnabled = denialIssue == null,
                            onSecondary = {
                                onReply(ServerRequestReply.connectionDecision(approved = false, reason = denialReason))
                            },
                            tertiaryLabel = "取消",
                            tertiaryEnabled = true,
                            onTertiary = cancel,
                            primaryTestTag = "connection-allow",
                            secondaryTestTag = "connection-deny",
                            tertiaryTestTag = "connection-cancel",
                        )
                    }
                },
            ) {
                ServerRequestFactList(facts)
                if (prompt.reason.isNotBlank()) {
                    Text(text = prompt.reason, style = typography.bodyMedium, color = colors.onSurface)
                }
                ServerRequestScopeList(
                    title = "请求权限范围",
                    scopes = prompt.scopes,
                    emptyWarning = "服务端未声明具体权限范围，请核对后再决定。",
                    tagPrefix = "connection-scope",
                )
                if (confirmingAllow) {
                    val scopeSummary =
                        if (prompt.scopes.isNotEmpty()) {
                            "以上全部 ${prompt.scopes.size} 项权限"
                        } else {
                            "未列明的连接权限"
                        }
                    ServerRequestHighRiskBanner("高风险确认：将向 ${prompt.connectorName} 授予$scopeSummary。")
                } else if (showReasonInput) {
                    DenialReasonInput(denialReason, denialIssue) { denialReason = it }
                } else {
                    TextButton(onClick = { showReasonInput = true }) {
                        Text("附带拒绝原因…", style = typography.labelMedium)
                    }
                }
            }
        }
        is ServerRequestPrompt.SetupBeat -> SetupRequest(prompt, queueCount, onReply)
        is ServerRequestPrompt.ThemePick -> {
            var preference by remember(prompt) { mutableStateOf("") }
            val cancel = { onReply(ServerRequestReply.desktopPreference(null)) }
            ServerRequestDialogSurface(
                title = "桌面端外观 · ${prompt.profile}",
                icon = AppIconName.Settings,
                queueCount = queueCount,
                testTag = "server-request-theme-pick",
                onDismissRequest = cancel,
                actions = {
                    ServerRequestActionBar(
                        primaryLabel = "转达偏好",
                        primaryEnabled = preference.isNotBlank(),
                        onPrimary = { onReply(ServerRequestReply.desktopPreference(preference)) },
                        secondaryLabel = "取消",
                        onSecondary = cancel,
                    )
                },
            ) {
                Text(
                    text = "将偏好发给 Agent。请在桌面端查看结果，手机外观保持不变。",
                    style = typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = preference,
                    onValueChange = { preference = it },
                    singleLine = true,
                    label = { Text(if (prompt.picker == "accent") "偏好的强调色" else "偏好的桌面布局") },
                    modifier = Modifier.fillMaxWidth().testTag("desktop-preference-input"),
                )
            }
        }
        is ServerRequestPrompt.Tour -> {
            var index by remember(prompt.requestIdKey) {
                mutableIntStateOf(prompt.initialStepIndex.coerceIn(0, (prompt.steps.size - 1).coerceAtLeast(0)))
            }
            val currentStep = prompt.steps.getOrNull(index)
            val isLast = prompt.steps.isEmpty() || index >= prompt.steps.lastIndex
            val skip = { onReply(prompt.readingResult(read = false)) }
            val stepHeader = if (prompt.steps.size > 1) " (${index + 1}/${prompt.steps.size})" else ""

            ServerRequestDialogSurface(
                title = "${currentStep?.title ?: prompt.title}$stepHeader",
                icon = AppIconName.Help,
                queueCount = queueCount,
                testTag = "server-request-tour",
                onDismissRequest = skip,
                actions = {
                    ServerRequestActionBar(
                        primaryLabel = if (isLast) "已阅读" else "下一步",
                        primaryEnabled = true,
                        onPrimary = {
                            if (isLast) {
                                onReply(prompt.readingResult(read = true))
                            } else {
                                index++
                            }
                        },
                        secondaryLabel = if (index > 0) "上一步" else "跳过",
                        onSecondary = if (index > 0) ({ index -= 1 }) else skip,
                        tertiaryLabel = if (index > 0) "跳过" else null,
                        onTertiary = if (index > 0) skip else null,
                    )
                },
            ) {
                if (prompt.hasDesktopTarget) {
                    Text(
                        text = "手机只显示说明。请在桌面端查看对应控件。",
                        style = typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                Text(
                    text = currentStep?.text?.ifBlank { prompt.text } ?: prompt.text,
                    style = typography.bodyMedium,
                    color = colors.onSurface,
                )
            }
        }
        is ServerRequestPrompt.TipShow -> {
            ServerRequestNonFocusableBanner(
                title = prompt.title,
                body = listOfNotNull(prompt.profile, prompt.sessionId, prompt.body.takeIf(String::isNotBlank)).joinToString(" · "),
                tone = HermesBadgeTone.Neutral,
                actionLabel = prompt.actionLabel,
                onAction = prompt.actionLabel?.let { { onReply(ServerRequestReply.value("action")) } },
                dismissLabel = prompt.dismissLabel,
                onDismiss = { onReply(ServerRequestReply.value("dismissed")) },
                tag = "server-request-tip-banner",
            )
        }
        is ServerRequestPrompt.VoiceLiveGrant -> {
            var confirmingAllow by remember(prompt) { mutableStateOf(false) }
            val deny = { onReply(ServerRequestReply.voiceLiveGrant(granted = false)) }
            val facts =
                remember(prompt) {
                    buildList {
                        add(ServerRequestReviewFact("Bot", prompt.profile))
                        prompt.sessionId?.let { add(ServerRequestReviewFact("会话", it, monospace = true)) }
                        add(ServerRequestReviewFact("语音引擎", prompt.engine.ifBlank { "未声明" }))
                        addAll(prompt.details)
                    }
                }
            ServerRequestDialogSurface(
                title = "实时语音会话授权",
                icon = AppIconName.Mic,
                riskBadge = "高风险授权" to HermesBadgeTone.Danger,
                queueCount = queueCount,
                testTag = "server-request-voice-grant",
                onDismissRequest = deny,
                actions = {
                    if (confirmingAllow) {
                        ServerRequestActionBar(
                            primaryLabel = "确认允许语音",
                            primaryEnabled = true,
                            primaryStyle = HermesButtonStyle.Danger,
                            onPrimary = { onReply(ServerRequestReply.voiceLiveGrant(granted = true)) },
                            secondaryLabel = "拒绝",
                            onSecondary = deny,
                            tertiaryLabel = "返回检查",
                            onTertiary = { confirmingAllow = false },
                            primaryTestTag = "voice-confirm-allow",
                            secondaryTestTag = "voice-deny",
                            tertiaryTestTag = "voice-back",
                        )
                    } else {
                        ServerRequestActionBar(
                            primaryLabel = "允许语音",
                            primaryEnabled = true,
                            primaryStyle = HermesButtonStyle.Primary,
                            onPrimary = { confirmingAllow = true },
                            secondaryLabel = "拒绝",
                            onSecondary = deny,
                            tertiaryLabel = "取消",
                            onTertiary = deny,
                            primaryTestTag = "voice-allow",
                            secondaryTestTag = "voice-deny",
                            tertiaryTestTag = "voice-cancel",
                        )
                    }
                },
            ) {
                ServerRequestFactList(facts)
                Text(
                    text = prompt.reason.ifBlank { "Hermes 请求开启实时语音会话。" },
                    style = typography.bodyMedium,
                    color = colors.onSurface,
                )
                if (prompt.scopes.isNotEmpty() || prompt.capabilities.isEmpty()) {
                    ServerRequestScopeList(
                        title = "语音权限范围",
                        scopes = prompt.scopes,
                        emptyWarning = "服务端未声明具体语音权限范围，请核对后再决定。",
                        tagPrefix = "voice-scope",
                    )
                }
                if (prompt.capabilities.isNotEmpty()) {
                    ServerRequestScopeList(
                        title = "请求能力",
                        scopes = prompt.capabilities,
                        emptyWarning = "",
                        tagPrefix = "voice-capability",
                    )
                }
                if (confirmingAllow) {
                    val total = prompt.scopes.size + prompt.capabilities.size
                    val detail = if (total > 0) "并授予以上 $total 项权限与能力" else "（服务端未列明权限范围）"
                    ServerRequestHighRiskBanner("高风险确认：将开启实时语音会话$detail。")
                }
            }
        }
    }
}
