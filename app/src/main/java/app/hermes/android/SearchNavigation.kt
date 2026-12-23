package app.hermes.android

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal fun LocalSessionSearch.updateIndex(
    scope: CoroutineScope,
    action: suspend LocalSessionSearch.() -> Unit,
) {
    scope.launch {
        try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            Log.w("HermesAndroid", "本机会话索引暂时无法更新")
        }
    }
}

internal fun SessionState.searchEntry(directory: SessionDirectory): DirectorySession? {
    val sid = sessionId?.takeUnless { it.isBlank() || placeholderSid }?.let { profileSessionKey(botProfile, it) } ?: return null
    val physical = historySessionId?.let { profileSessionKey(botProfile, it) } ?: sid
    val existing = directory.sessions().firstOrNull { it.storedSessionId == physical }
    if (existing != null) {
        val mergedSource = resolveSessionSourceChannel(existing.source, sourceChannel)
        return if (!mergedSource.isNullOrBlank() && mergedSource != existing.source) {
            existing.copy(source = mergedSource)
        } else {
            existing
        }
    }
    val resolvedSource = sourceChannel?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
    return DirectorySession(
        sid,
        setOf(sid, physical),
        displayTitle,
        0,
        false,
        localMessageActivityAt,
        storedSessionId = physical,
        source = resolvedSource,
    )
}

internal data class CachedSearchLocation(
    val sessionKey: String,
    val storedId: String,
    val message: ChatMsg,
    val qualifiedSessionKey: String = "",
    val invalidationEpoch: Long = 0L,
)

/** A search result is a display projection, so it cannot alter page offsets or replace streamed steps. */
internal fun List<SubagentTimelineMessage>.withSearchMatch(message: ChatMsg?): List<SubagentTimelineMessage> {
    val id = message?.serverId ?: return this
    if (any { it.message.serverId == id }) return this
    val later = indexOfFirst { (it.message.serverId ?: Long.MIN_VALUE) > id }
    return toMutableList().apply { add(if (later < 0) size else later, SubagentTimelineMessage(message)) }
}

@Composable
internal fun CachedMatchDialog(
    message: ChatMsg,
    onClose: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("本机搜索结果") },
        text = {
            Column(
                Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val notice = message.delegationNoticePart()
                val body = remember(message.parts) { message.plainText }
                val archived = remember(body, message.role) { if (message.role == "user") archivedDelegationText(body) else null }
                if (notice == null && archived == null) {
                    val roleLabel = if (message.role == "user") "我" else "助手"
                    Text(roleLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                when {
                    notice != null -> DelegationNoticeBlock(LocalPalette.current, notice)
                    archived != null -> DelegationNoticeBlock(LocalPalette.current, archived, title = "委派结果原文")
                    else -> AssistantMessageBody(LocalPalette.current, body)
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
    )
}
