package app.hermes.android

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ProfileSettingsAvatar(
    store: BotProfileStore,
    book: BotAvatarBook,
    profile: String,
    grant: Long,
    onBack: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val choice = book.choice(profile)
    var failure by remember(book, profile) { mutableStateOf<String?>(null) }
    var writing by remember(book, profile) { mutableStateOf(false) }
    var pickingMotion by remember(book, profile, store, grant) { mutableStateOf<Boolean?>(null) }

    fun permitted() = store.avatarGrant(profile) == grant

    fun update(change: suspend AvatarImport.(AvatarSettings) -> AvatarSettings) {
        if (writing || !permitted()) return
        failure = null
        writing = true
        scope.launch {
            try {
                book.update(profile, ::permitted, change)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (problem: BotProfileProblem) {
                failure = problem.message
            } catch (_: Exception) {
                failure = "无法保存头像，请检查图片和可用空间后重试"
            } finally {
                writing = false
            }
        }
    }

    fun picked(
        motion: Boolean,
        uris: List<Uri>,
    ) {
        val expected = pickingMotion
        pickingMotion = null
        if (uris.isEmpty()) return
        if (expected != motion || !permitted()) {
            failure = "当前 Bot 已变化，请重新选择图片"
            return
        }
        update { select(context, it, uris, motion) }
    }

    val single = rememberLauncherForActivityResult(PickVisualMedia()) { picked(false, listOfNotNull(it)) }
    val multiple =
        rememberLauncherForActivityResult(PickMultipleVisualMedia(MAX_AVATAR_SLIDES)) { picked(true, it) }

    fun pick(motion: Boolean) {
        failure = null
        pickingMotion = motion
        try {
            if (motion) {
                multiple.launch(
                    PickVisualMediaRequest
                        .Builder()
                        .setMediaType(PickVisualMedia.ImageOnly)
                        .setOrderedSelection(true)
                        .build(),
                )
            } else {
                single.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
            }
        } catch (_: RuntimeException) {
            pickingMotion = null
            failure = "此设备无法打开系统图库"
        }
    }

    var serverPage by remember(store, profile, grant) { mutableStateOf(false) }
    if (serverPage && permitted()) {
        ServerAvatarEditor(store, profile, grant) { serverPage = false }
        return
    }
    val enabled = !writing && pickingMotion == null && permitted()
    ProfileSettingsLayout("头像设置", onBack) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BotAvatar(
                profile,
                104.dp,
                bitmap = store.avatars[profile],
                contentDescription = store.summaries[profile]?.label ?: profile,
            )
            Text("当前头像", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        failure?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
        SettingsSectionHeader("仅本机")
        SettingsSegmentedGroup {
            AvatarSourceRow(
                book = book,
                title = "静态头像",
                detail =
                    when {
                        choice.still != null -> "已从图库选择"
                        choice.cover != null -> "使用动态头像首帧"
                        profile in store.avatars -> "使用服务器头像"
                        else -> "从系统图库选择"
                    },
                thumbnail = choice.still,
                enabled = enabled,
                index = 0,
                select = { pick(false) },
                remove = { update { it.copy(still = null) } },
            )
            AvatarSourceRow(
                book = book,
                title = "动态头像",
                detail =
                    when {
                        choice.clip?.endsWith(".gif") == true -> "GIF"
                        choice.clip != null -> "动态 WebP"
                        choice.motion.isNotEmpty() -> "${choice.motion.size} 张图片 · 每 ${AVATAR_SLIDE_MILLIS / 1000} 秒轮播"
                        else -> "GIF、动态 WebP 或多张图片轮播"
                    },
                thumbnail = choice.cover,
                enabled = enabled,
                index = 1,
                select = { pick(true) },
                remove = { update { it.copy(motion = emptyList()) } },
            )
        }
        SettingsSectionHeader("播放方式")
        PlaybackChoices(choice.playback, enabled) { next ->
            if (choice.playback != next) update { it.copy(playback = next) }
        }
        TextButton(
            onClick = { update { AvatarSettings() } },
            enabled = enabled && choice != AvatarSettings(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("恢复默认头像")
        }
        SettingsSectionHeader("服务器")
        HermesListRow(
            title = "服务器头像",
            subtitle = "跨设备共享",
            icon = AppIconName.Server,
            enabled = enabled,
            modifier = Modifier.hermesSegmentedCard(0, 1),
            trailingContent = { AppIcon(AppIconName.ChevronRight, size = 16.dp) },
            onClick = { serverPage = true },
        )
    }
}

private class RemoteAvatarPreview(
    val current: ByteArray?,
    val image: android.graphics.Bitmap?,
)

@Composable
private fun ServerAvatarEditor(
    store: BotProfileStore,
    profile: String,
    grant: Long,
    onBack: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var source by remember(store, profile, grant) { mutableStateOf<RemoteAvatarPreview?>(null) }
    var draft by remember(store, profile, grant) { mutableStateOf<RemoteAvatarPreview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var success by remember { mutableStateOf<String?>(null) }
    var needsRead by remember { mutableStateOf(false) }

    fun permitted() = store.avatarGrant(profile) == grant

    suspend fun preview(bytes: ByteArray?) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            RemoteAvatarPreview(bytes, bytes?.let(::botAvatarPreview))
        }

    fun run(
        writing: Boolean,
        action: suspend () -> Unit,
    ) {
        if (!permitted() || busy) return
        error = null
        success = null
        busy = true
        scope.launch {
            try {
                action()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                error = botProfileFeedback(failure, writing)
                if (writing) needsRead = true
            } finally {
                busy = false
            }
        }
    }

    fun read() =
        run(false) {
            val result = preview(store.serverAvatar(profile, grant))
            if (permitted()) {
                source = result
                needsRead = false
            }
        }

    val picker =
        rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
            val expected = picking
            picking = false
            if (uri != null && expected && permitted()) {
                run(false) {
                    val next = preview(pickedBotAvatar(context, uri))
                    if (permitted()) draft = next
                }
            }
        }
    LaunchedEffect(store, profile, grant) { read() }
    ProfileSettingsLayout(
        "服务器头像",
        onBack = onBack,
        backEnabled = !busy,
        onRefresh = if (busy || picking) null else ::read,
    ) {
        Text("@$profile", style = MaterialTheme.typography.headlineSmall)
        store.serverLabel?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (!permitted()) {
            SettingsNoticeCard(CHANGED_ROUTE_OWNER)
            return@ProfileSettingsLayout
        }
        error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
        success?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
        val baseline = source
        val next = draft
        val ready = baseline != null && !busy && !picking && !needsRead
        val cachedAvatar = store.avatars[profile]
        val displayedOld =
            when {
                baseline != null -> baseline.image ?: cachedAvatar?.takeIf { baseline.current != null }
                else -> cachedAvatar
            }
        if (displayedOld != null) {
            Image(
                displayedOld.asImageBitmap(),
                "当前服务器头像",
                modifier = Modifier.size(88.dp).clip(CircleShape),
                contentScale = ContentScale.Crop,
            )
            if (busy && baseline == null) {
                HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.45f).height(12.dp))
            }
        } else if (busy && baseline == null) {
            HermesShimmerBox(modifier = Modifier.size(88.dp), shape = CircleShape)
            HermesShimmerCard(lines = 1)
        } else if (baseline != null) {
            Text("尚未设置头像", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!busy && (baseline == null || needsRead)) {
            HermesButton("重新读取", onClick = ::read, enabled = !picking)
        }
        if (baseline == null) return@ProfileSettingsLayout
        if (busy) {
            HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.55f).height(10.dp))
        }
        if (next == null) {
            HermesButton(
                "选择图片",
                enabled = ready,
                leadingIcon = AppIconName.Photo,
                onClick = {
                    picking = true
                    try {
                        picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                    } catch (_: RuntimeException) {
                        picking = false
                        error = "此设备无法打开系统图库"
                    }
                },
            )
            if (baseline.current != null) {
                HermesButton(
                    "移除服务器头像",
                    onClick = { draft = RemoteAvatarPreview(null, null) },
                    style = HermesButtonStyle.Text,
                    destructive = true,
                    enabled = ready,
                    maxLines = 2,
                )
            }
        } else {
            if (next.image == null) {
                SettingsNoticeCard("将移除 @$profile 的服务器头像。", tone = HermesBadgeTone.Warning)
            } else {
                SettingsSectionHeader("将上传这张静态图片")
                Image(
                    next.image.asImageBitmap(),
                    "新服务器头像",
                    modifier = Modifier.size(116.dp).clip(CircleShape),
                    contentScale = ContentScale.Crop,
                )
            }
            HermesButton(
                if (next.current == null) "确认移除" else "上传并保存",
                enabled = ready,
                style = if (next.current == null) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                onClick = {
                    run(true) {
                        store.saveServerAvatar(profile, grant, baseline.current, next.current)
                        if (permitted()) {
                            source = next
                            draft = null
                            success = if (next.current == null) "已移除服务器头像" else "已保存服务器头像"
                        }
                    }
                },
            )
            HermesButton("取消", onClick = { draft = null }, style = HermesButtonStyle.Text, enabled = !busy)
        }
    }
}

