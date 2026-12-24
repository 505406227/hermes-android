package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.hermes.android.designsystem.tabular
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

private enum class VoicePanel { Scope, Input, Engine, Voice, Read }

@Composable
internal fun ProfileVoiceSettings(
    owner: String?,
    store: BotProfileStore,
    serverTtsSupported: Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val settings = ListeningVoiceSettings
    var selected by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    var grant by rememberSaveable(owner) { mutableStateOf<Long?>(null) }
    val profile = selected
    val expectedGrant = grant
    var panel by remember(owner, profile) { mutableStateOf<VoicePanel?>(null) }
    var error by remember(owner, profile) { mutableStateOf<String?>(null) }

    fun currentGrant(id: String): Long? =
        if (store.directoryDenied || store.loginExpired) null else runCatching { store.profileGrant(id) }.getOrNull()

    fun valid() =
        owner != null &&
            owner == settings.activeAccountKey &&
            selected == profile &&
            (profile == null || (expectedGrant != null && expectedGrant == currentGrant(profile)))

    fun update(change: (VoiceOverrides) -> VoiceOverrides) {
        panel = null
        error =
            when {
                owner == null || !valid() -> "账号或 Bot 已变化，请重新选择"
                !settings.update(context, owner, profile, change) -> "未能保存语音偏好，请重试"
                else -> null
            }
    }

    fun label(id: String): String {
        val title = store.summaries[id]?.label?.takeIf { it.isNotBlank() && it != id } ?: return id
        return "$title · $id"
    }

    val current = valid()
    val scopeTitle =
        when {
            profile == null -> "全局默认"
            !current -> "当前 Bot 不可用"
            else -> label(profile)
        }
    ProfileSettingsLayout("语音偏好", onBack) {
        if (owner == null || settings.activeAccountKey != owner) {
            SettingsNoticeCard("当前账号不可用", tone = HermesBadgeTone.Warning)
            return@ProfileSettingsLayout
        }
        ProfileSettingsRow("适用范围", scopeTitle) { panel = VoicePanel.Scope }
        error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
        if (!current) {
            SettingsNoticeCard("请选择其他 Bot 或全局默认。", tone = HermesBadgeTone.Warning)
            return@ProfileSettingsLayout
        }
        val options = settings.effective(profile)
        val overrides = settings.overrides(profile)
        val bot = profile != null

        fun value(
            label: String,
            pinned: Any?,
        ) = if (bot && pinned == null) "跟随全局 · ${label.removePrefix("跟随 ")}" else label
        SettingsSectionHeader("语音输入")
        val appRecorder = options.input == VoiceInputMode.Hermes
        val count =
            if (!appRecorder) {
                2
            } else if (options.stopOnSilence) {
                5
            } else {
                4
            }
        SettingsSegmentedGroup {
            ProfileSettingsRow("转写服务", value(options.input.label, overrides.input), index = 0, count = count) { panel = VoicePanel.Input }
            if (appRecorder) {
                VoiceSwitch("实时转写", options.streamInput, bot, overrides.streamInput, 1, count) { next ->
                    update { it.copy(streamInput = next) }
                }
                VoiceSwitch("停顿后结束录音", options.stopOnSilence, bot, overrides.stopOnSilence, 2, count) { next ->
                    update { it.copy(stopOnSilence = next) }
                }
                if (options.stopOnSilence) {
                    key(profile, grant) {
                        VoiceSlider(VoiceScale.Pause, options.pauseMs, bot, overrides.pauseMs != null, 3, count) { next ->
                            update { it.copy(pauseMs = next) }
                        }
                    }
                }
            }
            VoiceSwitch("识别后自动发送", options.sendFinal, bot, overrides.sendFinal, count - 1, count) { next ->
                update { it.copy(sendFinal = next) }
            }
        }

        SettingsSectionHeader("朗读")
        SettingsSegmentedGroup {
            val server = options.engine == ListeningTtsEngineMode.SERVER_TTS
            val rows = if (server) 6 else 5
            val source = if (server && !serverTtsSupported) "Hermes 合成 · 当前不可用" else options.engine.shortLabel
            ProfileSettingsRow("朗读来源", value(source, overrides.engine), index = 0, count = rows) { panel = VoicePanel.Engine }
            if (server) {
                ProfileSettingsRow("音色", "跟随 Bot", index = 1, count = rows, showChevron = false)
            } else {
                ProfileSettingsRow(
                    "本机音色",
                    value(options.voice.label, overrides.voice),
                    index = 1,
                    count = rows,
                ) { panel = VoicePanel.Voice }
            }
            key(profile, grant) {
                VoiceSlider(VoiceScale.Rate, options.rate, bot, overrides.rate != null, 2, rows) { rate -> update { it.copy(rate = rate) } }
            }
            VoiceSwitch("跳过代码块", options.skipCode, bot, overrides.skipCode, 3, rows) { next ->
                update { it.copy(skipCode = next) }
            }
            ProfileSettingsRow("自动朗读回复", value(options.autoRead.label, overrides.autoRead), index = 4, count = rows) {
                panel = VoicePanel.Read
            }
            if (server) {
                VoiceSwitch("边回复边朗读", options.streamOutput, bot, overrides.streamOutput, 5, rows) { next ->
                    update { it.copy(streamOutput = next) }
                }
            }
        }
        key(owner, profile, grant) {
            VoicePreview(owner, profile, options, serverTtsSupported, ::valid) { panel = it }
        }
        if (bot && overrides != VoiceOverrides()) {
            TextButton(onClick = { update { VoiceOverrides() } }, modifier = Modifier.fillMaxWidth()) {
                Text("全部跟随全局")
            }
        }
    }

    val close = { panel = null }
    when {
        panel == VoicePanel.Scope && owner != null && owner == settings.activeAccountKey -> {
            val roster =
                store.directory
                    ?.profiles
                    .orEmpty()
                    .mapNotNull { id -> currentGrant(id)?.let { id to it } }
                    .toMap()
            val entries =
                buildList<VoiceEntry<String>> {
                    add(VoiceEntry(null, "全局默认"))
                    for (id in roster.keys) {
                        val nickname = store.summaries[id]?.label?.takeIf { it.isNotBlank() && it != id }
                        add(VoiceEntry(id, nickname ?: id, id.takeIf { nickname != null }, "voice-scope-$id"))
                    }
                }
            VoiceChoiceDialog("适用范围", entries, profile, close) { id ->
                panel = null
                if (id != null && (roster[id] == null || currentGrant(id) != roster[id])) {
                    error = "Bot 列表已变化，请重新选择"
                } else {
                    error = null
                    grant = id?.let(roster::get)
                    selected = id
                }
            }
        }
        !current -> Unit
        panel == VoicePanel.Input -> {
            val global = settings.effective(null).input
            val input = if (profile == null) global else settings.overrides(profile).input
            val entries =
                buildList<VoiceEntry<VoiceInputMode>> {
                    if (profile != null) add(VoiceEntry(null, "跟随全局", global.label))
                    add(VoiceEntry(VoiceInputMode.Hermes, VoiceInputMode.Hermes.label, "录音发给当前 Bot 转写"))
                    add(VoiceEntry(VoiceInputMode.System, VoiceInputMode.System.label, "系统语音服务可能联网"))
                }
            VoiceChoiceDialog("转写服务", entries, input, close) { choice -> update { it.copy(input = choice) } }
        }
        panel == VoicePanel.Read -> {
            val global = settings.effective(null).autoRead
            val selectedOutput = if (profile == null) global else settings.overrides(profile).autoRead
            val entries =
                buildList<VoiceEntry<AutoRead>> {
                    if (profile != null) add(VoiceEntry(null, "跟随全局", global.label))
                    add(VoiceEntry(AutoRead.Off, "关闭"))
                    add(VoiceEntry(AutoRead.Output, "全部设备", "当前私聊的新回复可能外放"))
                    add(VoiceEntry(AutoRead.Headphones, "仅耳机", "仅朗读当前私聊"))
                }
            VoiceChoiceDialog("自动朗读回复", entries, selectedOutput, close) { choice -> update { it.copy(autoRead = choice) } }
        }
        panel == VoicePanel.Engine ->
            VoiceEngineDialog(profile, serverTtsSupported, close) { choice ->
                update { it.copy(engine = choice) }
            }
        panel == VoicePanel.Voice ->
            LocalVoiceDialog(profile, close) { choice ->
                update { it.copy(voice = choice) }
            }
    }
}

