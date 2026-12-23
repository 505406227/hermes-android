package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.CatalogFailure
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl

internal data class PhoneSetupForm(
    val active: String = "",
    val label: String = "",
    val base: String = "",
    val model: String = "",
    val mode: String = Provider.API_MODE_CHAT_COMPLETIONS,
    val details: Boolean = false,
    val manualModel: Boolean = false,
    val manualLabel: Boolean = false,
) {
    fun pickSaved(item: SavedService): PhoneSetupForm =
        PhoneSetupForm(
            active = item.id,
            label = item.label,
            base = item.address,
            model = item.model,
            mode = item.apiMode,
            details = item.address.isEmpty(),
        )

    fun pickTemplate(
        address: String = PhoneProtocol.OLLAMA,
        templateApiMode: String? = null,
    ): PhoneSetupForm {
        val keepModel = manualModel && model.isNotBlank()
        val nextModel =
            when {
                keepModel -> model
                address == PhoneProtocol.OLLAMA -> PhoneProtocol.SUGGESTED_MODEL
                else -> ""
            }
        val nextMode =
            templateApiMode
                ?: PhoneProtocol.endpoint(address)?.let(Provider::detectApiMode)
                ?: Provider.API_MODE_CHAT_COMPLETIONS
        return PhoneSetupForm(
            base = address,
            model = nextModel,
            mode = nextMode,
            details = address.isEmpty(),
            manualModel = keepModel,
        )
    }

    fun editAddress(
        nextBase: String,
        selected: SavedService?,
        templateApiMode: (HttpUrl) -> String? = { null },
    ): Pair<PhoneSetupForm, Boolean> {
        val currentEndpoint = PhoneProtocol.endpoint(base)
        val nextEndpoint = PhoneProtocol.endpoint(nextBase)
        val endpointChanged = nextEndpoint != currentEndpoint
        val leftSaved = selected != null && nextEndpoint != null && nextEndpoint.toString() != selected.address
        val clearModel =
            !manualModel &&
                (
                    leftSaved ||
                        (
                            selected == null &&
                                (nextBase.isBlank() || (nextEndpoint != null && nextEndpoint.toString() != PhoneProtocol.OLLAMA))
                        )
                )
        val nextMode =
            if (endpointChanged) {
                if (!leftSaved && selected != null && nextEndpoint?.toString() == selected.address) {
                    selected.apiMode
                } else {
                    nextEndpoint?.let { templateApiMode(it) ?: Provider.detectApiMode(it) }
                        ?: Provider.API_MODE_CHAT_COMPLETIONS
                }
            } else {
                mode
            }
        return copy(
            active = if (leftSaved) "" else active,
            label = if (leftSaved && !manualLabel) "" else label,
            base = nextBase,
            model = if (clearModel) "" else model,
            mode = nextMode,
        ) to endpointChanged
    }

    fun editModel(nextModel: String): PhoneSetupForm = copy(model = nextModel, manualModel = true)

    fun editLabel(nextLabel: String): PhoneSetupForm = copy(label = nextLabel.take(80), manualLabel = true)

    fun editMode(nextMode: String): PhoneSetupForm = copy(mode = nextMode)

    fun toggleDetails(): PhoneSetupForm = copy(details = !details)
}

/** Only the setup step and non-secret fields can leave this screen. Never save a raw URL or key. */
internal class PhoneEntryDraft(
    var form: PhoneSetupForm? = null,
) {
    fun snapshot(): List<String> {
        val current = form ?: return emptyList()
        val root = PhoneProtocol.endpoint(current.base)?.toString()
        val safeId = if (root != null) current.active.takeIf(PhoneProtocol.instance::matches).orEmpty() else ""
        val safeLabel =
            (if (root != null || current.manualLabel) current.label else "")
                .filterNot(Char::isISOControl)
                .take(80)
        val safeModel =
            (if (root != null || current.manualModel) current.model else "")
                .takeIf(PhoneProtocol.modelId::matches)
                .orEmpty()
        val keepWithoutEndpoint =
            (current.base.isBlank() && current.active.isEmpty()) ||
                current.details ||
                safeLabel.isNotEmpty() ||
                safeModel.isNotEmpty()
        if (root == null && !keepWithoutEndpoint) return emptyList()
        return listOf(
            safeId,
            safeLabel,
            root.orEmpty(),
            safeModel,
            Provider.normalizeApiMode(current.mode),
            (current.details || root == null).toString(),
            current.manualModel.toString(),
            current.manualLabel.toString(),
        )
    }

    companion object {
        fun restore(fields: List<String>): PhoneEntryDraft {
            val restored =
                if (fields.size >= 6) {
                    val id = fields[0]
                    val address = fields[2]
                    val model = fields[3]
                    PhoneSetupForm(
                        active = id,
                        label = fields[1],
                        base = address,
                        model = model,
                        mode = Provider.normalizeApiMode(fields[4]),
                        details = address.isBlank() || fields[5].toBoolean(),
                        manualModel =
                            fields.getOrNull(6)?.toBoolean()
                                ?: (
                                    id.isEmpty() &&
                                        model.isNotBlank() &&
                                        !(address == PhoneProtocol.OLLAMA && model == PhoneProtocol.SUGGESTED_MODEL)
                                ),
                        manualLabel = fields.getOrNull(7)?.toBoolean() ?: (id.isEmpty() && fields[1].isNotEmpty()),
                    )
                } else {
                    null
                }
            return PhoneEntryDraft(restored)
        }

        val Saver =
            listSaver<PhoneEntryDraft, String>(
                save = { it.snapshot() },
                restore = ::restore,
            )
    }
}

