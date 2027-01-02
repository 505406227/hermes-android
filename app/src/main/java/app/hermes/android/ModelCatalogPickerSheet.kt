package app.hermes.android

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph

/** Strips long `provider/` prefix for compact mobile pills while keeping full text for TalkBack. */
internal fun shortModelDisplayName(
    model: String,
    resources: Resources,
): String = shortModelDisplayName(model).ifEmpty { resources.getString(R.string.parity_tools_no_model) }

/** Strips long `provider/` prefix for compact mobile pills while keeping full text for TalkBack. */
internal fun shortModelDisplayName(model: String): String {
    val trimmed = model.trim()
    if (trimmed.isEmpty()) return ""
    val afterSlash = trimmed.substringAfterLast('/')
    return afterSlash.ifBlank { trimmed }
}

@Immutable
internal data class ModelCatalogEntry(
    val providerSlug: String,
    val providerName: String,
    val modelId: String,
    val authenticated: Boolean,
    val isCurrentProvider: Boolean,
    val favoriteKey: String,
    val isFavorite: Boolean,
    val originalOrder: Int,
)

/** A catalog can contain aliases with equal display names, duplicate rows and
 * colliding provider IDs. Never pick an arbitrary route from a collision. */
internal fun ModelCatalogSnapshot.uniqueRoutes(): List<DesensitizedModelProvider> {
    val counts = providers.groupingBy { it.slug.lowercase() }.eachCount()
    val names = providers.groupingBy { it.name.trim().lowercase() }.eachCount()
    return providers.mapNotNull { row ->
        if (row.slug.isBlank() || counts[row.slug.lowercase()] != 1) return@mapNotNull null
        val label =
            if (row.name.isNotBlank() && names[row.name.trim().lowercase()] != 1) {
                "${row.name} · ${row.slug}"
            } else {
                row.name.ifBlank { row.slug }
            }
        row.copy(name = label, models = row.models.filter(String::isNotBlank).distinct())
    }
}

internal fun ModelCatalogSnapshot.selectedRoute(
    provider: String,
    model: String,
): String? =
    uniqueRoutes()
        .singleOrNull {
            (provider.isBlank() || it.slug.equals(provider, ignoreCase = true)) && model in it.models
        }?.slug

internal fun filterModelCatalogProviders(
    catalog: ModelCatalogSnapshot,
    query: String,
    providerSlugFilter: String? = null,
): List<DesensitizedModelProvider> {
    val q = query.trim().lowercase()
    val routes = catalog.uniqueRoutes()
    val scoped =
        if (providerSlugFilter.isNullOrBlank()) {
            routes
        } else {
            routes.filter { it.slug.equals(providerSlugFilter, ignoreCase = true) }
        }
    if (q.isEmpty()) return scoped.filter { it.models.isNotEmpty() }
    return scoped.mapNotNull { provider ->
        val providerMatch = provider.slug.lowercase().contains(q) || provider.name.lowercase().contains(q)
        val matchedModels =
            if (providerMatch) {
                provider.models
            } else {
                provider.models.filter { it.lowercase().contains(q) }
            }
        if (matchedModels.isEmpty()) null else provider.copy(models = matchedModels)
    }
}

internal fun sortAndFilterModelCatalog(
    catalog: ModelCatalogSnapshot,
    query: String,
    favorites: Set<String> = emptySet(),
    sort: ModelCatalogSort = ModelCatalogSort.DEFAULT,
    favoritesOnly: Boolean = false,
    authenticatedOnly: Boolean = false,
    providerSlugFilter: String? = null,
): List<ModelCatalogEntry> {
    val filteredProviders = filterModelCatalogProviders(catalog, query, providerSlugFilter)
    val entries = mutableListOf<ModelCatalogEntry>()
    var order = 0
    for (provider in filteredProviders) {
        if (authenticatedOnly && !provider.authenticated) continue
        val displayProvider = provider.name.ifBlank { provider.slug }
        for (modelId in provider.models) {
            val favKey = modelFavoriteKey(provider.slug, modelId)
            val isFav = favKey in favorites
            if (favoritesOnly && !isFav) continue
            entries +=
                ModelCatalogEntry(
                    providerSlug = provider.slug,
                    providerName = displayProvider,
                    modelId = modelId,
                    authenticated = provider.authenticated,
                    isCurrentProvider = provider.isCurrent,
                    favoriteKey = favKey,
                    isFavorite = isFav,
                    originalOrder = order++,
                )
        }
    }
    return when (sort) {
        ModelCatalogSort.DEFAULT -> entries
        ModelCatalogSort.FAVORITES_FIRST ->
            entries.sortedWith(
                compareByDescending<ModelCatalogEntry> { it.isFavorite }
                    .thenBy { it.originalOrder },
            )
        ModelCatalogSort.NAME_ASC ->
            entries.sortedWith(
                compareBy<ModelCatalogEntry> { shortModelDisplayName(it.modelId).lowercase() }
                    .thenBy { it.modelId.lowercase() }
                    .thenBy { it.providerSlug.lowercase() },
            )
        ModelCatalogSort.PROVIDER ->
            entries.sortedWith(
                compareBy<ModelCatalogEntry> { it.providerName.lowercase() }
                    .thenBy { shortModelDisplayName(it.modelId).lowercase() }
                    .thenBy { it.originalOrder },
            )
    }
}

