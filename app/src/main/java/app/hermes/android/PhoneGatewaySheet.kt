package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.PhoneProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal fun DashboardSessions.phoneSettingsEntry(): List<SettingsServerEntry> {
    val current =
        account
            ?.api
            ?.phone
            ?.binding
            ?.alive == true
    val origin = phoneOrigin.toString()
    val health = if (current) ServerHealthSnapshot(origin, ServerHealthState.HEALTHY) else null
    return listOf(SettingsServerEntry(origin, "本机", "本机", health, isCurrent = current, signedIn = current, isLocal = true))
}

internal fun DashboardSessions.phoneQuickEntry() =
    phoneSettingsEntry().map { SidebarServerQuickOption(it.originKey, it.name, "", it.health, it.isCurrent) }

@Composable
internal fun PhoneServerRow(
    entry: SettingsServerEntry,
    index: Int,
    count: Int,
    open: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().hermesSegmentedCard(index, count).padding(horizontal = 4.dp, vertical = 2.dp)) {
        HermesListRow(
            title = if (entry.isCurrent) "本机" else "在本机运行",
            icon = AppIconName.Server,
            trailingContent = {
                if (entry.isCurrent) {
                    Text("运行中", color = MaterialTheme.colorScheme.primary)
                } else {
                    AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            onClick = open,
        )
    }
}

/** Give port help only if removing the empty port makes the complete address valid. */
internal fun phoneEntryAddressProblem(
    address: String,
    fallback: String,
): String {
    val raw = address.trim()
    val authority = raw.substringAfter("://", "").substringBefore('/')
    if (!authority.endsWith(':')) return fallback
    val host = authority.dropLast(1)
    if (':' in host && !host.endsWith(']')) return fallback
    val corrected = raw.replaceFirst("://$authority", "://$host")
    if (PhoneProtocol.endpoint(corrected) == null) return fallback
    return "冒号后输入端口号，或删除主机名后的冒号。"
}

private fun phoneFailure(reason: String) =
    when (reason) {
        "storage" -> "可用空间不足，请至少留出 500 MB。"
        "archive" -> "准备失败，请检查手机剩余空间后重试。"
        "config" -> "未能保存，请检查接口地址、模型名和密钥。"
        "denied" -> "授权已取消。"
        "expired" -> "授权码已过期，请重新登录。"
        "login" -> "授权未完成。请检查网络，重新选择账号登录。"
        "offline" -> "手机离线。联网后重新选择账号登录。"
        "network_restricted" -> "此应用的网络访问受限。检查系统联网设置后重新登录。"
        "changed" -> "请重新连接本机。"
        "directory" -> "暂时无法打开 Bot，请重新连接。"
        "launch" -> "系统未能启动 Hermes。"
        "timeout" -> "启动时间过长，请重试。"
        "startup", "exited" -> "启动中断，请重试。"
        else -> "本机服务暂时不可用，请重试。"
    }

@Composable
internal fun ConnectionHeader(
    local: Boolean,
    enabled: Boolean,
    switch: (() -> Unit)?,
) {
    ConnectionHeader(local = local, enabled = enabled, onAbout = null, switch = switch)
}

@Composable
internal fun ConnectionHeader(
    local: Boolean,
    enabled: Boolean,
    onAbout: (() -> Unit)?,
    switch: (() -> Unit)?,
) {
    val dimens = HermesDesign.dimens
    val space = dimens.spacing
    val sizes = dimens.sizes
    val styles = HermesDesign.typography
    val colors = HermesDesign.colors
    val fontScale = LocalDensity.current.fontScale
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(space.messageGap),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val avatarSize = sizes.iconButtonCompact
            val stackAvatar = fontScale >= 1.25f && maxWidth < 320.dp
            val identityText: @Composable (Modifier) -> Unit = { textModifier ->
                Column(textModifier) {
                    Text(
                        "Hermes Android",
                        style = styles.titleLarge,
                        color = colors.onSurface,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "非官方客户端",
                        style = styles.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            val identityBlock: @Composable (Modifier) -> Unit = { blockModifier ->
                if (stackAvatar) {
                    Column(blockModifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(space.xs)) {
                        LauncherArtwork(avatarSize)
                        identityText(Modifier.fillMaxWidth())
                    }
                } else {
                    Row(
                        blockModifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(space.md),
                    ) {
                        LauncherArtwork(avatarSize)
                        identityText(Modifier.weight(1f))
                    }
                }
            }
            if (onAbout == null) {
                identityBlock(Modifier.fillMaxWidth())
            } else {
                val hGap = space.sm
                val vGap = space.xs
                Layout(
                    content = {
                        Box { identityBlock(Modifier) }
                        Box {
                            TextButton(
                                onClick = onAbout,
                                enabled = enabled,
                                modifier = Modifier.heightIn(min = sizes.minTouchTarget).testTag("connection-about"),
                            ) {
                                AboutClientLabel()
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { measurables, constraints ->
                    val gapPx = hGap.roundToPx()
                    val wrapGapPx = vGap.roundToPx()
                    val loose = constraints.copy(minWidth = 0, minHeight = 0)
                    val aboutPlaceable = measurables[1].measure(loose)
                    val identityNeeded = measurables[0].maxIntrinsicWidth(Constraints.Infinity)
                    if (!stackAvatar && identityNeeded + gapPx + aboutPlaceable.width <= constraints.maxWidth) {
                        val remaining = (constraints.maxWidth - aboutPlaceable.width - gapPx).coerceAtLeast(0)
                        val identityPlaceable = measurables[0].measure(loose.copy(minWidth = remaining, maxWidth = remaining))
                        val height = maxOf(identityPlaceable.height, aboutPlaceable.height)
                        layout(constraints.maxWidth, height) {
                            identityPlaceable.placeRelative(0, (height - identityPlaceable.height) / 2)
                            aboutPlaceable.placeRelative(
                                constraints.maxWidth - aboutPlaceable.width,
                                (height - aboutPlaceable.height) / 2,
                            )
                        }
                    } else {
                        val fullWidth = constraints.copy(minWidth = constraints.maxWidth, maxWidth = constraints.maxWidth, minHeight = 0)
                        val identityPlaceable = measurables[0].measure(fullWidth)
                        val height = identityPlaceable.height + wrapGapPx + aboutPlaceable.height
                        layout(constraints.maxWidth, height) {
                            identityPlaceable.placeRelative(0, 0)
                            aboutPlaceable.placeRelative(0, identityPlaceable.height + wrapGapPx)
                        }
                    }
                }
            }
        }
        if (switch != null) {
            val index = if (local) 0 else 1
            HermesSegmentedControl(
                options = listOf("本机", "远端"),
                selectedIndex = index,
                onSelect = { if (it != index) switch() },
                modifier = Modifier.fillMaxWidth().testTag("connection-mode"),
                enabled = enabled,
                large = true,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneGatewaySheet(
    dashboard: DashboardSessions,
    draft: PhoneEntryDraft? = null,
    questions: SharedContentInbox? = null,
) {
    val source = remember { dashboard.account }
    if (source?.api?.phone != null) {
        AlertDialog(
            onDismissRequest = dashboard::dismissPhone,
            title = { Text("本机运行中") },
            text = { Text("管理模型服务或停止运行会中断当前任务。会话和配置会保留。") },
            confirmButton = {
                TextButton(onClick = { dashboard.leavePhone(true) }, modifier = Modifier.testTag("local-edit")) {
                    Text("管理模型服务")
                }
            },
            dismissButton = {
                Column {
                    TextButton(onClick = { dashboard.leavePhone(false) }, modifier = Modifier.testTag("local-stop")) {
                        Text("停止运行")
                    }
                    TextButton(onClick = dashboard::dismissPhone) { Text("取消") }
                }
            },
        )
        return
    }
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    val binding = remember(attempt) { PhoneBinding(context) }
    DisposableEffect(binding) {
        onDispose {
            if (dashboard.account
                    ?.api
                    ?.phone
                    ?.binding !== binding
            ) {
                dashboard.clearPhoneStartupHandoff()
                binding.close()
            }
        }
    }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var settings by remember(binding) { mutableStateOf<ProviderSummary?>(null) }
    var form by remember { mutableStateOf(PhoneSetupForm()) }
    val services = rememberPublicServices()
    // Deliberately excluded from saved instance state, drafts, logs and account exports.
    val secret = remember { TextFieldState() }
    val key = secret.text.toString().trim()

    fun eraseInput() = secret.edit { replace(0, length, "") }

    fun updateForm(next: PhoneSetupForm) {
        form = next
        draft?.form = next
    }
    var authorizing by remember(binding) { mutableStateOf<AccountProvider?>(null) }
    ProtectSetupSecrets(key.isNotEmpty() || authorizing != null)
    var phase by remember(binding) { mutableStateOf<PhoneStartupPhase?>(PhoneStartupPhase.BIND) }
    var operation by remember(binding) { mutableStateOf<Job?>(null) }
    val busy = phase != null
    var editingPreview by remember(binding) { mutableStateOf(false) }
    var readyForChat by remember(binding) { mutableStateOf(false) }
    var problem by remember(binding) { mutableStateOf<String?>(null) }
    var confirmForget by remember { mutableStateOf(false) }
    val active = form.active
    val label = form.label
    val details = form.details
    val mode = form.mode
    val base = form.base
    val model = form.model
    val endpoint = PhoneProtocol.endpoint(base)
    val selected = settings?.profiles?.firstOrNull { it.id == active }
    val account = selected?.account
    val reuse = phoneCanReuseKey(selected, endpoint, key)
    val knownServiceLabel = localServiceTemplates.firstOrNull { it.baseUrl == endpoint?.toString() }?.label
    val name =
        label.trim().ifEmpty {
            knownServiceLabel
                ?: endpoint?.let(PhoneProtocol::label)
                ?: "自定义"
        }
    val missing = phoneAddressProblem(endpoint, key, reuse)
    val addressProblem =
        if (account == null && details && endpoint == null && missing != null) {
            phoneEntryAddressProblem(base, missing)
        } else {
            null
        }

    fun pick(
        item: SavedService?,
        address: String = PhoneProtocol.OLLAMA,
    ) {
        eraseInput()
        problem = null
        val next =
            if (item != null) {
                form.pickSaved(item)
            } else {
                val templateMode = localServiceTemplates.firstOrNull { it.baseUrl == address }?.apiMode
                form.pickTemplate(address, templateMode)
            }
        updateForm(next)
    }

    suspend fun guarded(
        initial: PhoneStartupPhase,
        block: suspend () -> Unit,
    ) {
        if (operation != null) return
        val job = currentCoroutineContext().job
        operation = job
        phase = initial
        problem = null
        try {
            block()
        } catch (_: TimeoutCancellationException) {
            problem = "timeout"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: GatewayIssue) {
            problem = failure.reason
        } catch (_: ApiException) {
            problem = "directory"
        } catch (_: Exception) {
            problem = "closed"
        } finally {
            if (operation === job) {
                operation = null
                phase = null
                if (problem != null && dashboard.resumeHome != null) dashboard.cancelPhoneResume()
            }
        }
    }

    suspend fun open() {
        phase = PhoneStartupPhase.START
        val access = binding.start { phase = phoneStartupPhase(it) }
        currentCoroutineContext().ensureActive()
        phase = PhoneStartupPhase.VERIFY
        dashboard.enterPhone(access, source) {
            readyForChat = true
            binding.onLost = { editingPreview = false }
            try {
                if (binding.alive) snapshotFlow { editingPreview }.first { !it }
            } finally {
                binding.onLost = null
                readyForChat = false
            }
        }
    }

    fun cancelStart(openRemote: Boolean = false) {
        if (phase?.canCancel != true || dashboard.account !== source) return
        val bindingOnly = phase == PhoneStartupPhase.BIND
        operation?.cancel()
        operation = null
        phase = null
        dashboard.clearPhoneStartupHandoff()
        if (source == null) {
            if (openRemote) {
                binding.close()
                settings = null
                dashboard.dismissPhone()
                return
            }
            dashboard.cancelPhoneResume()
        }
        if (bindingOnly) {
            binding.close()
            settings = null
        } else {
            phase = PhoneStartupPhase.CANCEL
            scope.launch {
                try {
                    binding.cancelStartup()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Last unbind also closes the worker, including an interrupted directory check.
                } finally {
                    binding.close()
                }
                attempt++
            }
        }
    }

    LaunchedEffect(binding) {
        if (!binding.alive && phase == null) return@LaunchedEffect
        guarded(PhoneStartupPhase.BIND) {
            val saved = binding.bind()
            settings = saved
            val restored = draft?.form
            if (restored != null && (restored.active.isEmpty() || saved.profiles.any { it.id == restored.active })) {
                updateForm(restored)
            } else {
                pick(saved.profiles.firstOrNull())
            }
            if (attempt == 0 && saved.configured && saved.home == dashboard.resumeHome) {
                open()
            } else {
                dashboard.clearPhoneStartupHandoff()
            }
        }
    }

    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("移除 $name？") },
            text = { Text(if (account == null) "将删除这套配置和密钥，保留会话。" else "将退出本机上的 $name，保留会话。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmForget = false
                    scope.launch {
                        guarded(PhoneStartupPhase.FORGET) {
                            binding.forget(active)
                            settings = binding.settings()
                            pick(settings?.profiles?.firstOrNull())
                        }
                    }
                }) { Text("清除") }
            },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("取消") } },
        )
    }

    val standalone = source == null
    PhoneEntrySurface(
        standalone = standalone,
        showAbout = !busy && authorizing == null,
        leave = {
            when {
                authorizing != null -> authorizing = null
                phase != null -> cancelStart()
                else -> dashboard.dismissPhone()
            }
        },
    ) { openAbout ->
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val resuming = standalone && busy && dashboard.resumeHome != null
            if (!standalone) {
                Text("在本机运行", style = MaterialTheme.typography.headlineSmall)
            } else if (!resuming) {
                ConnectionHeader(
                    local = true,
                    enabled = !busy && authorizing == null,
                    onAbout =
                        openAbout?.let { open ->
                            {
                                focus.clearFocus()
                                open()
                            }
                        },
                ) {
                    focus.clearFocus()
                    dashboard.dismissPhone()
                }
            }
            val provider = authorizing
            if (provider != null) {
                PhoneAccountLogin(
                    provider = provider,
                    signIn = { service, onCode ->
                        val target = service.serviceTarget(ServiceAction.CONNECT)

                        fun accessFailure(issue: ServiceIssue) =
                            GatewayIssue(if (issue == ServiceIssue.APP_RESTRICTED) "network_restricted" else "offline")
                        services.network.accessIssue?.let { throw accessFailure(it) }
                        val observation = services.begin(target)
                        try {
                            binding.signIn(service, onCode).also { observation.success() }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: GatewayIssue) {
                            val issue = services.network.accessIssue
                            when {
                                issue != null -> {
                                    observation.failure(issue)
                                    throw accessFailure(issue)
                                }
                                failure.reason in listOf("expired", "denied") -> observation.failure(ServiceIssue.AUTHENTICATION)
                                else -> observation.unknown()
                            }
                            throw failure
                        }
                    },
                    approved = { id ->
                        val saved = binding.settings()
                        val profile = saved.profiles.single { it.id == id && it.account == provider }
                        settings = saved
                        pick(profile)
                        authorizing = null
                    },
                    failed = {
                        authorizing = null
                        problem = it
                    },
                    cancel = { authorizing = null },
                )
            } else if (busy) {
                val current = phase ?: return@Column
                PhoneStartupStatus(current, resuming, readyForChat) { cancelStart() }
                val previewHome =
                    if (source == null) {
                        val expected = dashboard.resumeHome?.takeIf(PhoneProtocol.instance::matches)
                        val bound = settings?.home
                        if (expected != null && (bound == null || bound == expected)) expected else null
                    } else {
                        null
                    }
                if (previewHome != null) {
                    PhoneStartupPreview(
                        home = previewHome,
                        authorized = { dashboard.phoneStartupBots?.contains(it) != false },
                        // Never stamp a provider-list head onto an arbitrary Bot or session preview.
                        configuredModel = null,
                        canSwitchRemote = current.canCancel,
                        onSwitchRemote = { cancelStart(openRemote = true) },
                        questions = questions,
                        onHandoffChanged = { handoff ->
                            editingPreview = handoff?.editing == true
                            dashboard.updatePhoneStartupHandoff(handoff)
                        },
                        onEnterChat =
                            if (readyForChat) {
                                {
                                    focus.clearFocus()
                                    editingPreview = false
                                }
                            } else {
                                null
                            },
                    ) {
                        phase != null &&
                            dashboard.phoneSheet &&
                            dashboard.account == null &&
                            dashboard.resumeHome == previewHome &&
                            (settings == null || (settings?.home == previewHome && binding.alive))
                    }
                }
            } else {
                val error =
                    problem?.let(::phoneFailure)
                        ?: "本机服务已停止。请重新启动。".takeIf { dashboard.lostPhone }
                if (error != null) {
                    Text(
                        error,
                        Modifier.testTag("local-error").semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (settings == null || problem in listOf("closed", "changed")) {
                    TextButton(onClick = { attempt++ }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("重新连接")
                    }
                } else {
                    val shape = MaterialTheme.shapes.large
                    PhoneAccountMenu(account) {
                        focus.clearFocus()
                        problem = null
                        authorizing = it
                    }
                    ServiceChoice(
                        settings?.profiles.orEmpty(),
                        active,
                        name,
                        choose = { pick(it) },
                        create = { pick(null, it) },
                        customize = if (account == null) ({ updateForm(form.toggleDetails()) }) else null,
                    )
                    if (account == null && details) {
                        OutlinedTextField(
                            value = label,
                            onValueChange = { updateForm(form.editLabel(it)) },
                            label = { Text("名称") },
                            placeholder = { Text(name) },
                            singleLine = true,
                            shape = shape,
                            modifier = Modifier.fillMaxWidth().testTag("local-name"),
                        )
                        OutlinedTextField(
                            value = base,
                            onValueChange = {
                                val (next, clearSecret) =
                                    form.editAddress(it, selected) { url ->
                                        localServiceTemplates.firstOrNull { template -> template.baseUrl == url.toString() }?.apiMode
                                    }
                                if (clearSecret) eraseInput()
                                updateForm(next)
                                problem = null
                            },
                            label = { Text("服务地址") },
                            placeholder = { Text("https://example.com/v1") },
                            singleLine = true,
                            isError = base.isNotEmpty() && endpoint == null,
                            supportingText =
                                addressProblem?.let { message ->
                                    { Text(message, Modifier.testTag("local-requirement")) }
                                },
                            shape = shape,
                            modifier = Modifier.fillMaxWidth().testTag("local-url"),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                        )
                        PhoneProtocolChoice(mode) {
                            updateForm(form.editMode(it))
                            problem = null
                        }
                    }
                    if (endpoint != null) {
                        Text(
                            phoneReceiverNotice(
                                endpoint = endpoint,
                                account = account,
                                serviceLabel = knownServiceLabel,
                                sendsKey = key.isNotEmpty() || reuse || endpoint.host == "ollama.com",
                            ),
                            Modifier.testTag("local-receiver"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (account == null) {
                        OutlinedSecureTextField(
                            state = secret,
                            label = { Text(if (reuse) "API 密钥 · 已保存" else "API 密钥") },
                            shape = shape,
                            textObfuscationMode = TextObfuscationMode.Hidden,
                            modifier = Modifier.fillMaxWidth().testTag("local-key"),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        )
                    }
                    if (missing != null && addressProblem == null) {
                        Text(
                            missing,
                            Modifier.testTag("local-requirement"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val catalog =
                        remember(active, endpoint, mode, account) {
                            account?.serviceTarget(ServiceAction.DISCOVER) ?: catalogTarget(active, endpoint, mode)
                        }
                    val catalogState = rememberServiceState(services, catalog)
                    val disabled = phoneStartRequirement(missing, model, catalogState.issue)
                    // A correction invalidates a refusal for the previous secret only. Respect rate limits.
                    var ready by remember(catalog) { mutableStateOf(false) }
                    LaunchedEffect(catalog, key) {
                        if (ready && services.state(catalog).issue in setOf(ServiceIssue.AUTHENTICATION, ServiceIssue.PERMISSION)) {
                            services.forget(catalog)
                        }
                        ready = true
                    }
                    androidx.compose.runtime.key(binding, active, endpoint, mode, key, reuse) {
                        PhoneModelPicker(
                            services = services,
                            target = catalog,
                            model = model,
                            usable = missing == null,
                            onChange = {
                                updateForm(form.editModel(it))
                                problem = null
                            },
                            discover = {
                                binding.discover(phoneDiscoverProfileId(selected, endpoint, key, reuse), base, key, reuse, mode)
                            },
                        )
                    }
                    if (disabled != null && missing == null) {
                        Text(
                            disabled,
                            Modifier.testTag("local-requirement"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Button(
                        onClick = {
                            focus.clearFocus()
                            scope.launch {
                                guarded(PhoneStartupPhase.CONFIGURE) {
                                    val current = settings
                                    val targetId = phoneConfigureProfileId(active, selected, endpoint, key)
                                    if (selected == null ||
                                        targetId != selected.id ||
                                        selected != current?.profiles?.firstOrNull() ||
                                        key.isNotEmpty() ||
                                        endpoint.toString() != selected.address ||
                                        model.trim() != selected.model ||
                                        name != selected.label ||
                                        mode != selected.apiMode
                                    ) {
                                        binding.configure(targetId, name, base, model, key, reuse, mode)
                                        eraseInput()
                                        settings = binding.settings()
                                        pick(settings?.profiles?.firstOrNull())
                                    }
                                    open()
                                }
                            }
                        },
                        enabled = disabled == null,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("local-start"),
                    ) { Text(if (problem == null) "启动 Hermes" else "重试启动") }
                    if (selected != null && endpoint?.toString() == selected.address) {
                        TextButton(onClick = { confirmForget = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("移除这套配置")
                        }
                    }
                }
                if (standalone) FirstQuestion(questions)
            }
        }
    }
}

internal fun phoneStartupStatusNote(
    phase: PhoneStartupPhase,
    resuming: Boolean,
    readyForChat: Boolean,
): String =
    when {
        readyForChat -> "返回仍保留配置和会话。"
        phase == PhoneStartupPhase.UNPACK && !resuming -> "首次启动较慢，取消保留配置和会话。"
        phase == PhoneStartupPhase.CONFIGURE -> "保存后将立即启动本机服务。"
        phase == PhoneStartupPhase.FORGET -> "本机会话记录会保留。"
        phase == PhoneStartupPhase.CANCEL -> "配置和会话会保留在本机。"
        else -> "取消后会保留配置和会话。"
    }

@Composable
internal fun PhoneStartupStatus(
    phase: PhoneStartupPhase,
    resuming: Boolean = false,
    readyForChat: Boolean = false,
    onEnterChat: (() -> Unit)? = null,
    cancel: () -> Unit,
) {
    val colors = HermesDesign.colors
    val dimens = HermesDesign.dimens
    val space = dimens.spacing
    val sizes = dimens.sizes
    val styles = HermesDesign.typography
    val headline = if (readyForChat) "本机已就绪" else phase.label
    val note = phoneStartupStatusNote(phase, resuming, readyForChat)
    val showCancel = phase.canCancel || readyForChat
    val showEnter = readyForChat && onEnterChat != null

    Surface(
        shape = HermesDesign.shapes.large,
        color = colors.surfaceContainerLow,
    ) {
        val hGap = space.sm
        val actionGap = space.xs
        val vGap = space.xs
        val minRowHeight = sizes.minTouchTarget
        Layout(
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(space.xxs)) {
                    Text(
                        headline,
                        Modifier
                            .testTag("local-stage-${phase.name.lowercase()}")
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        style = styles.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (readyForChat) colors.primary else colors.onSurface,
                    )
                    Text(
                        note,
                        Modifier.testTag("local-progress-note"),
                        style = styles.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                if (showCancel) {
                    TextButton(
                        onClick = cancel,
                        contentPadding = PaddingValues(horizontal = space.sm, vertical = space.xs),
                        colors =
                            ButtonDefaults.textButtonColors(
                                contentColor = if (readyForChat) colors.onSurfaceVariant else colors.primary,
                            ),
                        modifier = Modifier.heightIn(min = minRowHeight).testTag("local-cancel"),
                    ) {
                        Text(
                            when {
                                readyForChat -> "返回配置"
                                phase == PhoneStartupPhase.BIND -> "取消读取"
                                else -> "取消启动"
                            },
                            style = styles.labelLarge,
                        )
                    }
                }
                if (showEnter) {
                    Button(
                        onClick = onEnterChat,
                        contentPadding = PaddingValues(horizontal = space.md, vertical = space.xs),
                        colors =
                            ButtonDefaults.buttonColors(
                                containerColor = colors.primary,
                                contentColor = colors.onPrimary,
                            ),
                        modifier = Modifier.heightIn(min = minRowHeight).testTag("local-status-enter"),
                    ) {
                        Text("进入对话", style = styles.labelLarge)
                    }
                }
            },
            modifier =
                Modifier
                    .fillMaxWidth()
                    .testTag("local-progress")
                    .padding(horizontal = space.lg, vertical = space.sm),
        ) { measurables, constraints ->
            val gapPx = hGap.roundToPx()
            val actionGapPx = actionGap.roundToPx()
            val wrapGapPx = vGap.roundToPx()
            val minHeightPx = minRowHeight.roundToPx()
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            var nextIdx = 1
            val cancelPlaceable = if (showCancel) measurables[nextIdx++].measure(loose) else null
            val enterPlaceable = if (showEnter) measurables[nextIdx].measure(loose) else null
            val actionsInline =
                cancelPlaceable == null ||
                    enterPlaceable == null ||
                    cancelPlaceable.width + actionGapPx + enterPlaceable.width <= constraints.maxWidth
            val actionsWidth =
                when {
                    cancelPlaceable != null && enterPlaceable != null ->
                        if (actionsInline) {
                            cancelPlaceable.width + actionGapPx + enterPlaceable.width
                        } else {
                            maxOf(cancelPlaceable.width, enterPlaceable.width)
                        }
                    cancelPlaceable != null -> cancelPlaceable.width
                    enterPlaceable != null -> enterPlaceable.width
                    else -> 0
                }
            val actionsHeight =
                when {
                    cancelPlaceable != null && enterPlaceable != null ->
                        if (actionsInline) {
                            maxOf(cancelPlaceable.height, enterPlaceable.height)
                        } else {
                            enterPlaceable.height + wrapGapPx + cancelPlaceable.height
                        }
                    cancelPlaceable != null -> cancelPlaceable.height
                    enterPlaceable != null -> enterPlaceable.height
                    else -> 0
                }
            val hasActions = actionsWidth > 0
            val textNeeded = measurables[0].maxIntrinsicWidth(constraints.maxHeight)

            fun androidx.compose.ui.layout.Placeable.PlacementScope.placeActions(
                topY: Int,
                rowHeight: Int,
            ) {
                if (cancelPlaceable != null && enterPlaceable != null) {
                    if (actionsInline) {
                        val startX = (constraints.maxWidth - actionsWidth).coerceAtLeast(0)
                        cancelPlaceable.placeRelative(startX, topY + (rowHeight - cancelPlaceable.height) / 2)
                        enterPlaceable.placeRelative(
                            startX + cancelPlaceable.width + actionGapPx,
                            topY + (rowHeight - enterPlaceable.height) / 2,
                        )
                    } else {
                        enterPlaceable.placeRelative((constraints.maxWidth - enterPlaceable.width).coerceAtLeast(0), topY)
                        cancelPlaceable.placeRelative(
                            (constraints.maxWidth - cancelPlaceable.width).coerceAtLeast(0),
                            topY + enterPlaceable.height + wrapGapPx,
                        )
                    }
                } else {
                    val only = cancelPlaceable ?: enterPlaceable ?: return
                    only.placeRelative((constraints.maxWidth - only.width).coerceAtLeast(0), topY + (rowHeight - only.height) / 2)
                }
            }

            if (!hasActions || (actionsInline && textNeeded + gapPx + actionsWidth <= constraints.maxWidth)) {
                val textMaxWidth = if (hasActions) (constraints.maxWidth - actionsWidth - gapPx).coerceAtLeast(0) else constraints.maxWidth
                val textPlaceable = measurables[0].measure(loose.copy(minWidth = textMaxWidth, maxWidth = textMaxWidth))
                val height = maxOf(minHeightPx, textPlaceable.height, actionsHeight)
                layout(constraints.maxWidth, height) {
                    textPlaceable.placeRelative(0, (height - textPlaceable.height) / 2)
                    if (hasActions) placeActions(0, height)
                }
            } else {
                val fullWidth = constraints.copy(minWidth = constraints.maxWidth, maxWidth = constraints.maxWidth, minHeight = 0)
                val textPlaceable = measurables[0].measure(fullWidth)
                val height = maxOf(minHeightPx, textPlaceable.height + wrapGapPx + actionsHeight)
                layout(constraints.maxWidth, height) {
                    textPlaceable.placeRelative(0, 0)
                    placeActions(textPlaceable.height + wrapGapPx, actionsHeight)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneEntrySurface(
    standalone: Boolean,
    showAbout: Boolean,
    leave: () -> Unit,
    links: ProjectLinks = rememberProjectLinks(),
    content: @Composable (openAbout: (() -> Unit)?) -> Unit,
) {
    if (standalone) {
        var about by androidx.compose.runtime.saveable
            .rememberSaveable { mutableStateOf(false) }
        if (about) {
            Box(Modifier.fillMaxSize().systemBarsPadding().displayCutoutPadding()) {
                AboutHermes(onBack = { about = false }, signedIn = false, links = links)
            }
            return
        }
        BackHandler(onBack = leave)
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Box(
                Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
                    .displayCutoutPadding()
                    .imePadding(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    Modifier
                        .widthIn(max = 584.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 8.dp),
                ) {
                    content { if (showAbout) about = true }
                }
            }
        }
    } else {
        ModalBottomSheet(
            onDismissRequest = leave,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
            properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn),
        ) {
            Column(Modifier.imePadding().verticalScroll(rememberScrollState())) { content(null) }
        }
    }
}
