package app.hermes.android

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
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
        val secureProps = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
        selection?.let { (maximum, request) ->
            SelfAppControlGuard.ProtectScreen()
            val seconds = secondsRemaining(request.deadline)
            val fine = maximum == PhoneLocationPrecision.PRECISE
            SettingsConfirmDialog(
                title = "向 $profile 共享哪个范围？",
                confirmLabel = "仅城市",
                cancelLabel = "拒绝",
                confirmEnabled = seconds > 0L,
                properties = secureProps,
                body = {
                    Column {
                        Text("$host · 剩余 $seconds 秒")
                        Text("「仅城市」由系统按大致位置查询，只发送城市和时间。发送前还可以取消。")
                        if (!fine) Text("仅允许近似位置")
                        if (fine) {
                            TextButton(
                                enabled = seconds > 0L,
                                onClick = { request.decision.complete(PhoneLocationPrecision.PRECISE) },
                            ) { Text("改为含经纬度") }
                        }
                    }
                },
                onConfirm = { request.decision.complete(PhoneLocationPrecision.APPROXIMATE) },
                onDismiss = { request.decision.complete(null) },
            )
        }
        review?.let { (sample, request) ->
            SelfAppControlGuard.ProtectScreen()
            val seconds = secondsRemaining(request.deadline)
            SettingsConfirmDialog(
                title = "发送这个位置？",
                impact = "$host · $profile\n\n${sample.description}\n\n剩余 $seconds 秒",
                confirmLabel = "仅发送这次",
                cancelLabel = "拒绝",
                confirmEnabled = seconds > 0L,
                properties = secureProps,
                onConfirm = { request.decision.complete(true) },
                onDismiss = { request.decision.complete(false) },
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