internal enum class PhoneStartupPhase(
    val label: String,
    val canCancel: Boolean = true,
) {
    BIND("正在读取本机配置"),
    CONFIGURE("正在保存模型服务", false),
    FORGET("正在移除配置", false),
    UNPACK("正在准备本机运行环境"),
    START("正在启动本机服务"),
    CANCEL("正在停止本机服务", false),
    VERIFY("正在连接本机 Bot"),
}

internal fun phoneStartupPhase(state: String): PhoneStartupPhase =
    when (state) {
        PhoneProtocol.UNPACKING -> PhoneStartupPhase.UNPACK
        else -> PhoneStartupPhase.START
    }

internal fun phoneCanReuseKey(
    selected: SavedService?,
    endpoint: HttpUrl?,
    key: String,
): Boolean = selected?.hasKey == true && endpoint != null && endpoint.toString() == selected.address && key.isEmpty()

internal fun phoneConfigureProfileId(
    active: String,
    selected: SavedService?,
    endpoint: HttpUrl?,
    key: String,
): String {
    if (selected == null || active != selected.id || endpoint == null) return ""
    if (endpoint.toString() != selected.address) return ""
    if (selected.account != null && key.isNotEmpty()) return ""
    return active
}

internal fun phoneDiscoverProfileId(
    selected: SavedService?,
    endpoint: HttpUrl?,
    key: String,
    reuse: Boolean,
): String =
    when {
        selected == null || endpoint == null -> ""
        reuse -> selected.id
        selected.account != null && key.isEmpty() && endpoint.toString() == selected.address -> selected.id
        else -> ""
    }

internal fun phoneAddressProblem(
    endpoint: HttpUrl?,
    key: String,
    reuse: Boolean,
): String? =
    when {
        endpoint == null -> "输入 HTTPS 服务地址。地址中不要包含密钥。"
        !PhoneProtocol.validKey(key) -> "请检查密钥中是否有空格或多余字符。"
        endpoint.host == "ollama.com" && !reuse && key.isEmpty() -> "输入 Ollama Cloud 的 API 密钥，或选择其他服务。"
        else -> null
    }

internal fun phoneStartRequirement(
    addressProblem: String?,
    model: String,
    networkIssue: ServiceIssue? = null,
): String? =
    addressProblem ?: when {
        model.isBlank() ->
            when (networkIssue) {
                ServiceIssue.OFFLINE, ServiceIssue.APP_RESTRICTED -> "输入模型名后可先准备本机，对话仍需联网。"
                else -> "选择模型或输入模型名。"
            }
        !PhoneProtocol.modelId.matches(model.trim()) -> "请检查模型名。不要输入空格。"
        else -> null
    }

internal fun phoneReceiverNotice(
    endpoint: HttpUrl,
    account: AccountProvider?,
    serviceLabel: String?,
    sendsKey: Boolean,
): String {
    val recipient = account?.label ?: serviceLabel?.takeIf { it.isNotBlank() } ?: endpoint.host
    val payload =
        when {
            account != null -> "对话"
            sendsKey -> "密钥和对话"
            else -> "对话"
        }
    return "Hermes 在本机运行。${payload}发给 $recipient：\n$endpoint"
}

internal fun phoneModelPickerHint(
    loading: Boolean,
    issue: ServiceIssue?,
    usable: Boolean,
    model: String,
    result: String?,
): String? =
    when {
        loading -> "正在读取模型列表"
        issue == ServiceIssue.OFFLINE -> offlinePickerHint("当前离线", usable, model)
        issue == ServiceIssue.APP_RESTRICTED -> offlinePickerHint("此应用联网受限", usable, model)
        else -> result
    }

private fun offlinePickerHint(
    prefix: String,
    usable: Boolean,
    model: String,
): String =
    when {
        !usable -> "$prefix，无法读取列表。"
        model.isBlank() || !PhoneProtocol.modelId.matches(model.trim()) -> "$prefix，无法读取列表。"
        else -> "$prefix，无法读取列表。可先启动本机，对话仍需联网。"
    }

