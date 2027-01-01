package app.hermes.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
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

internal typealias DeliveryTarget = (String, String, Boolean, suspend (String, DeliveryPermission) -> PendingDelivery) -> Unit

/** Only the user can open a successfully published file. The URI and original
 * authorization stay in this composition and are never restored from a picker. */
internal class SavedDelivery(
    private val uri: Uri,
    private val mime: String,
    private val permitted: DeliveryPermission,
) {
    fun viewIntent(): Intent? {
        if (!permitted() || uri.scheme != "content" || uri.authority.isNullOrBlank()) return null
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

internal class DeliverySaver(
    private val start: (String, String, Boolean, suspend () -> ByteArray) -> Unit,
) {
    operator fun invoke(
        name: String,
        mime: String,
        load: suspend () -> ByteArray,
    ) = start(name, mime, false, load)

    fun toDownloads(
        name: String,
        mime: String,
        load: suspend () -> ByteArray,
    ) = start(name, mime, true, load)
}

internal val LocalDeliveryActions = staticCompositionLocalOf<AccountLibrary?> { null }
private val LocalDeliverySaver = staticCompositionLocalOf<DeliverySaver?> { null }
private const val LOST_SOURCE = "文件来源已不可访问，请重新打开原消息"
private const val PARTIAL = "上次另存未能确认，请在所选位置核对是否有空文件或不完整文件"

internal suspend fun savePickedWithJournal(
    journal: DocumentSaveJournal,
    openedWritableDescriptor: () -> Boolean,
    onStarted: () -> Unit = {},
    onPreOpenRejected: () -> Unit = {},
    runSave: suspend () -> String,
): String {
    val action = journal.begin()
    onStarted()
    var complete = false
    try {
        return runSave().also { complete = true }
    } finally {
        val clearJournal = complete || !openedWritableDescriptor()
        if (!journal.finish(action, clearJournal)) throw ApiException(PARTIAL)
        if (!complete && clearJournal) onPreOpenRejected()
    }
}

/** Capture the original checks before loading data. Never borrow a later row's restored authorization. */
@Composable
internal fun rememberDeliverySaver(
    owner: String,
    allowed: DeliveryPermission,
    capture: () -> DeliveryPermission?,
    recheck: (suspend () -> Unit)? = null,
    onSaved: ((SavedDelivery) -> Unit)? = null,
    onMessage: (String?) -> Unit,
): DeliverySaver {
    val target = rememberDeliveryTarget(owner, allowed, capture, onSaved = onSaved, onMessage = onMessage)
    return DeliverySaver { name, mime, downloads, load ->
        target(name, mime, downloads) { original, permitted -> PendingDelivery(original, load(), permitted, recheck) }
    }
}

@Composable
internal fun rememberDeliveryTarget(
    owner: String,
    allowed: DeliveryPermission,
    capture: () -> DeliveryPermission?,
    onJob: ((Job?) -> Unit)? = null,
    onSaved: ((SavedDelivery) -> Unit)? = null,
    onMessage: (String?) -> Unit,
): DeliveryTarget {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val report by rememberUpdatedState(onMessage)
    val active by rememberUpdatedState(onJob)
    val saved by rememberUpdatedState(onSaved)
    val currentOwner by rememberUpdatedState(owner)
    val currentAllowed by rememberUpdatedState(allowed)
    val journal =
        remember(context, owner) {
            DocumentSaveJournal(context.getSharedPreferences(SELECTED_SAVES, Context.MODE_PRIVATE), owner)
        }
    var staged by remember { mutableStateOf<PendingDelivery?>(null) }
    var stagedMime by remember { mutableStateOf<String?>(null) }
    var waiting by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var review by remember(owner) { mutableStateOf<String?>(null) }
    LaunchedEffect(journal) {
        val prior = withContext(Dispatchers.IO) { journal.pending() }
        if (prior != null && currentOwner == owner && currentAllowed() && capture()?.invoke() == true && !busy) report(PARTIAL)
    }
    val ticket = review
    if (ticket != null && allowed()) {
        HermesConfirmDialog(
            title = "上次另存未确认",
            impact = "请先检查所选位置。若有空文件或不完整文件，请勿打开。确认后可重新选择保存位置。",
            confirmLabel = "我已确认",
            cancelLabel = "稍后查看",
            onConfirm = {
                review = null
                val grant = capture() ?: return@HermesConfirmDialog
                scope.launch {
                    val cleared =
                        withContext(Dispatchers.IO) {
                            currentOwner == owner && currentAllowed() && grant() && journal.acknowledge(ticket)
                        }
                    if (currentOwner == owner && currentAllowed() && grant()) {
                        report(if (cleared) "已完成确认。如需另存，请重新选择。" else PARTIAL)
                    }
                }
            },
            onDismiss = { review = null },
        )
    }
    val save =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val original = staged
            staged = null
            val mime = stagedMime
            stagedMime = null
            val same = waiting == journal.key
            waiting = null
            if (!same) return@rememberLauncherForActivityResult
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
                scope.launch {
                    withContext(Dispatchers.IO) { runCatching { journal.interruptedPicker() } }
                    if (currentOwner == owner) report("$LOST_SOURCE。$PARTIAL")
                }
                return@rememberLauncherForActivityResult
            }
            busy = true
            scope.launch {
                active?.invoke(coroutineContext.job)
                var selected = false
                var rejectedPreOpen = false
                var publishedMessage: String? = null
                try {
                    val result =
                        withContext(Dispatchers.IO) {
                            val picked = PickedDocument(context, destination)
                            savePickedWithJournal(
                                journal = journal,
                                openedWritableDescriptor = { picked.openedWritableDescriptor },
                                onStarted = { selected = true },
                                onPreOpenRejected = { rejectedPreOpen = true },
                            ) {
                                original.saveVerified(
                                    currentOwner = { currentOwner },
                                    destination = picked,
                                    onPublished = { publishedMessage = it },
                                ) {
                                    if (onJob != null) {
                                        withContext(Dispatchers.Main.immediate) {
                                            if (original.allowed(currentOwner)) report("正在回读核对…")
                                        }
                                    }
                                }
                            }
                        }
                    if (currentOwner == owner) {
                        if (original.allowed(currentOwner)) {
                            report(result)
                            if (mime != null) saved?.invoke(SavedDelivery(destination, mime, original.access { currentOwner }))
                        } else {
                            report(PARTIAL)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    if (currentOwner == owner) {
                        val afterPublish = cancelled is DeliveryPublishedCancellationException || publishedMessage != null
                        report(
                            when {
                                afterPublish -> "文件已写入所选位置（取消发生在保存后），请核对文件"
                                rejectedPreOpen -> "已取消保存"
                                else -> PARTIAL
                            },
                        )
                    }
                    throw cancelled
                } catch (failure: Exception) {
                    if (currentOwner == owner) {
                        val why =
                            when {
                                failure is DeliveryPublishedUnverifiedException || publishedMessage != null ->
                                    "文件可能已写入所选位置，请核对文件"
                                !original.allowed(currentOwner) -> LOST_SOURCE
                                failure is ApiException -> failure.message ?: "无法核实文件来源"
                                else -> "无法确认保存结果"
                            }
                        val alreadyUnverified = failure is DeliveryPublishedUnverifiedException || publishedMessage != null
                        report(if (selected && !rejectedPreOpen && why != PARTIAL && !alreadyUnverified) "$why。$PARTIAL" else why)
                    }
                } finally {
                    busy = false
                    active?.invoke(null)
                }
            }
        }
    return save@{ name, mime, downloads, prepare ->
        if (waiting != null || busy) return@save
        val grant = capture()
        if (grant == null || !grant() || !allowed() || currentOwner != owner) {
            report(LOST_SOURCE)
            return@save
        }
        busy = true
        scope.launch {
            active?.invoke(coroutineContext.job)
            var publishedMessage: String? = null
            try {
                val permitted = { grant() && allowed() && currentAllowed() }
                check(permitted() && currentOwner == owner) { LOST_SOURCE }
                if (!downloads) {
                    val prior = withContext(Dispatchers.IO) { journal.pending() }
                    if (prior != null) {
                        if (permitted() && currentOwner == owner) {
                            report(PARTIAL)
                            review = prior
                        }
                        return@launch
                    }
                }
                check(permitted() && currentOwner == owner) { LOST_SOURCE }
                val delivery = prepare(owner, permitted)
                check(delivery.allowed(currentOwner)) { LOST_SOURCE }
                if (downloads) {
                    val destination = DownloadDestination(context, name, mime)
                    val result =
                        withContext(Dispatchers.IO) {
                            delivery.saveVerified(
                                currentOwner = { currentOwner },
                                destination = destination,
                                onPublished = { publishedMessage = it },
                            ) {
                                if (onJob != null) {
                                    withContext(Dispatchers.Main.immediate) {
                                        if (delivery.allowed(currentOwner)) report("正在回读核对…")
                                    }
                                }
                            }
                        }
                    if (delivery.allowed(currentOwner)) {
                        report(result)
                        saved?.invoke(SavedDelivery(destination.uri, mime, delivery.access { currentOwner }))
                    }
                    return@launch
                }
                staged = delivery
                stagedMime = mime
                waiting = journal.key
                save.launch(
                    Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(mime)
                        .putExtra(Intent.EXTRA_TITLE, name),
                )
                report(null)
            } catch (cancelled: CancellationException) {
                if (currentOwner == owner) {
                    val afterPublish = cancelled is DeliveryPublishedCancellationException || publishedMessage != null
                    report(if (afterPublish) "文件已保存到下载目录（取消发生在保存后），请在下载目录核对" else "已取消保存")
                }
                throw cancelled
            } catch (failure: Exception) {
                staged = null
                stagedMime = null
                waiting = null
                if (currentOwner == owner) {
                    report(
                        when {
                            failure is DeliveryPublishedUnverifiedException || publishedMessage != null ->
                                "文件可能已保存到下载目录，请核对下载目录中的文件"
                            !grant() || !currentAllowed() -> LOST_SOURCE
                            failure is ApiException -> failure.message ?: "无法核实文件来源"
                            downloads -> "下载未确认，请检查下载目录和可用空间。"
                            else -> "无法准备保存文件"
                        },
                    )
                }
            } finally {
                busy = false
                active?.invoke(null)
            }
        }
    }
}

@Composable
internal fun SessionDeliveryHost(
    session: SessionState,
    room: HostedGroupRoom?,
    isDenied: Boolean = false,
    deniedContent: (@Composable () -> Unit)? = null,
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
        }) {
            if (isDenied && deniedContent != null) {
                deniedContent()
            } else {
                content()
            }
        }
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
