package app.hermes.android

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val PLAY_STORE = "com.android.vending"

@Volatile
private var cachedProjectLinkHandlers: ProjectLinkHandlers? = null

private fun storeListing() = Intent(Intent.ACTION_VIEW, Uri.parse(OfficialHermesPlay.URL)).setPackage(PLAY_STORE)

private fun webPage(url: String) = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)

/** Package visibility is local. A handler, a dispatched intent and a reachable service are three different facts. */
internal data class ProjectLinkHandlers(
    val playStore: Boolean,
    val browsers: List<String>,
    val defaultBrowser: String? = null,
) {
    private fun browserIntent(url: String): Intent? {
        val browser = defaultBrowser?.takeIf { it in browsers } ?: browsers.singleOrNull()
        if (browser != null) return webPage(url).setPackage(browser)
        if (browsers.isEmpty()) return null
        // Keep the choice with the user when several browsers are installed and no default is set.
        val options = browsers.map { webPage(url).setPackage(it) }
        return Intent
            .createChooser(options.first(), null)
            .putExtra(Intent.EXTRA_INITIAL_INTENTS, options.drop(1).toTypedArray())
    }

    fun open(
        url: String,
        launch: (Intent) -> Unit,
    ): Boolean {
        if (!isAllowedExternalBrowserUrl(url)) return false

        fun dispatch(intent: Intent): Boolean =
            try {
                launch(intent)
                true
            } catch (_: RuntimeException) {
                // Includes a disabled handler or package removed between discovery and the tap.
                false
            }
        if (url == OfficialHermesPlay.URL && playStore && dispatch(storeListing())) return true
        return browserIntent(url)?.let(::dispatch) == true
    }

    companion object {
        fun resolve(manager: PackageManager): ProjectLinkHandlers {
            val flags =
                PackageManager.ResolveInfoFlags.of(
                    (PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_RESOLVED_FILTER).toLong(),
                )
            val store =
                runCatching {
                    val activity = manager.resolveActivity(storeListing(), flags)?.activityInfo
                    activity?.exported == true && activity.packageName == PLAY_STORE
                }.getOrDefault(false)
            // Ask Android for general HTTPS browsers without disclosing a project or account URL.
            val probe = webPage("https://example.invalid/")
            val browsers =
                runCatching {
                    manager
                        .queryIntentActivities(probe, flags)
                        .filter { it.filter?.countDataAuthorities() == 0 }
                        .mapNotNull { it.activityInfo?.takeIf { info -> info.exported }?.packageName }
                        .distinct()
                }.getOrDefault(emptyList())
            val preferred = runCatching { manager.resolveActivity(probe, flags)?.activityInfo?.packageName }.getOrNull()
            return ProjectLinkHandlers(store, browsers, preferred)
        }
    }
}

internal class ProjectLinks(
    val services: ServiceAvailability,
    val handlers: ProjectLinkHandlers?,
    val launch: (Intent) -> Unit,
)

@Composable
internal fun rememberProjectLinks(): ProjectLinks {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val services = rememberPublicServices()
    val route = rememberDeviceNetwork()
    val handlers by produceState(cachedProjectLinkHandlers, context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val resolved = withContext(Dispatchers.IO) { ProjectLinkHandlers.resolve(context.packageManager) }
            cachedProjectLinkHandlers = resolved
            value = resolved
        }
    }
    return remember(context, services, handlers, route) { ProjectLinks(services, handlers) { context.startActivity(it) } }
}

/** Each public page has its own scope. A release API error cannot mark the project website unavailable. */
internal fun projectLinkTarget(url: String): ServiceTarget {
    if (url == OfficialHermesPlay.URL) return OfficialHermesPlay.target
    val page = requireNotNull(url.toHttpUrlOrNull())
    val id =
        when (page.host) {
            "github.com" -> ServiceId.LINK_GITHUB_COM
            "nousresearch.com" -> ServiceId.LINK_NOUSRESEARCH_COM
            else -> ServiceId.LINK_EXTERNAL
        }
    return ServiceTarget.phone(id, ServiceAction.OPEN, ServiceScope.of(page.host, page.encodedPath))
}

@Composable
internal fun ProjectAction(
    title: String,
    icon: HermesIcon,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    actionLabel: String? = null,
    onClick: () -> Unit,
) {
    val space = HermesDesign.dimens.spacing
    val sizes = HermesDesign.dimens.sizes
    val ink = if (enabled) HermesDesign.colors.primary else HermesDesign.colors.onSurfaceVariant
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = sizes.minTouchTarget)
            .clip(HermesDesign.shapes.small)
            .clickable(role = Role.Button, enabled = enabled, onClickLabel = actionLabel, onClick = onClick)
            .padding(vertical = space.tight),
        horizontalArrangement = Arrangement.spacedBy(space.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, modifier = Modifier.weight(1f, fill = false), style = HermesDesign.typography.titleSmall, color = ink)
        HermesIconGlyph(
            icon,
            contentDescription = null,
            modifier = if (icon == HermesIcon.ArrowDown) Modifier.rotate(-135f) else Modifier,
            size = sizes.iconMedium,
            tint = ink,
        )
    }
}