private val protocolNames =
    mapOf(
        Provider.API_MODE_CHAT_COMPLETIONS to "Chat Completions",
        Provider.API_MODE_CODEX_RESPONSES to "Responses",
        Provider.API_MODE_ANTHROPIC_MESSAGES to "Messages",
    )

@Composable
internal fun PhoneProtocolChoice(
    mode: String,
    choose: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, modifier = Modifier.testTag("local-protocol")) {
            Text("接口 · ${protocolNames[mode]}")
            AppIcon(AppIconName.ChevronDown, size = 18.dp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            protocolNames.forEach { (option, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    trailingIcon = { if (mode == option) AppIcon(AppIconName.Check) },
                    onClick = {
                        open = false
                        choose(option)
                    },
                )
            }
        }
    }
}

internal fun AccountProvider.serviceTarget(action: ServiceAction): ServiceTarget {
    val id =
        when (this) {
            AccountProvider.Codex -> ServiceId.ACCOUNT_OPENAI_CODEX
            AccountProvider.Nous -> ServiceId.ACCOUNT_NOUS
            AccountProvider.MiniMax -> ServiceId.ACCOUNT_MINIMAX_OAUTH
            AccountProvider.Grok -> ServiceId.ACCOUNT_XAI_OAUTH
        }
    return ServiceTarget.phone(id, action)
}

internal fun catalogTarget(
    providerId: String,
    endpoint: HttpUrl?,
    mode: String,
) = ServiceTarget.phone(
    ServiceId.MODEL_DISCOVERY,
    ServiceAction.DISCOVER,
    ServiceScope.of(providerId, endpoint?.host, endpoint?.port?.toString(), endpoint?.encodedPath, mode),
)

internal fun catalogProblem(issue: ServiceIssue?): String =
    when (issue) {
        ServiceIssue.AUTHENTICATION -> "模型服务未接受凭据。检查密钥或重新登录。"
        ServiceIssue.PERMISSION -> "账号无权读取列表。请检查模型权限。"
        ServiceIssue.UNSUPPORTED, ServiceIssue.INVALID_RESPONSE -> "读不到模型列表。检查接口，或输入模型名。"
        else -> connectionProblem(issue)
    }

/** Explicit read only. Typing, changing a credential, resuming or reconnecting must never send it. */
@Composable
internal fun PhoneModelPicker(
    services: ServiceAvailability,
    target: ServiceTarget,
    model: String,
    usable: Boolean,
    onChange: (String) -> Unit,
    discover: suspend () -> List<String>,
) {
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val state = rememberServiceState(services, target)
    val retry = rememberServerRetryHint(state.retryAtMs)
    val admitted = services.shouldCheck(target, manual = true)
    var request by remember { mutableStateOf<Job?>(null) }
    var models by remember { mutableStateOf(emptyList<String>()) }
    var result by remember { mutableStateOf<String?>(null) }

    fun cancel() {
        request?.cancel()
        request = null
        result = null
    }

    DisposableEffect(Unit) { onDispose { request?.cancel() } }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        LocalModelChoice(model, models, request != null, onChange)
        TextButton(
            onClick = {
                focus.clearFocus()
                if (request != null) {
                    cancel()
                } else if (usable && services.shouldCheck(target, manual = true)) {
                    result = null
                    request =
                        scope.launch(start = CoroutineStart.LAZY) {
                            val route = services.routeEpoch
                            val attempt = services.begin(target)
                            try {
                                val received = discover().distinct()
                                ensureActive()
                                if (request !== coroutineContext.job) return@launch
                                if (route != services.routeEpoch) {
                                    result = "网络已变化。请重新读取列表。"
                                    return@launch
                                }
                                models = received
                                if (received.isEmpty()) {
                                    attempt.partial(ServiceIssue.INVALID_RESPONSE)
                                    result = "列表为空。请输入模型名。"
                                } else {
                                    attempt.success()
                                    result = "可选择 ${received.size} 个模型。首次发送时验证对话权限。"
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: CatalogFailure) {
                                ensureActive()
                                attempt.failure(failure.issue, failure.retryAfterMs)
                                result = if (route == services.routeEpoch) catalogProblem(failure.issue) else "网络已变化。请重新读取列表。"
                            } catch (_: Exception) {
                                ensureActive()
                                attempt.unknown()
                                result = "本机未能读取列表。重试或输入模型名。"
                            } finally {
                                if (request === coroutineContext.job) request = null
                            }
                        }
                    request?.start()
                }
            },
            enabled = request != null || usable && admitted,
            modifier = Modifier.heightIn(min = 48.dp).testTag("local-discover"),
        ) {
            Text(
                when {
                    request != null -> "取消读取"
                    !admitted && retry != null -> retry
                    models.isNotEmpty() -> "刷新模型列表"
                    else -> "读取模型列表"
                },
            )
        }
        val description =
            phoneModelPickerHint(
                loading = request != null,
                issue = state.issue,
                usable = usable,
                model = model,
                result = result,
            )
        if (description != null) {
            Text(
                description,
                Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
