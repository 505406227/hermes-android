package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.util.Consumer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
internal fun ListeningSession(
    accountKey: String,
    logged: Boolean,
    profiles: BotProfileStore,
    groups: HostedGroups,
    stores: WorkspaceReadStores,
) {
    val context = LocalContext.current
    val reports =
        (listOf(null) + profiles.directory?.profiles.orEmpty()).associateWith { profile ->
            key(stores, profile) {
                val cache = remember(stores, profile) { stores.forProfile(profile) }
                val revision by cache.accessRevision.collectAsState()
                ListeningReportAccess(cache, revision)
            }
        }
    val grant =
        ListeningAccess(
            profiles.directory,
            profiles.directoryVerified,
            profiles.directoryDenied,
            groups.rooms.mapTo(mutableSetOf()) { it.key },
            reports,
        )
    var boundAccount by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(accountKey, logged, grant) {
        if (logged) {
            if (boundAccount != accountKey) {
                ListeningVoiceSettings.switchAccount(context, accountKey)
                boundAccount = accountKey
            }
            ListeningQueue.sync(context, accountKey, grant)
        } else {
            boundAccount = null
            ListeningVoiceSettings.resetToOfflineForAccountChange(context, null)
            ListeningQueue.deactivate(accountKey)
        }
    }
    val activity = LocalActivity.current as? ComponentActivity
    DisposableEffect(activity, accountKey, logged) {
        val open =
            Consumer<Intent> { intent ->
                if (intent.action == OPEN_LISTENING_QUEUE) {
                    intent.action = null
                    if (logged && ListeningQueue.acceptsGeneration(intent.listeningGeneration())) ListeningQueue.openPanel = true
                }
            }
        activity?.intent?.let(open::accept)
        activity?.addOnNewIntentListener(open)
        onDispose { activity?.removeOnNewIntentListener(open) }
    }
    if (logged && ListeningQueue.openPanel) ListeningQueueDialog { ListeningQueue.openPanel = false }
}

@Composable
internal fun ListeningAction(
    body: String,
    title: String = "",
    profile: String? = null,
    jobId: String? = null,
    roomKey: String? = null,
    runId: String? = null,
    session: String? = null,
    messageKey: String? = null,
    modifier: Modifier = Modifier,
    onSpeak: ((String) -> Unit)? = null,
) {
    if (body.isBlank()) return
    val source = ListeningSource(profile, roomKey, session, jobId, runId)
    val context = LocalContext.current.applicationContext
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val actionAccent = LocalActionAccent.current
    var preparing by remember(body, source, messageKey) { mutableStateOf(false) }
    val isPlayingThis = ListeningQueue.isPlayingItem(messageKey, body, title, source)
    HermesIconButton(
        icon = if (isPlayingThis) AppIconName.Stop else AppIconName.Speaker,
        contentDescription = if (isPlayingThis) "停止朗读" else "朗读回答",
        compact = true,
        enabled = !preparing,
        modifier = modifier,
        tint = if (isPlayingThis) actionAccent else Color.Unspecified,
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
            when {
                isPlayingThis -> ListeningQueue.pause()
                onSpeak != null -> onSpeak(body)
                !ListeningQueue.signedIn || !ListeningQueue.allowed(source) ->
                    Toast.makeText(context, "当前无法朗读，请检查连接和语音偏好", Toast.LENGTH_SHORT).show()
                else -> {
                    val request = ListeningQueue.requestMessage()
                    preparing = true
                    scope.launch {
                        try {
                            val skipCode = ListeningQueue.voiceFor(source).skipCode
                            val passages = withContext(Dispatchers.Default) { spokenPassages(body, skipCode) }
                            ListeningQueue.playMessage(context, request, source, title, passages, messageKey) { reason ->
                                val hint =
                                    when {
                                        reason.startsWith("口述") || reason.contains("没有可朗读") -> reason
                                        else -> "暂时无法朗读，请检查「设置 → 语音偏好」"
                                    }
                                Toast.makeText(context, hint, Toast.LENGTH_SHORT).show()
                            }
                        } finally {
                            preparing = false
                        }
                    }
                }
            }
        },
    )
}

