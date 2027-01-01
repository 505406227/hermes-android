package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope

internal fun resolveHostedGroupTargets(
    groups: HostedGroups,
    canDisplayProfile: (String?) -> Boolean,
): List<CronRoomDeliveryOption> =
    groups.rooms
        .filter { it.created && canDisplayProfile(it.profile) && groups.canReadRoom(it) }
        .map { CronRoomDeliveryOption(roomId = it.id, hostProfile = it.profile, roomName = it.name) }

@Composable
internal fun RootScheduleWorkspacePage(
    page: HermesWorkspace.Schedule,
    pageAuth: Int,
    api: Api,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    taskAccess: TaskAccess,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    workspaces: WorkspaceReadStores,
    verifiedRoutes: List<String>,
    hostedGroupTargets: List<CronRoomDeliveryOption> = emptyList(),
    scheduledDrafts: ScheduledDraftStore,
    openScheduledInquiry: (ScheduledInquiry, Int, String?) -> Boolean,
    onUnauthorized: (Int) -> Unit,
    groups: HostedGroups? = null,
    canDisplayProfile: ((String?) -> Boolean)? = null,
) {
    val resolvedHostedGroupTargets =
        if (groups != null && canDisplayProfile != null) {
            resolveHostedGroupTargets(groups, canDisplayProfile)
        } else {
            hostedGroupTargets
        }
    key(page.sourceProfile, page.blueprint, page.requestedOwner) {
        val profile = page.sourceProfile
        if (isScheduleOwnerMismatch(page, taskAccess::retains)) {
            ProfileSettingsLayout("定时任务", onBack = navigation::closeWorkspace) {
                SettingsNoticeCard(CHANGED_ROUTE_OWNER, tone = HermesBadgeTone.Neutral)
            }
        } else if (profile == null) {
            ProfileSettingsLayout("定时任务", onBack = navigation::closeWorkspace) {
                SettingsNoticeCard(text = "请先选择可访问的 Bot，再打开定时任务。", tone = HermesBadgeTone.Neutral)
            }
        } else {
            val authorizedBots =
                verifiedRoutes.map { prof ->
                    val label = profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                    prof to label
                }
            val authorizedRoomWires = resolvedHostedGroupTargets.mapTo(mutableSetOf()) { it.wireTarget }
            val client =
                remember(api, verifiedRoutes, profile, authorizedRoomWires) {
                    api.scheduledTasks(
                        profile = profile,
                        grant = { profiles.profileGrant(profile) },
                        authorizedRoomDeliveries = { authorizedRoomWires },
                    )
                }
            val scheduleCache = workspaces.forProfile(profile)
            ScheduledTasksScreen(
                client,
                navigation::closeWorkspace,
                { onUnauthorized(pageAuth) },
                scheduleNavigation = scheduleNavigation,
                cache = scheduleCache,
                drafts = scheduledDrafts,
                initialPrompt = page.prompt,
                executionBot = profile,
                initialTaskId = page.taskId,
                initialBlueprint = page.blueprint,
                blueprintAllowed = { page.requestedOwner?.let { taskAccess.retains(it) } != false },
                inWorkbench = false,
                onInquiry = { openScheduledInquiry(it, pageAuth, profile) },
                cacheForProfile = workspaces::forProfile,
                avatars = profiles.avatars,
                authorizedBots = authorizedBots,
                onLoadMultiBotJobs =
                    if (authorizedBots.size >= 2) {
                        { force, publish ->
                            try {
                                val overview =
                                    loadMultiBotCronOverview(
                                        origin = api.origin,
                                        client = api.authenticatedHttpClient,
                                        authorizedBots = authorizedBots.filterNot { it.first == profile },
                                        cacheForProfile = workspaces::forProfile,
                                        force = force,
                                        onAvailable = publish,
                                    )
                                Result.success(overview)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: ApiException) {
                                Result.failure(error)
                            } catch (error: Exception) {
                                Result.failure(error)
                            }
                        }
                    } else {
                        null
                    },
                clientForProfile = { owner ->
                    api.scheduledTasks(
                        profile = owner,
                        grant = { profiles.profileGrant(owner) },
                        authorizedRoomDeliveries = {
                            if (owner == profile) authorizedRoomWires else emptySet()
                        },
                    )
                },
                hostedGroupTargets = resolvedHostedGroupTargets,
                onLoadCatalog = { owner ->
                    sprint.loadModelCatalog(
                        owner,
                        pageAuth,
                        force = true,
                        onUnauthorized = onUnauthorized,
                    )
                },
                catalogForProfile = { owner -> sprint.modelCatalogFor(owner) },
            )
        }
    }
}

@Composable
internal fun RootPlansWorkspacePage(
    page: HermesWorkspace.Plans,
    pageAuth: Int,
    api: Api,
    authGeneration: () -> Int,
    workScope: CoroutineScope,
    navigation: MobileNavigation,
    sessionNavigation: SessionNavigationCoordinator,
    workspaces: WorkspaceReadStores,
    localSearch: LocalSessionSearch,
    planSubmitter: ParallelPlanSubmitter,
    branchPrefs: (String?) -> SharedPreferences,
    onUnauthorized: (Int) -> Unit,
) {
    ParallelWorkspace(
        route = page.route,
        api = api,
        prefs = branchPrefs(page.profile),
        gateway = api.nativeGateway.forSession(page.profile),
        onDismiss = { navigation.workspace = null },
        onOpenSession = {
            sessionNavigation.openWorkspaceSession(it, profile = page.profile)
        },
        onSubmit = { id, text, key ->
            planSubmitter.submit(page.profile, pageAuth, id, text, key)
        },
        onUnauthorized = { onUnauthorized(pageAuth) },
        onOpenSource = { id, row ->
            sessionNavigation.openWorkspaceSession(id, row, page.profile)
        },
        onReturnToSource = { id, draft ->
            pageAuth == authGeneration() &&
                sessionNavigation.openWorkspaceSession(
                    id,
                    profile = page.profile,
                    draft = draft,
                )
        },
        workScope = workScope,
        cache = workspaces.forProfile(page.profile),
        localHistory = { id ->
            localSearch.historyPreview(profileSessionKey(page.profile, id))
        },
    )
}
