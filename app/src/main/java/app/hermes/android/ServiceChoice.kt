package app.hermes.android

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.gateway.PhoneProtocol
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class LocalServiceTemplate(
    val label: String,
    val baseUrl: String,
    val tier: ProviderTier,
    val apiMode: String = app.hermes.android.gateway.Provider.API_MODE_CHAT_COMPLETIONS,
)

internal val localServiceTemplates: List<LocalServiceTemplate> =
    listOf(
        LocalServiceTemplate("Ollama Cloud", PhoneProtocol.OLLAMA, ProviderTier.T1_OFFICIAL_BUILTIN),
        LocalServiceTemplate("DeepSeek", "https://api.deepseek.com/v1", ProviderTier.T1_OFFICIAL_BUILTIN),
        LocalServiceTemplate(
            "OpenAI",
            "https://api.openai.com/v1",
            ProviderTier.T1_OFFICIAL_BUILTIN,
            app.hermes.android.gateway.Provider.API_MODE_CODEX_RESPONSES,
        ),
        LocalServiceTemplate(
            "Claude",
            "https://api.anthropic.com/v1",
            ProviderTier.T1_OFFICIAL_BUILTIN,
            app.hermes.android.gateway.Provider.API_MODE_ANTHROPIC_MESSAGES,
        ),
        LocalServiceTemplate("OpenRouter", "https://openrouter.ai/api/v1", ProviderTier.T1_OFFICIAL_BUILTIN),
        LocalServiceTemplate(
            "xAI (Grok)",
            "https://api.x.ai/v1",
            ProviderTier.T1_OFFICIAL_BUILTIN,
            app.hermes.android.gateway.Provider.API_MODE_CODEX_RESPONSES,
        ),
        LocalServiceTemplate("Fireworks AI", "https://api.fireworks.ai/inference/v1", ProviderTier.T1_OFFICIAL_BUILTIN),
        LocalServiceTemplate("阿里云百炼 (国际)", "https://dashscope-intl.aliyuncs.com/compatible-mode/v1", ProviderTier.T1_OFFICIAL_BUILTIN),
        LocalServiceTemplate("阿里云百炼 (内地)", "https://dashscope.aliyuncs.com/compatible-mode/v1", ProviderTier.T1_OFFICIAL_BUILTIN),
        LocalServiceTemplate("智谱 Z.AI (国际)", "https://api.z.ai/api/paas/v4", ProviderTier.T1_OFFICIAL_BUILTIN),
        LocalServiceTemplate("智谱 GLM (内地)", "https://open.bigmodel.cn/api/paas/v4", ProviderTier.T1_OFFICIAL_BUILTIN),
        LocalServiceTemplate("Kimi / Moonshot (国际)", "https://api.moonshot.ai/v1", ProviderTier.T1_OFFICIAL_BUILTIN),
        LocalServiceTemplate("Kimi / Moonshot (内地)", "https://api.moonshot.cn/v1", ProviderTier.T1_OFFICIAL_BUILTIN),
        LocalServiceTemplate(
            "MiniMax (国际)",
            "https://api.minimax.io/anthropic",
            ProviderTier.T1_OFFICIAL_BUILTIN,
            app.hermes.android.gateway.Provider.API_MODE_ANTHROPIC_MESSAGES,
        ),
        LocalServiceTemplate(
            "MiniMax (内地)",
            "https://api.minimax.cn/anthropic",
            ProviderTier.T1_OFFICIAL_BUILTIN,
            app.hermes.android.gateway.Provider.API_MODE_ANTHROPIC_MESSAGES,
        ),
        LocalServiceTemplate(
            "Google Gemini",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            ProviderTier.T2_OFFICIAL_PLUGIN,
        ),
        LocalServiceTemplate("Groq", "https://api.groq.com/openai/v1", ProviderTier.T3_MODELS_DEV_CATALOG),
        LocalServiceTemplate("Mistral", "https://api.mistral.ai/v1", ProviderTier.T3_MODELS_DEV_CATALOG),
        LocalServiceTemplate("Together AI", "https://api.together.xyz/v1", ProviderTier.T3_MODELS_DEV_CATALOG),
        LocalServiceTemplate("硅基流动 (国际)", "https://api.siliconflow.com/v1", ProviderTier.T3_MODELS_DEV_CATALOG),
        LocalServiceTemplate("硅基流动 (内地)", "https://api.siliconflow.cn/v1", ProviderTier.T3_MODELS_DEV_CATALOG),
        LocalServiceTemplate("火山引擎 Ark (内地)", "https://ark.cn-beijing.volces.com/api/v3", ProviderTier.T3_MODELS_DEV_CATALOG),
        LocalServiceTemplate("百度千帆", "https://qianfan.baidubce.com/v2", ProviderTier.T4_CUSTOM_COMPATIBLE),
        LocalServiceTemplate("自定义接口地址", "", ProviderTier.T4_CUSTOM_COMPATIBLE),
    )

