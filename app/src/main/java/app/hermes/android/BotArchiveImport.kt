package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import app.hermes.android.designsystem.HermesSegmentedControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BotArchiveImport(
    client: AgentDistributionClient,
    profile: String,
    existing: Set<String>,
    allowed: DeliveryPermission,
    busy: Boolean,
    onBusy: (Boolean) -> Unit,
    onImported: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var source by remember(client) { mutableIntStateOf(0) }
    var picked by remember(client) { mutableStateOf<ByteArray?>(null) }
    var pasted by remember(client) { mutableStateOf("") }
    var path by remember(client) { mutableStateOf("") }
    var target by remember(client) { mutableStateOf("") }
    var review by remember(client) { mutableStateOf<ReviewedAgentArchive?>(null) }
    var checked by remember(client) { mutableStateOf<PostImportVerification?>(null) }
    var problem by remember(client) { mutableStateOf<String?>(null) }
    var acceptPersonal by remember(client) { mutableStateOf(false) }
    var acceptActions by remember(client) { mutableStateOf(false) }
    var trusted by remember(client) { mutableStateOf(false) }
    var showFiles by remember(client) { mutableStateOf(false) }
    var attempted by remember(client) { mutableStateOf<String?>(null) }
    var uploading by remember(client) { mutableStateOf(false) }
    var submitted by remember(client) { mutableStateOf(false) }

    fun reset() {
        review = null
        checked = null
        problem = null
        acceptPersonal = false
        acceptActions = false
        trusted = false
        showFiles = false
        attempted = null
        uploading = false
        submitted = false
    }

    fun perform(
        write: Boolean = false,
        action: suspend () -> Unit,
    ) {
        if (busy || !allowed()) return
        onBusy(true)
        problem = null
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (allowed()) problem = agentDistributionNotice(failure, write)
            } finally {
                onBusy(false)
            }
        }
    }
    val choose =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null || !allowed()) return@rememberLauncherForActivityResult
            perform {
                reset()
                picked = null
                val input =
                    withContext(Dispatchers.IO) {
                        if (uri.scheme != "content" || !allowed()) throw AgentArchiveProblem("请选择系统文件选择器中的文件。")
                        context.contentResolver.openInputStream(uri)?.use { it.readAgentArchive() }
                            ?: throw AgentArchiveProblem("无法打开文件。请检查读取权限。")
                    }
                if (allowed()) picked = input
            }
        }
    val locked = busy || attempted != null
    SettingsSectionHeader("来源")
    HermesSegmentedControl(
        options = listOf("手机", "服务器", "清单"),
        selectedIndex = source,
        onSelect = {
            if (!locked && source != it) {
                reset()
                source = it
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    when (source) {
        0 -> {
            HermesButton(
                text = if (picked == null) "选择归档或 YAML" else "重新选择文件",
                enabled = !locked,
                style = HermesButtonStyle.Tonal,
                onClick = {
                    try {
                        choose.launch(arrayOf("*/*"))
                    } catch (_: android.content.ActivityNotFoundException) {
                        problem = "无法打开文件选择器。可粘贴 YAML 或读取服务器文件。"
                    }
                },
            )
            Text(picked?.let { "已选择 ${it.size} 字节。尚未上传。" } ?: "支持 16 MiB 内的 .tar.gz 和 256 KiB 内的 YAML。")
        }
        1 -> {
            OutlinedTextField(
                value = path,
                onValueChange = {
                    if (it.length <= 4096) {
                        path = it
                        reset()
                    }
                },
                enabled = !locked,
                label = { Text("服务器文件路径") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text("用 @$profile 的文件权限下载并检查。无权读取时，可从手机选择原文件。")
        }
        else ->
            OutlinedTextField(
                value = pasted,
                onValueChange = {
                    if (it.length <= 262144) {
                        pasted = it
                        reset()
                    }
                },
                enabled = !locked,
                label = { Text("粘贴 distribution.yaml") },
                minLines = 4,
                maxLines = 10,
                modifier = Modifier.fillMaxWidth(),
            )
    }
    OutlinedTextField(
        value = target,
        onValueChange = {
            if (it.length <= 64) {
                target = it
                reset()
            }
        },
        enabled = !locked,
        label = { Text("新 Bot ID（可选）") },
        supportingText = { Text("留空沿用包内名称。不会覆盖已有 Bot。") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    val hasSource =
        when (source) {
            0 -> picked != null
            1 -> path.isNotBlank()
            else -> pasted.isNotBlank()
        }
    HermesButton(
        text = "检查文件和名称",
        style = HermesButtonStyle.Tonal,
        modifier = Modifier.fillMaxWidth().testTag("agent-archive-preview"),
        enabled = !locked && hasSource,
        onClick = {
            perform {
                reset()
                val bytes =
                    when (source) {
                        0 -> requireNotNull(picked)
                        1 -> client.readAgentFile(profile, path)
                        else -> pasted.encodeToByteArray()
                    }
                val local = ReviewedAgentArchive.prepare(profile, bytes, target, existing, "")
                if (!allowed()) return@perform
                val plan =
                    if (local.preview.manifest
                            ?.hermesRequires
                            .isNullOrEmpty()
                    ) {
                        local
                    } else {
                        val version =
                            try {
                                client.hermesVersion()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                ""
                            }
                        if (version.isEmpty()) local else ReviewedAgentArchive.prepare(profile, bytes, target, existing, version)
                    }
                if (allowed()) review = plan
            }
        },
    )
    problem?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
    val plan = review ?: return
    val summary = plan.preview
    val name = summary.targetName
    val collision = summary.nameConflict || name in existing
    SettingsSectionHeader("导入到 ${client.serverLabel}")
    Text("新 Bot · @$name", style = MaterialTheme.typography.titleMedium)
    if (plan.manifestOnly) {
        Text("仅创建带清单的 Bot。不会下载源仓库，也不包含人格、模型或技能文件。")
    }
    summary.manifest?.let { manifest ->
        Text("分发版本 ${manifest.version}")
        if (manifest.hermesRequires.isNotBlank()) {
            Text("需要 Hermes ${manifest.hermesRequires} · 当前 ${summary.versionCheck.currentVersion.ifBlank { "未核实" }}")
        }
    }
    if (summary.missingRequiredEnvVars.isNotEmpty()) {
        Text("请在目标实例配置或核对 · ${summary.missingRequiredEnvVars.joinToString("、")}")
    }
    if (summary.warnings.isNotEmpty() && attempted == null) {
        SettingsNoticeCard(summary.warnings.joinToString("\n"), tone = HermesBadgeTone.Warning)
    }
    if (summary.includedEntries.isEmpty()) Text("没有可导入的文件。请更换归档。")
    if (summary.includedEntries.isNotEmpty()) {
        ProfileSettingsRow(
            "${summary.includedEntries.size} 个文件",
            if (showFiles) "收起" else "查看内容",
            enabled = !busy,
        ) { showFiles = !showFiles }
        if (showFiles) Text(summary.includedEntries.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
    }
    plan.report?.takeIf { it.secretsScrubbedCount > 0 }?.let {
        Text("已遮盖 ${it.secretsScrubbedCount} 处疑似密钥。导入后请在实例上重新配置。")
    }
    if (attempted == null && plan.ready && !collision) {
        Text("将 ${plan.size} 字节上传到 @$profile 的 uploads 目录。即使导入失败，文件也可能留在服务器。超过 7 天的文件在后续上传时清理。")
        if (plan.containsPersonal) {
            ExportCheckboxRow("允许上传包内个人数据，包括记忆、画像或会话", acceptPersonal, !busy) { acceptPersonal = it }
        }
        if (plan.containsActions) {
            ExportCheckboxRow("已核对配置、工具和任务。导入后可能执行操作并产生费用", acceptActions, !busy) { acceptActions = it }
        }
        ExportCheckboxRow("我信任文件来源并同意上传", trusted, !busy) { trusted = it }
        HermesButton(
            text = "上传并创建 Bot",
            modifier = Modifier.fillMaxWidth().testTag("agent-archive-import"),
            enabled = !busy && trusted && (!plan.containsPersonal || acceptPersonal) && (!plan.containsActions || acceptActions),
            onClick = {
                if (!allowed() || name in existing || !trusted || !plan.ready) return@HermesButton
                perform(write = true) {
                    attempted = name
                    val result =
                        client.importReviewed(
                            profile,
                            plan,
                            acceptPersonal,
                            acceptActions,
                            onUploaded = { uploading = true },
                            onImporting = { submitted = true },
                        )
                    if (allowed()) {
                        checked = result
                        onImported(name)
                    }
                }
            },
        )
    } else if (attempted != null) {
        val observed = checked
        if (observed != null) {
            SettingsNoticeCard(
                text =
                    buildString {
                        append(if (observed.profilePresent) "目标已列入 Bot 名单。" else "尚未查到目标。")
                        if (observed.soulReadable) append("人格文件接口可读。")
                        if (observed.desktopOverlay != null) append("已识别桌面外观。")
                        if (observed.issues.isNotEmpty()) append("\n" + observed.issues.joinToString("\n"))
                        append("\n请在新对话中试用。此处没有调用模型。")
                    },
                tone = if (observed.verified) HermesBadgeTone.Success else HermesBadgeTone.Warning,
            )
        } else if (!busy) {
            Text(
                when {
                    submitted -> "已请求导入。请先核对目标，不要重复提交。"
                    uploading -> "已上传。导入未确认。"
                    else -> "导入未确认。请先检查服务器上的文件。"
                },
            )
        }
        if (submitted && observed?.profilePresent != true) {
            HermesButton(
                "仅核对目标 Bot",
                enabled = !busy,
                onClick = {
                    perform {
                        val result =
                            client.verifyImportedProfile(
                                name,
                                "SOUL.md" in summary.includedEntries,
                                summary.manifest?.envRequires.orEmpty(),
                            )
                        if (allowed()) {
                            checked = result
                            if (result.profilePresent) onImported(name)
                        }
                    }
                },
            )
        }
        HermesButton("检查另一份文件", enabled = !busy, style = HermesButtonStyle.Text, onClick = {
            reset()
            picked = null
        })
    }
}

@Composable
internal fun DistributionMaintenance(
    client: AgentDistributionClient,
    profile: String,
    allowed: DeliveryPermission,
    busy: Boolean,
    onBusy: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var installed by remember(client) { mutableStateOf<AgentProfileEntry?>(null) }
    var feedback by remember(client) { mutableStateOf<String?>(null) }
    ProfileSettingsRow("检查分发版本", "@$profile", enabled = !busy) {
        if (!allowed()) return@ProfileSettingsRow
        onBusy(true)
        scope.launch {
            try {
                val row = client.listProfiles().profiles.singleOrNull { it.name == profile }
                if (allowed()) {
                    installed = row
                    feedback =
                        when {
                            row == null -> "未找到原 Bot。请刷新列表。"
                            row.distributionName == null -> "这个 Bot 没有分发清单。"
                            row.distributionSource.isNullOrBlank() -> "没有记录更新来源。如需更换版本，请把新包导入为另一个 Bot。"
                            else -> null
                        }
                }
            } catch (failure: Exception) {
                feedback = agentDistributionNotice(failure, writing = false)
                installed = null
            } finally {
                onBusy(false)
            }
        }
    }
    feedback?.let { Text(it) }
    val entry = installed ?: return
    if (!entry.distributionName.isNullOrBlank()) Text("当前分发版本 · ${entry.distributionVersion ?: "未标明"}")
    if (entry.distributionSource.isNullOrBlank() || !nativeProfileName.matches(profile)) return
    val command = "hermes profile update $profile"
    Text("请在服务器终端运行，再核对来源和变更。更新可能替换人格、工具、技能及定时任务。默认保留个人数据和模型配置。")
    Text(command, style = HermesCodeTextStyle)
    HermesButton(
        "复制更新命令",
        enabled = !busy,
        style = HermesButtonStyle.Text,
        onClick = {
            if (allowed()) {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("更新 Bot", command))
                feedback = "已复制。运行后请再次检查版本。"
            }
        },
    )
}
