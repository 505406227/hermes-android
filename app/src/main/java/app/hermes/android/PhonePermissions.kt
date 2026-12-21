package app.hermes.android

import android.net.Uri
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal object PhonePermissions {
    private class Choice(
        val folder: PhoneFolder,
        val title: String,
        val detail: String,
        val action: String,
        val deadline: Long,
        val whole: Boolean = false,
        val writing: Boolean = false,
    ) {
        val answerBy = minOf(SystemClock.elapsedRealtime() + 120_000L, deadline)
        val decision = CompletableDeferred<Boolean>()
    }
    private val pending = mutableStateListOf<Choice>()

    suspend fun ask(
        folder: PhoneFolder,
        access: PhoneFileRequest,
        deadline: Long,
    ): Boolean {
        val title =
            when (access.tool) {
                "terminal" -> "在这台手机上运行命令？"
                "search_files" -> "搜索这台手机上的文件？"
                "read_file" -> "读取这台手机上的文件？"
                "write_file", "patch" -> "准备修改手机文件？"
                else -> return false
            }
        return request(Choice(folder, title, access.detail, "允许一次", deadline, access.path == null))
    }

    suspend fun save(
        folder: PhoneFolder,
        write: PhoneWrite,
        deadline: Long,
    ): Boolean {
        if (!folder.edit) return false
        val title = if (write.previous == null) "在手机上创建文件？" else "覆盖手机上的文件？"
        val text = runCatching { write.contents.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
        val body = text?.takeIf { '\u0000' !in it }?.let {
            if (it.length <= 8192) it else it.take(8192) + "\n…（仅显示开头）"
        } ?: "二进制文件"
        return request(Choice(folder, title, "${write.path}  ·  ${write.contents.size} B\n\n$body", "保存", deadline, writing = true))
    }

    private suspend fun request(choice: Choice) = withContext(Dispatchers.Main.immediate) {
        if (pending.size >= 6) return@withContext false
        pending.add(choice)
        try {
            withTimeoutOrNull(choice.answerBy - SystemClock.elapsedRealtime()) { choice.decision.await() } == true &&
                SystemClock.elapsedRealtime() < choice.answerBy
        } finally {
            pending.remove(choice)
        }
    }

    fun dismiss(folder: PhoneFolder) {
        pending.filter { it.folder == folder }.forEach { it.decision.complete(false) }
    }

    @Composable
    fun Present(owner: String, host: String) {
        val context = LocalContext.current
        val records = remember(context) { PhoneBackupRecords(context) }
        val backup = remember(owner, records.revision) { records.unresolved(owner) }
        if (backup != null) {
            val scratch = backup.removePrefix("stage:").takeIf { backup.startsWith("stage:") }
            val issue = records.nameIssue(backup) ?: PhoneNameIssue.Unconfirmed.takeIf { backup.startsWith("rename:") }
            val title =
                when {
                    issue != null -> "请核对手机上的保存位置"
                    scratch != null -> "请核对可能残留的临时副本"
                    else -> "请核对手机上的原文件"
                }
            AlertDialog(
                onDismissRequest = {},
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                title = { Text(title) },
                text = {
                    Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                        if (issue != null) Text(issue.message)
                        if (scratch != null) {
                            Text("请在原文件夹查找 Hermes-$scratch.tmp。文件可能只写了一部分，或已被其他文件替换。请先核对原件和副本，无法确认时请保留。")
                        } else if (!backup.startsWith("rename:")) {
                            Text("请在原文件夹查找以「Hermes-original-${backup.take(8)}」开头的备份。请同时核对目标文件和备份，避免覆盖新内容。")
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { records.dismiss(backup) }) { Text("知道了") } },
            )
            return
        }
        val choice = pending.firstOrNull { it.folder.owner == owner } ?: return
        key(choice) {
            val folder = choice.folder
            var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(choice) {
                while (now < choice.answerBy) {
                    delay(1000L)
                    now = SystemClock.elapsedRealtime()
                }
                choice.decision.complete(false)
            }
            AlertDialog(
                onDismissRequest = { choice.decision.complete(false) },
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                title = { Text(choice.title) },
                text = {
                    Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                        Text("${folder.profile} · $host", style = MaterialTheme.typography.labelLarge)
                        Text("文件夹「${folder.label}」", color = MaterialTheme.colorScheme.primary)
                        val seconds = ((choice.deadline - now) / 1000L).coerceAtLeast(0)
                        val answerSeconds = ((choice.answerBy - now) / 1000L).coerceAtLeast(0)
                        val scope =
                            when {
                                choice.writing -> "只保存下方这份文件"
                                folder.edit -> "仅允许本次工具调用，可含多个步骤，保存前会再确认"
                                else -> "本次工具调用可含多个步骤，只能读取"
                            }
                        Text("$scope。请在 $answerSeconds 秒内确认，本次权限还剩 $seconds 秒，锁屏即停止。", style = MaterialTheme.typography.bodyMedium)
                        if (choice.whole) Text("本次可读取整个文件夹及子文件夹。", style = MaterialTheme.typography.bodyMedium)
                        if (choice.detail.isNotBlank()) {
                            Text(choice.detail, Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                },
                confirmButton = {
                    TextButton(enabled = now < choice.answerBy, onClick = { choice.decision.complete(true) }) { Text(choice.action) }
                },
                dismissButton = { TextButton(onClick = { choice.decision.complete(false) }) { Text("拒绝") } },
            )
        }
    }
}

/** Only the result of a picker opened for this unchanged grant may alter it. */
internal fun folderSelectionKey(owner: String, profile: String, revision: String?, edit: Boolean) =
    phoneTextDigest("$owner\u0000$profile\u0000${revision.orEmpty()}\u0000$edit")

@Composable
internal fun PhoneFolderPanel(account: DashboardAccount, profile: String) {
    val context = LocalContext.current.applicationContext
    val sessions = DashboardSessions.get(context)
    val owner = account.storage.identity
    val store = remember(context) { PhoneFolders(context) }
    val gateway = account.api.nativeGateway
    val scope = rememberCoroutineScope()
    var folder by remember(account, profile) { mutableStateOf(store.folder(owner, profile)) }
    var busy by remember(account, profile) { mutableStateOf(false) }
    var issue by remember(account, profile) { mutableStateOf<String?>(null) }
    var missingPermission by remember(account, profile) { mutableStateOf(false) }
    // Do not relink an outstanding picker to a fresh grant after recreation or re-authorization.
    var pending by remember(account, profile) { mutableStateOf<Pair<String, GuideSource>?>(null) }
    var syncRevision by remember(account, profile) { mutableIntStateOf(0) }
    val resume = rememberProfileResumeRevision()
    val remote = account.api.phone == null
    val network = if (remote) rememberNetworkRevision(context, LocalLifecycleOwner.current.lifecycle) else 0
    val source = remember(account, profile, gateway.phoneProfileAccess(profile)) { GuideSource(account, profile) }
    var route by remember(source, resume, network, syncRevision) {
        mutableStateOf(if (remote) GuideRouteStatus.Checking else GuideRouteStatus.Ready)
    }
    fun current() = account === sessions.account && account.api.photoAccount == owner
    fun unchanged(expected: PhoneFolder?) = current() && store.folder(owner, profile) == expected

    fun update(granting: Boolean = false, next: (PhoneFolder?) -> Unit) {
        val old = folder
        if (busy || !unchanged(old)) return
        busy = true
        issue = null
        scope.launch {
            try {
                // A picker may remain open across a reconnect. Revocation never awaits the service.
                if (granting && remote) {
                    val ready = source.checkGuideRoute()
                    if (!unchanged(old)) return@launch
                    route = ready
                    if (ready != GuideRouteStatus.Ready) return@launch
                }
                if (old != null) {
                    PhonePermissions.dismiss(old)
                    gateway.forgetPhoneAccess(profile)
                }
                withContext(NonCancellable + Dispatchers.IO) {
                    if (!unchanged(old) || granting && !source.authorized()) return@withContext
                    next(old)
                    gateway.forgetPhoneAccess(profile)
                }
                if (!current()) return@launch
                folder = store.folder(owner, profile)
                if (remote) syncRevision++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                issue = "请重新选择文件夹"
            } finally {
                busy = false
            }
        }
    }

    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            val ticket = pending
            pending = null
            if (uri != null && (ticket == null || ticket.second !== source || !source.authorized())) {
                issue = "授权已变更，请重新选择文件夹"
                return@rememberLauncherForActivityResult
            }
            if (uri != null && ticket != null && unchanged(folder)) {
                val edit =
                    when (ticket.first) {
                        folderSelectionKey(owner, profile, folder?.revision, false) -> false
                        folderSelectionKey(owner, profile, folder?.revision, true) -> true
                        else -> return@rememberLauncherForActivityResult
                    }
                update(granting = true) { old ->
                    store.choose(owner, profile, uri, edit, account.api.origin.toString()) { unchanged(old) && source.authorized() }
                }
            }
        }

    fun choose(editable: Boolean) {
        if (busy || route != GuideRouteStatus.Ready || !unchanged(folder) || !source.authorized()) return
        pending = folderSelectionKey(owner, profile, folder?.revision, editable) to source
        runCatching { picker.launch(folder?.uri) }.onFailure {
            pending = null
            issue = "无法打开文件选择器"
        }
    }
    LaunchedEffect(account, profile, resume, busy) {
        if (busy || !current()) return@LaunchedEffect
        val old = store.folder(owner, profile)
        folder = old
        val missing = old != null && !withContext(Dispatchers.IO) {
            runCatching { store.current(old) }.getOrDefault(false)
        }
        if (!busy && folder == old && unchanged(old)) missingPermission = missing
    }
    LaunchedEffect(source, resume, network, syncRevision, busy) {
        if (busy || !remote || !current()) return@LaunchedEffect
        val expected = folder
        val status = source.checkGuideRoute()
        if (unchanged(expected)) route = status
    }

    SettingsControlSection("这台手机的文件 · $profile") {
        val shared = folder
        val canGrant = !busy && route == GuideRouteStatus.Ready
        ProfileSettingSwitch(
            "共享文件夹", shared != null,
            { enabled -> if (enabled) choose(false) else update { it?.let(store::remove) } },
            enabled = !busy && (shared != null || canGrant),
            supporting = issue ?: when {
                route == GuideRouteStatus.Denied -> "当前账号没有共享权限"
                route == GuideRouteStatus.Reselect -> "请重新选择 Bot"
                route == GuideRouteStatus.Ambiguous -> "当前服务无法核实由哪个 Bot 访问文件"
                route == GuideRouteStatus.Unsupported -> "当前服务器不支持文件夹共享"
                route == GuideRouteStatus.Offline -> "暂时连不上 Bot，已有共享可随时关闭"
                route == GuideRouteStatus.Checking -> "正在确认共享能力"
                missingPermission -> "请重新选择文件夹"
                shared == null -> "由你选择文件夹，每次访问先征得你同意。"
                else -> ""
            },
        )
        if (route == GuideRouteStatus.Offline) {
            ProfileSettingsRow("重新连接", enabled = !busy, showChevron = false) { syncRevision++ }
        }
        if (shared != null) {
            ProfileSettingsRow("文件夹", shared.label, enabled = canGrant, iconRes = R.drawable.ic_attach_file) { choose(false) }
            ProfileSettingSwitch(
                "允许修改文件", shared.edit,
                { enabled -> if (enabled) choose(true) else update { it?.let(store::revokeWrites) } },
                enabled = !busy && (shared.edit || canGrant),
                supporting = if (shared.edit) "保存前由你确认" else "",
            )
        }
    }
}
