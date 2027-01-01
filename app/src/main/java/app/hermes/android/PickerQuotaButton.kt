package app.hermes.android

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.repeatOnLifecycle
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal class PickerQuotaSource(
    private val gateway: NativeGateway,
    private val profile: String,
    epoch: Pair<Long, Long>,
    private val services: ServiceAvailability,
    private val permitted: () -> Boolean,
    private val onUnauthorized: () -> Unit,
    private val resources: (() -> Resources)? = null,
) {
    private val authentication = gateway.authenticationGeneration
    private val route = gateway.withProfile(profile)
    val generations get() = route.modelConnectionGeneration
    val scope = Scope(gateway, profile, epoch, authentication)

    data class Scope(
        val gateway: NativeGateway,
        val profile: String,
        val epoch: Pair<Long, Long>,
        val authentication: Long,
    )

    fun current() = authentication == gateway.authenticationGeneration && permitted()

    suspend fun read(requested: Set<String>): PickerQuotaPage {
        if (requested.isEmpty() || !current()) return PickerQuotaPage(generations.value)
        var issued = generations.value
        return try {
            services.gatewayReads(profile).forEach { services.requireRead(it) }
            services.requireRead(services.rpc("model.options", profile))
            gateway.withProfileWorkspace(profile, authentication) { connection, generation ->
                issued = connection.connectionGeneration

                fun guard() {
                    if (!current() ||
                        generation != issued ||
                        generation != route.currentConnectionGeneration
                    ) {
                        throw CancellationException("模型菜单所属 Bot 已变化")
                    }
                }
                guard()
                if (connection.contract != NativeChatContract.SessionAuthority) {
                    return@withProfileWorkspace PickerQuotaPage(issued, issue = "当前连接不支持订阅额度")
                }
                val reply =
                    connection.call(
                        "model.options",
                        JSONObject().put("picker_usage", true),
                        ::guard,
                    )
                currentCoroutineContext().ensureActive()
                guard()
                PickerQuotaPage(generation, reply.pickerQuotas(profile, requested))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (error is ApiException && error.httpCode == 401 && current()) onUnauthorized()
            val issue =
                when {
                    error is ServiceReadDeferred ->
                        resources?.invoke()?.let { error.localizedMessage(it) } ?: error.message ?: "暂缓读取额度"
                    error is ApiException && error.httpCode == 401 -> "登录已过期"
                    error is ApiException &&
                        error.httpCode == 403 ||
                        error is NativeGatewayRpcException &&
                        error.code == 4003 -> "当前无权查看订阅额度"
                    error is NativeGatewayRpcException &&
                        error.code in
                        setOf(
                            -32601,
                            -32602,
                        )
                    -> "当前连接不支持订阅额度"
                    else -> "暂时无法读取订阅额度"
                }
            PickerQuotaPage(issued, issue = issue)
        }
    }
}

/** The picker owns this optional read. Never write its result back to the model catalog, or change a selection. */
@Composable
internal fun PickerQuotaButton(
    catalog: ModelCatalogSnapshot,
    watch: ModelCatalogWatch?,
) {
    val source = watch?.quota
    val providers = remember(catalog) { catalog.uniqueRoutes().filter { it.authenticated && it.quota != null } }
    val issue =
        when {
            watch?.quotaUnavailable != null -> watch.quotaUnavailable
            source == null -> "未能核实当前服务"
            !source.current() -> "登录或 Bot 权限已变化"
            providers.isEmpty() -> "当前目录未提供订阅额度"
            else -> null
        }
    if (issue != null || source == null) {
        var explain by remember(issue) { mutableStateOf(false) }
        IconButton(onClick = { explain = true }, modifier = Modifier.size(48.dp)) {
            AppIcon(
                AppIconName.Analytics,
                size = 20.dp,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                contentDescription = "订阅额度不可用，查看原因",
            )
        }
        if (explain) {
            val scheme = MaterialTheme.colorScheme
            AlertDialog(
                onDismissRequest = { explain = false },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(28.dp),
                title = {
                    Text(
                        text = "订阅额度",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                },
                text = {
                    Text(
                        text = issue ?: "当前连接不支持查询额度",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                    )
                },
                confirmButton = {
                    HermesButton(
                        text = "关闭",
                        onClick = { explain = false },
                        style = HermesButtonStyle.Tonal,
                    )
                },
            )
        }
        return
    }
    val requested = providers.filter { it.quota?.onDemand == true }.map { it.slug }.toSet()
    var shown by remember(watch.auth, source.scope) { mutableStateOf(false) }
    var detail by remember(watch.auth, source.scope, requested) {
        mutableStateOf<PickerQuotaPage?>(null)
    }
    IconButton(onClick = { shown = true }, modifier = Modifier.size(48.dp)) {
        AppIcon(AppIconName.Analytics, size = 20.dp, contentDescription = "供应商订阅额度")
    }
    if (!shown) return
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, watch.auth, source.scope, requested) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            collectPickerQuota(requested, source.generations, source::current, source::read) { detail = it }
        }
    }

    val rows =
        providers.map { provider ->
            val summary = requireNotNull(provider.quota)
            provider.name.ifBlank { provider.slug } to
                if (summary.onDemand) detail?.providers?.get(provider.slug) else summary
        }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(rows) {
        while (true) {
            now = System.currentTimeMillis()
            val next = rows.mapNotNull { it.second?.nextUpdate(now) }.minOrNull() ?: break
            delay((next - now).coerceAtLeast(1))
        }
    }
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = { shown = false },
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                text = "供应商订阅额度",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                rows.forEachIndexed { index, (name, quota) ->
                    if (index > 0) {
                        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
                    }
                    Text(
                        text = name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                    when {
                        quota != null ->
                            quota.describe(now).forEach { line ->
                                Text(
                                    text = line,
                                    style = MaterialTheme.typography.bodySmall.tabular(),
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                        detail == null ->
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                HermesShimmerBox(
                                    modifier = Modifier.fillMaxWidth(0.76f).height(12.dp),
                                    shape = RoundedCornerShape(6.dp),
                                )
                                HermesShimmerBox(
                                    modifier = Modifier.fillMaxWidth(0.52f).height(12.dp),
                                    shape = RoundedCornerShape(6.dp),
                                )
                            }
                        else ->
                            Text(
                                text = detail?.issue ?: "暂时无法读取订阅额度",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                    }
                }
            }
        },
        confirmButton = {
            HermesButton(
                text = "返回选择模型",
                onClick = { shown = false },
                style = HermesButtonStyle.Tonal,
            )
        },
    )
}