internal fun LocalServiceTemplate.displayLabel(
    context: Context,
    locale: HermesLocale,
): String {
    val resId =
        when (label) {
            "阿里云百炼 (国际)" -> R.string.sys_misc_service_bailian_global
            "阿里云百炼 (内地)" -> R.string.sys_misc_service_bailian_china
            "智谱 Z.AI (国际)" -> R.string.sys_misc_service_zhipu_global
            "智谱 GLM (内地)" -> R.string.sys_misc_service_zhipu_china
            "Kimi / Moonshot (国际)" -> R.string.sys_misc_service_kimi_global
            "Kimi / Moonshot (内地)" -> R.string.sys_misc_service_kimi_china
            "MiniMax (国际)" -> R.string.sys_misc_service_minimax_global
            "MiniMax (内地)" -> R.string.sys_misc_service_minimax_china
            "硅基流动 (国际)" -> R.string.sys_misc_service_siliconflow_global
            "硅基流动 (内地)" -> R.string.sys_misc_service_siliconflow_china
            "火山引擎 Ark (内地)" -> R.string.sys_misc_service_volcengine_china
            "百度千帆" -> R.string.sys_misc_service_baidu_qianfan
            "自定义接口地址" -> R.string.sys_misc_service_custom_endpoint
            else -> return label
        }
    return context.forHermesLocale(locale).resources.getString(resId)
}

internal fun LocalServiceTemplate.displayLabel(locale: HermesLocale): String =
    when (locale) {
        HermesLocale.EN ->
            when (label) {
                "阿里云百炼 (国际)" -> "Alibaba Cloud Bailian (Global)"
                "阿里云百炼 (内地)" -> "Alibaba Cloud Bailian (China)"
                "智谱 Z.AI (国际)" -> "Zhipu Z.AI (Global)"
                "智谱 GLM (内地)" -> "Zhipu GLM (China)"
                "Kimi / Moonshot (国际)" -> "Kimi / Moonshot (Global)"
                "Kimi / Moonshot (内地)" -> "Kimi / Moonshot (China)"
                "MiniMax (国际)" -> "MiniMax (Global)"
                "MiniMax (内地)" -> "MiniMax (China)"
                "硅基流动 (国际)" -> "SiliconFlow (Global)"
                "硅基流动 (内地)" -> "SiliconFlow (China)"
                "火山引擎 Ark (内地)" -> "Volcengine Ark (China)"
                "百度千帆" -> "Baidu Qianfan"
                "自定义接口地址" -> "Custom endpoint"
                else -> label
            }
        HermesLocale.AR ->
            when (label) {
                "阿里云百炼 (国际)" -> "Alibaba Cloud Bailian (عالمي)"
                "阿里云百炼 (内地)" -> "Alibaba Cloud Bailian (الصين)"
                "智谱 Z.AI (国际)" -> "Zhipu Z.AI (عالمي)"
                "智谱 GLM (内地)" -> "Zhipu GLM (الصين)"
                "Kimi / Moonshot (国际)" -> "Kimi / Moonshot (عالمي)"
                "Kimi / Moonshot (内地)" -> "Kimi / Moonshot (الصين)"
                "MiniMax (国际)" -> "MiniMax (عالمي)"
                "MiniMax (内地)" -> "MiniMax (الصين)"
                "硅基流动 (国际)" -> "SiliconFlow (عالمي)"
                "硅基流动 (内地)" -> "SiliconFlow (الصين)"
                "火山引擎 Ark (内地)" -> "Volcengine Ark (الصين)"
                "百度千帆" -> "Baidu Qianfan"
                "自定义接口地址" -> "عنوان مخصص"
                else -> label
            }
        else -> label
    }

internal val serviceTemplates: List<Pair<String, String>> =
    localServiceTemplates.map { it.label to it.baseUrl }