internal fun filterProvidersOnly(
    catalog: ModelCatalogSnapshot,
    query: String,
): List<DesensitizedModelProvider> {
    val q = query.trim().lowercase()
    val routes = catalog.uniqueRoutes()
    if (q.isEmpty()) return routes
    return routes.filter { provider ->
        provider.slug.lowercase().contains(q) ||
            provider.name.lowercase().contains(q) ||
            provider.models.any { it.lowercase().contains(q) }
    }
}

@Composable
internal fun CatalogSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    inputModifier: Modifier = Modifier,
    onSearch: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = HandTarget)
                .clip(CircleShape)
                .background(scheme.surfaceContainerHigh, CircleShape)
                .padding(start = 16.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.weight(1f).padding(vertical = 6.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (query.isEmpty()) {
                Text(
                    text = placeholder,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                enabled = enabled,
                singleLine = true,
                textStyle =
                    MaterialTheme.typography.bodyMedium.copy(
                        color = scheme.onSurface,
                    ),
                cursorBrush = SolidColor(scheme.primary),
                keyboardOptions = if (onSearch == null) KeyboardOptions.Default else KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = onSearch?.let { search -> KeyboardActions(onSearch = { search() }) } ?: KeyboardActions.Default,
                modifier = inputModifier.fillMaxWidth().semantics { contentDescription = placeholder },
            )
        }
        if (query.isNotEmpty() && enabled) {
            HermesIconButton(
                icon = AppIconName.Close,
                contentDescription = stringResource(R.string.parity_setup_clear_field),
                compact = true,
                onClick = { onQueryChange("") },
            )
        }
    }
}

@Composable
internal fun ModelStar(
    route: String,
    model: String,
    favorite: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    IconButton(
        enabled = enabled,
        onClick = onClick,
        modifier = Modifier.size(HandTarget).testTag("favorite-$route/$model").semantics { selected = favorite },
    ) {
        HermesIconGlyph(
            contentDescription = if (favorite) "取消收藏 $route / $model" else "收藏 $route / $model",
            icon = if (favorite) HermesIcon.StarFill else HermesIcon.Star,
            size = 20.dp,
            tint = if (favorite) scheme.primary else scheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun ModelSortMenu(
    sort: ModelCatalogSort,
    enabled: Boolean,
    onChoose: (ModelCatalogSort) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { open = true },
            enabled = enabled,
            modifier = Modifier.heightIn(min = HandTarget).semantics { contentDescription = "排序，${sort.label}" },
        ) {
            Text(sort.label)
            AppIcon(AppIconName.ChevronDown, size = 16.dp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            ModelCatalogSort.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label) },
                    modifier = Modifier.semantics { selected = option == sort },
                    onClick = {
                        open = false
                        onChoose(option)
                    },
                    trailingIcon = { if (option == sort) AppIcon(AppIconName.Check, size = 18.dp) },
                )
            }
        }
    }
}