@Composable
private fun VoicePreview(
    account: String,
    profile: String?,
    options: VoiceOptions,
    serverSupported: Boolean,
    valid: () -> Boolean,
    select: (VoicePanel) -> Unit,
) {
    val queue = ListeningQueue
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val generation = queue.generation
    val token = remember(account, profile, generation) { Any() }
    var failure by remember(token, options) { mutableStateOf<String?>(null) }
    val playing = queue.isBriefPlayback(token)
    val server = options.engine == ListeningTtsEngineMode.SERVER_TTS
    val needsBot = server && profile == null
    DisposableEffect(token, lifecycle) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) {
                    queue.endBriefPlayback(token)
                    failure = null
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            queue.endBriefPlayback(token)
        }
    }
    TextButton(
        modifier = Modifier.fillMaxWidth(),
        enabled = playing || (!queue.playing && (!server || serverSupported)),
        onClick = {
            when {
                playing -> queue.endBriefPlayback(token)
                needsBot -> select(VoicePanel.Scope)
                valid() &&
                    lifecycle.currentState.isAtLeast(
                        Lifecycle.State.RESUMED,
                    ) &&
                    options == ListeningVoiceSettings.effective(profile) -> {
                    val sample =
                        ListeningItem(
                            UUID.randomUUID().toString(),
                            "试听",
                            listOf(options.sampleText(context.readingLocale())),
                            ListeningSource(profile),
                        )
                    failure = null
                    if (!queue.playBriefly(context, account, generation, token, sample) { failure = it } && failure == null) {
                        failure = "当前无法试听，请稍后重试"
                    }
                }
            }
        },
    ) {
        Text(
            when {
                playing -> "停止试听"
                needsBot -> "选择 Bot 试听"
                else -> "试听"
            },
        )
    }
    failure?.let { reason ->
        val actions = remember { BringIntoViewRequester() }
        LaunchedEffect(reason) { actions.bringIntoView() }
        Column(Modifier.fillMaxWidth().bringIntoViewRequester(actions)) {
            SettingsNoticeCard(reason, tone = HermesBadgeTone.Warning)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                if (!server) {
                    TextButton(onClick = { openSystemTtsSettings(context) }) { Text("系统语音设置") }
                }
                if (!server && options.localVoice != null) {
                    TextButton(onClick = { select(VoicePanel.Voice) }) { Text("本机音色") }
                }
                TextButton(onClick = { select(VoicePanel.Engine) }) { Text("朗读来源") }
            }
        }
    }
}

