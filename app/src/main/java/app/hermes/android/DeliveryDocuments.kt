package app.hermes.android

import android.app.Activity
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal typealias DeliverySaver = (String, String, suspend () -> ByteArray) -> Unit
internal typealias DeliveryTarget = (String, String, suspend (String, DeliveryPermission) -> PendingDelivery) -> Unit

internal val LocalDeliveryActions = staticCompositionLocalOf<AccountLibrary?> { null }
private val LocalDeliverySaver = staticCompositionLocalOf<DeliverySaver?> { null }
private const val LOST_SOURCE = "文件来源已不可访问，请重新打开原消息"
private const val PARTIAL = "保存已中断，请核对保存位置是否留下不完整文件"

/** Capture the original checks before loading data. Never borrow a later row's restored authorization. */
@Composable
internal fun rememberDeliverySaver(
    owner: String,
    allowed: DeliveryPermission,
    capture: () -> DeliveryPermission?,
    recheck: (suspend () -> Unit)? = null,
    onMessage: (String?) -> Unit,
): DeliverySaver {
    val target = rememberDeliveryTarget(owner, allowed, capture, onMessage = onMessage)
    return { name, mime, load ->
        target(name, mime) { original, permitted -> PendingDelivery(original, load(), permitted, recheck) }
    }
}

@Composable
internal fun rememberDeliveryTarget(
    owner: String,
    allowed: DeliveryPermission,
    capture: () -> DeliveryPermission?,
    onJob: (Job?) -> Unit = {},
    onMessage: (String?) -> Unit,
): DeliveryTarget {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val report by rememberUpdatedState(onMessage)
    val active by rememberUpdatedState(onJob)
    val currentOwner by rememberUpdatedState(owner)
    val currentAllowed by rememberUpdatedState(allowed)
    var staged by remember { mutableStateOf<PendingDelivery?>(null) }
    var waiting by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val save =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val original = staged
            staged = null
            waiting = false
            val destination = result.data?.data
            if (result.resultCode != Activity.RESULT_OK || destination == null) {
                report("已取消保存")
                return@rememberLauncherForActivityResult
            }
            if (destination.scheme != "content" || destination.authority.isNullOrBlank()) {
                report("保存位置无效，请重新选择")
                return@rememberLauncherForActivityResult
            }
            if (original == null || !original.allowed(currentOwner)) {
                report(LOST_SOURCE)
                return@rememberLauncherForActivityResult
            }
            busy = true
            scope.launch {
                active(coroutineContext.job)
                var opened = false
                try {
                    original.revalidate(currentOwner)
                    withContext(Dispatchers.IO) {
                        original.write({ currentOwner }) {
                            opened = true
                            checkNotNull(context.contentResolver.openOutputStream(destination, "wt"))
                        }
                    }
                    report(if (original.allowed(currentOwner)) "文件已保存" else PARTIAL)
                } catch (cancelled: CancellationException) {
                    report(if (opened) PARTIAL else "已取消保存，请检查目标位置是否留下空文件")
                    throw cancelled
                } catch (failure: Exception) {
                    report(
                        when {
                            opened -> PARTIAL
                            !original.allowed(currentOwner) -> LOST_SOURCE
                            failure is ApiException -> failure.message ?: "无法核实文件来源"
                            else -> "无法保存文件，请重新选择保存位置"
                        },
                    )
                } finally {
                    busy = false
                    active(null)
                }
            }
        }
    return save@{ name, mime, prepare ->
        if (waiting || busy) return@save
        val grant = capture()
        if (grant == null || !grant() || !allowed() || currentOwner != owner) {
            report(LOST_SOURCE)
            return@save
        }
        busy = true
        scope.launch {
            active(coroutineContext.job)
            try {
                val permitted = { grant() && allowed() && currentAllowed() }
                check(permitted() && currentOwner == owner) { LOST_SOURCE }
                val delivery = prepare(owner, permitted)
                check(delivery.allowed(currentOwner)) { LOST_SOURCE }
                staged = delivery
                waiting = true
                save.launch(
                    Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(mime)
                        .putExtra(Intent.EXTRA_TITLE, name),
                )
                report(null)
            } catch (cancelled: CancellationException) {
                report("已取消保存")
                throw cancelled
            } catch (failure: Exception) {
                staged = null
                waiting = false
                report(failure.message ?: "无法准备保存文件")
            } finally {
                busy = false
                active(null)
            }
        }
    }
}

@Composable
internal fun SessionDeliveryHost(
    session: SessionState,
    room: HostedGroupRoom?,
    content: @Composable () -> Unit,
) {
    key(session.key) {
        val revision = session.accessRevision
        val profile = room?.profile ?: session.botProfile
        val source = room?.key ?: session.historySessionId
        DeliveryDocumentHost(profile, source, allowed = {
            session.accessRevision == revision &&
                !session.previewUnavailable &&
                if (room != null) {
                    session.hostedRoomKey == source && room.created
                } else {
                    session.hostedRoomKey == null &&
                        session.botProfile == profile &&
                        session.historySessionId == source &&
                        !session.showingPreview
                }
        }, content)
    }
}

@Composable
internal fun DeliveryDocumentHost(
    profile: String?,
    session: String?,
    allowed: DeliveryPermission,
    content: @Composable () -> Unit,
) {
    val actions = LocalDeliveryActions.current
    val context = LocalContext.current
    val save =
        if (actions == null || profile.isNullOrBlank() || session.isNullOrBlank()) {
            null
        } else {
            rememberDeliverySaver(
                owner = "${actions.owner}:$profile:$session",
                allowed = allowed,
                capture = { actions.capture(profile, session) },
            ) { message ->
                if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        }
    CompositionLocalProvider(LocalDeliverySaver provides save, content = content)
}

@Composable
internal fun currentDeliverySaver(): DeliverySaver? = LocalDeliverySaver.current

@Composable
internal fun DeliveryTextAction(
    label: String,
    name: String,
    mime: String,
    text: () -> String,
) {
    val save = LocalDeliverySaver.current ?: return
    TextButton(onClick = {
        save(name, mime) { withContext(Dispatchers.Default) { text().toByteArray(Charsets.UTF_8) } }
    }) { Text(label) }
}

private val csvNumber = Regex("""[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?%?""")

/** UTF-8 BOM for desktop spreadsheets. Preserve CSV delimiters and display formula-like input as text. */
internal fun AssistantTable.toCsv(): String =
    buildString {
        append('\uFEFF')
        for (row in listOf(header) + rows) {
            for (column in 0 until columns) {
                if (column > 0) append(',')
                val value = row.getOrNull(column).orEmpty().joinToString("") { it.text }
                val trimmed = value.trimStart()
                append('"')
                if (trimmed.firstOrNull() in listOf('=', '+', '-', '@') && !csvNumber.matches(trimmed)) append('\'')
                append(value.replace("\"", "\"\""))
                append('"')
            }
            append("\r\n")
        }
    }
