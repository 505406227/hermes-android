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