internal fun availableListeningTtsModes(serverTtsSupported: Boolean): List<ListeningTtsEngineMode> =
    if (serverTtsSupported) {
        ListeningTtsEngineMode.entries
    } else {
        listOf(
            ListeningTtsEngineMode.LOCAL_OFFLINE,
            ListeningTtsEngineMode.LOCAL_ONLINE_FALLBACK,
        )
    }

internal fun openSystemTtsSettings(context: Context) {
    val ttsIntent = Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(ttsIntent)
    } catch (_: ActivityNotFoundException) {
        try {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: RuntimeException) {
            Toast.makeText(context, "无法打开语音设置", Toast.LENGTH_SHORT).show()
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ListeningQueueDialog(
    serverTtsSupported: Boolean = ListeningServerTtsBridge.serverTtsSupportedState,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val actionAccent = LocalActionAccent.current
    val entries = ListeningQueue.items
    val item = entries.firstOrNull()
    val voice = item?.let { ListeningQueue.voiceFor(it) }
    val profile = item?.source?.profile
    val multipleBots = entries.any { it.source.profile != profile }
    val owner = ListeningVoiceSettings.activeAccountKey
    val generation = ListeningQueue.generation
    var sourceId by remember(owner, generation) { mutableStateOf<String?>(null) }

    fun changeEngine(
        target: ListeningItem?,
        mode: ListeningTtsEngineMode?,
    ) {
        sourceId = null
        val bot = target?.source?.profile ?: return
        if (owner == null ||
            !ListeningQueue.acceptsGeneration(generation) ||
            ListeningQueue.items.none { it.id == target.id && it.source == target.source }
        ) {
            return
        }
        if (ListeningVoiceSettings.update(context, owner, bot) { it.copy(engine = mode) }) {
            if (target.id == ListeningQueue.items.firstOrNull()?.id) ListeningQueue.clearMessage()
        } else {
            Toast.makeText(context, "未能保存朗读来源，请重试", Toast.LENGTH_SHORT).show()
        }
    }

    val selected = entries.firstOrNull { it.id == sourceId }
    if (selected?.source?.profile != null) {
        VoiceEngineDialog(selected.source.profile, serverTtsSupported, { sourceId = null }) { changeEngine(selected, it) }
    } else if (sourceId != null) {
        LaunchedEffect(sourceId) { sourceId = null }
    }
    val currentMode = voice?.engine
    val missingLocale = ListeningVoiceSettings.missingOfflineLocale
    val missingOfflineDetected =
        missingLocale != null ||
            ListeningQueue.message.startsWith("缺少可用的") ||
            ListeningQueue.message.contains("离线语音")
    val serverFailedDetected =
        currentMode == ListeningTtsEngineMode.SERVER_TTS &&
            profile != null &&
            (ListeningQueue.message.contains("服务端") || !serverTtsSupported)

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        title = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppIcon(
                    name = AppIconName.Speaker,
                    size = 20.dp,
                    tint = actionAccent,
                )
                Text(
                    text = "收听队列",
                    color = scheme.onSurface,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (entries.isNotEmpty()) HermesCountBadge(count = entries.size)
            }
        },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
            ) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!multipleBots && voice != null) {
                            val title = if (profile == null) "全局朗读来源" else "朗读来源 · $profile"
                            HermesListRow(
                                title = title,
                                subtitle = "${voice.engine.shortLabel} · ${voice.speedLabel}",
                                modifier = Modifier.testTag("voice-queue-source"),
                                trailingContent =
                                    if (profile == null) {
                                        null
                                    } else {
                                        { AppIcon(AppIconName.ChevronRight, size = 18.dp, tint = scheme.onSurfaceVariant) }
                                    },
                                onClick =
                                    if (profile == null) {
                                        null
                                    } else {
                                        { sourceId = item.id }
                                    },
                            )
                        }
                        if (missingOfflineDetected && currentMode != ListeningTtsEngineMode.SERVER_TTS) {
                            val langName =
                                missingLocale?.getDisplayLanguage(Locale.SIMPLIFIED_CHINESE)?.ifBlank { null } ?: "对应语种"
                            SettingsNoticeCard(
                                text = "手机尚未安装${langName}离线语音包，可前往系统设置下载。",
                                tone = HermesBadgeTone.Warning,
                            )
                            HermesButton(
                                text = "系统语音",
                                style = HermesButtonStyle.Tonal,
                                onClick = { openSystemTtsSettings(context) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (serverFailedDetected) {
                            HermesButton(
                                text = "切回离线",
                                style = HermesButtonStyle.Tonal,
                                onClick = { changeEngine(item, ListeningTtsEngineMode.LOCAL_OFFLINE) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (ListeningQueue.hasHeldItems) {
                            SettingsNoticeCard(
                                text = "部分材料已暂挂，确认访问权限后会重新显示。",
                                tone = HermesBadgeTone.Neutral,
                            )
                        } else if (entries.isEmpty()) {
                            SettingsNoticeCard(
                                text = "点回复末尾朗读图标即可加入收听。",
                                tone = HermesBadgeTone.Neutral,
                            )
                        }
                        if (ListeningQueue.message.isNotEmpty() &&
                            (!missingOfflineDetected || currentMode == ListeningTtsEngineMode.SERVER_TTS)
                        ) {
                            SettingsNoticeCard(
                                text = ListeningQueue.message,
                                tone = if (missingOfflineDetected || serverFailedDetected) HermesBadgeTone.Warning else HermesBadgeTone.Secondary,
                            )
                        }
                    }
                }
                itemsIndexed(entries, key = { _, item -> item.id }) { index, item ->
                    val current = item.id == entries.firstOrNull()?.id
                    val playingCurrent = current && ListeningQueue.playing
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = index, count = entries.size)
                                .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = item.title,
                                modifier = Modifier.weight(1f),
                                color = scheme.onSurface,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (item.paragraphs.size > 1) {
                                HermesTonalBadge(
                                    text = "第 ${item.position + 1} / ${item.paragraphs.size} 段",
                                    tone = if (playingCurrent) HermesBadgeTone.Primary else HermesBadgeTone.Neutral,
                                    tabular = true,
                                )
                            }
                        }
                        if (multipleBots) {
                            val options = ListeningQueue.voiceFor(item)
                            val canChange = item.source.profile != null
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .testTag(if (current) "voice-queue-source" else "voice-queue-${item.id}")
                                        .clickable(enabled = canChange, role = Role.Button) { sourceId = item.id }
                                        .heightIn(min = 42.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text =
                                        listOfNotNull(
                                            item.source.profile,
                                            options.engine.shortLabel,
                                            options.speedLabel,
                                        ).joinToString(" · "),
                                    style = MaterialTheme.typography.labelLarge,
                                    modifier = Modifier.weight(1f),
                                    color = scheme.primary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (canChange) AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.primary)
                            }
                        }
                        Text(
                            text = item.paragraphs[item.position],
                            color = scheme.onSurfaceVariant,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (playingCurrent) {
                                HermesButton(
                                    text = "暂停",
                                    style = HermesButtonStyle.Tonal,
                                    onClick = ListeningQueue::pause,
                                )
                            } else {
                                HermesButton(
                                    text = if (item.position > 0) "继续" else "朗读",
                                    style = HermesButtonStyle.Primary,
                                    onClick = { ListeningQueue.play(context, item.id) },
                                )
                            }
                            HermesButton(
                                text = "移除",
                                style = HermesButtonStyle.Text,
                                destructive = true,
                                onClick = { ListeningQueue.remove(item) },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            HermesButton(
                text = "关闭",
                style = HermesButtonStyle.Text,
                onClick = onDismiss,
            )
        },
        containerColor = scheme.surfaceContainerHigh,
    )
}
