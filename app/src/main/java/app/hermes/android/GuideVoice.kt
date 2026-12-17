package app.hermes.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Checkbox
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.UUID

/** Private, per-session draft. Do not put screen text or attachments into saved state. */
internal class GuideDraft {
    var text by mutableStateOf("")
    var mode by mutableStateOf(GuideIntent.Talk)
    var image by mutableStateOf(false)
    fun clear() {
        text = ""
        mode = GuideIntent.Talk
        image = false
    }
}

/** A tap opens a foreground editor. No microphone recording in an accessibility service. */
internal object GuideVoice {
    private var token by mutableStateOf<String?>(null)
    private var session: ScreenGuideSession? = null

    var listen = false
        private set
    val current get() = session

    fun open(context: Context, client: ScreenGuideSession, speak: Boolean): Boolean {
        listen = speak
        val id = UUID.randomUUID().toString()
        token = id
        session = client
        return runCatching {
            context.startActivity(Intent(context, GuideInstructionActivity::class.java)
                .putExtra(PHONE_ASSIST_TOKEN, id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        }.isSuccess
    }

    fun valid(id: String?) = id != null && id == token && session != null
    fun answer(id: String?, answer: GuideRequest?) {
        if (!valid(id)) return
        val previous = session ?: return
        cancel(previous)
        previous.returnFromVoice(answer)
    }
    fun cancel(client: ScreenGuideSession) {
        if (session === client) {
            token = null
            session = null
            listen = false
        }
    }
}

class GuideInstructionActivity : ComponentActivity() {
    private val request get() = intent.getStringExtra(PHONE_ASSIST_TOKEN)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!GuideVoice.valid(request)) return finish()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            if (!GuideVoice.valid(request)) {
                LaunchedEffect(Unit) { finish() }
                return@setContent
            }
            BackHandler { done(null) }
            HermesTheme {
                var listening by remember { mutableStateOf(false) }
                val companion = GuideVoice.current ?: return@HermesTheme
                val choices = companion.choices()
                val state = companion.draft
                val text = state.text
                val mode = state.mode.takeIf { it in choices } ?: GuideIntent.Talk
                val selection = companion.preview
                val canSend = selection == null || selection.text.isNotBlank() || state.image && selection.canAttach
                Surface {
                    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        selection?.let {
                            Image(it.thumbnail.asImageBitmap(), "框选的画面",
                                Modifier.fillMaxWidth().heightIn(max = 130.dp), contentScale = ContentScale.Fit)
                            if (it.canAttach) {
                                Row(
                                    Modifier.fillMaxWidth()
                                        .toggleable(state.image, role = Role.Checkbox) { enabled -> state.image = enabled }
                                        .heightIn(min = 48.dp),
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                ) {
                                    Checkbox(state.image, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                                    val bot = companion.remoteImageBot
                                    Column {
                                        Text(if (bot == null) "这次附上选区图片" else "这次把选区图片发给 $bot",
                                            style = MaterialTheme.typography.bodyMedium)
                                        if (bot != null) Text("服务器可能保留图片", style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            if (it.text.isNotBlank() && !state.image) {
                                SelectionContainer {
                                    Text(it.text, Modifier.heightIn(max = 104.dp).verticalScroll(rememberScrollState()),
                                        style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                        if (selection == null) companion.editorText?.let {
                            SelectionContainer {
                                Text(it, modifier = Modifier.heightIn(max = 178.dp).verticalScroll(rememberScrollState()))
                            }
                        }
                        var clipped by remember { mutableStateOf(companion.pinnedText.takeIf { selection == null }) }
                        clipped?.let { summary ->
                            Row(Modifier.fillMaxWidth()) {
                                Text(summary, Modifier.weight(1f), maxLines = 2,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                                TextButton(onClick = { companion.releaseClip(); clipped = null }) { Text("放下") }
                            }
                        }
                        if (choices.size > 1) SettingsChoiceLine(choices, mode, { it.title }) { state.mode = it }
                        GuideField(text, GuideVoice.listen && savedInstanceState == null, { listening = it }) { state.text = it }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { done(null) }) { Text("取消") }
                            Button(
                                enabled = canSend && text.isNotBlank() && !listening && !privateGuideLabel(text),
                                onClick = { done(GuideRequest(mode, text.trim().take(480), selection?.canAttach == true && state.image)) },
                            ) { Text(mode.submit) }
                        }
                    }
                }
            }
        }
    }

    private fun done(text: GuideRequest?, interrupted: Boolean = false) {
        if (GuideVoice.valid(request)) GuideVoice.current?.draft?.let {
            if (!interrupted || GuideVoice.current?.preview != null) it.clear()
            it.image = false
        }
        GuideVoice.answer(request, text)
        finish()
    }

    override fun onStop() {
        if (!isFinishing && !isChangingConfigurations) done(null, interrupted = true)
        super.onStop()
    }
}
