package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BotProfileHeading(
    store: BotProfileStore,
    profile: String,
) {
    val label = store.summaries[profile]?.label ?: profile
    Row(
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BotAvatar(profile, 64.dp, bitmap = store.avatars[profile])
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = label,
                modifier = Modifier.testTag("bot-profile-name"),
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleLargeEmphasized,
            )
            if (label != profile) Text("@$profile", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ProfileSettingsBot(
    store: BotProfileStore,
    profile: String?,
    onBack: () -> Unit,
    onChanged: () -> Unit,
    onSelectProfile: (String?) -> Unit,
    modelCatalog: ModelCatalogSnapshot? = null,
    modelCatalogLoading: Boolean = false,
    modelCatalogError: String? = null,
    modelCatalogWatch: ModelCatalogWatch? = null,
    onReloadModelCatalog: ((String) -> Unit)? = null,
    capabilities: ProfileCapabilitySnapshot? = null,
    onRefreshCapabilities: (() -> Unit)? = null,
    onMessage: ((String) -> Unit)? = null,
) {
    var field by rememberSaveable { mutableStateOf<BotProfileField?>(null) }
    var reading by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var choosingProfile by rememberSaveable { mutableStateOf(false) }
    var approvalRefresh by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val name = profile ?: store.directory?.defaultProfile
    val book = LocalAvatarBook.current
    var avatarPage by rememberSaveable(name) { mutableStateOf(false) }
    val avatarGrant = name?.let(store::avatarGrant)
    val row = name?.let(store.details::get)
    val summary = name?.let(store.summaries::get)
    val available = !store.directoryDenied && !store.loginExpired && (name == null || store.directory?.let { name in it.profiles } != false)
    val position = rememberScrollState()
    var overview by rememberSaveable(name) { mutableStateOf(false) }
    LaunchedEffect(available, avatarGrant) {
        if (!available) overview = false
        if (avatarGrant == null) avatarPage = false
    }
    LaunchedEffect(store) {
        try {
            store.refreshIfStale(profile)
        } catch (e: Exception) {
            botProfileFeedback(e)
        }
    }
    val modelReadable = row != null && store.directoryVerified
    LaunchedEffect(available, modelReadable) { if (!available || !modelReadable && field == BotProfileField.Model) field = null }

    fun saved() {
        field = null
        notice = "Bot 资料已保存"
        onChanged()
    }

    if (avatarPage && name != null && book != null && avatarGrant != null) {
        ProfileSettingsAvatar(store, book, name, avatarGrant) { avatarPage = false }
        return
    }
    if (overview && available && name != null && capabilities != null) {
        BotProfileCapabilities(store, name, capabilities, onRefreshCapabilities) { overview = false }
        return
    }
    val edit = field
    if (edit != null && available && (modelReadable || edit != BotProfileField.Model)) {
        if (edit == BotProfileField.Model && name != null && modelCatalog == null && !modelCatalogLoading && modelCatalogError == null) {
            LaunchedEffect(name, edit) { onReloadModelCatalog?.invoke(name) }
        }
        ProfileSettingsEditor(
            store = store,
            owner = name,
            initial = row,
            field = edit,
            onBack = { field = null },
            onSaved = ::saved,
            modelCatalog = modelCatalog,
            modelCatalogLoading = modelCatalogLoading,
            modelCatalogError = modelCatalogError,
            modelCatalogWatch = modelCatalogWatch,
            onReloadModelCatalog =
                if (name != null && onReloadModelCatalog != null) {
                    { onReloadModelCatalog(name) }
                } else {
                    null
                },
        )
        return
    }
    if (choosingProfile) {
        BotProfilePicker(
            store,
            name,
            onRetry = {
                scope.launch {
                    try {
                        store.refreshDirectory()
                    } catch (failure: Exception) {
                        notice = botProfileFeedback(failure)
                    }
                }
            },
            onDismiss = { choosingProfile = false },
            title = "选择要配置的 Bot",
        ) {
            choosingProfile = false
            onSelectProfile(it)
        }
    }
    ProfileSettingsLayout(
        "Bot 资料",
        onBack,
        scrollState = position,
        action = {
            TextButton(
                onClick = {
                    reading = true
                    approvalRefresh++
                    notice = ""
                    onRefreshCapabilities?.invoke()
                    scope.launch {
                        try {
                            store.reload(name)
                        } catch (e: Exception) {
                            notice = botProfileFeedback(e)
                        } finally {
                            reading = false
                        }
                    }
                },
                enabled = !reading,
            ) { Text("刷新") }
        },
    ) {
        val feedback =
            if (!available) {
                "当前 Bot 已不在此服务器的可用名单中"
            } else {
                notice.ifEmpty {
                    name?.let { store.errors[it] ?: store.avatarErrors[it] }.orEmpty().ifEmpty { store.directoryError }
                }
            }
        if (feedback.isNotEmpty()) {
            val feedbackTone =
                when {
                    !available -> HermesBadgeTone.Danger
                    feedback == "Bot 资料已保存" -> HermesBadgeTone.Success
                    else -> HermesBadgeTone.Warning
                }
            SettingsNoticeCard(text = feedback, tone = feedbackTone)
        }
        Column(
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (available && name != null) {
                BotProfileHeading(store, name)
            } else {
                Text(if (available) "Dashboard 默认 Bot" else "Bot 暂不可用", style = MaterialTheme.typography.titleMedium)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(onClick = { choosingProfile = true }) { Text("切换 Bot") }
                FilledTonalButton(onClick = { avatarPage = true }, enabled = book != null && avatarGrant != null) {
                    Text("头像设置")
                }
            }
        }
        SettingsSectionHeader("资料与模型")
        SettingsSegmentedGroup {
            val fields = BotProfileField.entries
            fields.forEachIndexed { index, item ->
                val value = if (item == BotProfileField.Title) summary?.label else row?.fieldText(item)
                val locked = !modelReadable && item == BotProfileField.Model
                val detail = if (locked) "请先刷新此 Bot 的模型资料" else value.orEmpty()
                val iconRes =
                    when (item) {
                        BotProfileField.Title -> R.drawable.ic_robot
                        BotProfileField.Description -> R.drawable.ic_info
                        BotProfileField.Soul -> R.drawable.ic_brain
                        BotProfileField.Model -> R.drawable.ic_skills
                    }
                ProfileSettingsRow(
                    title = item.label,
                    value = detail,
                    enabled = available && !locked,
                    iconRes = iconRes,
                    index = index,
                    count = fields.size,
                    showChevron = !locked,
                ) { field = item }
            }
        }
        if (available && name != null) {
            key(approvalRefresh) { BotDefaultApproval(store, name) }
            if (capabilities != null) {
                ProfileSettingsRow(
                    title = "能力概览",
                    value = capabilities.overviewText(),
                    iconRes = R.drawable.ic_skills,
                    onClick = { overview = true },
                )
            }
            if (onMessage != null) {
                HermesButton(
                    text = "发消息",
                    onClick = { if (store.canStartChat(name)) onMessage(name) },
                    modifier = Modifier.fillMaxWidth().testTag("message-profile"),
                    enabled = store.canStartChat(name),
                )
            }
        }
    }
}

internal fun BotProfileDetails.fieldText(field: BotProfileField): String =
    when (field) {
        BotProfileField.Title -> summary.title
        BotProfileField.Description -> description
        BotProfileField.Soul -> soul
        BotProfileField.Model -> model
    }
