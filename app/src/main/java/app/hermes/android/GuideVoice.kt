package app.hermes.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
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

/** A tap opens a foreground editor. No microphone recording in an accessibility service. */
internal object GuideVoice {
    private var token by mutableStateOf<String?>(null)
    private var session: ScreenGuideSession? = null

    fun open(context: Context, client: ScreenGuideSession): Boolean {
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
    fun answer(id: String?, answer: String?) {
        if (!valid(id)) return
        val previous = session ?: return
        cancel(previous)
        previous.returnFromVoice(answer)
    }
    fun cancel(client: ScreenGuideSession) {
        if (session === client) {
            token = null
            session = null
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
                var text by remember { mutableStateOf("") }
                var listening by remember { mutableStateOf(false) }
                Surface {
                    Column(Modifier.padding(16.dp)) {
                        GuideField(text, savedInstanceState == null, { listening = it }) { text = it }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { done(null) }) { Text("取消") }
                            Button(
                                enabled = text.isNotBlank() && !listening && !privateGuideLabel(text),
                                onClick = { done(text) },
                            ) { Text("继续") }
                        }
                    }
                }
            }
        }
    }

    private fun done(text: String?) {
        GuideVoice.answer(request, text)
        finish()
    }

    override fun onStop() {
        if (!isFinishing && !isChangingConfigurations) done(null)
        super.onStop()
    }
}
