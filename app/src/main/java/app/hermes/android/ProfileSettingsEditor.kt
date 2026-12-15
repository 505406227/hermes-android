package app.hermes.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ProfileSettingsEditor(
    store: BotProfileStore,
    owner: String?,
    initial: BotProfileDetails?,
    field: BotProfileField,
    onBack: () -> Unit,
    onSaved: () -> Unit,
    modelCatalog: ModelCatalogSnapshot? = null,
    modelCatalogLoading: Boolean = false,
    modelCatalogError: String? = null,
    modelCatalogWatch: ModelCatalogWatch? = null,
    onReloadModelCatalog: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val reducedMotion = rememberReducedMotion()
    var baseline by remember(field) { mutableStateOf(initial) }
    var value by rememberSaveable(field) { mutableStateOf(initial?.fieldText(field).orEmpty()) }
    var provider by rememberSaveable(field) { mutableStateOf(initial?.provider.orEmpty()) }
    var edited by rememberSaveable(field) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var uncertain by rememberSaveable(field) { mutableStateOf(false) }
    var showServerValue by remember { mutableStateOf(false) }
    var warning by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf("") }

    val model = field == BotProfileField.Model
    val catalogFeatureAvailable =
        model && (modelCatalog != null || modelCatalogLoading || modelCatalogError != null || onReloadModelCatalog != null)
    val hasCatalogEntries = modelCatalog != null && modelCatalog.providers.isNotEmpty()
    var useCatalogMode by rememberSaveable(field) { mutableStateOf(true) }
    var providerPickerOpen by remember { mutableStateOf(false) }
    var modelPickerOpen by remember { mutableStateOf(false) }
    var modelSelectionHint by remember { mutableStateOf<String?>(null) }

    val changed = value != baseline?.fieldText(field).orEmpty() || (model && provider != baseline?.provider.orEmpty())
    val editable = !busy && warning == null
    LaunchedEffect(initial) {
        if (!edited && !busy && initial != null) {
            baseline = initial
            value = initial.fieldText(field)
            provider = initial.provider
        }
    }

    fun save(confirmed: Boolean) {
        if (busy || uncertain || !changed) return
        busy = true
        uncertain = true
        warning = null
        feedback = ""
        scope.launch {
            try {
                val confirmation = store.save(owner, baseline, field, value, provider, confirmed)
                uncertain = false
                if (confirmation == null) onSaved() else warning = confirmation
            } catch (e: Exception) {
                feedback = botProfileFeedback(e, writing = true)
                uncertain = true
            } finally {
                busy = false
            }
        }
    }

    fun reload() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val refreshed = store.reload(owner)
                baseline = refreshed
                uncertain = false
                showServerValue = value != refreshed.fieldText(field) || (model && provider != refreshed.provider)
                feedback = if (showServerValue) "已刷新，请核对后保存" else "服务器已保存当前内容"
            } catch (e: Exception) {
                feedback = botProfileFeedback(e)
            } finally {
                busy = false
            }
        }
    }

    ProfileSettingsLayout(
        title = field.label,
        onBack = onBack,
        backEnabled = !busy,
        action = {
            if (uncertain && !busy) {
                TextButton(::reload, enabled = !busy) { Text("刷新") }
            } else {
                TextButton(
                    onClick = { save(false) },
                    enabled = changed && editable && (!model || (value.isNotBlank() && provider.isNotBlank())),
                ) { Text("保存") }
            }
        },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = 0, count = 1)
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_robot),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = scheme.primary,
                )
                Text(
                    text = "Bot · " + (baseline?.summary?.label ?: owner ?: "Dashboard 默认 Bot"),
                    color = scheme.onSurfaceVariant,
                    style = typography.labelLarge,
                )
            }

            if (catalogFeatureAvailable) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                ) {
                    val modes = listOf(true to "从目录选择", false to "手动输入")
                    modes.forEachIndexed { idx, (catalogTab, label) ->
                        val checked = useCatalogMode == catalogTab
                        FilledTonalToggleButton(
                            checked = checked,
                            onCheckedChange = { if (editable) useCatalogMode = catalogTab },
                            enabled = editable,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { selected = checked },
                            shapes =
                                if (idx == 0) {
                                    ButtonGroupDefaults.connectedLeadingButtonShapes()
                                } else {
                                    ButtonGroupDefaults.connectedTrailingButtonShapes()
                                },
                            colors =
                                ToggleButtonDefaults.colors(
                                    containerColor = scheme.surfaceContainerHigh,
                                    contentColor = scheme.onSurface,
                                    checkedContainerColor = scheme.primaryContainer,
                                    checkedContentColor = scheme.onPrimaryContainer,
                                ),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = label,
                                style = if (checked) typography.labelLargeEmphasized else typography.labelLarge,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            if (catalogFeatureAvailable && useCatalogMode) {
                if (modelCatalogLoading) {
                    if (reducedMotion) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                if (!modelCatalogError.isNullOrBlank()) {
                    SettingsNoticeCard(
                        text = "目录暂不可用（$modelCatalogError），可重试或切换手动填写",
                        tone = HermesBadgeTone.Secondary,
                    )
                    if (onReloadModelCatalog != null) {
                        TextButton(
                            onClick = onReloadModelCatalog,
                            enabled = editable && !modelCatalogLoading,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("重试加载")
                        }
                    }
                } else if (!modelCatalogLoading && !hasCatalogEntries) {
                    SettingsNoticeCard(
                        text = "目录暂不可用，可切换手动输入自定义服务商与模型",
                        tone = HermesBadgeTone.Secondary,
                    )
                }

                val activeProviderObj =
                    modelCatalog?.providers?.firstOrNull { it.slug.equals(provider, ignoreCase = true) }
                val providerLabel =
                    when {
                        activeProviderObj != null -> {
                            val title = activeProviderObj.name.ifBlank { activeProviderObj.slug }
                            "$title (${activeProviderObj.slug})"
                        }
                        provider.isNotBlank() -> provider
                        else -> "选择服务商"
                    }
                CatalogPickerField(
                    label = "服务商",
                    displayValue = providerLabel,
                    placeholder = provider.isBlank(),
                    enabled = editable && hasCatalogEntries,
                    onClick = {
                        providerPickerOpen = true
                        if (modelCatalogWatch == null) onReloadModelCatalog?.invoke()
                    },
                )
                CatalogPickerField(
                    label = "模型名称",
                    displayValue = value.ifBlank { "选择模型" },
                    placeholder = value.isBlank(),
                    error = !modelSelectionHint.isNullOrBlank(),
                    enabled = editable && hasCatalogEntries,
                    onClick = {
                        modelPickerOpen = true
                        if (modelCatalogWatch == null) onReloadModelCatalog?.invoke()
                    },
                )
                if (!modelSelectionHint.isNullOrBlank()) {
                    Text(
                        text = modelSelectionHint.orEmpty(),
                        color = scheme.error,
                        style = typography.labelSmall,
                    )
                }
            } else {
                if (model) {
                    OutlinedTextField(
                        value = provider,
                        onValueChange = {
                            edited = true
                            modelSelectionHint = null
                            provider = it
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("服务商") },
                        enabled = editable,
                        singleLine = true,
                        shape = MaterialTheme.shapes.medium,
                    )
                }
                val singleLine = model || field == BotProfileField.Title
                OutlinedTextField(
                    value = value,
                    onValueChange = {
                        edited = true
                        modelSelectionHint = null
                        value = it
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (model) "模型名称" else field.label) },
                    enabled = editable,
                    singleLine = singleLine,
                    minLines = if (singleLine) 1 else 4,
                    maxLines = if (singleLine) 1 else 12,
                    shape = MaterialTheme.shapes.medium,
                )
            }
            if (field == BotProfileField.Soul) {
                Text(
                    text = "保存到此 Bot 的 SOUL.md。",
                    color = scheme.onSurfaceVariant,
                    style = typography.bodySmall,
                )
            }
        }
        if (feedback.isNotEmpty()) {
            SettingsNoticeCard(
                text = feedback,
                tone = if (uncertain) HermesBadgeTone.Warning else HermesBadgeTone.Secondary,
            )
        } else if (uncertain && !busy) {
            SettingsNoticeCard(
                text = "请刷新核对上次保存结果",
                tone = HermesBadgeTone.Warning,
            )
        }
        if (showServerValue) {
            val serverValue =
                if (model) {
                    (baseline?.provider.orEmpty() + " / " + baseline?.model.orEmpty())
                } else {
                    baseline?.fieldText(field).orEmpty()
                }
            SettingsNoticeCard(
                text = "服务器当前内容：" + serverValue.ifEmpty { "（空）" },
                tone = HermesBadgeTone.Neutral,
            )
        }
    }

    if ((providerPickerOpen || modelPickerOpen) && modelCatalog != null) {
        WatchOpenModelCatalog(modelCatalogWatch, onReloadModelCatalog)
    }
    if (providerPickerOpen && modelCatalog != null) {
        ProviderCatalogPickerSheet(
            catalog = modelCatalog,
            selectedProviderSlug = provider,
            onSelect = { chosen ->
                edited = true
                provider = chosen.slug
                if (value.isNotBlank() && chosen.models.none { it == value }) {
                    value = ""
                    modelSelectionHint = "已切换服务商，请重新选择模型"
                } else {
                    modelSelectionHint = null
                }
            },
            onSwitchToManual = { useCatalogMode = false },
            onDismiss = { providerPickerOpen = false },
        )
    }

    if (modelPickerOpen && modelCatalog != null) {
        ModelCatalogPickerSheet(
            title = "选择模型",
            catalog = modelCatalog,
            selectedProvider = provider,
            selectedModel = value,
            providerSlugFilter = provider.takeIf { pSlug -> modelCatalog.providers.any { it.slug.equals(pSlug, ignoreCase = true) } },
            onSelect = { chosenProvider, chosenModel ->
                edited = true
                provider = chosenProvider
                value = chosenModel
                modelSelectionHint = null
            },
            onSwitchToManual = { useCatalogMode = false },
            onDismiss = { modelPickerOpen = false },
        )
    }

    val message = warning
    if (message != null) {
        AlertDialog(
            onDismissRequest = { warning = null },
            containerColor = scheme.surfaceContainerHigh,
            title = { Text("确认更改模型") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { save(true) }) { Text("确认更改") } },
            dismissButton = { TextButton(onClick = { warning = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun CatalogPickerField(
    label: String,
    displayValue: String,
    placeholder: Boolean,
    enabled: Boolean,
    error: Boolean = false,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(enabled = enabled, role = Role.Button, onClickLabel = "选择$label", onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = scheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, if (error) scheme.error else scheme.outline.copy(alpha = if (enabled) 0.7f else 0.35f)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = label,
                    style = typography.labelSmall,
                    color = if (error) scheme.error else scheme.onSurfaceVariant,
                )
                Text(
                    text = displayValue,
                    style = typography.bodyLarge,
                    color = if (placeholder || !enabled) scheme.onSurfaceVariant else scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                modifier = Modifier.size(16.dp).rotate(90f),
                tint = scheme.onSurfaceVariant,
            )
        }
    }
}
