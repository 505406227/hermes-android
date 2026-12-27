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
    BIND("正在准备本机设置"),
    CONFIGURE("正在保存模型服务", false),
    FORGET("正在移除配置", false),
    UNPACK("首次准备运行环境"),
    START("正在启动本机服务"),
    CANCEL("正在停止本机服务", false),
    VERIFY("正在连接本机对话"),
    ;

    fun label(locale: HermesLocale): String =
        when (locale) {
            HermesLocale.EN ->
                when (this) {
                    BIND -> "Preparing local setup"
                    CONFIGURE -> "Saving model provider"
                    FORGET -> "Removing setup"
                    UNPACK -> "Preparing local runtime"
                    START -> "Starting local service"
                    CANCEL -> "Stopping local service"
                    VERIFY -> "Connecting local chat"
                }
            HermesLocale.AR ->
                when (this) {
                    BIND -> "جارٍ تجهيز الإعداد المحلي"
                    CONFIGURE -> "جارٍ حفظ مزوّد النموذج"
                    FORGET -> "جارٍ إزالة الإعداد"
                    UNPACK -> "جارٍ تجهيز بيئة التشغيل لأول مرة"
                    START -> "جارٍ تشغيل الخدمة المحلية"
                    CANCEL -> "جارٍ إيقاف الخدمة المحلية"
                    VERIFY -> "جارٍ الاتصال بالمحادثة المحلية"
                }
            else -> label
        }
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
    locale: HermesLocale = HermesLocale.ZH_CN,
): String? =
    when (locale) {
        HermesLocale.EN ->
            when {
                endpoint == null -> "Enter an HTTPS service URL. Do not include your API key in the URL."
                !PhoneProtocol.validKey(key) -> "Check the API key for spaces or unexpected characters."
                endpoint.host == "ollama.com" && !reuse && key.isEmpty() ->
                    "Enter an API key for Ollama Cloud, or choose another provider."
                else -> null
            }
        HermesLocale.AR ->
            when {
                endpoint == null -> "أدخل عنوان خدمة HTTPS. لا تضع مفتاح API داخل العنوان."
                !PhoneProtocol.validKey(key) -> "تحقّق من خلو مفتاح API من المسافات أو الأحرف الزائدة."
                endpoint.host == "ollama.com" && !reuse && key.isEmpty() ->
                    "أدخل مفتاح API لخدمة Ollama Cloud، أو اختر مزوّدًا آخر."
                else -> null
            }
        else ->
            when {
                endpoint == null -> "输入 HTTPS 服务地址。地址中不要包含密钥。"
                !PhoneProtocol.validKey(key) -> "请检查密钥中是否有空格或多余字符。"
                endpoint.host == "ollama.com" && !reuse && key.isEmpty() -> "输入 Ollama Cloud 的 API 密钥，或选择其他服务。"
                else -> null
            }
    }

