package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal class PickerQuotaSource(
    private val gateway: NativeGateway,
    private val profile: String,
    epoch: Pair<Long, Long>,
    private val permitted: () -> Boolean,
    private val onUnauthorized: () -> Unit,
) {
    private val authentication = gateway.authenticationGeneration
    val scope = Scope(gateway, profile, epoch, authentication)
    data class Scope(val gateway: NativeGateway, val profile: String, val epoch: Pair<Long, Long>, val authentication: Long)

    fun current() = authentication == gateway.authenticationGeneration && permitted()

    suspend fun read(requested: Set<String>): Map<String, ProviderQuota> {
        if (requested.isEmpty() || !current()) return emptyMap()
        return try {
            gateway.withProfileWorkspace(profile, authentication) { connection, generation ->
                fun guard() {
                    if (!current() || generation != gateway.withProfile(profile).currentConnectionGeneration) {
                        throw CancellationException("模型菜单所属 Bot 已变化")
                    }
                }
                if (connection.contract != NativeChatContract.SessionAuthority) return@withProfileWorkspace emptyMap()
                val reply = connection.call("model.options", JSONObject().put("picker_usage", true), ::guard)
                currentCoroutineContext().ensureActive()
                guard()
                reply.pickerQuotas(profile, requested)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (error is ApiException && error.httpCode == 401 && current()) onUnauthorized()
            emptyMap()
        }
    }
}

/** The picker owns this optional read. Never write its result back to the model catalog, or change a selection. */
@Composable
internal fun PickerQuotaButton(catalog: ModelCatalogSnapshot, watch: ModelCatalogWatch?) {
    val source = watch?.quota
    if (source == null || !source.current()) return
    val providers = catalog.providers.filter { it.authenticated && it.quota != null }
    if (providers.isEmpty()) return
    val requested = providers.filter { it.quota?.onDemand == true }.map { it.slug }.toSet()
    var shown by remember(watch.auth, source.scope) { mutableStateOf(false) }
    var detail by remember(watch.auth, source.scope) { mutableStateOf<Map<String, ProviderQuota>?>(null) }
    var started by remember(watch.auth, source.scope) { mutableStateOf(false) }
    LaunchedEffect(watch.auth, source.scope, requested.isNotEmpty()) {
        if (requested.isEmpty() || started) return@LaunchedEffect
        started = true
        try {
            val result = source.read(requested)
            if (source.current()) detail = result
        } finally {
            if (detail == null) detail = emptyMap()
        }
    }

    TextButton(
        modifier = Modifier.semantics { contentDescription = "供应商订阅额度" },
        onClick = { shown = true },
    ) { Text("额度") }
    if (!shown) return

    val rows = providers.map { provider ->
        val summary = requireNotNull(provider.quota)
        provider.name.ifBlank { provider.slug } to if (summary.onDemand) detail?.get(provider.slug) else summary
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(rows) {
        while (true) {
            now = System.currentTimeMillis()
            val next = rows.mapNotNull { it.second?.nextUpdate(now) }.minOrNull() ?: break
            delay((next - now).coerceAtLeast(1))
        }
    }
    AlertDialog(
        onDismissRequest = { shown = false },
        title = { Text("供应商订阅额度") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("按供应商和账号分别展示。会话上下文用量请看用量菜单。", style = MaterialTheme.typography.bodySmall)
                rows.forEach { (name, quota) ->
                    HorizontalDivider()
                    Text(name, style = MaterialTheme.typography.titleMedium)
                    when {
                        quota != null -> quota.describe(now).forEach { Text(it) }
                        detail == null -> Text("正在读取…")
                        else -> Text("暂时无法读取订阅额度")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { shown = false }) { Text("返回选择模型") } },
    )
}