/**
 * Reusable searchable model list shared by Session Model Sheet and Bot Profile Model Picker.
 * Supports local per-(account, profile) star favorites (independent 48dp touch area) and
 * segmented sort controls, using primaryContainer and SemiBold for selection.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ModelCatalogSearchContent(
    catalog: ModelCatalogSnapshot,
    selectedProvider: String,
    selectedModel: String,
    enabled: Boolean = true,
    applyingModel: String? = null,
    providerSlugFilter: String? = null,
    maxListHeight: Dp = 320.dp,
    onSelect: (providerSlug: String, model: String) -> Unit,
    onSwitchToManual: (() -> Unit)? = null,
    favoriteModels: Set<String> = emptySet(),
    onToggleFavorite: ((favoriteKey: String) -> Unit)? = null,
    sortMode: ModelCatalogSort = ModelCatalogSort.DEFAULT,
    onSelectSortMode: ((ModelCatalogSort) -> Unit)? = null,
    showFilterAndSortControls: Boolean = true,
    signals: RelaySignals? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    var query by remember(providerSlugFilter) { mutableStateOf("") }
    var favoritesOnly by remember(providerSlugFilter) { mutableStateOf(false) }
    var authenticatedOnly by remember(providerSlugFilter) { mutableStateOf(false) }
    var localSort by remember(sortMode) { mutableStateOf(sortMode) }
    val activeSort = if (onSelectSortMode != null) sortMode else localSort
    val selectedRoute =
        remember(catalog, selectedProvider, selectedModel) {
            catalog.selectedRoute(selectedProvider, selectedModel)
        }

    val entries =
        remember(catalog, query, favoriteModels, activeSort, favoritesOnly, authenticatedOnly, providerSlugFilter) {
            sortAndFilterModelCatalog(
                catalog = catalog,
                query = query,
                favorites = favoriteModels,
                sort = activeSort,
                favoritesOnly = favoritesOnly,
                authenticatedOnly = authenticatedOnly,
                providerSlugFilter = providerSlugFilter,
            )
        }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CatalogSearchBar(
            query = query,
            onQueryChange = { query = it },
            placeholder = if (providerSlugFilter.isNullOrBlank()) "搜索模型或服务商" else "搜索模型名称或 ID",
            enabled = enabled,
        )

        if (showFilterAndSortControls) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onSwitchToManual != null) {
                    TextButton(enabled = enabled, onClick = onSwitchToManual) { Text("手动输入") }
                }
                if (onToggleFavorite != null || favoriteModels.isNotEmpty()) {
                    HermesFilterChip(
                        label = "收藏",
                        selected = favoritesOnly,
                        count = favoriteModels.size.takeIf { it > 0 },
                        enabled = enabled,
                        onClick = { favoritesOnly = !favoritesOnly },
                    )
                }
                HermesFilterChip(
                    label = "已认证",
                    selected = authenticatedOnly,
                    enabled = enabled,
                    onClick = { authenticatedOnly = !authenticatedOnly },
                )
                ModelSortMenu(activeSort, enabled) { chosen ->
                    localSort = chosen
                    onSelectSortMode?.invoke(chosen)
                }
            }
        }

        if (entries.isEmpty()) {
            SettingsNoticeCard(
                text =
                    when {
                        favoritesOnly -> "还没有收藏的模型"
                        query.isBlank() -> "当前目录没有可选模型"
                        else -> "没有找到匹配「$query」的模型"
                    },
                tone = HermesBadgeTone.Neutral,
            )
        } else {
            val resources = LocalResources.current
            LazyColumn(
                modifier = Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(max = maxListHeight),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(entries, key = { it.favoriteKey }) { entry ->
                    val isSelected =
                        entry.modelId.equals(selectedModel, ignoreCase = false) &&
                            entry.providerSlug == selectedRoute
                    val isApplying = applyingModel == "${entry.providerSlug}:${entry.modelId}"
                    val rowShape = MaterialTheme.shapes.medium
                    val containerColor = if (isSelected) scheme.primaryContainer else scheme.surfaceContainerLow
                    val contentColor = if (isSelected) scheme.onPrimaryContainer else scheme.onSurface
                    val supportingColor =
                        if (isSelected) {
                            scheme.onPrimaryContainer.copy(alpha = 0.78f)
                        } else {
                            scheme.onSurfaceVariant
                        }

                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .clip(rowShape)
                                .background(containerColor, rowShape),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = 52.dp)
                                    .clickable(
                                        enabled = enabled && applyingModel == null,
                                        role = Role.RadioButton,
                                        onClickLabel = "选择模型 ${entry.providerName} ${entry.modelId}",
                                    ) {
                                        onSelect(entry.providerSlug, entry.modelId)
                                    }.semantics { selected = isSelected }
                                    .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = shortModelDisplayName(entry.modelId, resources),
                                color = contentColor,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis,
                            )
                            val meta =
                                buildString {
                                    append(entry.providerName)
                                    if (!entry.authenticated) append(" · 未认证")
                                    append(" · ")
                                    append(entry.modelId)
                                }
                            Text(
                                text = meta,
                                color = supportingColor,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            signals.message(entry.providerSlug, entry.modelId)?.let {
                                Text(it, style = MaterialTheme.typography.labelSmall, color = supportingColor)
                            }
                        }

                        if (isApplying) {
                            Box(
                                modifier = Modifier.size(48.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (reducedMotion) {
                                    Text("…", fontSize = 12.sp, color = scheme.primary)
                                } else {
                                    LoadingIndicator(modifier = Modifier.size(18.dp), color = scheme.primary)
                                }
                            }
                        } else if (isSelected && onToggleFavorite == null) {
                            Box(
                                modifier = Modifier.size(40.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                AppIcon(
                                    name = AppIconName.Check,
                                    size = 18.dp,
                                    tint = scheme.onPrimaryContainer,
                                )
                            }
                        }

                        if (onToggleFavorite != null) {
                            ModelStar(entry.providerSlug, entry.modelId, entry.isFavorite, enabled) {
                                onToggleFavorite(entry.favoriteKey)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CatalogHeading(
    title: String,
    catalog: ModelCatalogSnapshot,
    watch: ModelCatalogWatch?,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        PickerQuotaButton(catalog, watch)
    }
    if (remember(catalog) { catalog.uniqueRoutes().size != catalog.providers.size }) {
        Text("服务商 ID 缺失或重复。请先核对服务商配置。", color = MaterialTheme.colorScheme.error)
    }
    watch?.library?.notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ModelCatalogPickerSheet(
    title: String,
    catalog: ModelCatalogSnapshot,
    quotaWatch: ModelCatalogWatch? = null,
    selectedProvider: String,
    selectedModel: String,
    providerSlugFilter: String? = null,
    onSelect: (providerSlug: String, model: String) -> Unit,
    onSwitchToManual: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    favoriteModels: Set<String> = emptySet(),
    onToggleFavorite: ((String) -> Unit)? = null,
    sortMode: ModelCatalogSort = ModelCatalogSort.DEFAULT,
    onSelectSortMode: ((ModelCatalogSort) -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape =
            MaterialTheme.shapes.extraLarge.copy(
                bottomStart =
                    androidx.compose.foundation.shape
                        .CornerSize(0.dp),
                bottomEnd =
                    androidx.compose.foundation.shape
                        .CornerSize(0.dp),
            ),
        containerColor = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 20.dp)
                    .semantics { contentDescription = title.ifBlank { "选择模型" } },
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val library = quotaWatch?.library
            val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
            if (!keyboard) CatalogHeading(title, catalog, quotaWatch)
            ModelCatalogSearchContent(
                catalog = catalog,
                selectedProvider = selectedProvider,
                selectedModel = selectedModel,
                providerSlugFilter = providerSlugFilter,
                maxListHeight = 380.dp,
                favoriteModels = library?.favorites ?: favoriteModels,
                onToggleFavorite = library?.let { it::toggle } ?: onToggleFavorite,
                sortMode = library?.sort ?: sortMode,
                onSelectSortMode = library?.let { it::sortBy } ?: onSelectSortMode,
                showFilterAndSortControls = !keyboard,
                signals = quotaWatch?.signals,
                onSelect = { providerSlug, model ->
                    onSelect(providerSlug, model)
                    onDismiss()
                },
                onSwitchToManual =
                    onSwitchToManual?.let { switchManual ->
                        {
                            onDismiss()
                            switchManual()
                        }
                    },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ProviderCatalogPickerSheet(
    catalog: ModelCatalogSnapshot,
    quotaWatch: ModelCatalogWatch? = null,
    selectedProviderSlug: String,
    onSelect: (DesensitizedModelProvider) -> Unit,
    onSwitchToManual: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember { mutableStateOf("") }
    val filtered = remember(catalog, query) { filterProvidersOnly(catalog, query) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape =
            MaterialTheme.shapes.extraLarge.copy(
                bottomStart =
                    androidx.compose.foundation.shape
                        .CornerSize(0.dp),
                bottomEnd =
                    androidx.compose.foundation.shape
                        .CornerSize(0.dp),
            ),
        containerColor = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 20.dp)
                    .semantics { contentDescription = "选择服务商" },
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (WindowInsets.ime.getBottom(LocalDensity.current) == 0) CatalogHeading("选择服务商", catalog, quotaWatch)
            CatalogSearchBar(
                query = query,
                onQueryChange = { query = it },
                placeholder = "搜索服务商名称",
            )
            if (filtered.isEmpty()) {
                SettingsNoticeCard(
                    text = if (query.isBlank()) "暂无可选服务商" else "没有找到匹配「$query」的服务商",
                    tone = HermesBadgeTone.Neutral,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(filtered, key = { it.slug }) { provider ->
                        val isSelected = provider.slug.equals(selectedProviderSlug, ignoreCase = true)
                        HermesListRow(
                            title = provider.name.ifBlank { provider.slug },
                            subtitle = "${provider.slug} · ${provider.models.size} 个模型",
                            selected = isSelected,
                            onClick = {
                                onSelect(provider)
                                onDismiss()
                            },
                            trailingContent =
                                if (isSelected) {
                                    {
                                        AppIcon(
                                            name = AppIconName.Check,
                                            size = 18.dp,
                                            tint = scheme.onPrimaryContainer,
                                        )
                                    }
                                } else {
                                    null
                                },
                        )
                    }
                }
            }
            if (onSwitchToManual != null) {
                HermesButton(
                    text = "手动输入",
                    style = HermesButtonStyle.Text,
                    onClick = {
                        onDismiss()
                        onSwitchToManual()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
