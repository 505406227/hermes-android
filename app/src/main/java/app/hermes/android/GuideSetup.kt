package app.hermes.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesSegmentedControl
import java.util.Locale

@Composable
internal fun GuideRunningRow(currentAccountIdentity: String? = null) {
    val service = PhoneAssistService.active
    val guideToken = service?.activeGuideToken
    val pauseEpoch = service?.guidePauseEpoch
    val source = service?.activeGuideSource
    val paused = service?.guidePaused == true
    val pauseReason = service?.guidePauseReason
    val sourceApi = source?.account?.api
    val isLocal = sourceApi?.phone != null
    val sanitizedOrigin = sourceApi?.origin?.toString()?.let(::sanitizeGuideOriginLabel)
    val accountDiffers =
        currentAccountIdentity != null &&
            source != null &&
            source.account.storage.identity != currentAccountIdentity
    val originHint =
        when {
            source == null -> null
            !isLocal && sanitizedOrigin != null -> sanitizedOrigin
            accountDiffers -> if (isLocal) hermesString(AppStringKey.TOP_THIS_PHONE) else sanitizedOrigin
            else -> null
        }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val name = source?.displayName.orEmpty()
        Column(Modifier.weight(1f)) {
            val heading =
                listOfNotNull(
                    name.takeIf(String::isNotBlank),
                    originHint,
                    "已暂停".takeIf { paused },
                ).joinToString(" · ")
            Text(
                heading,
                color = if (paused) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
            )
            if (paused && pauseReason != null) {
                Text(
                    pauseReason.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (paused) {
            TextButton(
                onClick = {
                    if (service != null && guideToken != null) {
                        service.resumeGuide(guideToken, pauseEpoch)
                    }
                },
            ) {
                Text("继续操作")
            }
        }
        TextButton(
            onClick = {
                if (service != null && guideToken != null) {
                    service.finishSession(guideToken)
                }
            },
        ) {
            Text("停止操作", color = MaterialTheme.colorScheme.error)
        }
    }
}

private enum class GuideScope(
    val label: String,
) {
    ReadOnly("只看"),
    Apps("指定应用"),
    Follow("跟随我"),
}

/** Tapping an already selected app scope reopens its picker. Ordinary toggles stay idempotent. */
@Composable
private fun GuideScopeLine(
    items: List<GuideScope>,
    selected: GuideScope,
    enabled: Boolean = true,
    change: (GuideScope) -> Unit,
) {
    HermesSegmentedControl(
        options = items.map { it.label },
        selectedIndex = items.indexOf(selected),
        onSelect = { change(items[it]) },
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        reselect = items.indexOf(GuideScope.Apps),
    )
}

private enum class PickScope { Read, Control, Launch }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GuideSetup(
    bot: String,
    location: String,
    serviceEnabled: Boolean,
    route: GuideRouteStatus,
    retryRoute: () -> Unit,
    resumeVersion: Int,
    back: () -> Unit,
    openSettings: () -> Unit,
    loadTargets: suspend () -> List<PhoneAssistTarget>,
    autonomousActive: Boolean = false,
    currentAccountIdentity: String? = null,
    start: (PhoneAssistTarget?, GuideGrant) -> Unit,
) {
    SelfAppControlGuard.ProtectScreen()
    if (PhoneAssistService.active?.guiding == true || autonomousActive) {
        ProfileSettingsLayout("操作手机", back) {
            if (PhoneAssistService.active?.guiding == true) {
                GuideRunningRow(currentAccountIdentity = currentAccountIdentity)
            } else {
                Text(
                    "已在「手机能力与权限」开启「允许操控手机」。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }
    // The draft survives a trip to system settings, but is never reused for another launch.
    var readAll by rememberSaveable { mutableStateOf(false) }
    var apps by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var launchPkg by rememberSaveable { mutableStateOf<String?>(null) }
    var controlAll by rememberSaveable { mutableStateOf(false) }
    var controls by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var fill by rememberSaveable { mutableStateOf(false) }
    var picker by rememberSaveable { mutableStateOf<PickScope?>(null) }
    val targets = rememberAssistTargets(resumeVersion, picker != null || apps.isNotEmpty() || controls.isNotEmpty(), loadTargets)

    fun selectControls(
        all: Boolean,
        packages: List<String>,
    ) {
        controlAll = all && readAll
        controls = if (controlAll) emptyList() else packages.filter { readAll || it in apps }
        if (!controlAll && controls.isEmpty()) fill = false
    }

    fun selectApps(
        all: Boolean,
        packages: List<String>,
    ) {
        readAll = all
        apps = if (all) emptyList() else packages
        launchPkg = launchPkg?.takeIf { it in apps }
        // Changing the read scope never grants control of a newly included application.
        selectControls(controlAll && all, controls)
    }
    LaunchedEffect(targets) {
        if (targets == null) return@LaunchedEffect
        val available = targets.mapTo(mutableSetOf()) { it.pkg }
        selectApps(readAll, apps.filter { it in available })
        selectControls(controlAll, controls.filter { it in available })
    }
    val watching = readAll || apps.isNotEmpty()
    val acting = controlAll || controls.isNotEmpty()
    val initial = targets?.firstOrNull { it.pkg == launchPkg && it.pkg in apps }
    val grant =
        GuideGrant(
            readAll = readAll,
            apps = apps.toSet(),
            controlAll = controlAll,
            controls = controls.toSet(),
            fill = fill && acting,
        )
    val valid =
        grant.valid &&
            (launchPkg == null || initial != null) &&
            (apps + controls).all { pkg -> targets?.any { it.pkg == pkg } == true }
    ProfileSettingsLayout("操作手机", back) {
        Text("$bot · $location", style = MaterialTheme.typography.titleMedium)
        Text(
            "需要时，$bot 可以读取前台应用的文字和画面，并在你允许的范围内操作。锁屏后停止。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SettingsControlSection("能看哪里") {
            GuideScopeLine(
                listOf(GuideScope.Apps, GuideScope.Follow),
                when {
                    readAll -> GuideScope.Follow
                    apps.isNotEmpty() -> GuideScope.Apps
                    else -> GuideScope.ReadOnly // No read scope selected yet.
                },
            ) {
                if (it == GuideScope.Follow) selectApps(true, emptyList()) else picker = PickScope.Read
            }
            if (apps.isNotEmpty()) GuideAppNames(apps, targets) { picker = PickScope.Read }
        }
        SettingsControlSection("能操作哪里") {
            GuideScopeLine(
                if (readAll) GuideScope.entries else listOf(GuideScope.ReadOnly, GuideScope.Apps),
                when {
                    controlAll -> GuideScope.Follow
                    controls.isNotEmpty() -> GuideScope.Apps
                    else -> GuideScope.ReadOnly
                },
                enabled = watching,
            ) {
                when (it) {
                    GuideScope.Apps -> picker = PickScope.Control
                    else -> selectControls(it == GuideScope.Follow, emptyList())
                }
            }
            if (controls.isNotEmpty()) GuideAppNames(controls, targets) { picker = PickScope.Control }
            ProfileSettingSwitch(
                "允许填字",
                fill,
                { fill = it },
                enabled = acting,
                supporting = if (acting) "发送、付款由你完成。" else "",
            )
        }
        if (!serviceEnabled) {
            ProfileSettingsRow(
                "开启无障碍服务",
                stringResource(R.string.phone_assist_label),
                iconRes = R.drawable.ic_settings,
                onClick = openSettings,
            )
        }
        if (apps.isNotEmpty()) {
            ProfileSettingsRow(
                "开始时打开",
                initial?.label ?: "不打开应用",
                enabled = targets != null,
                iconRes = R.drawable.ic_phone_assist_page,
            ) { picker = PickScope.Launch }
        }
        GuideNoticeOption()
        when (route) {
            GuideRouteStatus.Offline -> ProfileSettingsRow("暂时连不上 Bot", "重试", iconRes = R.drawable.ic_robot, onClick = retryRoute)
            GuideRouteStatus.Denied -> Text("当前账号没有操作手机的权限。")
            GuideRouteStatus.Ambiguous -> Text("当前服务无法核实由哪个 Bot 操作手机。")
            GuideRouteStatus.Reselect -> Text("请重新选择 Bot。")
            GuideRouteStatus.Unsupported -> Text("当前服务器不支持操作手机。")
            GuideRouteStatus.UpgradeRequired -> Text(SERVER_UPGRADE_REQUIRED_MESSAGE)
            else -> Unit
        }
        Button(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            enabled = serviceEnabled && valid && route == GuideRouteStatus.Ready,
            onClick = { start(initial, grant) },
        ) { Text("允许操作手机") }
    }
    picker?.let { scope ->
        if (scope == PickScope.Launch) {
            val choices = targets.orEmpty().filter { it.pkg in apps }
            ModalBottomSheet(onDismissRequest = { picker = null }, dragHandle = { HermesBottomSheetHandle() }) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp)) {
                    Text("开始时打开", style = MaterialTheme.typography.titleMedium)
                    ProfileSettingsRow("不打开应用", if (launchPkg == null) "已选" else "", showChevron = false) {
                        launchPkg = null
                        picker = null
                    }
                    LazyColumn {
                        items(choices, key = { it.pkg }) { app ->
                            val name = if (choices.count { it.label == app.label } > 1) "${app.label} · ${app.pkg}" else app.label
                            ProfileSettingsRow(name, if (launchPkg == app.pkg) "已选" else "", showChevron = false) {
                                launchPkg = app.pkg
                                picker = null
                            }
                        }
                    }
                }
            }
            return@let
        }
        val reading = scope == PickScope.Read
        GuideAppsSheet(
            title = if (reading) "能看的应用" else "能操作的应用",
            targets = if (reading || readAll) targets else targets?.filter { it.pkg in apps },
            selected = if (reading) apps else controls,
            dismiss = { picker = null },
        ) { selected ->
            if (reading) selectApps(false, selected) else selectControls(false, selected)
            picker = null
        }
    }
}

@Composable
internal fun GuideField(
    value: String,
    recording: (Boolean) -> Unit,
    enabled: Boolean,
    autoStartVoice: Boolean = false,
    onAutoVoiceConsumed: () -> Unit = {},
    onAudioPermissionRequestChange: (Boolean) -> Unit = {},
    canListen: () -> Boolean = { true },
    change: (String) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val available = remember { SpeechRecognizer.isRecognitionAvailable(context) }
    val currentInput by rememberUpdatedState(value)
    val writable by rememberUpdatedState(enabled)
    val listenAllowed by rememberUpdatedState(canListen)
    var voice by remember { mutableStateOf<SpeechRecognizer?>(null) }
    var fallback by remember { mutableStateOf(false) }

    fun stop() {
        val active = voice
        voice = null
        recording(false)
        runCatching { active?.destroy() }
    }

    fun listen() {
        if (voice != null || !available || !writable || !listenAllowed()) return
        fallback = false
        runCatching {
            val mic = SpeechRecognizer.createSpeechRecognizer(context)
            voice = mic
            recording(true)
            mic.setRecognitionListener(
                object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit

                    override fun onBeginningOfSpeech() = Unit

                    override fun onRmsChanged(rmsdB: Float) = Unit

                    override fun onBufferReceived(buffer: ByteArray?) = Unit

                    override fun onEndOfSpeech() = Unit

                    override fun onPartialResults(partialResults: Bundle?) = Unit

                    override fun onEvent(
                        eventType: Int,
                        params: Bundle?,
                    ) = Unit

                    override fun onError(error: Int) {
                        if (voice !== mic) return
                        fallback = true
                        stop()
                    }

                    override fun onResults(results: Bundle?) {
                        if (voice !== mic) return
                        val phrase =
                            results
                                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()
                                .orEmpty()
                                .trim()
                        stop()
                        if (phrase.isNotEmpty() && writable && listenAllowed()) {
                            change(appendBubbleDictation(currentInput, phrase))
                        } else {
                            fallback = true
                        }
                    }
                },
            )
            mic.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1),
            )
        }.onFailure {
            stop()
            fallback = true
        }
    }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            onAudioPermissionRequestChange(false)
            if (it && listenAllowed()) {
                listen()
            } else if (!it) {
                fallback = true
            }
        }

    fun start() {
        if (!available || !listenAllowed()) {
            if (!available) fallback = true
        } else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            listen()
        } else {
            onAudioPermissionRequestChange(true)
            runCatching { permission.launch(Manifest.permission.RECORD_AUDIO) }.onFailure {
                onAudioPermissionRequestChange(false)
                fallback = true
            }
        }
    }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focus =
        remember {
            androidx.compose.ui.focus
                .FocusRequester()
        }
    LaunchedEffect(Unit) {
        if (autoStartVoice) {
            onAutoVoiceConsumed()
            if (enabled && available) start() else focus.requestFocus()
        } else {
            focus.requestFocus()
        }
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stop() }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            stop()
        }
    }

    OutlinedTextField(
        value = value,
        enabled = enabled,
        onValueChange = {
            if (voice == null) {
                fallback = false
                change(it)
            }
        },
        modifier = Modifier.fillMaxWidth().focusRequester(focus),
        label = { Text(if (voice == null) "说点什么" else "正在听…") },
        minLines = 2,
        maxLines = 6,
        supportingText =
            when {
                fallback -> ({ Text("这次没能听写，原稿已保留") })
                value.isLongBubbleText() -> ({ Text("已保留全部 ${value.codePointCount(0, value.length)} 字，请核对后提交") })
                else -> null
            },
        trailingIcon =
            if (available && enabled) {
                {
                    IconButton(onClick = {
                        if (voice == null) {
                            start()
                        } else {
                            stop()
                            focus.requestFocus()
                            keyboard?.show()
                        }
                    }) {
                        HermesIconGlyph(
                            icon = if (voice == null) HermesIcon.Mic else HermesIcon.Keyboard,
                            contentDescription = if (voice == null) "语音输入" else "停止听写，切换键盘",
                        )
                    }
                }
            } else {
                null
            },
    )
}
