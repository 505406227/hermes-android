package app.hermes.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PhoneSkillActions(
    val entries: List<ImportedSkill>,
    val pick: () -> Unit,
    val remove: (ImportedSkill) -> Unit,
)

@Composable
internal fun rememberPhoneSkills(
    profile: String,
    snapshot: ProfileCapabilitySnapshot,
    onRefresh: (() -> Unit)?,
): PhoneSkillActions? {
    if (LocalPhoneApi.current == null || profile != "default") return null
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { PhoneSkillStore(context.noBackupFilesDir) }
    var entries by remember { mutableStateOf(emptyList<ImportedSkill>()) }
    var pending by remember { mutableStateOf<ImportedSkill?>(null) }
    var removing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var revision by remember { mutableStateOf(0) }
    LaunchedEffect(revision, snapshot.skills) {
        entries = withContext(Dispatchers.IO) { store.list() }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val skill = withContext(Dispatchers.IO) {
                    require(uri.scheme == "content")
                    requireNotNull(context.contentResolver.openInputStream(uri)).use(::readPhoneSkill)
                }
                if (entries.any { it.name == skill.name } || snapshot.skills.orEmpty().any { it.name == skill.name }) {
                    problem = "已经有同名技能"
                } else {
                    removing = false
                    pending = skill
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                problem = "请选择只含文字说明的 SKILL.md"
            }
        }
    }
    problem?.let { reason ->
        AlertDialog(
            onDismissRequest = { problem = null },
            text = { Text(reason) },
            confirmButton = { TextButton(onClick = { problem = null }) { Text("知道了") } },
        )
    }
    pending?.let { skill ->
        AlertDialog(
            onDismissRequest = { if (!working) pending = null },
            title = { Text(if (removing) "移除 ${skill.name}？" else skill.name) },
            text = {
                if (!removing) {
                    Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                        Text(skill.description, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(skill.instructions, Modifier.padding(top = 12.dp))
                    }
                }
            },
            dismissButton = {
                TextButton(enabled = !working, onClick = { pending = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = !working,
                    onClick = {
                        working = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    if (removing) store.remove(skill) else store.add(skill)
                                }
                                revision++
                                onRefresh?.invoke()
                            } catch (error: CancellationException) {
                                throw error
                            } catch (_: Exception) {
                                problem = if (removing) "未能移除这个技能" else "未能导入这个技能"
                            } finally {
                                working = false
                                pending = null
                            }
                        }
                    },
                ) { Text(if (removing) "移除" else "安装") }
            },
        )
    }
    return PhoneSkillActions(entries, { picker.launch(arrayOf("*/*")) }) {
        removing = true
        pending = it
    }
}
