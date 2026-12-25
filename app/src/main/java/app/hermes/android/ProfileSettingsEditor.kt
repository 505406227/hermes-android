package app.hermes.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerCard
import app.hermes.android.designsystem.HermesShimmerPill
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ProfileSettingsEditor(
    store: BotProfileStore,
    owner: String,
    grant: Long,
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
    val model = field == BotProfileField.Model
    val restored = remember(store, owner, grant, field) { store.draft(owner, field, grant) }
    var draft by remember(store, owner, grant, field) { mutableStateOf(restored) }
    val signature = remember(initial, field) { initial?.fieldSignature(field) }
    val value = draft?.value ?: initial?.fieldText(field).orEmpty()
    val provider = draft?.provider ?: initial?.provider.orEmpty()
    val pending = draft?.pending == true
    val conflict = draft != null && draft?.baseline != signature
    var busy by remember { mutableStateOf(false) }
    var warning by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    val catalogFeatureAvailable =
        model && (modelCatalog != null || modelCatalogLoading || modelCatalogError != null || onReloadModelCatalog != null)
    val hasCatalogEntries = modelCatalog?.providers?.any { it.models.isNotEmpty() } == true
    var useCatalogMode by rememberSaveable(field) { mutableStateOf(restored == null || hasCatalogEntries) }
    var providerPickerOpen by remember { mutableStateOf(false) }
    var modelPickerOpen by remember { mutableStateOf(false) }
    val editable = !busy && warning == null

    DisposableEffect(store, owner, grant, field) {
        onDispose { store.flushDraft(owner, field, grant) }
    }

    fun stage(next: BotFieldDraft?) {
        draft = next
        store.stageDraft(owner, field, grant, next)
    }

    fun edit(
        text: String = value,
        vendor: String = provider,
    ) {
        feedback = ""
        val original = draft ?: BotFieldDraft(value, if (model) provider else "", signature)
        val same = text == initial?.fieldText(field).orEmpty() && (!model || vendor == initial?.provider.orEmpty())
        stage(if (same && !original.pending) null else original.copy(value = text, provider = if (model) vendor else ""))
    }

    fun save(confirmed: Boolean) {
        val current = draft ?: return
        if (busy || current.pending || current.baseline != signature) return
        busy = true
        warning = null
        feedback = ""
        scope.launch {
            try {
                val confirmation =
                    store.save(owner, initial, field, value, provider, confirmed, grant) {
                        stage(current.copy(pending = true))
                    }
                if (confirmation == null) {
                    stage(null)
                    onSaved()
                } else {
                    stage(current)
                    warning = confirmation
                }
            } catch (e: Exception) {
                feedback = botProfileFeedback(e, writing = draft?.pending == true)
            } finally {
                busy = false
            }
        }
    }

    fun reload() {
        val current = draft ?: return
        if (busy) return
        busy = true
        scope.launch {
            try {
                val refreshed = store.reload(owner)
                if (store.avatarGrant(owner) != grant) return@launch
                feedback = ""
                if (value == refreshed.fieldText(field) && (!model || provider == refreshed.provider)) {
                    stage(null)
                    onSaved()
                } else {
                    stage(current.copy(baseline = refreshed.fieldSignature(field), pending = false, reviewed = true))
                }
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
            if (busy) {
                HermesShimmerPill(width = 42.dp, height = 24.dp)
            } else {
                if (draft != null && !pending && (restored != null || conflict || draft?.reviewed == true)) {
                    TextButton(onClick = { discard = true }) { Text("放弃草稿") }
                }
                if (pending || conflict) {
                    TextButton(::reload) { Text("核对") }
                } else {
                    TextButton(
                        onClick = { save(false) },
                        enabled = draft != null && editable && (!model || (value.isNotBlank() && provider.isNotBlank())),
                    ) { Text("保存") }
                }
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
                    text = initial?.summary?.label ?: owner,
                    color = scheme.onSurfaceVariant,
                    style = typography.labelLarge,
                )
            }

            if (catalogFeatureAvailable) {
                SettingsChoiceLine(
                    listOf(true, false),
                    useCatalogMode,
                    title = { if (it) "从列表选择" else "手动输入" },
                    enabled = editable,
                ) { useCatalogMode = it }
            }

            if (catalogFeatureAvailable && useCatalogMode) {
                if (!hasCatalogEntries) {
                    if (modelCatalogLoading) {
                        HermesShimmerCard(lines = 2)
                    } else {
                        Text(if (modelCatalogError == null) "暂无可选模型" else "暂时无法获取模型", color = scheme.onSurfaceVariant)
                        if (onReloadModelCatalog != null) {
                            TextButton(onClick = onReloadModelCatalog, enabled = editable) { Text("重试") }
                        }
                    }
                }

                val activeProviderObj =
                    modelCatalog?.providers?.firstOrNull { it.slug.equals(provider, ignoreCase = true) }
                val providerLabel =
                    when {
                        activeProviderObj != null -> activeProviderObj.name.ifBlank { activeProviderObj.slug }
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
                    enabled = editable && hasCatalogEntries,
                    onClick = {
                        modelPickerOpen = true
                        if (modelCatalogWatch == null) onReloadModelCatalog?.invoke()
                    },
                )
            } else {
                if (model) {
                    OutlinedTextField(
                        value = provider,
                        onValueChange = { edit(vendor = it) },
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
                    onValueChange = { edit(text = it) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (model) "模型名称" else field.label) },
                    enabled = editable,
                    singleLine = singleLine,
                    minLines = if (singleLine) 1 else 4,
                    maxLines = if (singleLine) 1 else 12,
                    shape = MaterialTheme.shapes.medium,
                )
            }
        }
        if (feedback.isNotEmpty()) {
            SettingsNoticeCard(text = feedback, tone = HermesBadgeTone.Warning)
        } else if (!busy && (pending || conflict)) {
            SettingsNoticeCard(
                text = if (pending) "请核对上次保存结果" else "资料已在别处更新，请先核对",
                tone = HermesBadgeTone.Warning,
            )
        }
        if (draft?.reviewed == true && initial != null && !conflict) {
            val serverValue = if (model) "${initial.provider} / ${initial.model}" else initial.fieldText(field)
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(index = 0, count = 1)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text("当前已保存内容", style = typography.labelMedium, color = scheme.onSurfaceVariant)
                Text(serverValue.ifEmpty { "（空）" }, style = typography.bodyMedium, color = scheme.onSurface)
            }
        }
    }

    if (discard) {
        SettingsConfirmDialog(
            title = "放弃未保存的更改？",
            impact = "当前编辑的草稿将被清除。",
            confirmLabel = "放弃",
            cancelLabel = "继续编辑",
            destructive = true,
            onConfirm = {
                stage(null)
                discard = false
            },
            onDismiss = { discard = false },
        )
    }

    if ((providerPickerOpen || modelPickerOpen) && modelCatalog != null) {
        WatchOpenModelCatalog(modelCatalogWatch, onReloadModelCatalog)
    }
    if (providerPickerOpen && modelCatalog != null) {
        ProviderCatalogPickerSheet(
            catalog = modelCatalog,
            quotaWatch = modelCatalogWatch,
            selectedProviderSlug = provider,
            onSelect = { chosen ->
                edit(value.takeIf { it in chosen.models }.orEmpty(), chosen.slug)
            },
            onSwitchToManual = { useCatalogMode = false },
            onDismiss = { providerPickerOpen = false },
        )
    }

    if (modelPickerOpen && modelCatalog != null) {
        ModelCatalogPickerSheet(
            title = "选择模型",
            catalog = modelCatalog,
            quotaWatch = modelCatalogWatch,
            selectedProvider = provider,
            selectedModel = value,
            providerSlugFilter = provider.takeIf { pSlug -> modelCatalog.providers.any { it.slug.equals(pSlug, ignoreCase = true) } },
            onSelect = { chosenProvider, chosenModel ->
                edit(chosenModel, chosenProvider)
            },
            onSwitchToManual = { useCatalogMode = false },
            onDismiss = { modelPickerOpen = false },
        )
    }

    val message = warning
    if (message != null) {
        SettingsConfirmDialog(
            title = "确认更改模型",
            impact = message,
            confirmLabel = "确认更改",
            onConfirm = { save(true) },
            onDismiss = { warning = null },
        )
    }
}

@Composable
private fun CatalogPickerField(
    label: String,
    displayValue: String,
    placeholder: Boolean,
    enabled: Boolean,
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
        color = if (scheme.surface.luminance() < 0.5f) scheme.surfaceContainerHigh else scheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, scheme.outline.copy(alpha = if (enabled) 0.7f else 0.35f)),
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
                    color = scheme.onSurfaceVariant,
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
