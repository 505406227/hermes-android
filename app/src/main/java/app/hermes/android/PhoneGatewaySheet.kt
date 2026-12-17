package app.hermes.android

import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.PhoneProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun DashboardSessions.phoneSettingsEntry(): List<SettingsServerEntry> {
    if (!canUsePhone) return emptyList()
    val current =
        account
            ?.api
            ?.phone
            ?.binding
            ?.alive == true
    val origin = phoneOrigin.toString()
    val health = if (current) ServerHealthSnapshot(origin, ServerHealthState.HEALTHY) else null
    return listOf(SettingsServerEntry(origin, "本机", "本机", health, isCurrent = current, signedIn = current))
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
        "system" -> "在本机运行需要 Android 10 或更高版本。"
        "storage" -> "可用空间不足，请至少留出 500 MB。"
        "archive" -> "准备失败，请检查手机剩余空间后重试。"
        "config" -> "未能保存，请检查接口地址、模型名和密钥。"
        "denied" -> "授权已取消。"
        "expired" -> "授权码已过期，请重新登录。"
        "login" -> "登录未完成，请稍后重试。"
        "changed" -> "本机运行环境已更换，请重新连接。"
        "directory" -> "本机已启动，暂时无法读取 Bot。"
        "launch" -> "系统未能启动 Hermes。"
        "timeout" -> "启动时间过长，请重试。"
        "startup", "exited" -> "启动中断，请重试。"
        else -> "本机服务暂时不可用，请重试。"
    }

internal class PhoneEntryDraft {
    var id: String? = null
    var label: String? = null
    var address: String? = null
    var model: String? = null
}