@Composable
private fun AvatarSourceRow(
    book: BotAvatarBook,
    title: String,
    detail: String,
    thumbnail: String?,
    enabled: Boolean,
    index: Int,
    select: () -> Unit,
    remove: () -> Unit,
) {
    ProfileSettingsRow(
        title,
        detail,
        enabled,
        index = index,
        count = 2,
        showChevron = thumbnail == null,
        trailing = {
            if (thumbnail != null) {
                var image by remember(book, thumbnail) { mutableStateOf(book.thumbnails.cached(thumbnail)) }
                LaunchedEffect(book, thumbnail) { image = book.thumbnails.read(thumbnail) }
                image?.let {
                    Image(it.asImageBitmap(), null, Modifier.size(36.dp).clip(CircleShape), contentScale = ContentScale.Crop)
                }
                IconButton(onClick = remove, enabled = enabled) {
                    Icon(painterResource(R.drawable.ic_session_search_clear), "移除$title")
                }
            }
        },
        onClick = select,
    )
}

@Composable
private fun PlaybackChoices(
    current: AvatarPlayback,
    enabled: Boolean,
    select: (AvatarPlayback) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 344.dp * LocalDensity.current.fontScale) {
            SettingsChoiceLine(AvatarPlayback.entries, current, { it.label }, enabled, select)
        } else {
            SettingsSegmentedGroup(Modifier.selectableGroup()) {
                for (option in AvatarPlayback.entries) {
                    val chosen = current == option
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = option.ordinal, count = AvatarPlayback.entries.size)
                            .selectable(chosen, enabled, Role.RadioButton) { select(option) }
                            .heightIn(min = 52.dp)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(chosen, onClick = null, enabled = enabled)
                        Text(option.label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }
}
