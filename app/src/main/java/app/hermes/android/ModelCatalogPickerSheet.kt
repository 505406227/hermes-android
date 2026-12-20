package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Strips long `provider/` prefix for compact mobile pills while keeping full text for TalkBack. */
internal fun shortModelDisplayName(model: String): String {
    val trimmed = model.trim()
    if (trimmed.isEmpty()) return "未选择模型"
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

internal fun filterModelCatalogProviders(
    catalog: ModelCatalogSnapshot,
    query: String,
    providerSlugFilter: String? = null,
): List<DesensitizedModelProvider> {
    val q = query.trim().lowercase()
    val scoped =
        if (providerSlugFilter.isNullOrBlank()) {
            catalog.providers
        } else {
            catalog.providers.filter { it.slug.equals(providerSlugFilter, ignoreCase = true) }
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
    val normalizedFavs = favorites.mapTo(mutableSetOf()) { it.trim().lowercase() }
    val filteredProviders = filterModelCatalogProviders(catalog, query, providerSlugFilter)
    val entries = mutableListOf<ModelCatalogEntry>()
    var order = 0
    for (provider in filteredProviders) {
        if (authenticatedOnly && !provider.authenticated) continue
        val displayProvider = provider.name.ifBlank { provider.slug }
        for (modelId in provider.models) {
            val favKey = modelFavoriteKey(provider.slug, modelId)
            val isFav = favKey.lowercase() in normalizedFavs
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
    if (q.isEmpty()) return catalog.providers
    return catalog.providers.filter { provider ->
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
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clip(CircleShape)
                .background(scheme.surfaceContainerHigh, CircleShape)
                .padding(start = 16.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.weight(1f).padding(vertical = 10.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (query.isEmpty()) {
                Text(
                    text = placeholder,
                    color = scheme.onSurfaceVariant,
                    fontSize = 13.5.sp,
                    lineHeight = 18.sp,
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
                        fontSize = 13.5.sp,
                    ),
                cursorBrush = SolidColor(scheme.primary),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = placeholder },
            )
        }
        if (query.isNotEmpty() && enabled) {
            HermesIconButton(
                icon = AppIconName.Close,
                contentDescription = "清空搜索",
                compact = true,
                onClick = { onQueryChange("") },
            )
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
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    var query by remember(providerSlugFilter) { mutableStateOf("") }
    var favoritesOnly by remember(providerSlugFilter) { mutableStateOf(false) }
    var authenticatedOnly by remember(providerSlugFilter) { mutableStateOf(false) }
    var localSort by remember(sortMode) { mutableStateOf(sortMode) }
    val activeSort = if (onSelectSortMode != null) sortMode else localSort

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
            }

            val sortOptions = remember { listOf("默认", "收藏优先", "名称", "服务商") }
            val sortValues = ModelCatalogSort.entries
            HermesSegmentedControl(
                options = sortOptions,
                selectedIndex = sortValues.indexOf(activeSort).coerceAtLeast(0),
                enabled = enabled,
                onSelect = { idx ->
                    val chosen = sortValues.getOrElse(idx) { ModelCatalogSort.DEFAULT }
                    localSort = chosen
                    onSelectSortMode?.invoke(chosen)
                },
                modifier = Modifier.fillMaxWidth(),
            )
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
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = maxListHeight),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(entries, key = { "${it.providerSlug}:${it.modelId}" }) { entry ->
                    val isSelected =
                        entry.modelId.equals(selectedModel, ignoreCase = false) &&
                            (selectedProvider.isBlank() || entry.providerSlug.equals(selectedProvider, ignoreCase = true))
                    val isApplying = applyingModel == "${entry.providerSlug}:${entry.modelId}"
                    val rowShape = RoundedCornerShape(16.dp)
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
                                text = shortModelDisplayName(entry.modelId),
                                color = contentColor,
                                fontSize = 13.5.sp,
                                lineHeight = 18.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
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
                                fontSize = 11.sp,
                                lineHeight = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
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
                            // 独立 48dp 收藏星标热区：点击仅切换收藏，绝不触发切模型
                            Box(
                                modifier =
                                    Modifier
                                        .size(48.dp)
                                        .clip(CircleShape)
                                        .clickable(
                                            enabled = enabled,
                                            role = Role.Button,
                                            onClickLabel = if (entry.isFavorite) "取消收藏" else "收藏模型",
                                        ) {
                                            onToggleFavorite(entry.favoriteKey)
                                        }.semantics {
                                            role = Role.Button
                                            contentDescription =
                                                if (entry.isFavorite) {
                                                    "取消收藏 ${shortModelDisplayName(entry.modelId)}"
                                                } else {
                                                    "收藏 ${shortModelDisplayName(entry.modelId)}"
                                                }
                                        },
                                contentAlignment = Alignment.Center,
                            ) {
                                AppIcon(
                                    name = if (entry.isFavorite) AppIconName.Star else AppIconName.StarOff,
                                    size = 20.dp,
                                    tint = if (entry.isFavorite) contentColor else supportingColor,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (onSwitchToManual != null) {
            HermesButton(
                text = "手动输入",
                style = HermesButtonStyle.Text,
                enabled = enabled,
                onClick = onSwitchToManual,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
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
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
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
            PickerQuotaButton(catalog, quotaWatch)
            ModelCatalogSearchContent(
                catalog = catalog,
                selectedProvider = selectedProvider,
                selectedModel = selectedModel,
                providerSlugFilter = providerSlugFilter,
                maxListHeight = 380.dp,
                favoriteModels = favoriteModels,
                onToggleFavorite = onToggleFavorite,
                sortMode = sortMode,
                onSelectSortMode = onSelectSortMode,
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
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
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
            PickerQuotaButton(catalog, quotaWatch)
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
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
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