internal fun phoneStartRequirement(
    addressProblem: String?,
    model: String,
    networkIssue: ServiceIssue? = null,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String? =
    addressProblem ?: when (locale) {
        HermesLocale.EN ->
            when {
                model.isBlank() ->
                    when (networkIssue) {
                        ServiceIssue.OFFLINE, ServiceIssue.APP_RESTRICTED ->
                            "Enter a model name to prepare local setup. Chat still requires internet."
                        else -> "Choose a model or enter a model name."
                    }
                !PhoneProtocol.modelId.matches(model.trim()) -> "Check the model name. Do not include spaces."
                else -> null
            }
        HermesLocale.AR ->
            when {
                model.isBlank() ->
                    when (networkIssue) {
                        ServiceIssue.OFFLINE, ServiceIssue.APP_RESTRICTED ->
                            "أدخل اسم نموذج لتجهيز الإعداد المحلي. المحادثة ما زالت تحتاج إلى اتصال بالإنترنت."
                        else -> "اختر نموذجًا أو أدخل اسم نموذج."
                    }
                !PhoneProtocol.modelId.matches(model.trim()) -> "تحقّق من اسم النموذج. لا تُدخل مسافات."
                else -> null
            }
        else ->
            when {
                model.isBlank() ->
                    when (networkIssue) {
                        ServiceIssue.OFFLINE, ServiceIssue.APP_RESTRICTED -> "输入模型名后可先准备本机，对话仍需联网。"
                        else -> "选择模型或输入模型名。"
                    }
                !PhoneProtocol.modelId.matches(model.trim()) -> "请检查模型名。不要输入空格。"
                else -> null
            }
    }

internal fun phoneReceiverNotice(
    endpoint: HttpUrl,
    account: AccountProvider?,
    serviceLabel: String?,
    sendsKey: Boolean,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String {
    val recipient = account?.label ?: serviceLabel?.takeIf { it.isNotBlank() } ?: endpoint.host
    return when (locale) {
        HermesLocale.EN -> {
            val payload = if (account == null && sendsKey) "API key and chats" else "Chats"
            "Hermes runs on this phone. $payload are sent to $recipient:\n$endpoint"
        }
        HermesLocale.AR -> {
            val payload = if (account == null && sendsKey) "مفتاح API والمحادثات" else "المحادثات"
            "يعمل Hermes على هذا الهاتف. تُرسل $payload إلى $recipient:\n$endpoint"
        }
        else -> {
            val payload =
                when {
                    account != null -> "对话"
                    sendsKey -> "密钥和对话"
                    else -> "对话"
                }
            "Hermes 在本机运行。${payload}发给 $recipient：\n$endpoint"
        }
    }
}

internal fun phoneModelPickerHint(
    loading: Boolean,
    issue: ServiceIssue?,
    usable: Boolean,
    model: String,
    result: String?,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String? =
    when {
        loading ->
            when (locale) {
                HermesLocale.EN -> "Loading model list"
                HermesLocale.AR -> "جارٍ تحميل قائمة النماذج"
                else -> "正在读取模型列表"
            }
        issue == ServiceIssue.OFFLINE ->
            offlinePickerHint(
                when (locale) {
                    HermesLocale.EN -> "Offline"
                    HermesLocale.AR -> "غير متصل"
                    else -> "当前离线"
                },
                usable,
                model,
                locale,
            )
        issue == ServiceIssue.APP_RESTRICTED ->
            offlinePickerHint(
                when (locale) {
                    HermesLocale.EN -> "Network access restricted for this app"
                    HermesLocale.AR -> "اتصال هذا التطبيق بالشبكة مقيّد"
                    else -> "此应用联网受限"
                },
                usable,
                model,
                locale,
            )
        else -> result
    }

private fun offlinePickerHint(
    prefix: String,
    usable: Boolean,
    model: String,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String =
    when (locale) {
        HermesLocale.EN ->
            if (usable && model.isNotBlank() && PhoneProtocol.modelId.matches(model.trim())) {
                "$prefix, unable to load model list. You can prepare local setup; chat still requires internet."
            } else {
                "$prefix, unable to load model list."
            }
        HermesLocale.AR ->
            if (usable && model.isNotBlank() && PhoneProtocol.modelId.matches(model.trim())) {
                "$prefix، تعذّر تحميل قائمة النماذج. يمكنك تجهيز الإعداد المحلي؛ المحادثة ما زالت تحتاج إلى الإنترنت."
            } else {
                "$prefix، تعذّر تحميل قائمة النماذج."
            }
        else ->
            when {
                !usable -> "$prefix，无法读取列表。"
                model.isBlank() || !PhoneProtocol.modelId.matches(model.trim()) -> "$prefix，无法读取列表。"
                else -> "$prefix，无法读取列表。可先启动本机，对话仍需联网。"
            }
    }

private val protocolNames =
    mapOf(
        Provider.API_MODE_CHAT_COMPLETIONS to "Chat Completions",
        Provider.API_MODE_CODEX_RESPONSES to "Responses",
        Provider.API_MODE_ANTHROPIC_MESSAGES to "Messages",
    )

internal fun customServiceName(locale: HermesLocale): String =
    when (locale) {
        HermesLocale.EN -> "Custom"
        HermesLocale.AR -> "مخصص"
        else -> "自定义"
    }

@Composable
internal fun PhoneProtocolChoice(
    mode: String,
    choose: (String) -> Unit,
) {
    val locale = LocalHermesLocale.current
    val prefix =
        when (locale) {
            HermesLocale.EN -> "Protocol"
            HermesLocale.AR -> "البروتوكول"
            else -> "接口"
        }
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, modifier = Modifier.testTag("local-protocol")) {
            Text("$prefix · ${protocolNames[mode]}")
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

internal fun catalogProblem(
    issue: ServiceIssue?,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String =
    when (locale) {
        HermesLocale.EN ->
            when (issue) {
                ServiceIssue.AUTHENTICATION -> "Credentials were rejected. Check your API key or sign in again."
                ServiceIssue.PERMISSION -> "This account cannot read the model list. Check permissions."
                ServiceIssue.UNSUPPORTED, ServiceIssue.INVALID_RESPONSE ->
                    "Unable to load the model list. Check the protocol or enter a model name."
                ServiceIssue.OFFLINE -> "Your phone is offline. Reconnect and try again."
                ServiceIssue.APP_RESTRICTED -> "Network access is restricted for this app."
                ServiceIssue.CAPTIVE_PORTAL -> "Sign in to the network before trying again."
                ServiceIssue.DNS -> "Could not resolve the server address."
                ServiceIssue.CONNECTION -> "Could not connect to the server."
                ServiceIssue.TLS -> "Secure connection failed. Check the certificate or address."
                ServiceIssue.TIMEOUT -> "The request timed out. Try again."
                ServiceIssue.INTERRUPTED -> "The connection was interrupted. Try again."
                ServiceIssue.RATE_LIMITED -> "Too many requests. Wait and try again."
                ServiceIssue.SERVER -> "The server encountered an error. Try again later."
                ServiceIssue.REJECTED -> "The request was rejected. Check the address."
                ServiceIssue.GATEWAY_STOPPED -> "The gateway is not running."
                null -> "Temporarily unable to connect. Try again."
            }
        HermesLocale.AR ->
            when (issue) {
                ServiceIssue.AUTHENTICATION -> "تم رفض بيانات الاعتماد. تحقّق من مفتاح API أو أعد تسجيل الدخول."
                ServiceIssue.PERMISSION -> "لا يملك هذا الحساب صلاحية قراءة قائمة النماذج. تحقّق من الصلاحيات."
                ServiceIssue.UNSUPPORTED, ServiceIssue.INVALID_RESPONSE ->
                    "تعذّر تحميل قائمة النماذج. تحقّق من البروتوكول أو أدخل اسم نموذج."
                ServiceIssue.OFFLINE -> "الهاتف غير متصل بالإنترنت. أعد الاتصال ثم أعد المحاولة."
                ServiceIssue.APP_RESTRICTED -> "اتصال هذا التطبيق بالشبكة مقيّد."
                ServiceIssue.CAPTIVE_PORTAL -> "سجّل الدخول إلى الشبكة قبل إعادة المحاولة."
                ServiceIssue.DNS -> "تعذّر العثور على عنوان الخادم."
                ServiceIssue.CONNECTION -> "تعذّر الاتصال بالخادم."
                ServiceIssue.TLS -> "فشل الاتصال الآمن. تحقّق من الشهادة أو العنوان."
                ServiceIssue.TIMEOUT -> "انتهت مهلة الطلب. أعد المحاولة."
                ServiceIssue.INTERRUPTED -> "انقطع الاتصال. أعد المحاولة."
                ServiceIssue.RATE_LIMITED -> "طلبات كثيرة جدًا. انتظر ثم أعد المحاولة."
                ServiceIssue.SERVER -> "واجه الخادم خطأً. أعد المحاولة لاحقًا."
                ServiceIssue.REJECTED -> "تم رفض الطلب. تحقّق من العنوان."
                ServiceIssue.GATEWAY_STOPPED -> "البوابة لا تعمل حاليًا."
                null -> "تعذّر الاتصال مؤقتًا. أعد المحاولة."
            }
        else ->
            when (issue) {
                ServiceIssue.AUTHENTICATION -> "模型服务未接受凭据。检查密钥或重新登录。"
                ServiceIssue.PERMISSION -> "账号无权读取列表。请检查模型权限。"
                ServiceIssue.UNSUPPORTED, ServiceIssue.INVALID_RESPONSE -> "读不到模型列表。检查接口，或输入模型名。"
                else -> connectionProblem(issue)
            }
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
    val locale = LocalHermesLocale.current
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
                                    result =
                                        when (locale) {
                                            HermesLocale.EN -> "Network changed. Load the list again."
                                            HermesLocale.AR -> "تغيّرت الشبكة. أعد تحميل القائمة."
                                            else -> "网络已变化。请重新读取列表。"
                                        }
                                    return@launch
                                }
                                models = received
                                if (received.isEmpty()) {
                                    attempt.partial(ServiceIssue.INVALID_RESPONSE)
                                    result =
                                        when (locale) {
                                            HermesLocale.EN -> "The list is empty. Enter a model name."
                                            HermesLocale.AR -> "القائمة فارغة. أدخل اسم نموذج."
                                            else -> "列表为空。请输入模型名。"
                                        }
                                } else {
                                    attempt.success()
                                    result =
                                        when (locale) {
                                            HermesLocale.EN ->
                                                "${received.size} models available. Chat access is verified on first send."
                                            HermesLocale.AR ->
                                                "${received.size} نماذج متاحة. يُتحقّق من صلاحية المحادثة عند أول إرسال."
                                            else -> "可选择 ${received.size} 个模型。首次发送时验证对话权限。"
                                        }
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: CatalogFailure) {
                                ensureActive()
                                attempt.failure(failure.issue, failure.retryAfterMs)
                                result =
                                    if (route == services.routeEpoch) {
                                        catalogProblem(failure.issue, locale)
                                    } else {
                                        when (locale) {
                                            HermesLocale.EN -> "Network changed. Load the list again."
                                            HermesLocale.AR -> "تغيّرت الشبكة. أعد تحميل القائمة."
                                            else -> "网络已变化。请重新读取列表。"
                                        }
                                    }
                            } catch (_: Exception) {
                                ensureActive()
                                attempt.unknown()
                                result =
                                    when (locale) {
                                        HermesLocale.EN -> "Could not load the list on this phone. Retry or enter a model name."
                                        HermesLocale.AR -> "تعذّر تحميل القائمة على هذا الهاتف. أعد المحاولة أو أدخل اسم نموذج."
                                        else -> "本机未能读取列表。重试或输入模型名。"
                                    }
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
                    request != null -> hermesString(AppStringKey.START_CANCEL_LIST)
                    !admitted && retry != null -> retry
                    models.isNotEmpty() -> hermesString(AppStringKey.START_REFRESH_LIST)
                    else -> hermesString(AppStringKey.START_FETCH_LIST)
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
                locale = locale,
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