internal fun VoiceOptions.sampleText(primary: Locale): String {
    if (engine == ListeningTtsEngineMode.SERVER_TTS) return "你好，这是当前的朗读声音。"
    val language = localVoice?.let { Locale.forLanguageTag(it.localeTag) } ?: primary
    return when (language.speechLanguage()) {
        "zh" -> "你好，这是当前的朗读声音。"
        "ja" -> "こんにちは。この声で読み上げます。"
        "fr" -> "Bonjour, voici un exemple de lecture."
        "de" -> "Hallo, so klingt die ausgewählte Stimme."
        "es" -> "Hola, así suena la voz seleccionada."
        else -> "This is how replies will sound."
    }
}

@Composable
private fun VoiceSwitch(
    title: String,
    checked: Boolean,
    bot: Boolean,
    pinned: Boolean?,
    index: Int,
    count: Int,
    detail: String = "",
    save: (Boolean?) -> Unit,
) {
    Column(Modifier.fillMaxWidth().hermesSegmentedCard(index, count).padding(horizontal = 14.dp, vertical = 6.dp)) {
        ProfileSettingSwitch(
            title = title,
            checked = checked,
            onCheckedChange = { save(it) },
            supporting = listOfNotNull("跟随全局".takeIf { bot && pinned == null }, detail.takeIf { it.isNotEmpty() }).joinToString(" · "),
            accessory =
                if (bot && pinned != null) {
                    { TextButton(onClick = { save(null) }) { Text("恢复跟随") } }
                } else {
                    null
                },
        )
    }
}

private enum class VoiceScale(
    val title: String,
    val tag: String,
    val values: IntProgression,
    val units: Int,
) {
    Rate("语速", "voice-rate", 5..20, 10),
    Pause("说话结束等待", "voice-pause", 500..5000 step 250, 1000),
    ;

    fun number(value: Float): Int = ((value * units / values.step).roundToInt() * values.step).coerceIn(values.first, values.last)

    fun label(value: Int): String =
        when (this) {
            Rate -> VoiceOptions(rate = value).speedLabel
            Pause -> "${(value / 1000.0)} 秒"
        }
}

@Composable
private fun VoiceSlider(
    scale: VoiceScale,
    current: Int,
    bot: Boolean,
    pinned: Boolean,
    index: Int,
    count: Int,
    save: (Int?) -> Unit,
) {
    val slider =
        remember(scale, current, pinned) {
            val range = scale.values
            val units = scale.units.toFloat()
            SliderState(current / units, (range.last - range.first) / range.step - 1, (range.first / units)..(range.last / units))
        }
    val number = scale.number(slider.value)
    val label = scale.label(number)
    Column(Modifier.fillMaxWidth().hermesSegmentedCard(index, count).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(scale.title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (bot && pinned) {
                TextButton(onClick = { save(null) }) { Text("恢复跟随") }
            } else if (bot && number == current) {
                Text("跟随全局", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(label, style = MaterialTheme.typography.titleMedium.tabular(), color = MaterialTheme.colorScheme.primary)
        }
        Slider(
            state = slider,
            onValueChange = { slider.value = it },
            onValueChangeFinished = {
                val next = scale.number(slider.value)
                slider.value = current.toFloat() / scale.units
                if (next != current) save(next)
            },
            modifier =
                Modifier.fillMaxWidth().testTag(scale.tag).semantics {
                    contentDescription = if (scale == VoiceScale.Rate) "朗读语速" else scale.title
                    stateDescription = label
                },
        )
    }
}