@Composable
internal fun OfficialMobileLink(
    links: ProjectLinks,
    reads: OfficialPlayReads =
        remember(links.services) {
            OfficialPlayReads { manual -> OfficialHermesPlay.check(links.services, manual) }
        },
) {
    var visible by remember { mutableStateOf(false) }
    val handlers = links.handlers
    val canOpen = handlers != null && (handlers.playStore || handlers.browsers.isNotEmpty())
    val state = rememberOfficialPlayState(links.services, visible && canOpen, reads)
    val label =
        if (handlers != null && !handlers.playStore && handlers.browsers.isNotEmpty()) {
            "在浏览器查看 Google Play 页面"
        } else {
            "在 Google Play 查看官方应用"
        }
    Column(Modifier.fillMaxWidth().onVisibilityChanged(minFractionVisible = 0.01f) { visible = it }) {
        PublicPageLink(label, OfficialHermesPlay.URL, links, state, Modifier.testTag("official-mobile"), reads)
    }
}

@Composable
internal fun PublicPageLink(
    title: String,
    url: String,
    links: ProjectLinks,
    state: ServiceState,
    modifier: Modifier = Modifier,
    reads: OfficialPlayReads? = null,
) {
    val context = LocalContext.current
    val services = links.services
    val handlers = links.handlers
    val play = url == OfficialHermesPlay.URL
    val destination = if (play) "Google Play 上的官方应用" else title
    var failed by remember(url, handlers) { mutableStateOf(false) }
    val checking = reads?.checking == true
    val noHandler = handlers != null && handlers.browsers.isEmpty() && !(play && handlers.playStore)
    val route = services.network
    // Android's app-specific network restriction says nothing about the selected external handler.
    val offline = route.kind == RouteKind.NONE || (!route.blocked && state.issue == ServiceIssue.OFFLINE)
    val unavailable = state.status == ServiceStatus.UNAVAILABLE
    val interruption =
        when {
            offline -> "手机已离线。"
            failed || noHandler -> "没有可打开此链接的应用。"
            route.blocked -> null
            state.issue == ServiceIssue.CAPTIVE_PORTAL -> "先完成网络登录。"
            state.issue == ServiceIssue.RATE_LIMITED -> "访问次数过多。请稍后重试。"
            state.issue == ServiceIssue.TIMEOUT -> "连接超时。请检查网络。"
            state.issue == ServiceIssue.DNS -> "找不到网站地址。请检查网络。"
            state.issue == ServiceIssue.TLS -> "无法验证网站证书。请检查网络。"
            state.issue == ServiceIssue.SERVER -> "网站暂时无法响应。请稍后重试。"
            unavailable && play -> "暂时无法打开 Google Play 页面。"
            unavailable -> "暂时无法打开此页面。"
            else -> null
        }
    if (interruption == null) {
        if (route.blocked && play) {
            Text(
                "本应用联网受限。仍可用外部应用查看。",
                style = HermesDesign.typography.bodyMedium,
                color = HermesDesign.colors.onSurfaceVariant,
            )
        }
        ProjectAction(title, HermesIcon.ArrowDown, modifier) {
            val current =
                handlers ?: ProjectLinkHandlers.resolve(context.packageManager).also { cachedProjectLinkHandlers = it }
            failed = !current.open(url, links.launch)
        }
        return
    }
    val copy = if (play) "复制官方应用链接" else "复制链接"
    Column(modifier.fillMaxWidth()) {
        Text(
            if (play) "Google Play · $interruption" else "$title · $interruption",
            color = HermesDesign.colors.onSurfaceVariant,
            style = HermesDesign.typography.bodyMedium,
        )
        if (!offline && !noHandler) {
            val canCheck =
                !checking &&
                    (
                        failed ||
                            !play ||
                            (reads != null && services.shouldCheck(OfficialHermesPlay.target, manual = true))
                    )
            val retryLabel =
                when {
                    checking -> "正在检查「$destination」"
                    !canCheck -> "请稍后重试「$destination」"
                    failed || !play -> "重新打开「$destination」"
                    else -> "重新检查「$destination」"
                }
            ProjectAction(
                when {
                    checking -> "正在检查"
                    !canCheck -> "请稍后重试"
                    else -> "重试"
                },
                HermesIcon.Refresh,
                modifier = Modifier.semantics { contentDescription = retryLabel },
                enabled = canCheck,
                actionLabel = retryLabel,
            ) {
                if (failed) {
                    val resolved = ProjectLinkHandlers.resolve(context.packageManager).also { cachedProjectLinkHandlers = it }
                    failed = !resolved.open(url, links.launch)
                } else if (play) {
                    reads?.retry()
                } else {
                    val current =
                        handlers ?: ProjectLinkHandlers.resolve(context.packageManager).also { cachedProjectLinkHandlers = it }
                    failed = !current.open(url, links.launch)
                }
            }
        }
        val copyLabel = "复制「$destination」链接"
        ProjectAction(
            copy,
            HermesIcon.Copy,
            modifier = Modifier.semantics { contentDescription = copyLabel },
            actionLabel = copyLabel,
        ) { context.copyForUser("链接", url) }
    }
}
