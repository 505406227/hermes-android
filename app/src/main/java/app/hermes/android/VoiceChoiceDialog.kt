package app.hermes.android

import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

internal val ListeningTtsEngineMode.shortLabel: String
    get() =
        when (this) {
            ListeningTtsEngineMode.LOCAL_OFFLINE -> "本机离线"
            ListeningTtsEngineMode.LOCAL_ONLINE_FALLBACK -> "本机优先，允许联网"
            ListeningTtsEngineMode.SERVER_TTS -> "Hermes 合成"
        }

internal val VoiceChoice.label: String
    get() =
        when (this) {
            VoiceChoice.Auto -> "自动匹配"
            is VoiceChoice.Installed -> Locale.forLanguageTag(localeTag).getDisplayName(Locale.SIMPLIFIED_CHINESE) + " · " + name
        }

internal data class VoiceEntry<T>(
    val value: T?,
    val title: String,
    val note: String? = null,
    val tag: String? = null,
    val enabled: Boolean = true,
)

@Composable
internal fun <T> VoiceChoiceDialog(
    title: String,
    entries: List<VoiceEntry<T>>,
    current: T?,
    close: () -> Unit,
    extra: (@Composable () -> Unit)? = null,
    choose: (T?) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered =
        remember(query, entries) {
            val needle = query.trim()
            entries.filter { it.title.contains(needle, true) || it.note?.contains(needle, true) == true }
        }
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = close,
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = { Text(title, style = MaterialTheme.typography.titleMedium, color = scheme.onSurface) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (entries.size > 10) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text("搜索") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (filtered.isEmpty()) item { Text("没有匹配项") }
                    items(filtered) { entry ->
                        val active = entry.value == current
                        HermesListRow(
                            title = entry.title,
                            subtitle = entry.note,
                            modifier = (entry.tag?.let { Modifier.testTag(it) } ?: Modifier).semantics { selected = active },
                            selected = active,
                            enabled = entry.enabled,
                            trailingContent =
                                if (active) {
                                    { AppIcon(AppIconName.Check, size = 18.dp, tint = MaterialTheme.colorScheme.onPrimaryContainer) }
                                } else {
                                    null
                                },
                            onClick = { choose(entry.value) },
                        )
                    }
                }
            }
        },
        dismissButton = extra,
        confirmButton = { HermesButton("取消", onClick = close, style = HermesButtonStyle.Tonal) },
    )
}

@Composable
internal fun VoiceEngineDialog(
    profile: String?,
    serverTtsSupported: Boolean,
    close: () -> Unit,
    choose: (ListeningTtsEngineMode?) -> Unit,
) {
    val global = ListeningVoiceSettings.effective(null).engine
    val current = if (profile == null) global else ListeningVoiceSettings.overrides(profile).engine
    val modes = availableListeningTtsModes(serverTtsSupported)
    val entries =
        buildList<VoiceEntry<ListeningTtsEngineMode>> {
            if (profile != null) add(VoiceEntry(null, "跟随全局", global.shortLabel, "voice-engine-follow"))
            for (mode in ListeningTtsEngineMode.entries) {
                if (mode !in modes && current != mode) continue
                val note =
                    when {
                        mode !in modes -> "当前服务器连接不可用"
                        mode == ListeningTtsEngineMode.LOCAL_OFFLINE -> null
                        mode == ListeningTtsEngineMode.LOCAL_ONLINE_FALLBACK -> "需要时由系统联网朗读"
                        else -> "正文发给原 Bot 朗读"
                    }
                add(VoiceEntry(mode, mode.shortLabel, note, enabled = mode in modes))
            }
        }
    VoiceChoiceDialog(
        title = if (profile == null) "全局朗读来源" else "朗读来源 · $profile",
        entries = entries,
        current = current,
        close = close,
        choose = choose,
    )
}

private data class SystemVoices(
    val choices: List<VoiceChoice.Installed>,
    val status: String? = null,
)

/** Enumerate on demand. Opening the dialog never speaks, downloads an asset or calls Hermes. */
@Composable
private fun systemVoices(): SystemVoices? {
    val context = LocalContext.current.applicationContext
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    // A single client per visible dialog. Resume after Android's voice settings reads the new catalog.
    if (!lifecycle.isAtLeast(Lifecycle.State.RESUMED)) return null
    var engine by remember(context) { mutableStateOf<TextToSpeech?>(null) }
    var result by remember(context) { mutableStateOf<SystemVoices?>(null) }
    val failure = SystemVoices(emptyList(), "无法读取系统音色")
    DisposableEffect(context) {
        var disposed = false
        var client: TextToSpeech? = null
        val main = Handler(Looper.getMainLooper())
        try {
            client =
                TextToSpeech(context) { status ->
                    main.post {
                        if (!disposed && result == null) {
                            if (status == TextToSpeech.SUCCESS) engine = client else result = failure
                        }
                    }
                }
        } catch (_: RuntimeException) {
            result = failure
        }
        onDispose {
            disposed = true
            client?.shutdown()
        }
    }
    LaunchedEffect(context) {
        delay(8000)
        if (result == null) result = failure
    }
    LaunchedEffect(engine) {
        val client = engine ?: return@LaunchedEffect
        val choices =
            withContext(Dispatchers.IO) {
                try {
                    val system = client.defaultEngine ?: return@withContext null
                    val preferred = context.readingLocale().speechLanguage()
                    AndroidVoiceClient(client)
                        .choices()
                        .asSequence()
                        .filter { it.installed && !it.isNetworkRequired }
                        .sortedWith(
                            compareByDescending<ListeningVoiceCandidate> { it.locale.speechLanguage() == preferred }
                                .thenBy { it.locale.language }
                                .thenByDescending { it.quality }
                                .thenBy { it.name },
                        ).map { VoiceChoice.Installed(system, it.name, it.locale.toLanguageTag()) }
                        .filter { it.valid }
                        .distinct()
                        .toList()
                } catch (_: RuntimeException) {
                    null
                }
            }
        if (result == null) {
            result =
                when {
                    choices == null -> failure
                    choices.isEmpty() -> SystemVoices(emptyList(), "系统未列出可选的离线音色")
                    else -> SystemVoices(choices)
                }
        }
    }
    return result
}

@Composable
internal fun LocalVoiceDialog(
    profile: String?,
    close: () -> Unit,
    choose: (VoiceChoice?) -> Unit,
) {
    val actual = systemVoices()
    val context = LocalContext.current
    val global = ListeningVoiceSettings.effective(null).voice
    val current = if (profile == null) global else ListeningVoiceSettings.overrides(profile).voice
    val entries =
        buildList<VoiceEntry<VoiceChoice>> {
            if (profile != null) add(VoiceEntry(null, "跟随全局", global.label))
            add(VoiceEntry(VoiceChoice.Auto, "自动匹配", actual?.status))
            val installed = actual?.choices.orEmpty()
            if (current is VoiceChoice.Installed && actual != null && current !in installed) {
                add(VoiceEntry(current, current.name, "此音色当前不可用", enabled = false))
            }
            for ((index, choice) in installed.withIndex()) {
                val language = Locale.forLanguageTag(choice.localeTag).getDisplayName(Locale.SIMPLIFIED_CHINESE)
                add(VoiceEntry(choice, language, choice.name, tag = "voice-installed-$index"))
            }
        }
    VoiceChoiceDialog(
        "本机音色",
        entries,
        current,
        close,
        extra = { HermesButton("系统语音设置", onClick = { openSystemTtsSettings(context) }, style = HermesButtonStyle.Text) },
        choose = choose,
    )
}
