package app.hermes.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale

@Composable
internal fun rememberGuideStart(account: DashboardAccount?, profile: String?): (() -> Unit)? {
    if (Build.VERSION.SDK_INT < 30 || account == null || profile == null || !account.api.hasSession()) return null
    val context = LocalContext.current
    val source = remember(account, profile) { GuideSource(account, profile) }
    var consent by remember(source) { mutableStateOf(false) }
    if (consent) {
        AlertDialog(
            onDismissRequest = { consent = false },
            title = { Text("允许屏幕协助？") },
            text = { Text("你选定应用并开始后，$profile 会收到当前页面上可见的文字。切换应用或锁屏即停止。") },
            confirmButton = {
                TextButton(onClick = {
                    consent = false
                    PhoneAssist.update(context, account) { it.copy(enabled = true, read = true, fill = it.canFill, shortcut = it.canUseShortcut) }
                    PhoneAssist.guide(context, source)
                }) { Text("允许并继续") }
            },
            dismissButton = { TextButton(onClick = { consent = false }) { Text("取消") } },
        )
    }
    return { if (!PhoneAssist.policy(context).canRead) consent = true else PhoneAssist.guide(context, source) }
}

@Composable
internal fun GuideSetup(source: GuideSource, target: PhoneAssistTarget, back: () -> Unit, start: (GuideGoal) -> Unit) {
    val context = LocalContext.current
    var text by remember(source, target) { mutableStateOf("") }
    var mode by remember(source, target) { mutableStateOf(GuideMode.Point) }
    var listening by remember { mutableStateOf(false) }
    val canFill = PhoneAssist.policy(context).canFill
    val name = source.profile
    BackHandler(onBack = back)
    ProfileSettingsLayout("屏幕协助", back) {
        Text(target.label, style = MaterialTheme.typography.titleLarge)
        SettingsChoiceLine(GuideMode.entries, mode, { it.title }) { mode = it }
        GuideField(text, false, { listening = it }) { text = it }
        val location = if (source.account.api.phone != null) "本机" else source.account.api.origin.host
        Text(
            "${name}（$location）会把此应用的可见文字交给当前模型。" +
                when (mode) {
                    GuideMode.Point -> "只指位置，由你操作。"
                    GuideMode.Assist -> if (canFill) "可翻页，点击和填字前会先问你。" else "可翻页，点击前会先问你。"
                },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Button(
                enabled = !listening && text.isNotBlank() && !privateGuideLabel(text),
                onClick = { start(GuideGoal(text.trim(), mode)) },
            ) { Text("开始") }
        }
    }
}

@Composable
internal fun GuideField(value: String, speak: Boolean, recording: (Boolean) -> Unit, change: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val available = remember { SpeechRecognizer.isRecognitionAvailable(context) }
    var voice by remember { mutableStateOf<SpeechRecognizer?>(null) }
    var fallback by remember { mutableStateOf(false) }
    fun stop() {
        val active = voice
        voice = null
        recording(false)
        active?.destroy()
    }
    fun listen() {
        if (voice != null || !available) return
        fallback = false
        val original = value
        runCatching {
            val mic = SpeechRecognizer.createSpeechRecognizer(context)
            voice = mic
            recording(true)
            mic.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onError(error: Int) {
                    if (voice !== mic) return
                    fallback = true
                    stop()
                }
                override fun onResults(results: Bundle?) {
                    if (voice !== mic) return
                    val phrase = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                    stop()
                    if (phrase.isNotEmpty()) change((original + phrase).take(480)) else fallback = true
                }
            })
            mic.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1))
        }.onFailure { stop(); fallback = true }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) listen() else fallback = true
    }
    fun start() {
        if (!available) {
            fallback = true
        } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            listen()
        } else {
            permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    LaunchedEffect(Unit) { if (speak) start() }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stop() }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            stop()
        }
    }
    val confidential = privateGuideLabel(value)
    OutlinedTextField(
        value = value,
        onValueChange = { if (voice == null && it.length <= 480) change(it) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(if (voice == null) "想做什么" else "正在听…") },
        minLines = 2,
        maxLines = 6,
        isError = confidential,
        supportingText = if (!confidential && !fallback) null else {
            { Text(if (confidential) "请删去敏感内容" else "可以直接打字") }
        },
        trailingIcon = if (available) {
            {
                IconButton(onClick = { if (voice == null) start() else stop() }) {
                    Icon(painterResource(if (voice == null) R.drawable.ic_mic else R.drawable.ic_stop),
                        if (voice == null) "语音输入" else "停止听写")
                }
            }
        } else null,
    )
}
