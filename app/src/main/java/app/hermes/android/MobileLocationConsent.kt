package app.hermes.android

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

/** Remember only for the lifetime of the foreground sharing page. Never put samples into saved state. */
internal class MobileLocationConsent {
    private class Choice<T>(
        val deadline: Long,
        val decision: CompletableDeferred<T> = CompletableDeferred(),
    )

    private var selection by mutableStateOf<Pair<PhoneLocationPrecision, Choice<PhoneLocationPrecision?>>?>(null)
    private var review by mutableStateOf<Pair<MobilePlace, Choice<Boolean>>?>(null)

    fun cancel() {
        selection?.second?.decision?.complete(null)
        review?.second?.decision?.complete(false)
        selection = null
        review = null
    }

    fun flow(
        source: MobileLocationSource,
        status: (String) -> Unit,
    ) = MobileLocationFlow(
        source,
        SystemClock::elapsedRealtime,
        System::currentTimeMillis,
        choose = { precision, deadline ->
            val choice = Choice<PhoneLocationPrecision?>(deadline)
            try {
                selection = precision to choice
                choice.decision.await()?.also { status("定位中…") }
            } finally {
                if (selection?.second === choice) selection = null
            }
        },
        confirm = { value, deadline ->
            val choice = Choice<Boolean>(deadline)
            try {
                review = value to choice
                choice.decision.await()
            } finally {
                if (review?.second === choice) review = null
            }
        },
    )

    @Composable
    fun Dialogs(
        host: String,
        profile: String,
    ) {
        selection?.let { (maximum, request) ->
            val seconds = secondsRemaining(request.deadline)
            val fine = maximum == PhoneLocationPrecision.PRECISE
            AlertDialog(
                onDismissRequest = { request.decision.complete(null) },
                title = { Text("向 $profile 共享哪个范围？") },
                text = {
                    Column {
                        Text("$host · 剩余 $seconds 秒")
                        Text("「仅城市」由系统按大致位置查询，只发送城市和时间。发送前还可以取消。")
                        if (!fine) Text("仅允许近似位置")
                    }
                },
                confirmButton = {
                    OutlinedButton(
                        enabled = seconds > 0L,
                        onClick = { request.decision.complete(PhoneLocationPrecision.APPROXIMATE) },
                    ) { Text("仅城市") }
                    if (fine) {
                        TextButton(
                            enabled = seconds > 0L,
                            onClick = { request.decision.complete(PhoneLocationPrecision.PRECISE) },
                        ) { Text("含经纬度") }
                    }
                },
                dismissButton = { TextButton(onClick = { request.decision.complete(null) }) { Text("拒绝") } },
            )
        }
        review?.let { (sample, request) ->
            val seconds = secondsRemaining(request.deadline)
            AlertDialog(
                onDismissRequest = { request.decision.complete(false) },
                title = { Text("发送这个位置？") },
                text = { Text("$host · $profile\n\n${sample.description}\n\n剩余 $seconds 秒") },
                confirmButton = {
                    TextButton(enabled = seconds > 0L, onClick = { request.decision.complete(true) }) { Text("仅发送这次") }
                },
                dismissButton = { TextButton(onClick = { request.decision.complete(false) }) { Text("拒绝") } },
            )
        }
    }
}

@Composable
internal fun secondsRemaining(deadline: Long): Long {
    fun remaining() = ((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0) + 999) / 1000
    val seconds by produceState(remaining(), deadline) {
        value = remaining()
        while (value > 0) {
            delay(250L)
            value = remaining()
        }
    }
    return seconds
}