@Composable
internal fun ConnectionHeader(
    local: Boolean,
    enabled: Boolean,
    switch: (() -> Unit)?,
) {
    val inset = (LocalConfiguration.current.screenHeightDp / 7 - 48).coerceIn(0, 88).dp
    Column(
        Modifier.fillMaxWidth().padding(top = inset),
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            LauncherArtwork(52.dp)
            Text("Hermes", color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.headlineMedium)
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
) {
    val source = remember { dashboard.account }
    if (source?.api?.phone != null) {
        AlertDialog(
            onDismissRequest = dashboard::dismissPhone,
            title = { Text("本机") },
            text = { Text("更改服务或停止运行会中断当前任务。") },
            confirmButton = {
                TextButton(onClick = { dashboard.leavePhone(true) }, modifier = Modifier.testTag("local-edit")) {
                    Text("管理模型服务")
                }
            },
            dismissButton = {
                TextButton(onClick = { dashboard.leavePhone(false) }, modifier = Modifier.testTag("local-stop")) {
                    Text("停止运行")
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
    var active by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var details by remember { mutableStateOf(false) }
    var models by remember { mutableStateOf(emptyList<String>()) }
    var reading by remember { mutableStateOf(false) }
    var base by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    // Deliberately excluded from saved instance state, drafts, logs and account exports.
    val secret = remember { TextFieldState() }
    val key = secret.text.toString().trim()

    fun eraseInput() = secret.edit { replace(0, length, "") }
    var authorizing by remember(binding) { mutableStateOf<AccountProvider?>(null) }
    val sensitive = key.isNotEmpty() || authorizing != null
    DisposableEffect(context, sensitive) {
        val window = (context as? android.app.Activity)?.window
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val protect = sensitive && window?.attributes?.flags?.and(flag) == 0
        if (protect) window.addFlags(flag)
        onDispose { if (protect) window.clearFlags(flag) }
    }
    var phase by remember(binding) { mutableStateOf("打开本机配置") }
    var problem by remember(binding) { mutableStateOf<String?>(null) }
    var confirmForget by remember { mutableStateOf(false) }
    val endpoint = PhoneProtocol.endpoint(base)
    val selected = settings?.profiles?.firstOrNull { it.id == active }
    val account = selected?.account
    val reuse = selected?.hasKey == true && endpoint?.toString() == selected.address && key.isEmpty()
    val name = label.trim().ifEmpty { endpoint?.let(PhoneProtocol::label) ?: "自定义" }

    fun pick(item: SavedService?, address: String = PhoneProtocol.OLLAMA) {
        eraseInput()
        problem = null
        active = item?.id.orEmpty()
        base = item?.address ?: address
        label = item?.label.orEmpty()
        model = item?.model ?: if (base == PhoneProtocol.OLLAMA) PhoneProtocol.SUGGESTED_MODEL else ""
        models = emptyList()
        details = base.isEmpty()
        draft?.id = active
        draft?.label = label
        draft?.model = model
        draft?.address = base
    }

    LaunchedEffect(binding, active, base, key, reuse, phase, authorizing) {
        models = emptyList()
        reading = false
        if (authorizing != null || phase.isNotEmpty() || endpoint == null || !PhoneProtocol.validKey(key)) return@LaunchedEffect
        if (account == null && key.isEmpty() && !reuse && base.isNotEmpty() && serviceTemplates.any { it.second == base }) return@LaunchedEffect
        val original = model
        delay(if (account != null || reuse) 80 else 660)
        reading = true
        try {
            val list = binding.discover(active, base, key, reuse)
            models = list
            if (original.isEmpty() && model.isEmpty() && list.isNotEmpty()) {
                model = list.first()
                draft?.model = model
            }
            reading = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A provider can accept chat completions without exposing its catalog.
            reading = false
        }
    }

    suspend fun guarded(block: suspend () -> Unit) {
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
            phase = ""
        }
    }

    suspend fun open() {
        phase = "启动 Hermes"
        val access =
            binding.start {
                phase = if (it == PhoneProtocol.UNPACKING) "准备运行环境" else "启动 Hermes"
            }
        phase = "打开会话"
        dashboard.enterPhone(access, source)
    }

    LaunchedEffect(binding) {
        guarded {
            val saved = binding.bind()
            settings = saved
            if (draft?.address != null && (draft.id.isNullOrEmpty() || saved.profiles.any { it.id == draft.id })) {
                base = draft.address.orEmpty()
                label = draft.label.orEmpty()
                model = draft.model.orEmpty()
                active = draft.id.orEmpty()
                details = base.isBlank()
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
                        phase = "清除配置"
                        guarded {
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
    PhoneEntrySurface(standalone, dashboard::dismissPhone) {
        Column(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (standalone) {
                ConnectionHeader(true, phase.isEmpty()) {
                    focus.clearFocus()
                    dashboard.dismissPhone()
                }
            } else {
                Text("在本机运行", style = MaterialTheme.typography.headlineSmall)
            }
            val provider = authorizing
            if (provider != null) {
                PhoneAccountLogin(
                    provider = provider,
                    signIn = binding::signIn,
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
            } else if (phase.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 68.dp).testTag("local-progress"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(phase)
                }
            } else {
                problem?.let {
                    Text(phoneFailure(it), Modifier.testTag("local-error"), color = MaterialTheme.colorScheme.error)
                }
                if (settings == null || problem in listOf("closed", "changed", "directory")) {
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
                        customize = if (account == null) ({ details = !details }) else null,
                    )
                    if (account == null && details) {
                        OutlinedTextField(
                            value = label,
                            onValueChange = { label = it.take(80); draft?.label = label },
                            label = { Text("名称") },
                            placeholder = { Text(name) },
                            singleLine = true,
                            shape = shape,
                            modifier = Modifier.fillMaxWidth().testTag("local-name"),
                        )
                        OutlinedTextField(
                            value = base,
                            onValueChange = {
                                if (PhoneProtocol.endpoint(it) != endpoint) eraseInput()
                                base = it
                                draft?.address = it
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
                    androidx.compose.runtime.key(active, base) {
                        LocalModelChoice(model, models, reading) {
                            model = it
                            draft?.model = model
                            problem = null
                        }
                    }
                    Button(
                        onClick = {
                            focus.clearFocus()
                            phase = "保存模型配置"
                            scope.launch {
                                guarded {
                                    val current = settings
                                    if (selected == null || selected != current?.profiles?.firstOrNull() ||
                                        key.isNotEmpty() || endpoint.toString() != selected.address ||
                                        model.trim() != selected.model || name != selected.label
                                    ) {
                                        binding.configure(active, name, base, model, key, reuse)
                                        eraseInput()
                                        settings = binding.settings()
                                    }
                                    open()
                                }
                            }
                        },
                        enabled =
                            endpoint != null &&
                                PhoneProtocol.modelId.matches(model.trim()) &&
                                PhoneProtocol.validKey(key) &&
                                (endpoint.host != "ollama.com" || reuse || key.isNotEmpty()),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("local-start"),
                    ) { Text("启动 Hermes") }
                    if (selected != null) {
                        TextButton(onClick = { confirmForget = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("移除这套配置")
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun PhoneEntrySurface(
    standalone: Boolean,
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
            Column(
                Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
                    .imePadding()
                    .padding(vertical = 12.dp),
            ) {
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.Top,
                ) { content() }
                if (!androidx.compose.foundation.layout.WindowInsets.isImeVisible) {
                    TextButton(onClick = { about = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        AboutClientLabel()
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
