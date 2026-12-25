@file:Suppress("ktlint:standard:filename")

package app.hermes.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
    val refresh: () -> Unit,
    val loading: Boolean,
    val failed: Boolean,
) {
    private val owned = entries.associateBy { it.directoryItem }

    fun ownerOf(item: SkillCapabilityItem): ImportedSkill? = owned[item]
}

@Composable
internal fun rememberPhoneSkills(
    phone: PhoneCapabilityCache,
    snapshot: ProfileCapabilitySnapshot,
    onSkillsChanged: (() -> Unit)?,
    visible: Boolean,
): PhoneSkillActions {
    SelfAppControlGuard.ProtectScreen()
    val currentSnapshot by rememberUpdatedState(snapshot)
    val changed by rememberUpdatedState(onSkillsChanged)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = phone.store
    var entries by remember(phone) { mutableStateOf(phone.skills.orEmpty()) }
    var pending by remember { mutableStateOf<ImportedSkill?>(null) }
    var removing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var revision by remember { mutableStateOf(0) }
    var loading by remember(store) { mutableStateOf(!phone.freshSkills()) }
    var failed by remember(store) { mutableStateOf(false) }
    LaunchedEffect(store, revision, visible) {
        if (!visible || phone.freshSkills()) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        try {
            val result = withContext(Dispatchers.IO) { store.list() }
            if (phone.permitted()) {
                phone.publish(result)
                entries = result
                failed = false
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null || !phone.permitted() || working) return@rememberLauncherForActivityResult
            working = true
            scope.launch {
                try {
                    val skill =
                        withContext(Dispatchers.IO) {
                            require(uri.scheme == "content")
                            requireNotNull(context.contentResolver.openInputStream(uri)).use(::readPhoneSkill)
                        }
                    if (!phone.permitted()) return@launch
                    if (entries.any { it.name == skill.name } ||
                        currentSnapshot.skills.orEmpty().any { it.category != "mobile-imports" && it.name == skill.name }
                    ) {
                        problem = "已经有同名技能"
                    } else {
                        removing = false
                        pending = skill
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    problem = "请选择只含文字说明的 SKILL.md"
                } finally {
                    working = false
                }
            }
        }
    problem?.let { reason ->
        val colors = MaterialTheme.colorScheme
        AlertDialog(
            onDismissRequest = { problem = null },
            containerColor = colors.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            text = { Text(reason, color = colors.onSurface) },
            confirmButton = { HermesButton("知道了", onClick = { problem = null }) },
        )
    }
    pending?.let { skill ->
        SettingsConfirmDialog(
            title = if (removing) "移除 ${skill.name}？" else skill.name,
            confirmLabel = if (removing) "移除" else "安装",
            destructive = removing,
            confirmEnabled = !working && !loading,
            onDismiss = { if (!working) pending = null },
            onConfirm = {
                if (working || loading || !phone.permitted()) return@SettingsConfirmDialog
                if (!removing && currentSnapshot.skills.orEmpty().any { it.category != "mobile-imports" && it.name == skill.name }) {
                    pending = null
                    problem = "已经有同名技能"
                    return@SettingsConfirmDialog
                }
                working = true
                scope.launch {
                    try {
                        phone.expireSkills()
                        withContext(Dispatchers.IO) {
                            check(phone.permitted())
                            if (removing) store.remove(skill) else store.add(skill)
                        }
                        if (!phone.permitted()) return@launch
                        entries = if (removing) entries - skill else (entries + skill).sortedBy { it.name }
                        phone.publish(entries)
                        changed?.invoke()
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
            body =
                if (!removing) {
                    {
                        Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                            Text(skill.description, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(skill.instructions, Modifier.padding(top = 12.dp))
                        }
                    }
                } else {
                    null
                },
        )
    }
    return PhoneSkillActions(
        entries = entries,
        pick = { if (!working && pending == null) picker.launch(arrayOf("*/*")) },
        remove = { skill ->
            if (!working && !loading && skill in entries) {
                removing = true
                pending = skill
            }
        },
        refresh = {
            if (!working && !loading) {
                phone.expireSkills()
                revision++
            }
        },
        loading = loading,
        failed = failed,
    )
}
