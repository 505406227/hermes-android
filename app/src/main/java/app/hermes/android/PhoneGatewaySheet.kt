package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.PhoneProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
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
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LauncherArtwork(36.dp)
            Column {
                Text("Hermes Android", style = MaterialTheme.typography.titleLarge)
                Text(
                    "非官方客户端",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
    val name = label.trim().ifEmpty {
        knownServiceLabel
            ?: endpoint?.let(PhoneProtocol::label)
            ?: "自定义"
    }
    val missing = phoneAddressProblem(endpoint, key, reuse)

    fun pick(item: SavedService?, address: String = PhoneProtocol.OLLAMA) {
        eraseInput()
        problem = null
        val next = if (item != null) {
            form.pickSaved(item)
        } else {
            val templateMode = localServiceTemplates.firstOrNull { it.baseUrl == address }?.apiMode
            form.pickTemplate(address, templateMode)
        }
        updateForm(next)
    }

    suspend fun guarded(initial: PhoneStartupPhase, block: suspend () -> Unit) {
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
        dashboard.enterPhone(access, source)
    }

    fun cancelStart() {
        if (phase?.canCancel != true || dashboard.account !== source) return
        val bindingOnly = phase == PhoneStartupPhase.BIND
        operation?.cancel()
        operation = null
        phase = null
        if (source == null) dashboard.cancelPhoneResume()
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
            if (attempt == 0 && saved.configured && saved.home == dashboard.resumeHome) open()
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
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val resuming = standalone && busy && dashboard.resumeHome != null
            if (!standalone) {
                Text("在本机运行", style = MaterialTheme.typography.headlineSmall)
            } else if (!resuming) {
                ConnectionHeader(true, !busy && authorizing == null) {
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
                PhoneStartupStatus(current, resuming, ::cancelStart)
                val home = settings?.home
                if (source == null && home != null && home == dashboard.resumeHome) {
                    PhoneStartupPreview(home) {
                        binding.alive && dashboard.phoneSheet && dashboard.resumeHome == home && dashboard.account == null
                    }
                }
            } else {
                val error = problem?.let(::phoneFailure)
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
                                val (next, clearSecret) = form.editAddress(it, selected) { url ->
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
                    if (missing != null) {
                        Text(
                            missing,
                            Modifier.testTag("local-requirement"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val catalog = remember(active, endpoint, mode, account) {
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
                                    if (selected == null || targetId != selected.id || selected != current?.profiles?.firstOrNull() ||
                                        key.isNotEmpty() || endpoint.toString() != selected.address ||
                                        model.trim() != selected.model || name != selected.label || mode != selected.apiMode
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

@Composable
internal fun PhoneStartupStatus(
    phase: PhoneStartupPhase,
    resuming: Boolean = false,
    cancel: () -> Unit,
) {
    var waiting by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(12_000)
        waiting = true
    }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(
            Modifier.fillMaxWidth().testTag("local-progress").padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                phase.label,
                Modifier.testTag("local-stage-${phase.name.lowercase()}").semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleMedium,
            )
            if (waiting && phase in setOf(PhoneStartupPhase.UNPACK, PhoneStartupPhase.START, PhoneStartupPhase.VERIFY)) {
                Text(
                    if (resuming) "取消后会保留配置和会话。" else "首次启动可能需要几分钟。取消后会保留配置和会话。",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (phase.canCancel) {
                TextButton(onClick = cancel, modifier = Modifier.testTag("local-cancel")) {
                    Text(if (phase == PhoneStartupPhase.BIND) "取消读取" else "取消启动")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhoneEntrySurface(
    standalone: Boolean,
    showAbout: Boolean,
    leave: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (standalone) {
        var about by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
        if (about) {
            Box(Modifier.fillMaxSize().systemBarsPadding()) { AboutHermes(onBack = { about = false }, signedIn = false) }
            return
        }
        BackHandler(onBack = leave)
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Box(
                Modifier.fillMaxSize().systemBarsPadding().displayCutoutPadding().imePadding(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    Modifier.widthIn(max = 584.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                ) {
                    content()
                    if (showAbout) {
                        TextButton(onClick = { about = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            AboutClientLabel()
                        }
                    }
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
            Column(Modifier.imePadding().verticalScroll(rememberScrollState())) { content() }
        }
    }
}
