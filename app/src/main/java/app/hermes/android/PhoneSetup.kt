package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.CatalogFailure
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    context: Context,
    loading: Boolean,
    issue: ServiceIssue?,
    usable: Boolean,
    model: String,
    result: String?,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String? {
    val localized = context.forHermesLocale(locale).resources
    if (loading) return localized.getString(R.string.parity_phone_loading)
    val reason =
        when (issue) {
            ServiceIssue.OFFLINE -> R.string.parity_phone_offline
            ServiceIssue.APP_RESTRICTED -> R.string.parity_phone_blocked
            else -> return result
        }
    val offline = localized.getString(reason)
    return if (usable && model.isNotBlank() && PhoneProtocol.modelId.matches(model.trim())) {
        localized.getString(R.string.parity_phone_can_prepare, offline)
    } else {
        offline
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
    context: Context,
    issue: ServiceIssue?,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String {
    val resId =
        when (issue) {
            ServiceIssue.AUTHENTICATION -> R.string.parity_phone_auth
            ServiceIssue.PERMISSION -> R.string.parity_phone_access
            ServiceIssue.UNSUPPORTED, ServiceIssue.INVALID_RESPONSE -> R.string.parity_phone_list_unsupported
            ServiceIssue.REJECTED -> R.string.parity_phone_list_rejected
            else -> guidanceReadKey(issue) ?: R.string.parity_phone_failed
        }
    return context.forHermesLocale(locale).resources.getString(resId)
}

internal sealed interface PhoneCatalogResult {
    data class Loaded(
        val names: List<String>,
    ) : PhoneCatalogResult

    data object RouteChanged : PhoneCatalogResult

    data class Failed(
        val issue: ServiceIssue?,
    ) : PhoneCatalogResult

    fun message(
        context: Context,
        locale: HermesLocale,
    ): String {
        val localized = context.forHermesLocale(locale).resources
        return when (this) {
            is Loaded ->
                if (names.isEmpty()) {
                    localized.getString(R.string.parity_phone_empty)
                } else {
                    localized.getString(R.string.parity_phone_loaded, names.size)
                }
            RouteChanged -> localized.getString(R.string.parity_phone_route_changed)
            is Failed -> catalogProblem(context, issue, locale)
        }
    }

    fun choicesAfter(previous: List<String>): List<String> =
        when {
            this is Loaded -> names
            this is Failed && (issue == ServiceIssue.PERMISSION || issue == ServiceIssue.AUTHENTICATION) -> emptyList()
            else -> previous
        }
}

// Model text, labels and the expanded editor do not change the destination of a catalog read.
internal fun PhoneSetupForm.matchesCatalog(
    displayed: PhoneSetupForm,
    selected: SavedService?,
    settings: ProviderSummary?,
): Boolean =
    settings != null &&
        active == displayed.active &&
        base == displayed.base &&
        mode == displayed.mode &&
        settings.profiles.firstOrNull { it.id == active } === selected

/** One explicit read. Never retry on a route change, cancellation, credential edit or locale change. */
internal suspend fun readPhoneCatalog(
    services: ServiceAvailability,
    target: ServiceTarget,
    route: Long,
    isCurrent: () -> Boolean = { true },
    discover: suspend () -> List<String>,
): PhoneCatalogResult? {
    currentCoroutineContext().ensureActive()
    if (!isCurrent() || !services.isCurrent(target)) return null
    if (route != services.routeEpoch) return PhoneCatalogResult.RouteChanged
    if (!services.shouldCheck(target, manual = true)) return null
    val attempt = services.begin(target)
    try {
        val names = discover().distinct()
        currentCoroutineContext().ensureActive()
        if (!isCurrent() || !services.isCurrent(target) || attempt.wasReplaced()) return null
        if (route != services.routeEpoch) return PhoneCatalogResult.RouteChanged
        if (names.isEmpty()) attempt.partial(ServiceIssue.INVALID_RESPONSE) else attempt.success()
        return PhoneCatalogResult.Loaded(names)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent() || !services.isCurrent(target) || attempt.wasReplaced()) return null
        if (route != services.routeEpoch) return PhoneCatalogResult.RouteChanged
        if (failure is CatalogFailure) {
            attempt.failure(failure.issue, failure.retryAfterMs)
            return PhoneCatalogResult.Failed(failure.issue)
        }
        attempt.unknown()
        return PhoneCatalogResult.Failed(null)
    } finally {
        attempt.abandon()
    }
}
