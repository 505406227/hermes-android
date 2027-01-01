package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import okhttp3.HttpUrl

internal class RootAccountSwitchCoordinator(
    private val scope: CoroutineScope,
    private val currentOrigin: HttpUrl,
    private val phoneOrigin: HttpUrl,
    private val isLogged: () -> Boolean,
    private val authGeneration: () -> Int,
    private val credentialRevision: () -> Int,
    private val selectedServer: () -> DashboardServer?,
    private val switchingServer: () -> DashboardServer?,
    private val servers: () -> List<DashboardServer>,
    private val isAccountCurrent: () -> Boolean,
    private val savedServerCredentialUserId: (DashboardServer) -> String?,
    private val openServerLogin: (String) -> Unit,
    private val switchTo: suspend (DashboardServer) -> DashboardSwitchOutcome,
    private val showPhone: () -> Unit,
    private val onFailureHint: (String) -> Unit,
) {
    var serverNotice by mutableStateOf<String?>(null)
    var pendingSwitch by mutableStateOf<SavedServerSwitch?>(null)
    val isSwitching: Boolean get() = pendingSwitch != null

    fun switchDashboard(target: DashboardServer) {
        if (!isLogged() || switchingServer() != null || selectedServer() == target) return
        val generation = authGeneration()
        val revision = credentialRevision()
        val request = SavedServerSwitch(target, savedServerCredentialUserId)
        pendingSwitch = request
        scope.launch {
            try {
                val signedIn =
                    request.signedInIfCurrent {
                        pendingSwitch === request &&
                            isLogged() &&
                            generation == authGeneration() &&
                            revision == credentialRevision() &&
                            isAccountCurrent() &&
                            target in servers() &&
                            switchingServer() == null
                    } ?: return@launch
                pendingSwitch = null
                serverNotice = null
                if (!signedIn) {
                    openServerLogin(target.originKey)
                    return@launch
                }
                val outcome = switchTo(target)
                val failure = outcome.error
                val revisionCurrent =
                    if (outcome.credentialRevisionAfterOwnClear != null) {
                        outcome.credentialRevisionBeforeOwnClear == revision &&
                            outcome.credentialRevisionAfterOwnClear == revision + 1 &&
                            credentialRevision() == outcome.credentialRevisionAfterOwnClear
                    } else {
                        credentialRevision() == revision
                    }
                if (failure != null &&
                    isLogged() &&
                    generation == authGeneration() &&
                    revisionCurrent &&
                    isAccountCurrent() &&
                    target in servers()
                ) {
                    serverNotice = failure
                    onFailureHint(failure)
                }
            } finally {
                if (pendingSwitch === request) pendingSwitch = null
            }
        }
    }

    fun selectSavedServer(key: String) {
        pendingSwitch = null
        if (key == phoneOrigin.toString()) {
            showPhone()
            return
        }
        val target = servers().firstOrNull { it.originKey == key }
        if (target != null && target.origin != currentOrigin) switchDashboard(target)
    }
}

@Composable
internal fun rememberRootAccountSwitchCoordinator(
    dashboard: DashboardSessions,
    api: Api,
    state: ChatState,
    scope: CoroutineScope,
    phoneOrigin: HttpUrl,
    openServerLogin: (String) -> Unit,
    onFailureHint: (String) -> Unit,
): RootAccountSwitchCoordinator {
    val latestOpenServerLogin by rememberUpdatedState(openServerLogin)
    val latestFailureHint by rememberUpdatedState(onFailureHint)
    return remember(dashboard, api, state, scope, phoneOrigin) {
        RootAccountSwitchCoordinator(
            scope = scope,
            currentOrigin = api.origin,
            phoneOrigin = phoneOrigin,
            isLogged = { state.logged },
            authGeneration = { state.authGeneration },
            credentialRevision = { dashboard.credentialRevision },
            selectedServer = { dashboard.selected },
            switchingServer = { dashboard.switching },
            servers = { dashboard.servers },
            isAccountCurrent = { dashboard.account?.api === api },
            savedServerCredentialUserId = dashboard::savedServerCredentialUserId,
            openServerLogin = { originKey -> latestOpenServerLogin(originKey) },
            switchTo = { target -> dashboard.switchToWithOutcome(target) },
            showPhone = dashboard::showPhone,
            onFailureHint = { failure -> latestFailureHint(failure) },
        )
    }
}