@Composable
internal fun ServiceChoice(
    services: List<SavedService>,
    selected: String,
    title: String,
    choose: (SavedService) -> Unit,
    create: (String) -> Unit,
    customize: (() -> Unit)?,
) {
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val focus = LocalFocusManager.current
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth()) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = colors.surfaceContainer,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp)
                        .testTag("local-profiles")
                        .clickable {
                            focus.clearFocus()
                            expanded = true
                        }.padding(horizontal = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppIcon(if (customize == null) AppIconName.Shield else AppIconName.Cloud, tint = colors.primary)
                    Text(title, Modifier.weight(1f))
                    AppIcon(AppIconName.ChevronDown, size = 18.dp)
                }
                if (customize != null) {
                    val customizeLabel =
                        context
                            .forHermesLocale(locale)
                            .resources
                            .getString(R.string.sys_misc_service_customize_label)
                    HermesIconButton(AppIconName.Edit, customizeLabel, customize)
                }
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth(.9f).heightIn(max = 416.dp),
        ) {
            services.forEach { item ->
                DropdownMenuItem(
                    leadingIcon = { AppIcon(if (item.account != null) AppIconName.Shield else AppIconName.Cloud) },
                    text = {
                        Column {
                            Text(item.label)
                            Text(
                                item.model,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    trailingIcon = { if (item.id == selected) AppIcon(AppIconName.Check, tint = colors.primary) },
                    onClick = {
                        expanded = false
                        choose(item)
                    },
                )
            }
            if (services.isNotEmpty()) HorizontalDivider()
            localServiceTemplates.forEach { template ->
                val hostLabel = remember(template.baseUrl) { template.baseUrl.toHttpUrlOrNull()?.host }
                DropdownMenuItem(
                    leadingIcon = { AppIcon(if (services.isEmpty()) AppIconName.Cloud else AppIconName.Add) },
                    text = {
                        Column {
                            Text(template.displayLabel(context, locale))
                            if (!hostLabel.isNullOrBlank()) {
                                Text(
                                    hostLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    },
                    onClick = {
                        expanded = false
                        create(template.baseUrl)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocalModelChoice(
    model: String,
    models: List<String>,
    loading: Boolean,
    onChange: (String) -> Unit,
) {
    val focus = LocalFocusManager.current
    val scheme = MaterialTheme.colorScheme
    var sheetOpen by remember(models, loading) { mutableStateOf(false) }
    DisposableEffect(models, loading) { onDispose { sheetOpen = false } }
    val currentLoading by rememberUpdatedState(loading)
    val availableModels by rememberUpdatedState(models)
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        OutlinedTextField(
            value = model,
            onValueChange = { onChange(it) },
            label = { Text(stringResource(R.string.parity_start_model)) },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            isError = model.isNotEmpty() && !PhoneProtocol.modelId.matches(model.trim()),
            modifier = Modifier.fillMaxWidth().testTag("local-model"),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
            trailingIcon = {
                if (loading && !rememberReducedMotion()) {
                    CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
                } else if (!loading && models.isNotEmpty()) {
                    HermesIconButton(
                        AppIconName.ChevronDown,
                        stringResource(R.string.parity_start_choose_model),
                        {
                            focus.clearFocus()
                            sheetOpen = true
                        },
                        modifier = Modifier.testTag("local-choices"),
                        selected = sheetOpen,
                    )
                }
            },
        )
    }
    if (sheetOpen && models.isNotEmpty()) {
        ModalBottomSheet(
            onDismissRequest = { sheetOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            containerColor = scheme.surfaceContainer,
            contentColor = scheme.onSurface,
            dragHandle = { HermesBottomSheetHandle() },
        ) {
            LocalModelOptions(model, models) { name ->
                if (sheetOpen && !currentLoading && name in availableModels) {
                    sheetOpen = false
                    onChange(name)
                }
            }
        }
    }
}

@Composable
internal fun LocalModelOptions(
    model: String,
    models: List<String>,
    choose: (String) -> Unit,
) {
    val focus = LocalFocusManager.current
    val scheme = MaterialTheme.colorScheme
    val position = rememberLazyListState()
    val currentModels by rememberUpdatedState(models)
    val latestChoice by rememberUpdatedState(choose)
    var query by remember(models) { mutableStateOf("") }
    val matching =
        remember(query, models) {
            val needle = query.trim()
            if (needle.isEmpty()) models else models.filter { it.contains(needle, ignoreCase = true) }
        }
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .heightIn(max = 456.dp),
    ) {
        val density = LocalDensity.current
        val imeVisible = WindowInsets.ime.getBottom(density) > 0
        val preImeHeight = remember { mutableStateOf(maxHeight) }
        if (!imeVisible) preImeHeight.value = maxHeight
        val pinSearch = preImeHeight.value >= HandTarget * 3 * density.fontScale.coerceAtLeast(1f)
        val search: @Composable () -> Unit = {
            CatalogSearchBar(
                query = query,
                onQueryChange = {
                    query = it
                    position.requestScrollToItem(0)
                },
                placeholder = stringResource(R.string.parity_start_find_model),
                modifier = Modifier.background(scheme.surfaceContainer).padding(vertical = 6.dp),
                inputModifier = Modifier.testTag("local-model-query"),
                onSearch = { focus.clearFocus() },
            )
        }
        LazyColumn(
            state = position,
            modifier = Modifier.fillMaxWidth().testTag("local-model-list"),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            item {
                Text(
                    text = stringResource(R.string.parity_start_choose_model),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    modifier = Modifier.padding(4.dp).semantics { heading() },
                )
            }
            if (models.size > 6) {
                if (pinSearch) {
                    stickyHeader(key = "local-model-search") { search() }
                } else {
                    item(key = "local-model-search") { search() }
                }
            }
            if (matching.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.parity_start_no_model),
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 16.dp),
                    )
                }
            }
            items(matching, key = { it }) { name ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = HandTarget)
                        .testTag("local-model-option")
                        .selectable(
                            selected = model == name,
                            role = Role.RadioButton,
                            onClick = {
                                if (name in currentModels && name.contains(query.trim(), ignoreCase = true)) {
                                    focus.clearFocus()
                                    latestChoice(name)
                                }
                            },
                        ).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        name,
                        Modifier.weight(1f),
                        color = if (model == name) scheme.primary else scheme.onSurface,
                        style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr),
                    )
                    if (model == name) AppIcon(AppIconName.Check, tint = scheme.primary)
                }
            }
        }
    }
}
