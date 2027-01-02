package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** Shared by both inbox panes for this account. Never retain reply text. */
internal class RoutineDraftTransfers {
    private val active = mutableSetOf<Pair<String, String>>()
    private val unconfirmed = mutableSetOf<Pair<String, String>>()

    @Synchronized
    fun begin(item: RoutinesInboxItem): String? {
        val key = item.profile to item.sessionId
        return when {
            key in unconfirmed -> ROUTINE_CLEAR_UNCONFIRMED
            !active.add(key) -> "正在转入聊天草稿"
            else -> null
        }
    }

    @Synchronized
    fun written(item: RoutinesInboxItem) {
        unconfirmed.add(item.profile to item.sessionId)
    }

    @Synchronized
    fun release(item: RoutinesInboxItem) {
        active.remove(item.profile to item.sessionId)
    }

    @Synchronized
    fun edited(
        profile: String,
        sessionId: String,
    ) {
        unconfirmed.remove(profile to sessionId)
    }

    @Synchronized
    fun retainProfiles(allowed: Set<String>) {
        unconfirmed.removeAll { it.first !in allowed }
    }
}

internal inline fun tryRoutineDraftEdit(edit: () -> Boolean): Boolean =
    try {
        edit()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

// A failed commit may already have removed the value from the process-local preferences.
internal fun clearTransferredRoutineDraft(
    prefs: SharedPreferences,
    key: String,
    original: String,
    current: () -> Boolean,
): Boolean {
    if (original.isBlank() || !current() || prefs.getString(key, null) != original) return false
    var committed = false
    try {
        committed = tryRoutineDraftEdit { prefs.edit().remove(key).commit() }
    } finally {
        if (!committed && current() && !prefs.contains(key)) {
            tryRoutineDraftEdit { prefs.edit().putString(key, original).commit() }
        }
    }
    return committed && !prefs.contains(key)
}

@Stable
internal class SprintWorkspaceController(
    context: Context,
    private val api: Api,
    val accountKey: String,
    private val scope: CoroutineScope,
    private val currentAuthGeneration: () -> Int,
    private val isLogged: () -> Boolean,
    private val isProfileAllowed: (String) -> Boolean = { true },
    private val sessionAliases: (String, String?) -> Set<String> = { _, _ -> emptySet() },
    private val chatDraftPrefs: android.content.SharedPreferences? = null,
    private val modelProfilePreferences: BotProfilePreferences? = null,
    private val modelProfiles: BotProfileStore? = null,
    private val revokeDiscoveries: (String, String?) -> Unit = { _, _ -> },
    private val onContractObserved: (String, NativeChatContract) -> Unit = { _, _ -> },
) {
    val capabilityCache = GatewayCapabilityCache()
    private val appContext = context.applicationContext
    private val recoveryStore = SharedPreferencesRewindRecoveryStore(appContext)
    private val routineDraftPrefs = context.applicationContext.accountPreferences("routineReplyDrafts", accountKey)
    val routineDraftTransfers = RoutineDraftTransfers()
    private val subagentAnchorPrefs = context.applicationContext.accountPreferences("subagentScrollAnchors", accountKey)
    private val deniedPhysicalPrefs = context.applicationContext.accountPreferences("deniedPhysicalSessions", accountKey)
    private val directoryAccess = context.applicationContext.accountPreferences("sessionDirectoryAccess", accountKey)
    private val deniedDirectories =
        mutableStateMapOf<String, Boolean>().apply {
            directoryAccess.all.keys.forEach { put(it, true) }
        }
    val writeCoordinator = SessionWriteCoordinator(recoveryStore)
    val sessionControl = api.sessionControl(accountKey, capabilityCache, writeCoordinator)
    val routinesInbox = api.routinesInbox(accountKey, capabilityCache)
    val btwCorrelator = BtwCorrelator()

    val routinesSnapshots = mutableStateMapOf<String, RoutinesInboxSnapshot>()
    private val controlReads = SessionControlReads()
    private val choiceReviews = SessionChoiceReviews(context, accountKey)
    val sessionParameters = mutableStateMapOf<String, SessionParameterState>()
    val deferredHints = mutableStateMapOf<String, DeferredChoice>()
    val contextSummaries = mutableStateMapOf<String, SessionContextSummary>()
    val btwExchanges = mutableStateMapOf<String, List<BtwExchange>>()
    val subagentThreads = mutableStateMapOf<String, SubagentThreadUiState>()
    private val toolExpanded = mutableStateMapOf<String, ToolOutputPage>()

    fun visibleToolOutput(session: SessionState): Map<ToolOutputKey, ToolFullOutputUiState> =
        toolExpanded[session.key]?.visible(session).orEmpty()

    val subagentRosters = mutableStateMapOf<String, List<SubagentRosterItem>>()
    val worktrees = mutableStateMapOf<String, List<SafeWorktreeItem>>()
    val gitTurnBaselines = GitTurnBaselineStore()
    val teammateWaits = mutableStateMapOf<String, List<TeammateDeliveryWait>>()
    private val modelPreferenceContext = context.applicationContext
    private val modelAccount = api.identity
    private val modelOwnsStorage = modelAccount != null && api.storageScopeFor(modelAccount).owns(accountKey)
    private val modelDefaults = mutableMapOf<String, ModelPreferencesStore>()
    private val lastKnownModels = mutableMapOf<String, LastKnownModelSnapshotStore>()
    private val modelSettings = java.util.WeakHashMap<SessionState, SessionModelPreferences>()
    private val modelLibraries = mutableMapOf<String, ModelLibrary>()
    private val modelCatalogs = mutableStateMapOf<String, AdmittedModelCatalog>()
    val modelCatalogLoading = mutableStateMapOf<String, Boolean>()
    val modelCatalogErrors = mutableStateMapOf<String, String>()
    val modelCatalogIssues = mutableStateMapOf<String, ControlIssue>()
    private val catalogRequests = mutableMapOf<String, Any>()
    val serverQueueHeld = mutableStateMapOf<String, Boolean>()
    val serverQueueUnconfirmed = mutableStateMapOf<String, Boolean>()
    val serverQueueSupportsHold = mutableStateMapOf<String, Boolean>()
    val serverQueueResuming = mutableStateMapOf<String, Boolean>()
    val serverQueueError = mutableStateMapOf<String, String>()
    val sentPhotoUrisById = mutableStateMapOf<String, Map<String, Uri>>()
    private val sentAttachmentsById = mutableMapOf<String, MutableMap<String, ComposerAttachment>>()
    val deniedRoutineBodies = mutableStateMapOf<String, Boolean>()
    val emptyRoutineBodies = mutableStateMapOf<String, Boolean>()
    val deniedPhysicalSessions = mutableStateMapOf<String, Boolean>()
    val archivedEntries = mutableStateMapOf<String, List<DirectorySession>>()

    private data class PendingModelConfirmScope(
        val accountKey: String,
        val profile: String,
        val sessionKey: String,
        val physicalSessionId: String,
        val revision: Long,
        val generation: Long,
        val sessionEpoch: Long,
    )

    val parameterErrors = mutableStateMapOf<String, String>()
    var pendingModelConfirm by mutableStateOf<SessionMutationOutcome.ConfirmationRequired?>(null)
        private set
    private var pendingModelConfirmScope by mutableStateOf<PendingModelConfirmScope?>(null)
    var contextSessionKey by mutableStateOf<String?>(null)
    var compactingSessionKey by mutableStateOf<String?>(null)
        private set
    var regeneratingSessionKey by mutableStateOf<String?>(null)
        private set
    var rewindRecoveryRevision by mutableIntStateOf(0)
        private set

    private val sessionProfiles = mutableMapOf<String, String>()
    private val sessionCanonicalIds = mutableMapOf<String, String>()
    private val verifiedAttachmentSnapshots = mutableMapOf<String, Pair<String, NativeAttachment>>()
    private val subagentScrollAnchors = mutableMapOf<String, Pair<String?, Int>>()
    private val subagentThreadEpochs = mutableMapOf<String, Long>()
    private val sessionEpochs = mutableMapOf<String, Long>()
    private val routineRefreshSeq = mutableMapOf<String, Long>()
    private val routineBodyEpochs = mutableMapOf<String, Long>()
    private var routineBodyEpochSeq: Long = 0L
    private var routineBodyEpochFloor: Long = 0L
    private var globalEpoch: Long = 0L
    private val profileEpochs = mutableMapOf<String, Long>()
    private var lastRetainedProfiles: Set<String>? = null
    private val deliveryRevocations = DeliveryRevocations()

    fun captureDeliveryAccess(
        profile: String,
        session: String,
    ): DeliveryPermission {
        val aliases = sessionAliases(profile, session) + session
        val current = deliveryRevocations.capture(profile, aliases)
        return {
            current() && !isDirectoryDenied(profile) && aliases.none { isPhysicalSessionDenied(profile, it) }
        }
    }

    /** A recheck starts with denied keys. Only the revocation generations can be reused here. */
    fun captureSessionRecheck(
        profile: String,
        keys: Set<String>,
    ): () -> Boolean = deliveryRevocations.capture(profile, keys.mapTo(mutableSetOf()) { it.rawSessionId() })

    init {
        deniedPhysicalPrefs.all.keys.forEach { key ->
            if (key.isNotBlank()) deniedPhysicalSessions[key] = true
        }
    }

    private fun isCurrentAuth(authGen: Int): Boolean = isLogged() && currentAuthGeneration() == authGen

    internal fun captureProfileEpoch(profile: String): Pair<Long, Long> {
        profileEpochs.putIfAbsent(profile, 0L)
        return globalEpoch to (profileEpochs[profile] ?: 0L)
    }

    internal fun captureSessionEpoch(sessionKey: String): Long {
        sessionEpochs.putIfAbsent(sessionKey, 0L)
        return sessionEpochs[sessionKey] ?: 0L
    }

    internal fun isSessionEpochCurrent(
        sessionKey: String,
        expectedEpoch: Long,
    ): Boolean = (sessionEpochs[sessionKey] ?: 0L) == expectedEpoch

    private fun isAllowedFor(
        authGen: Int,
        profile: String,
        epoch: Pair<Long, Long>? = null,
    ): Boolean =
        isCurrentAuth(authGen) &&
            isProfileAllowed(profile) &&
            (epoch == null || (globalEpoch == epoch.first && (profileEpochs[profile] ?: 0L) == epoch.second))

    private fun canonicalPhysicalKey(
        profile: String?,
        rawOrQualifiedId: String?,
    ): String? {
        val raw = rawOrQualifiedId?.rawSessionId()?.takeIf { it.isNotBlank() } ?: return null
        val resolvedProfile = profile?.takeIf { it.isNotBlank() } ?: rawOrQualifiedId.sessionProfile() ?: return null
        return profileSessionKey(resolvedProfile, raw)
    }

    private fun currentRoutineBodyEpoch(bodyKey: String): Long = routineBodyEpochs[bodyKey] ?: routineBodyEpochFloor

    private fun advanceRoutineBodyEpoch(bodyKey: String): Long = (++routineBodyEpochSeq).also { routineBodyEpochs[bodyKey] = it }

    // Listing sessions and opening one known session use different grants. Keep a refusal until a fresh directory succeeds.
    fun isDirectoryDenied(profile: String?): Boolean = profile != null && deniedDirectories[profile] == true

    fun setDirectoryDenied(
        profile: String,
        denied: Boolean,
    ) {
        if (denied) deliveryRevocations.revoke(profile)
        if (isDirectoryDenied(profile) == denied) return
        if (denied) {
            deniedDirectories[profile] = true
            directoryAccess.edit { putBoolean(profile, true) }
            api.sentPhotos()?.forget(profile)
        } else {
            deniedDirectories.remove(profile)
            directoryAccess.edit { remove(profile) }
        }
    }

    fun isPhysicalSessionDenied(
        profile: String?,
        rawOrQualifiedId: String?,
    ): Boolean {
        val key = canonicalPhysicalKey(profile, rawOrQualifiedId) ?: return false
        return deniedPhysicalSessions[key] == true
    }

    fun isAttachedSessionDenied(
        profile: String?,
        attached: NativeAttachment,
    ): Boolean =
        isPhysicalSessionDenied(profile, attached.sessionId) ||
            isPhysicalSessionDenied(profile, attached.storedSessionId) ||
            isPhysicalSessionDenied(profile, attached.resumeSessionId)

    fun effectiveDeniedRoutineBodyKeys(): Set<String> {
        val out = LinkedHashSet<String>(deniedRoutineBodies.keys)
        deniedPhysicalSessions.keys.forEach { canonical ->
            val profile = canonical.sessionProfile()?.takeIf(String::isNotBlank) ?: return@forEach
            val raw = canonical.rawSessionId().takeIf(String::isNotBlank) ?: return@forEach
            if (isProfileAllowed(profile)) {
                out.add(routineDraftKey(profile, raw))
            }
        }
        return out
    }

    fun markRoutineBodyEmpty(sid: String) {
        val profile = sid.sessionProfile() ?: return
        val raw = sid.rawSessionId().ifBlank { sid }
        if (raw.isBlank() || !isProfileAllowed(profile)) return
        val bodyKey = routineDraftKey(profile, raw)
        advanceRoutineBodyEpoch(bodyKey)
        emptyRoutineBodies[bodyKey] = true
    }

    fun markPhysicalSessionDenied(sid: String) {
        val profile = sid.sessionProfile() ?: return
        val raw = sid.rawSessionId().ifBlank { sid }
        if (raw.isBlank()) return
        val canonical = profileSessionKey(profile, raw)
        val bodyKey = routineDraftKey(profile, raw)
        deliveryRevocations.revoke(profile, raw)
        revokeDiscoveries(profile, raw)
        PhoneAssist.revokeReplyFillForPhysicalSession(profile, raw)
        deniedPhysicalSessions[canonical] = true
        chatDraftPrefs?.dropSideSelections { it == canonical }
        deniedPhysicalPrefs.edit { putBoolean(canonical, true) }
        api.sentPhotos()?.forget(profile, setOf(raw))
        gitTurnBaselines.clearForSessionIds(setOf(raw), profile)
        advanceRoutineBodyEpoch(bodyKey)
        emptyRoutineBodies.remove(bodyKey)
        if (isProfileAllowed(profile)) {
            deniedRoutineBodies[bodyKey] = true
        }
        subagentRosters[profile]?.let { roster ->
            val filtered = roster.filterNot { isPhysicalSessionDenied(profile, it.sessionId) }
            if (filtered.size != roster.size) {
                subagentRosters[profile] = filtered
            }
        }
    }

    fun confirmPhysicalSessionAvailable(sid: String) {
        val canonical = canonicalPhysicalKey(null, sid) ?: return
        val profile = canonical.sessionProfile()
        val raw = canonical.rawSessionId()
        deniedPhysicalSessions.remove(canonical)
        deniedPhysicalPrefs.edit { remove(canonical) }
        if (!profile.isNullOrBlank() && raw.isNotBlank()) {
            val bodyKey = routineDraftKey(profile, raw)
            deniedRoutineBodies.remove(bodyKey)
            emptyRoutineBodies.remove(bodyKey)
            advanceRoutineBodyEpoch(bodyKey)
        }
    }

    fun clearPendingModelConfirm() {
        pendingModelConfirm = null
        pendingModelConfirmScope = null
    }

    fun pendingModelConfirmFor(session: SessionState): SessionMutationOutcome.ConfirmationRequired? {
        val confirm = pendingModelConfirm ?: return null
        val confirmScope = pendingModelConfirmScope ?: return null
        if (confirmScope.accountKey != accountKey) return null
        val profile = session.botProfile?.takeIf { it.isNotBlank() } ?: return null
        if (confirmScope.profile != profile || !isProfileAllowed(profile)) return null
        if (confirmScope.sessionKey != session.key) return null
        if (session.previewUnavailable || isPhysicalSessionDenied(profile, confirmScope.physicalSessionId)) return null
        if ((sessionEpochs[session.key] ?: 0L) != confirmScope.sessionEpoch) return null
        val sid = session.sessionId?.takeIf { it.isNotBlank() } ?: return null
        val matchesPhysical =
            confirmScope.physicalSessionId == sid ||
                confirmScope.physicalSessionId == session.storedSessionId ||
                confirmScope.physicalSessionId == sessionCanonicalIds[session.key] ||
                confirmScope.physicalSessionId in sessionAliases(profile, sid)
        return if (matchesPhysical) confirm else null
    }

    internal fun isSessionAllowed(
        authGen: Int,
        profile: String,
        epoch: Pair<Long, Long>,
        sessionKey: String,
        sessionEpoch: Long,
    ): Boolean = isAllowedFor(authGen, profile, epoch) && (sessionEpochs[sessionKey] ?: 0L) == sessionEpoch

    private fun candidateSessionIds(session: SessionState): List<String> =
        listOfNotNull(sessionCanonicalIds[session.key], session.sessionId, session.storedSessionId)
            .filter(String::isNotBlank)
            .distinct()

    private fun subagentAnchorPrefKey(
        profile: String,
        parentSessionKey: String,
        childKey: String,
    ): String = "$profile\u0000$parentSessionKey\u0000$childKey"

    fun subagentScrollAnchor(
        profile: String,
        parentSessionKey: String,
        childKey: String,
    ): Pair<String?, Int> {
        if (!isProfileAllowed(profile)) return null to 0
        val cacheKey = subagentThreadCacheKey(accountKey, profile, parentSessionKey, childKey)
        subagentScrollAnchors[cacheKey]?.let { return it }
        val raw = subagentAnchorPrefs.getString(subagentAnchorPrefKey(profile, parentSessionKey, childKey), null) ?: return null to 0
        val parsed =
            runCatching {
                val obj = JSONObject(raw)
                val key = obj.optString("key", "").takeIf { it.isNotBlank() }
                val offset = obj.optInt("offset", 0).coerceAtLeast(0)
                if (key == null && offset <= 0) null else key to offset
            }.getOrNull() ?: return null to 0
        subagentScrollAnchors[cacheKey] = parsed
        return parsed
    }

    fun saveSubagentScrollAnchor(
        profile: String,
        parentSessionKey: String,
        childKey: String,
        anchorKey: String?,
        offset: Int,
    ) {
        if (!isProfileAllowed(profile)) return
        val cacheKey = subagentThreadCacheKey(accountKey, profile, parentSessionKey, childKey)
        val prefKey = subagentAnchorPrefKey(profile, parentSessionKey, childKey)
        if (anchorKey.isNullOrBlank() && offset <= 0) {
            subagentScrollAnchors.remove(cacheKey)
            subagentAnchorPrefs.edit { remove(prefKey) }
        } else {
            val safeOffset = offset.coerceAtLeast(0)
            subagentScrollAnchors[cacheKey] = anchorKey to safeOffset
            val encoded = JSONObject().put("key", anchorKey.orEmpty()).put("offset", safeOffset).toString()
            subagentAnchorPrefs.edit { putString(prefKey, encoded) }
        }
    }

    private fun clearSubagentScrollAnchor(
        profile: String,
        parentSessionKey: String,
        childKey: String,
    ) {
        val cacheKey = subagentThreadCacheKey(accountKey, profile, parentSessionKey, childKey)
        subagentScrollAnchors.remove(cacheKey)
        subagentAnchorPrefs.edit { remove(subagentAnchorPrefKey(profile, parentSessionKey, childKey)) }
    }

    private fun bumpSubagentThreadEpoch(cacheKey: String): Long {
        val next = (subagentThreadEpochs[cacheKey] ?: 0L) + 1L
        subagentThreadEpochs[cacheKey] = next
        return next
    }

    private fun bumpSubagentThreadEpochs(keys: Collection<String>) {
        for (key in keys) bumpSubagentThreadEpoch(key)
    }

    fun evictParentSession(
        sessionKeyOrId: String,
        matchingLocalKeys: Collection<String> = emptyList(),
    ) {
        if (sessionKeyOrId.isBlank() && matchingLocalKeys.isEmpty()) return
        val targetProfile = sessionKeyOrId.sessionProfile()
        val rawId = sessionKeyOrId.rawSessionId().ifBlank { sessionKeyOrId }
        val parentTokens =
            buildSet {
                if (rawId.isNotBlank()) add(rawId)
                if (sessionKeyOrId.isNotBlank()) add(sessionKeyOrId)
                addAll(matchingLocalKeys.filter { it.isNotBlank() })
                for ((localKey, canonical) in sessionCanonicalIds) {
                    val ownerProfile = sessionProfiles[localKey]
                    if ((targetProfile == null || ownerProfile == targetProfile) &&
                        (canonical == rawId || localKey in matchingLocalKeys)
                    ) {
                        add(localKey)
                        add(canonical)
                    }
                }
            }
        if (parentTokens.isEmpty()) return
        val localKeysToBump =
            buildSet {
                addAll(matchingLocalKeys)
                for ((localKey, canonical) in sessionCanonicalIds) {
                    val ownerProfile = sessionProfiles[localKey]
                    if ((targetProfile == null || ownerProfile == targetProfile) && canonical in parentTokens) {
                        add(localKey)
                    }
                }
            }
        localKeysToBump.forEach { key ->
            sessionEpochs[key] = (sessionEpochs[key] ?: 0L) + 1L
            controlReads.invalidate(key)
            parameterErrors.remove(key)
            if (contextSessionKey == key) contextSessionKey = null
        }
        val evictedPhysicalByProfile = LinkedHashMap<String, MutableSet<String>>()
        if (!targetProfile.isNullOrBlank() && rawId.isNotBlank()) {
            evictedPhysicalByProfile.getOrPut(targetProfile) { LinkedHashSet() }.add(rawId)
            markPhysicalSessionDenied(profileSessionKey(targetProfile, rawId))
        }
        for (localKey in localKeysToBump) {
            val ownerProfile = sessionProfiles[localKey] ?: targetProfile
            val canonical = sessionCanonicalIds[localKey]
            if (!ownerProfile.isNullOrBlank() && !canonical.isNullOrBlank()) {
                val cleanCanonical = canonical.rawSessionId().ifBlank { canonical }
                evictedPhysicalByProfile.getOrPut(ownerProfile) { LinkedHashSet() }.add(cleanCanonical)
                markPhysicalSessionDenied(profileSessionKey(ownerProfile, cleanCanonical))
            }
        }
        for ((ownerProfile, rawIds) in evictedPhysicalByProfile) {
            if (rawIds.isEmpty()) continue
            writeCoordinator.invalidateSessions(accountKey, ownerProfile, rawIds)
            gitTurnBaselines.clearForSessionIds(rawIds, ownerProfile)
            rewindRecoveryRevision++
            subagentRosters[ownerProfile]?.let { roster ->
                val filtered =
                    roster.filterNot { item ->
                        val parentRaw = item.sessionId.rawSessionId().ifBlank { item.sessionId }
                        parentRaw in rawIds || isPhysicalSessionDenied(ownerProfile, item.sessionId)
                    }
                if (filtered.size != roster.size) {
                    subagentRosters[ownerProfile] = filtered
                }
            }
        }
        pendingModelConfirmScope?.let { confirmScope ->
            val confirmProfileMatches = targetProfile == null || confirmScope.profile == targetProfile
            if (confirmProfileMatches &&
                (confirmScope.sessionKey in localKeysToBump || confirmScope.physicalSessionId in parentTokens)
            ) {
                clearPendingModelConfirm()
            }
        }
        if (localKeysToBump.isNotEmpty()) {
            verifiedAttachmentSnapshots.keys.removeAll(localKeysToBump)
            sessionParameters.keys.removeAll(localKeysToBump)
            deferredHints.keys.removeAll(localKeysToBump)
            contextSummaries.keys.removeAll(localKeysToBump)
            btwExchanges.keys.removeAll(localKeysToBump)
            toolExpanded.keys.removeAll(localKeysToBump)
            worktrees.keys.removeAll(localKeysToBump)
            gitTurnBaselines.clearForSessionKeys(localKeysToBump)
            serverQueueHeld.keys.removeAll(localKeysToBump)
            serverQueueUnconfirmed.keys.removeAll(localKeysToBump)
            serverQueueSupportsHold.keys.removeAll(localKeysToBump)
            serverQueueResuming.keys.removeAll(localKeysToBump)
            serverQueueError.keys.removeAll(localKeysToBump)
        }
        val doomedThreads =
            (subagentThreads.keys + subagentScrollAnchors.keys + subagentThreadEpochs.keys)
                .filter { key ->
                    val parts = key.split('\u0000')
                    parts.size >= 4 &&
                        (targetProfile == null || parts[1] == targetProfile) &&
                        (parts[2] in parentTokens || parts[3] in parentTokens)
                }.toSet()
        if (doomedThreads.isNotEmpty()) {
            bumpSubagentThreadEpochs(doomedThreads)
            subagentThreads.keys.removeAll(doomedThreads)
            subagentScrollAnchors.keys.removeAll(doomedThreads)
        }
        val doomedAnchorPrefKeys =
            subagentAnchorPrefs.all.keys.filter { key ->
                val parts = key.split('\u0000')
                parts.size >= 3 &&
                    (targetProfile == null || parts[0] == targetProfile) &&
                    (parts[1] in parentTokens || parts[2] in parentTokens)
            }
        if (doomedAnchorPrefKeys.isNotEmpty()) {
            subagentAnchorPrefs.edit { doomedAnchorPrefKeys.forEach(::remove) }
        }
    }

    fun clearPrivateAuthorityCachesForProfile(profile: String) {
        deliveryRevocations.revoke(profile)
        revokeDiscoveries(profile, null)
        chatDraftPrefs?.dropSideSelections { it.sessionProfile() == profile }
        profileEpochs[profile] = (profileEpochs[profile] ?: 0L) + 1L
        writeCoordinator.invalidateProfile(accountKey, profile)
        modelLibraries.remove(profile)
        modelCatalogs.remove(profile)
        lastKnownModels.remove(profile)?.clear()
        modelCatalogLoading.remove(profile)
        modelCatalogErrors.remove(profile)
        modelCatalogIssues.remove(profile)
        catalogRequests.remove(profile)
        subagentRosters.remove(profile)
        teammateWaits.remove(profile)
        if (pendingModelConfirmScope?.profile == profile) {
            clearPendingModelConfirm()
        }
        val ownedSessions = sessionProfiles.filterValues { it == profile }.keys.toSet()
        if (ownedSessions.isNotEmpty()) {
            gitTurnBaselines.clearForSessionKeys(ownedSessions)
            for (sessionKey in ownedSessions) {
                controlReads.invalidate(sessionKey)
                verifiedAttachmentSnapshots.remove(sessionKey)
                parameterErrors.remove(sessionKey)
                if (contextSessionKey == sessionKey) contextSessionKey = null
                sessionParameters[sessionKey] = SessionParameterState(visible = false)
                deferredHints.remove(sessionKey)
                contextSummaries.remove(sessionKey)
                worktrees.remove(sessionKey)
                btwExchanges.remove(sessionKey)
                serverQueueHeld.remove(sessionKey)
                serverQueueUnconfirmed.remove(sessionKey)
                serverQueueSupportsHold.remove(sessionKey)
                serverQueueResuming.remove(sessionKey)
                serverQueueError.remove(sessionKey)
            }
        }
        gitTurnBaselines.clearForProfile(profile)
    }

    /**
     * Captures a best-effort async pre-turn git baseline without blocking or failing a chat turn.
     *
     * All session/epoch/authorization state is read strictly on `Dispatchers.Main.immediate`,
     * while the OkHttp `readGuard` checks only an [AtomicBoolean]. If the turn finishes, rolls
     * over to another [LiveTurn], or records tool activity before snapshot completion, recording
     * is aborted so post-edit state is not mislabeled as pre-turn; `capturedAtMs` records real
     * capture time while `turnStartedAt` preserves monotonic turn ordering.
     *
     * Note: `worktrees[session.key]` stores [SafeWorktreeItem] (stripped of host paths), so repo
     * resolution checks authorized `projectStart`/`projectOpening` folders first, then falls back
     * to `/api/fs/default-cwd` -> `/api/fs/git-root` only when [ServiceAvailability] allows reads.
     */
    fun captureGitTurnBaselineAsync(
        session: SessionState,
        ownerKey: String,
        profile: String,
        authGeneration: Int,
        turnStartedAt: Long,
        owner: TaskOwner? = null,
        projectOpening: ProjectOpening? = null,
    ) {
        if (ownerKey.isBlank() || profile.isBlank() || session.key.isBlank()) return
        val stillAllowed = AtomicBoolean(true)
        val readGuard =
            NativeWriteGuard {
                if (!stillAllowed.get()) throw ApiException(GIT_REVOKED_MESSAGE, 401)
            }
        scope.launch(Dispatchers.Main.immediate) {
            try {
                if (!isAllowedFor(authGeneration, profile)) return@launch
                if (owner != null && (owner.profile != profile || !owner.matches(api))) return@launch
                val profileEpoch = captureProfileEpoch(profile)
                val sessionEpoch = captureSessionEpoch(session.key)
                val sessionKey = session.key
                val opening = projectOpening ?: session.projectStart
                val expectedLive = session.live
                var observedNewLive: LiveTurn? = expectedLive
                val initialSessionId =
                    if (session.placeholderSid) {
                        null
                    } else {
                        session.storedSessionId?.takeIf(String::isNotBlank)
                            ?: session.sessionId?.takeIf(String::isNotBlank)
                    }

                fun isStillCurrentOnMain(): Boolean {
                    val currentSid =
                        if (session.placeholderSid) {
                            null
                        } else {
                            session.storedSessionId?.takeIf(String::isNotBlank)
                                ?: session.sessionId?.takeIf(String::isNotBlank)
                                ?: initialSessionId
                        }
                    val currentLive = session.live
                    val turnEligible =
                        when {
                            currentLive == null -> observedNewLive == null
                            expectedLive != null && currentLive !== expectedLive -> false
                            expectedLive == null && observedNewLive == null -> {
                                observedNewLive = currentLive
                                !currentLive.finished && currentLive.parts.none { it is Part.Tool }
                            }
                            expectedLive == null && currentLive !== observedNewLive -> false
                            else -> !currentLive.finished && currentLive.parts.none { it is Part.Tool }
                        }
                    val allowed =
                        turnEligible &&
                            isSessionAllowed(authGeneration, profile, profileEpoch, sessionKey, sessionEpoch) &&
                            !session.previewUnavailable &&
                            !isDirectoryDenied(profile) &&
                            (owner == null || owner.matches(api)) &&
                            (initialSessionId == null || !isPhysicalSessionDenied(profile, initialSessionId)) &&
                            (currentSid == null || !isPhysicalSessionDenied(profile, currentSid))
                    stillAllowed.set(allowed)
                    return allowed
                }

                if (!isStillCurrentOnMain()) return@launch
                val gitClient =
                    runCatching {
                        GitClient(
                            origin = api.origin,
                            client = api.authenticatedHttpClient,
                            readGuard = readGuard,
                            services = api.services,
                            termuxEndpoint = api.termuxEndpoint,
                        )
                    }.getOrNull() ?: return@launch

                withTimeoutOrNull(4_000L) {
                    val projectFolder: String? =
                        if (opening != null) {
                            if (owner == null || owner.profile != profile) return@withTimeoutOrNull
                            val (primary, entries) =
                                resolveAuthorizedProjectFolders(
                                    record = opening.project,
                                    ownerProfile = owner.profile,
                                    authenticationMatches = opening.authentication == owner.authentication,
                                    grantMatches = opening.grant == owner.grant,
                                )
                            if (entries.isEmpty()) {
                                if (opening.project.profile != owner.profile ||
                                    opening.project.archived ||
                                    opening.authentication != owner.authentication ||
                                    opening.grant != owner.grant
                                ) {
                                    return@withTimeoutOrNull
                                }
                                null
                            } else {
                                opening.folder?.path?.takeIf { path -> entries.any { it.first == path } } ?: primary
                            }
                        } else {
                            null
                        }

                    val repoRoot =
                        withContext(Dispatchers.IO) {
                            if (!stillAllowed.get()) return@withContext null
                            if (!projectFolder.isNullOrBlank()) {
                                val rootTarget =
                                    api.services.rest(
                                        "/api/fs/git-root",
                                        "GET",
                                        profile = profile,
                                        subject = ServiceScope.of(projectFolder, null),
                                    )
                                if (!api.services.mayRead(rootTarget, manual = false)) return@withContext null
                                gitClient.discoverGitRoot(projectFolder, profile)?.trim()?.takeIf(String::isNotEmpty)
                            } else {
                                val cwdTarget = api.services.rest("/api/fs/default-cwd", "GET", profile = profile)
                                if (!api.services.mayRead(cwdTarget, manual = false)) return@withContext null
                                val cwd = gitClient.getDefaultWorkspace(profile).cwd.trim()
                                if (cwd.isEmpty() || !stillAllowed.get()) return@withContext null
                                val rootTarget =
                                    api.services.rest(
                                        "/api/fs/git-root",
                                        "GET",
                                        profile = profile,
                                        subject = ServiceScope.of(cwd, null),
                                    )
                                if (!api.services.mayRead(rootTarget, manual = false)) return@withContext null
                                gitClient.discoverGitRoot(cwd, profile)?.trim()?.takeIf(String::isNotEmpty)
                            }
                        } ?: return@withTimeoutOrNull

                    if (!isStillCurrentOnMain()) return@withTimeoutOrNull
                    val snapshot =
                        withContext(Dispatchers.IO) {
                            if (!stillAllowed.get()) return@withContext null
                            val repoScope = ServiceScope.of(normalizeGitRepoPath(repoRoot))
                            val revParseTarget = api.services.rest("/api/git/review/rev-parse", "GET", null, repoScope)
                            val listTarget = api.services.rest("/api/git/review/list", "GET", null, repoScope)
                            if (!api.services.mayRead(revParseTarget, manual = false) ||
                                !api.services.mayRead(listTarget, manual = false)
                            ) {
                                return@withContext null
                            }
                            gitClient.captureTurnSnapshot(
                                path = repoRoot,
                                nowMs = System.currentTimeMillis(),
                                ownerKey = ownerKey,
                                sessionKey = sessionKey,
                                turnStartedAt = turnStartedAt,
                            )
                        } ?: return@withTimeoutOrNull

                    if (!isStillCurrentOnMain()) return@withTimeoutOrNull
                    val currentSid =
                        if (session.placeholderSid) {
                            null
                        } else {
                            session.storedSessionId?.takeIf(String::isNotBlank)
                                ?: session.sessionId?.takeIf(String::isNotBlank)
                                ?: initialSessionId
                        }
                    gitTurnBaselines.record(
                        ownerKey = ownerKey,
                        sessionKey = sessionKey,
                        sessionId = currentSid,
                        snapshot = snapshot,
                        profile = profile,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Pre-turn baseline capture is best-effort and must never interrupt a chat turn.
            } finally {
                stillAllowed.set(false)
            }
        }
    }

    private fun trackSessionOwner(
        sessionKey: String,
        profile: String?,
        canonicalSid: String? = null,
    ) {
        if (!profile.isNullOrBlank()) sessionProfiles[sessionKey] = profile
        if (!canonicalSid.isNullOrBlank()) sessionCanonicalIds[sessionKey] = canonicalSid
    }

    internal data class AttachedSessionHandle(
        val connection: NativeGatewayConnection,
        val attached: NativeAttachment,
        val connectionGeneration: Long,
    )

    private fun promptReadGuard(
        profile: String,
        sessionId: String,
        method: String,
        manual: Boolean,
        authentication: Long,
        current: () -> Boolean,
    ): () -> Unit {
        val target = api.services.rpc(method, profile, sessionId)
        val route = api.services.epochFor(target)
        val account = api.identity ?: throw NativeTurnUnconfirmed()
        val required = api.services.gatewayReads(profile) + target
        return {
            if (!current() ||
                account != api.identity ||
                authentication != api.nativeGateway.authenticationGeneration ||
                api.services.epochFor(target) != route ||
                isDirectoryDenied(profile) ||
                isPhysicalSessionDenied(profile, sessionId)
            ) {
                throw NativeTurnUnconfirmed()
            }
            required.forEach { api.services.requireRead(it, manual = manual) }
        }
    }

    internal suspend fun readStoredReceipt(
        profile: String,
        sessionId: String,
        admissionId: String,
        current: () -> Boolean,
        manual: Boolean = true,
    ): JSONObject {
        val auth = api.nativeGateway.authenticationGeneration
        val guard = promptReadGuard(profile, sessionId, "prompt.receipt", manual, auth, current)
        guard()
        return api.nativeGateway.readStoredReceipt(profile, sessionId, admissionId, auth, guard)
    }

    internal fun ownsUpload(owner: NativeUploadOwner): Boolean {
        val currentIdentity = api.identity?.let { api.storageScopeFor(it).identity }
        return currentIdentity == owner.accountKey
    }

    internal suspend fun readStoredEvents(
        profile: String,
        sessionId: String,
        params: JSONObject,
        manual: Boolean,
        current: () -> Boolean,
    ): JSONObject {
        val auth = api.nativeGateway.authenticationGeneration
        val guard = promptReadGuard(profile, sessionId, "session.events.since", manual, auth, current)
        guard()
        return api.nativeGateway.withReadOnlySessionProbe(profile, sessionId, auth, guard) { read ->
            read("session.events.since", params)
        }
    }

    internal val controlRoute: Long get() = api.services.routeEpoch

    internal fun checkUserOpening(
        profile: String,
        id: String,
    ) {
        val service = api.services.rpc("session.resume", profile, id)
        for (target in api.services.gatewayReads(profile) + service) api.services.requireRead(target, manual = true)
    }

    internal suspend fun readStoredGoal(
        profile: String,
        id: String,
        knownEpoch: String?,
        manual: Boolean,
        current: () -> Boolean,
    ): SessionGoalSnapshot? {
        val auth = api.nativeGateway.authenticationGeneration
        val guard = promptReadGuard(profile, id, "session.control.read", manual, auth, current)
        guard()
        val epoch =
            knownEpoch?.takeIf(String::isNotBlank) ?: readStoredEvents(
                profile,
                id,
                JSONObject().put("session_id", id).put("last_sequence", 0),
                manual,
                current,
            ).requireReplayIdentity(profile, id)
        guard()
        val reply =
            api.nativeGateway.callParityTool(
                profile,
                "session.control.read",
                JSONObject().put("session_id", id),
                guard,
            )
        guard()
        return reply.checkedGoal(profile, id, epoch)
    }

    internal suspend fun inspectDetachedPrompt(
        saved: DetachedPrompt,
        manual: Boolean,
        current: () -> Boolean,
    ): DetachedReceipt =
        saved.inspect(
            events = { params -> readStoredEvents(saved.profile, saved.session, params, manual, current) },
            receipt = { id -> readStoredReceipt(saved.profile, saved.session, id, current, manual) },
        )

    internal suspend fun <T> withAttachedAuthoritySession(
        session: SessionState,
        profile: String,
        allowSessionControl: Boolean,
        authGen: Int,
        epoch: Pair<Long, Long> = captureProfileEpoch(profile),
        sessionEpoch: Long? = null,
        aliases: Set<String> = sessionAliases(profile, session.sessionId),
        onPlainDesktop: () -> Unit = {},
        beforeAttach: () -> Unit = {},
        block: suspend (AttachedSessionHandle) -> T,
    ): T? {
        val resolvedSessionEpoch = sessionEpoch ?: captureSessionEpoch(session.key)
        if (!isSessionAllowed(authGen, profile, epoch, session.key, resolvedSessionEpoch)) return null
        if (session.previewUnavailable ||
            isPhysicalSessionDenied(profile, session.sessionId) ||
            isPhysicalSessionDenied(profile, session.storedSessionId)
        ) {
            return null
        }
        val sid = session.sessionId?.takeIf { it.isNotBlank() } ?: return null
        val route = api.nativeGateway.withProfile(profile)
        val gatewayAuth = route.authenticationGeneration
        var connection: NativeGatewayConnection? = null
        try {
            connection =
                route.open(
                    expectedAuthentication = gatewayAuth,
                    receivePrompts = false,
                    allowSessionControl = allowSessionControl,
                )
            if (!isSessionAllowed(authGen, profile, epoch, session.key, resolvedSessionEpoch) ||
                session.previewUnavailable ||
                isPhysicalSessionDenied(profile, sid) ||
                isPhysicalSessionDenied(profile, session.storedSessionId)
            ) {
                return null
            }
            onContractObserved(profile, connection.contract)
            if (connection.contract != NativeChatContract.SessionAuthority) {
                trackSessionOwner(session.key, profile, session.sessionId)
                clearPrivateAuthorityCachesForProfile(profile)
                onPlainDesktop()
                return null
            }
            val attached = attachNative(connection, sid, requestId = "", aliases = aliases, beforeSend = beforeAttach)
            if (!isSessionAllowed(authGen, profile, epoch, session.key, resolvedSessionEpoch) ||
                session.previewUnavailable ||
                isPhysicalSessionDenied(profile, sid) ||
                isAttachedSessionDenied(profile, attached)
            ) {
                return null
            }
            trackSessionOwner(session.key, profile, attached.sessionId)
            recordAttachmentSnapshot(session.key, attached, profile)
            return block(
                AttachedSessionHandle(
                    connection = connection,
                    attached = attached,
                    connectionGeneration = route.currentConnectionGeneration,
                ),
            )
        } finally {
            connection?.close()
        }
    }

    fun clearAll() {
        deliveryRevocations.reset()
        chatDraftPrefs?.dropSideSelections { true }
        globalEpoch++
        profileEpochs.clear()
        sessionEpochs.clear()
        controlReads.clear()
        routineRefreshSeq.clear()
        routineBodyEpochFloor = ++routineBodyEpochSeq
        routineBodyEpochs.clear()
        lastRetainedProfiles = emptySet()
        routineDraftTransfers.retainProfiles(emptySet())
        capabilityCache.clearAll()
        writeCoordinator.invalidateAccount(accountKey)
        writeCoordinator.invalidateAuthGeneration(api.nativeGateway.authenticationGeneration + 1L)
        routinesInbox.clear()
        btwCorrelator.clear()
        routinesSnapshots.clear()
        sessionParameters.clear()
        deferredHints.clear()
        contextSummaries.clear()
        btwExchanges.clear()
        subagentThreads.clear()
        subagentScrollAnchors.clear()
        bumpSubagentThreadEpochs(subagentThreadEpochs.keys.toList())
        toolExpanded.clear()
        subagentRosters.clear()
        worktrees.clear()
        gitTurnBaselines.clearAll()
        teammateWaits.clear()
        modelSettings.clear()
        modelDefaults.clear()
        lastKnownModels.values.forEach { it.clear() }
        lastKnownModels.clear()
        modelLibraries.clear()
        modelCatalogs.clear()
        modelCatalogLoading.clear()
        modelCatalogErrors.clear()
        modelCatalogIssues.clear()
        catalogRequests.clear()
        serverQueueHeld.clear()
        serverQueueUnconfirmed.clear()
        serverQueueSupportsHold.clear()
        serverQueueResuming.clear()
        serverQueueError.clear()
        sentPhotoUrisById.clear()
        sentAttachmentsById.clear()
        deniedRoutineBodies.clear()
        emptyRoutineBodies.clear()
        archivedEntries.clear()
        sessionProfiles.clear()
        sessionCanonicalIds.clear()
        verifiedAttachmentSnapshots.clear()
        parameterErrors.clear()
        clearPendingModelConfirm()
        contextSessionKey = null
        compactingSessionKey = null
        regeneratingSessionKey = null
    }

    fun clearRemoteState() = retainProfiles(emptySet())

    fun retainProfiles(allowed: Set<String>) {
        if (lastRetainedProfiles != allowed) chatDraftPrefs?.dropSideSelections { it.sessionProfile() !in allowed }
        api.sentPhotos()?.retainProfiles(allowed)
        routinesInbox.retainProfiles(allowed)
        routineDraftTransfers.retainProfiles(allowed)
        val knownProfiles =
            buildSet {
                addAll(routinesSnapshots.keys)
                addAll(subagentRosters.keys)
                addAll(teammateWaits.keys)
                addAll(modelCatalogs.keys)
                addAll(archivedEntries.keys)
                addAll(sessionProfiles.values)
                addAll(profileEpochs.keys)
                lastRetainedProfiles?.let(::addAll)
            }
        val revokedProfileNames = knownProfiles.filter { it !in allowed }
        if (allowed.isEmpty()) {
            deliveryRevocations.reset()
            globalEpoch++
            profileEpochs.clear()
        } else {
            for (revoked in revokedProfileNames) {
                deliveryRevocations.revoke(revoked)
                profileEpochs[revoked] = (profileEpochs[revoked] ?: 0L) + 1L
            }
        }
        lastRetainedProfiles = allowed
        if (allowed.isEmpty() || revokedProfileNames.isNotEmpty()) {
            capabilityCache.clearAll()
            btwCorrelator.clear()
        }
        gitTurnBaselines.retainProfiles(allowed)
        routinesSnapshots.keys.retainAll(allowed)
        subagentRosters.keys.retainAll(allowed)
        teammateWaits.keys.retainAll(allowed)
        modelCatalogs.keys.retainAll(allowed)
        modelCatalogLoading.keys.retainAll(allowed)
        modelCatalogErrors.keys.retainAll(allowed)
        modelCatalogIssues.keys.retainAll(allowed)
        catalogRequests.keys.retainAll(allowed)
        archivedEntries.keys.retainAll(allowed)

        val revokedSessions =
            if (allowed.isEmpty()) {
                (
                    sessionProfiles.keys +
                        sessionParameters.keys +
                        deferredHints.keys +
                        contextSummaries.keys +
                        btwExchanges.keys +
                        toolExpanded.keys +
                        worktrees.keys +
                        serverQueueHeld.keys +
                        serverQueueUnconfirmed.keys +
                        serverQueueSupportsHold.keys +
                        serverQueueResuming.keys +
                        serverQueueError.keys +
                        sentPhotoUrisById.keys
                ).toSet()
            } else {
                sessionProfiles.filterValues { it !in allowed }.keys.toSet()
            }
        if (revokedSessions.isNotEmpty()) {
            revokedSessions.forEach { key ->
                sessionEpochs[key] = (sessionEpochs[key] ?: 0L) + 1L
                controlReads.invalidate(key)
                parameterErrors.remove(key)
                if (contextSessionKey == key) contextSessionKey = null
            }
            sessionParameters.keys.removeAll(revokedSessions)
            deferredHints.keys.removeAll(revokedSessions)
            contextSummaries.keys.removeAll(revokedSessions)
            btwExchanges.keys.removeAll(revokedSessions)
            toolExpanded.keys.removeAll(revokedSessions)
            worktrees.keys.removeAll(revokedSessions)
            gitTurnBaselines.clearForSessionKeys(revokedSessions)
            serverQueueHeld.keys.removeAll(revokedSessions)
            serverQueueUnconfirmed.keys.removeAll(revokedSessions)
            serverQueueSupportsHold.keys.removeAll(revokedSessions)
            serverQueueResuming.keys.removeAll(revokedSessions)
            serverQueueError.keys.removeAll(revokedSessions)
            sentPhotoUrisById.keys.removeAll(revokedSessions)
            sentAttachmentsById.keys.removeAll(revokedSessions)
            sessionProfiles.keys.removeAll(revokedSessions)
            sessionCanonicalIds.keys.removeAll(revokedSessions)
        }
        val revokedDeniedBodies =
            deniedRoutineBodies.keys.filter { key ->
                val profileSegment = key.substringBefore('\u0000', missingDelimiterValue = "")
                profileSegment.isEmpty() || profileSegment !in allowed
            }
        if (revokedDeniedBodies.isNotEmpty()) {
            deniedRoutineBodies.keys.removeAll(revokedDeniedBodies.toSet())
        }
        val revokedEmptyBodies =
            emptyRoutineBodies.keys.filter { key ->
                val profileSegment = key.substringBefore('\u0000', missingDelimiterValue = "")
                profileSegment.isEmpty() || profileSegment !in allowed
            }
        if (revokedEmptyBodies.isNotEmpty()) {
            emptyRoutineBodies.keys.removeAll(revokedEmptyBodies.toSet())
        }
        val revokedRoutineEpochs =
            routineBodyEpochs.keys.filter { key ->
                val profileSegment = key.substringBefore('\u0000', missingDelimiterValue = "")
                profileSegment.isEmpty() || profileSegment !in allowed
            }
        if (revokedRoutineEpochs.isNotEmpty()) {
            revokedRoutineEpochs.forEach(::advanceRoutineBodyEpoch)
        }
        val revokedThreads =
            (subagentThreads.keys + subagentScrollAnchors.keys + subagentThreadEpochs.keys).filter { key ->
                val profileSegment = key.split('\u0000').getOrNull(1)
                profileSegment == null || profileSegment !in allowed
            }
        if (revokedThreads.isNotEmpty()) {
            val revokedSet = revokedThreads.toSet()
            bumpSubagentThreadEpochs(revokedSet)
            subagentThreads.keys.removeAll(revokedSet)
            subagentScrollAnchors.keys.removeAll(revokedSet)
        }
        val revokedAnchorKeys =
            subagentAnchorPrefs.all.keys.filter { key ->
                val profileSegment = key.substringBefore('\u0000', missingDelimiterValue = "")
                profileSegment.isEmpty() || profileSegment !in allowed
            }
        if (revokedAnchorKeys.isNotEmpty()) {
            subagentAnchorPrefs.edit { revokedAnchorKeys.forEach(::remove) }
        }
        writeCoordinator.invalidateRevokedProfiles(accountKey, allowed)
        rewindRecoveryRevision++
        if (allowed.isEmpty() || (pendingModelConfirmScope != null && pendingModelConfirmScope?.profile !in allowed)) {
            clearPendingModelConfirm()
            contextSessionKey = null
        }
        if (allowed.isEmpty() || compactingSessionKey in revokedSessions) compactingSessionKey = null
        if (allowed.isEmpty() || regeneratingSessionKey in revokedSessions) regeneratingSessionKey = null
    }

    private fun routineDraftKey(
        profile: String,
        sessionId: String,
    ): String = "$profile\u0000$sessionId"

    private fun canAccessLocalInput(
        profile: String,
        sessionId: String,
    ): Boolean =
        isLogged() &&
            profile.isNotBlank() &&
            sessionId.isNotBlank() &&
            isProfileAllowed(profile) &&
            lastRetainedProfiles?.contains(profile) != false &&
            !isPhysicalSessionDenied(profile, sessionId) &&
            deniedRoutineBodies[routineDraftKey(profile, sessionId.rawSessionId())] != true

    fun loadRoutineReplyDraft(
        profile: String,
        sessionId: String,
    ): String {
        if (!canAccessLocalInput(profile, sessionId)) return ""
        return routineDraftPrefs.getString(routineDraftKey(profile, sessionId), "").orEmpty()
    }

    private fun routineTargetCurrent(
        item: RoutinesInboxItem,
        authGen: Int,
    ): Boolean =
        isCurrentAuth(authGen) &&
            canAccessLocalInput(item.profile, item.sessionId) &&
            !isDirectoryDenied(item.profile) &&
            routinesInbox.canContinue(item.profile, item.sessionId, reviewed = item)

    fun canContinueRoutineDraft(
        item: RoutinesInboxItem,
        original: String,
        authGen: Int,
    ): Boolean = routineTargetCurrent(item, authGen) && loadRoutineReplyDraft(item.profile, item.sessionId) == original

    fun clearRoutineReplyDraft(
        item: RoutinesInboxItem,
        original: String,
        authGen: Int,
    ): Boolean =
        clearTransferredRoutineDraft(routineDraftPrefs, routineDraftKey(item.profile, item.sessionId), original) {
            routineTargetCurrent(item, authGen)
        }

    fun saveRoutineReplyDraft(
        profile: String,
        sessionId: String,
        text: String,
    ) {
        if (!canAccessLocalInput(profile, sessionId)) return
        val key = routineDraftKey(profile, sessionId)
        if (routineDraftPrefs.getString(key, null) != text) routineDraftTransfers.edited(profile, sessionId)
        routineDraftPrefs.edit {
            if (text.isEmpty()) remove(key) else putString(key, text)
        }
    }

    fun forgetDeletedSessions(
        profile: String,
        deletedIds: Set<String>,
        authGen: Int? = null,
        onUnauthorized: ((Int) -> Unit)? = null,
    ) {
        if (deletedIds.isEmpty()) return
        api.sentPhotos()?.forget(profile, deletedIds)
        val qualifiedIds = deletedIds.mapTo(mutableSetOf()) { profileSessionKey(profile, it) }
        archivedEntries[profile]?.let { existing ->
            archivedEntries[profile] =
                existing.filterNot { entry ->
                    entry.storedSessionId in qualifiedIds ||
                        entry.sessionId in qualifiedIds ||
                        entry.storedSessionId.rawSessionId() in deletedIds ||
                        entry.sessionId.rawSessionId() in deletedIds
                }
        }
        val inboxForget = routinesInbox.forgetSessionsWithRefreshHint(profile, deletedIds)
        if (inboxForget.snapshot != null) {
            routinesSnapshots[profile] = inboxForget.snapshot
        } else {
            routinesSnapshots[profile]?.let { snap ->
                val remaining = snap.items.filterNot { it.sessionId in deletedIds }
                if (remaining.size != snap.items.size) {
                    val removedUnread = snap.items.count { it.sessionId in deletedIds && it.unread }
                    val nextUnread =
                        maxOf((snap.unreadCount - removedUnread).coerceAtLeast(0), remaining.count { it.unread })
                    routinesSnapshots[profile] = snap.copy(items = remaining, unreadCount = nextUnread)
                }
            }
        }
        if (inboxForget.needsUnreadRefresh && authGen != null && onUnauthorized != null) {
            refreshRoutinesInbox(listOf(profile), authGen, onUnauthorized)
        }
        val matchingKeys =
            sessionProfiles.keys
                .filter { key ->
                    sessionProfiles[key] == profile && sessionCanonicalIds[key] in deletedIds
                }.toSet()
        if (matchingKeys.isNotEmpty()) {
            matchingKeys.forEach { key ->
                sessionEpochs[key] = (sessionEpochs[key] ?: 0L) + 1L
                controlReads.invalidate(key)
                parameterErrors.remove(key)
                if (contextSessionKey == key) contextSessionKey = null
            }
            sessionParameters.keys.removeAll(matchingKeys)
            deferredHints.keys.removeAll(matchingKeys)
            contextSummaries.keys.removeAll(matchingKeys)
            btwExchanges.keys.removeAll(matchingKeys)
            toolExpanded.keys.removeAll(matchingKeys)
            worktrees.keys.removeAll(matchingKeys)
            gitTurnBaselines.clearForSessionKeys(matchingKeys)
            serverQueueHeld.keys.removeAll(matchingKeys)
            serverQueueUnconfirmed.keys.removeAll(matchingKeys)
            serverQueueSupportsHold.keys.removeAll(matchingKeys)
            serverQueueResuming.keys.removeAll(matchingKeys)
            serverQueueError.keys.removeAll(matchingKeys)
            sentPhotoUrisById.keys.removeAll(matchingKeys)
            sentAttachmentsById.keys.removeAll(matchingKeys)
            sessionProfiles.keys.removeAll(matchingKeys)
            sessionCanonicalIds.keys.removeAll(matchingKeys)
        }
        pendingModelConfirmScope?.let { confirmScope ->
            if (confirmScope.profile == profile &&
                (confirmScope.sessionKey in matchingKeys || confirmScope.physicalSessionId in deletedIds)
            ) {
                clearPendingModelConfirm()
            }
        }
        gitTurnBaselines.clearForSessionIds(deletedIds, profile)
        deletedIds.forEach { sid ->
            deliveryRevocations.revoke(profile, sid)
            val bodyKey = routineDraftKey(profile, sid)
            val canonical = profileSessionKey(profile, sid)
            deniedRoutineBodies.remove(bodyKey)
            emptyRoutineBodies.remove(bodyKey)
            advanceRoutineBodyEpoch(bodyKey)
            deniedPhysicalSessions.remove(canonical)
        }
        deniedPhysicalPrefs.edit {
            deletedIds.forEach { sid -> remove(profileSessionKey(profile, sid)) }
        }
        val doomedThreads =
            (subagentThreads.keys + subagentScrollAnchors.keys + subagentThreadEpochs.keys)
                .filter { key ->
                    val parts = key.split('\u0000')
                    parts.size >= 4 && parts[1] == profile && (parts[2] in deletedIds || parts[3] in deletedIds)
                }.toSet()
        if (doomedThreads.isNotEmpty()) {
            bumpSubagentThreadEpochs(doomedThreads)
            subagentThreads.keys.removeAll(doomedThreads)
            subagentScrollAnchors.keys.removeAll(doomedThreads)
        }
        val doomedAnchorPrefKeys =
            subagentAnchorPrefs.all.keys.filter { key ->
                val parts = key.split('\u0000')
                parts.size >= 3 && parts[0] == profile && (parts[1] in deletedIds || parts[2] in deletedIds)
            }
        if (doomedAnchorPrefKeys.isNotEmpty()) {
            subagentAnchorPrefs.edit { doomedAnchorPrefKeys.forEach(::remove) }
        }
        routineDraftPrefs.edit {
            deletedIds.forEach { sid -> remove(routineDraftKey(profile, sid)) }
        }
        deletedIds.forEach { sid -> routineDraftTransfers.edited(profile, sid) }
        chatDraftPrefs?.edit {
            deletedIds.forEach { sid -> remove(routineTransferKey(localSessionSlot(profile, sid, localArchive = false))) }
        }
        choiceReviews.remove(profile, deletedIds)
        writeCoordinator.invalidateSessions(accountKey, profile, deletedIds, deleted = true)
        rewindRecoveryRevision++
    }

    fun subagentThreadsFor(
        profile: String?,
        parentSessionKey: String?,
    ): Map<String, SubagentThreadUiState> {
        if (profile.isNullOrBlank() || parentSessionKey.isNullOrBlank() || !isProfileAllowed(profile)) {
            return emptyMap()
        }
        val prefix = "$accountKey\u0000$profile\u0000$parentSessionKey\u0000"
        val out = LinkedHashMap<String, SubagentThreadUiState>()
        for ((key, value) in subagentThreads) {
            if (key.startsWith(prefix)) {
                out[key.removePrefix(prefix)] = value
            }
        }
        return out
    }

    fun seedSessionParametersFromAttachment(
        sessionKey: String,
        profile: String,
        attached: NativeAttachment,
        firstTurn: FirstTurnModel?,
        firstTurnVerified: Boolean = false,
    ) {
        if (attached.contract != NativeChatContract.SessionAuthority) return
        val existing = sessionParameters[sessionKey]
        if (
            existing != null &&
            (
                existing.model.isNotBlank() ||
                    existing.reasoningEffort != null ||
                    existing.modelIssue != null ||
                    existing.reasoningIssue != null ||
                    existing.applying
            )
        ) {
            return
        }
        val verifiedFirstTurn = firstTurn?.takeIf { firstTurnVerified && it.profile == profile }
        val (snapProvider, snapModel) = extractSessionModelAndProvider(attached.snapshot)
        val effort = resolveSeededReasoningEffort(attached.snapshot, verifiedFirstTurn)
        val model = snapModel.ifBlank { verifiedFirstTurn?.model.orEmpty() }
        val provider = snapProvider.ifBlank { verifiedFirstTurn?.provider.orEmpty() }
        if (model.isBlank() && effort == null) return
        val authGen = currentAuthGeneration()
        sessionParameters[sessionKey] =
            SessionParameterState(
                visible = true,
                provider = provider,
                model = model,
                canSwitchModel = true,
                reasoningEffort = effort,
                canSwitchReasoning = false,
                applying = false,
            ).forCatalog(modelCatalogFor(profile, authGen))
    }

    fun recordAttachmentSnapshot(
        sessionKey: String,
        attached: NativeAttachment,
        profile: String? = null,
    ) {
        trackSessionOwner(sessionKey, profile, attached.sessionId)
        if (!profile.isNullOrBlank()) verifiedAttachmentSnapshots[sessionKey] = profile to attached
        serverQueueSupportsHold[sessionKey] = attached.supportsHoldQueue
        if (serverQueueResuming[sessionKey] == true) return
        val pending = attached.snapshot.optJSONArray("pending")
        val unconfirmed =
            pending != null &&
                (0 until pending.length()).any { i ->
                    pending.optJSONObject(i)?.opt("status") == "unknown"
                }
        val held = attached.queueHeld || unconfirmed
        if (!held && !attached.supportsHoldQueue && serverQueueHeld[sessionKey] == true) return
        serverQueueHeld[sessionKey] = held
        serverQueueUnconfirmed[sessionKey] = unconfirmed
        if (!held) {
            serverQueueError.remove(sessionKey)
        }
    }

    fun rememberSentAttachments(
        sessionKey: String,
        attachments: List<ComposerAttachment>,
        store: ComposerAttachmentStore,
        profile: String? = null,
    ) {
        if (attachments.isEmpty()) return
        trackSessionOwner(sessionKey, profile)
        val existingUris = sentPhotoUrisById[sessionKey].orEmpty().toMutableMap()
        val existingById = sentAttachmentsById.getOrPut(sessionKey) { LinkedHashMap() }
        var uriChanged = false
        for (item in attachments) {
            if (store.hasFile(item)) {
                existingById[item.id] = item
                if (item.isImage) {
                    val uri = runCatching { store.previewUri(item) }.getOrNull()
                    if (uri != null) {
                        existingUris[item.id] = uri
                        uriChanged = true
                    }
                }
            }
        }
        if (uriChanged) sentPhotoUrisById[sessionKey] = existingUris
    }

    fun resolveRewindAttachments(
        sessionKey: String,
        targetMsg: ChatMsg,
        store: ComposerAttachmentStore,
    ): Pair<List<ComposerAttachment>, Boolean> {
        if (targetMsg.hasHiddenOriginalAttachments) {
            // Raw message carried hidden model-handoff attachments stripped from display projection:
            // fail closed before any outbound rewind so we neither leak hidden paths nor drop original attachments.
            return emptyList<ComposerAttachment>() to false
        }
        val byId = sentAttachmentsById[sessionKey].orEmpty()
        val names = targetMsg.attachmentNames
        val rawBoundIds = targetMsg.attachmentIds
        if (names.isNotEmpty()) {
            // Require every visible attachment slot to carry an explicit per-item ID on the message itself.
            if (rawBoundIds.size != names.size || rawBoundIds.any { it.isBlank() }) {
                return emptyList<ComposerAttachment>() to false
            }
            val recovered = ArrayList<ComposerAttachment>(rawBoundIds.size)
            for (id in rawBoundIds) {
                val file = byId[id]?.takeIf(store::hasFile) ?: return emptyList<ComposerAttachment>() to false
                recovered.add(file)
            }
            return recovered to true
        }
        val nonBlankIds = rawBoundIds.filter { it.isNotBlank() }
        if (nonBlankIds.isNotEmpty()) {
            val recovered = ArrayList<ComposerAttachment>(nonBlankIds.size)
            for (id in nonBlankIds) {
                val file = byId[id]?.takeIf(store::hasFile) ?: return emptyList<ComposerAttachment>() to false
                recovered.add(file)
            }
            return recovered to true
        }
        return emptyList<ComposerAttachment>() to true
    }

    fun resolveRewindAttachmentsByIds(
        session: SessionState,
        attachmentIds: List<String>,
        store: ComposerAttachmentStore,
    ): Pair<List<ComposerAttachment>, Boolean> {
        if (attachmentIds.isEmpty()) return emptyList<ComposerAttachment>() to true
        val recovery =
            pendingRecoveryFor(session)?.takeIf { it.attachmentIds == attachmentIds }
                ?: return emptyList<ComposerAttachment>() to false
        val byId = recovery.localFiles.associateBy { it.id } + sentAttachmentsById[session.key].orEmpty()
        val recovered = ArrayList<ComposerAttachment>(attachmentIds.size)
        for (id in attachmentIds) {
            val file = byId[id]?.takeIf(store::hasFile) ?: return emptyList<ComposerAttachment>() to false
            recovered.add(file)
        }
        return recovered to true
    }

    fun messageAttachmentsFor(
        session: SessionState,
        msg: ChatMsg,
    ): List<UserBubbleAttachment> {
        if (msg.attachmentNames.isEmpty()) return emptyList()
        val preview = msg.photoPreview
        if (preview != null) {
            val profile = session.botProfile
            val id = session.historySessionId
            val account = api.photoAccount
            if (account != null &&
                profile != null &&
                isLogged() &&
                isProfileAllowed(profile) &&
                !session.previewUnavailable &&
                !isDirectoryDenied(profile) &&
                !isPhysicalSessionDenied(profile, id)
            ) {
                preview.forMessage(account, profile, id, msg)?.let { return it }
            }
            return emptyList()
        }
        val urisById = sentPhotoUrisById[session.key].orEmpty()
        return userBubbleAttachmentsForMessage(msg.attachmentNames, msg.attachmentIds, urisById)
    }

    fun onBtwNotification(signal: BtwCompleteSignal) {
        if (!isProfileAllowed(signal.profile)) return
        val exchange = btwCorrelator.onNotification(api.nativeGateway.authenticationGeneration, signal) ?: return
        val targetKeys =
            btwExchanges.keys.filter { key ->
                sessionProfiles[key] == signal.profile && sessionCanonicalIds[key] == signal.sessionId
            }
        for (key in targetKeys) {
            val list = btwExchanges[key].orEmpty()
            if (list.any { it.taskId == exchange.taskId && it.connectionGeneration == signal.connectionGeneration }) {
                btwExchanges[key] =
                    list.map { existing ->
                        if (existing.taskId == exchange.taskId && existing.connectionGeneration == signal.connectionGeneration) {
                            exchange.copy(
                                question = existing.question.ifBlank { exchange.question },
                                connectionGeneration = existing.connectionGeneration,
                                cardId = existing.cardId,
                            )
                        } else {
                            existing
                        }
                    }
            }
        }
    }

    fun dismissBtw(
        sessionKey: String,
        cardId: String,
    ) {
        val list = btwExchanges[sessionKey].orEmpty()
        val hasExactCard = list.any { it.cardId == cardId }
        val updated =
            if (hasExactCard) {
                list.filterNot { it.cardId == cardId }
            } else {
                list.filterNot { it.taskId == cardId }
            }
        if (updated.isEmpty()) {
            btwExchanges.remove(sessionKey)
        } else {
            btwExchanges[sessionKey] = updated
        }
    }

    fun pendingRecoveryFor(session: SessionState): PendingRewindRecovery? {
        if (rewindRecoveryRevision < 0 || session.previewUnavailable) return null
        val profile = session.botProfile ?: return null
        val candidates = candidateSessionIds(session)
        if (candidates.any { !canAccessLocalInput(profile, it) }) return null
        for (sid in candidates) {
            writeCoordinator.pendingRecovery(SessionWriteKey(accountKey, profile, sid))?.let { return it }
        }
        return null
    }

    fun dismissPendingRecovery(session: SessionState) {
        val profile = session.botProfile ?: return
        val recovery = pendingRecoveryFor(session) ?: return
        if (!writeCoordinator.dismissPendingRecovery(SessionWriteKey(accountKey, profile, recovery.sessionId), recovery)) {
            session.queueNotice = REWIND_RECOVERY_REMOVE_FAILED
            rewindRecoveryRevision++
            return
        }
        session.feedback.resolve(SessionIssue.Rewrite)
        rewindRecoveryRevision++
    }

    fun markRewindSubmissionAccepted(
        session: SessionState,
        submissionId: String,
        admissionId: String,
    ) {
        val profile = session.botProfile?.takeIf { it.isNotBlank() } ?: return
        if (submissionId.isBlank() || admissionId.isBlank()) return
        candidateSessionIds(session).forEach { sid ->
            writeCoordinator.markSubmissionAccepted(SessionWriteKey(accountKey, profile, sid), submissionId, admissionId)
        }
        rewindRecoveryRevision++
    }

    fun completeRewindSubmittedRecovery(
        session: SessionState,
        submissionId: String,
    ) {
        val profile = session.botProfile?.takeIf { it.isNotBlank() } ?: return
        if (submissionId.isBlank()) return
        candidateSessionIds(session).forEach { sid ->
            if (!writeCoordinator.completeSubmittedRecovery(SessionWriteKey(accountKey, profile, sid), submissionId)) {
                session.queueNotice = REWIND_RECOVERY_REMOVE_FAILED
            }
        }
        rewindRecoveryRevision++
    }

    fun bringBackPendingRecoveryDraft(
        session: SessionState,
        store: ComposerAttachmentStore? = null,
        approved: DraftReplacement? = null,
        onHint: ((String) -> Unit)? = null,
    ): Boolean {
        val rec = pendingRecoveryFor(session) ?: return false
        if (rec.canCheckProgressOnly &&
            !rec.canCopyUnverifiedDraft ||
            !isLogged() ||
            !isProfileAllowed(session.botProfile ?: return false)
        ) {
            return false
        }
        val expected = DraftReplacement(session, rec.draftText, rec)
        if (approved != expected && (approved != null || expected.needsConfirmation)) {
            onHint?.invoke("当前草稿已保留，请先确认替换")
            return false
        }
        val restoredAttachments =
            if (rec.attachmentIds.isNotEmpty()) {
                val activeStore = store
                if (activeStore == null) {
                    onHint?.invoke("部分原附件已不可读取，恢复记录已保留")
                    return false
                }
                val (files, ready) = resolveRewindAttachmentsByIds(session, rec.attachmentIds, activeStore)
                if (!ready || files.size != rec.attachmentIds.size) {
                    onHint?.invoke("部分原附件已不可读取，恢复记录已保留")
                    return false
                }
                files
            } else {
                emptyList()
            }
        if (pendingRecoveryFor(session) != rec || !session.replaceDraft(expected, restoredAttachments)) {
            onHint?.invoke("恢复草稿未能写入输入框，恢复记录已保留")
            return false
        }
        dismissPendingRecovery(session)
        return true
    }

    private fun restoreChoice(
        sessionKey: String,
        profile: String,
        sid: String,
    ): DeferredChoice? {
        val stored = choiceReviews.current(profile, sid)
        if (stored == null) deferredHints.remove(sessionKey) else deferredHints[sessionKey] = stored
        return stored
    }

    private suspend fun recordSelection(
        sessionKey: String,
        attempt: SessionChoiceReviews.Attempt,
        allowed: () -> Boolean,
    ) {
        if (!allowed()) throw ApiException("当前会话已不可访问", 403)
        val saved = withContext(Dispatchers.IO) { attempt.record() }
        if (!allowed()) throw ApiException("当前会话已不可访问", 403)
        if (!saved) throw ApiException("本次选择未能保存，未发送更改", 409)
        deferredHints[sessionKey] = attempt.target
    }

    private fun settleSelection(
        sessionKey: String,
        profile: String,
        sid: String,
        attempt: SessionChoiceReviews.Attempt,
        result: SessionMutationOutcome<*>,
    ): Boolean {
        val applies = attempt.finish(result)
        val latest = restoreChoice(sessionKey, profile, sid)
        if (attempt.failed) {
            parameterErrors[sessionKey] = "选择未能保存或已变化，未发送更改，请核对"
            return false
        }
        if (!applies && latest?.selectionId == attempt.target.selectionId) {
            parameterErrors[sessionKey] = "选择结果未能保存，请核对实际档位"
        }
        return applies
    }

    fun refreshSessionControls(
        session: SessionState,
        profile: String,
        fallbackProvider: String,
        fallbackModel: String,
        aliases: Set<String>,
        authorizedProfiles: Set<String>,
        visibleSessionIds: Set<String>,
        authGen: Int,
        allowAttach: Boolean = false,
        onUnauthorized: (Int) -> Unit,
        stillVisible: () -> Boolean,
    ) {
        if (session.sessionId.isNullOrBlank() ||
            session.previewUnavailable ||
            isPhysicalSessionDenied(profile, session.sessionId) ||
            isPhysicalSessionDenied(profile, session.storedSessionId)
        ) {
            return
        }
        val sessionKey = session.key
        val requestedSid = session.sessionId ?: return
        val epoch = captureProfileEpoch(profile)
        if (sessionParameters[sessionKey]?.applying == true || compactingSessionKey == sessionKey) return
        val sessionEpoch = captureSessionEpoch(sessionKey)
        if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) return
        trackSessionOwner(sessionKey, profile)
        restoreChoice(sessionKey, profile, sessionCanonicalIds[sessionKey] ?: requestedSid)
        val shouldAttach = allowAttach && session.queue.entries.isEmpty()
        val readToken = controlReads.startControls(sessionKey, includesContext = shouldAttach)
        val attachConsumed =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        scope.launch {
            var isAuthority = false

            class ControlAttachSkipped : RuntimeException()

            suspend fun readPassive() {
                val route = api.nativeGateway.withProfile(profile)
                val gatewayAuth = route.authenticationGeneration
                var connection: NativeGatewayConnection? = null
                try {
                    connection =
                        route.open(
                            expectedAuthentication = gatewayAuth,
                            receivePrompts = false,
                            allowSessionControl = false,
                        )
                    if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                        session.previewUnavailable ||
                        isPhysicalSessionDenied(profile, requestedSid) ||
                        isPhysicalSessionDenied(profile, session.storedSessionId)
                    ) {
                        return
                    }
                    onContractObserved(profile, connection.contract)
                    if (connection.contract != NativeChatContract.SessionAuthority) {
                        trackSessionOwner(sessionKey, profile, session.sessionId)
                        clearPrivateAuthorityCachesForProfile(profile)
                        if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) &&
                            controlReads.currentControls(sessionKey, readToken)
                        ) {
                            sessionParameters[sessionKey] = SessionParameterState().withRestrictions(ControlIssue.Unsupported, null)
                            contextSummaries.remove(sessionKey)
                        }
                        return
                    }
                    isAuthority = true
                    if (!controlReads.currentControls(sessionKey, readToken)) return
                    val pending = restoreChoice(sessionKey, profile, sessionCanonicalIds[sessionKey] ?: requestedSid)
                    loadModelCatalog(profile, authGen, onUnauthorized = onUnauthorized)
                    var freshInfoSnapshot: JSONObject? = null
                    try {
                        freshInfoSnapshot = connection.call("session.info", JSONObject().put("session_id", requestedSid))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: NativeGatewayRpcException) {
                        val nonFatal =
                            error.code == -32601 ||
                                error.reason in setOf("not_found", "session_not_found", "method_not_found", "unknown_method")
                        if (!nonFatal) throw error
                    }
                    if (freshInfoSnapshot != null) {
                        val infoNested = freshInfoSnapshot.optJSONObject("info")
                        val reportedProfile =
                            freshInfoSnapshot.nativeText("profile").ifBlank { freshInfoSnapshot.nativeText("profile_name") }
                        val nestedProfile =
                            infoNested?.nativeText("profile").orEmpty().ifBlank { infoNested?.nativeText("profile_name").orEmpty() }
                        val reportedSid = freshInfoSnapshot.nativeText("session_id")
                        val reportedStored = freshInfoSnapshot.nativeText("stored_session_id")
                        val nestedSid = infoNested?.nativeText("session_id").orEmpty()
                        val nestedStored = infoNested?.nativeText("stored_session_id").orEmpty()
                        val allowedSids =
                            buildSet {
                                add(requestedSid)
                                session.storedSessionId?.takeIf(String::isNotBlank)?.let(::add)
                                sessionCanonicalIds[sessionKey]?.takeIf(String::isNotBlank)?.let(::add)
                                addAll(aliases)
                            }
                        if ((reportedProfile.isNotBlank() && reportedProfile != profile) ||
                            (nestedProfile.isNotBlank() && nestedProfile != profile) ||
                            (reportedSid.isNotBlank() && reportedSid !in allowedSids) ||
                            (reportedStored.isNotBlank() && reportedStored !in allowedSids) ||
                            (nestedSid.isNotBlank() && nestedSid !in allowedSids) ||
                            (nestedStored.isNotBlank() && nestedStored !in allowedSids)
                        ) {
                            freshInfoSnapshot = null
                        }
                    }
                    val cachedSnapshot =
                        if (freshInfoSnapshot == null) {
                            verifiedAttachmentSnapshots[sessionKey]
                                ?.takeIf { (owner, snap) ->
                                    owner == profile &&
                                        (
                                            snap.sessionId == requestedSid ||
                                                snap.storedSessionId == requestedSid ||
                                                snap.resumeSessionId == requestedSid
                                        )
                                }?.second
                                ?.snapshot
                        } else {
                            null
                        }
                    val displaySnapshot = freshInfoSnapshot ?: cachedSnapshot
                    if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                        !controlReads.currentControls(sessionKey, readToken) ||
                        isPhysicalSessionDenied(profile, requestedSid) ||
                        isPhysicalSessionDenied(profile, session.storedSessionId)
                    ) {
                        return
                    }
                    val resolvedSid =
                        freshInfoSnapshot?.nativeText("session_id")?.takeIf(String::isNotBlank)
                            ?: sessionCanonicalIds[sessionKey]
                            ?: requestedSid
                    if (pending != choiceReviews.current(profile, resolvedSid)) return
                    val previous = sessionParameters[sessionKey]
                    val (provider, model) =
                        if (displaySnapshot != null) {
                            if (pending != null) {
                                extractSessionModelAndProvider(displaySnapshot)
                            } else {
                                extractSessionModelAndProvider(
                                    displaySnapshot,
                                    previous?.provider?.ifBlank { fallbackProvider } ?: fallbackProvider,
                                    previous?.model?.ifBlank { fallbackModel } ?: fallbackModel,
                                )
                            }
                        } else if (pending != null) {
                            "" to ""
                        } else {
                            (previous?.provider?.ifBlank { fallbackProvider } ?: fallbackProvider) to
                                (previous?.model?.ifBlank { fallbackModel } ?: fallbackModel)
                        }
                    val infoObj = displaySnapshot?.optJSONObject("info")
                    val sameModel =
                        previous != null &&
                            previous.provider.equals(provider, ignoreCase = true) &&
                            previous.model == model
                    val rawEffort = resolvePassiveReasoningEffort(displaySnapshot, previous, provider, model)
                    val rawTier =
                        (displaySnapshot?.opt("service_tier") as? String)?.trim()?.ifEmpty { null }
                            ?: (infoObj?.opt("service_tier") as? String)?.trim()?.ifEmpty { null }
                    val hasTierSignal =
                        displaySnapshot?.has("fast") == true ||
                            displaySnapshot?.has("service_tier") == true ||
                            infoObj?.has("fast") == true ||
                            infoObj?.has("service_tier") == true
                    val tierValue = normalizeServiceTierForUi(rawTier) ?: if (hasTierSignal) null else previous?.serviceTier
                    val canToggleFast =
                        if (hasTierSignal) {
                            displaySnapshot?.opt("fast") is Boolean || infoObj?.opt("fast") is Boolean || rawTier != null
                        } else {
                            previous?.canToggleFast == true
                        }
                    val catalog = modelCatalogFor(profile, authGen)
                    val catalogEfforts = catalog?.effortsFor(provider, model, defaultWhenSilent = true).orEmpty()
                    if (contextSummaries[sessionKey]?.matchesControlRoute(previous, provider, model) == false) {
                        contextSummaries.remove(sessionKey)
                    }
                    val contextSummary = contextSummaries[sessionKey]
                    val updated =
                        SessionParameterState(
                            visible = true,
                            provider = provider,
                            model = model,
                            canSwitchModel = true,
                            reasoningEffort = rawEffort,
                            canSwitchReasoning =
                                rawEffort != null ||
                                    catalogEfforts.isNotEmpty() ||
                                    (sameModel && previous?.canSwitchReasoning == true),
                            reasoningIssue =
                                if (rawEffort != null || catalogEfforts.isNotEmpty()) {
                                    null
                                } else {
                                    previous?.reasoningIssue?.takeIf { sameModel }
                                },
                            serviceTier = tierValue,
                            supportedServiceTiers = previous?.supportedServiceTiers.orEmpty(),
                            canToggleFast = canToggleFast,
                            fastIssue = previous?.fastIssue,
                            contextIssue = previous?.contextIssue,
                            promptCacheHitPercent = computePromptCacheHitPercent(contextSummary),
                            promptCacheWarmUntilEpochSec = contextSummary?.promptCacheWarmUntilEpochSec,
                            applying = false,
                        ).forCatalog(catalog)
                    sessionParameters[sessionKey] = updated
                    if (updated.model.isNotBlank()) {
                        saveLastKnownModel(
                            profile = profile,
                            provider = updated.provider,
                            model = updated.model,
                            reasoningEffort = updated.reasoningEffort,
                            supportedEfforts = updated.supportedReasoningEfforts,
                        )
                    }
                    // Only a fresh session.info receipt may confirm or clear a deferred selection.
                    if (pending != null && freshInfoSnapshot != null) {
                        val (actualProvider, actualModel) = extractSessionModelAndProvider(freshInfoSnapshot)
                        val freshEffort = resolveSeededReasoningEffort(freshInfoSnapshot, null)
                        val readback =
                            updated.copy(
                                provider = actualProvider,
                                model = actualModel,
                                reasoningEffort = freshEffort,
                            )
                        val remaining =
                            choiceReviews.compare(
                                profile,
                                resolvedSid,
                                pending,
                                readback,
                                running = session.live?.finished == false || freshInfoSnapshot.opt("running") == true,
                            )
                        if (remaining == null) {
                            modelSettings(session, profile).selected(actualProvider, actualModel, pending.effort)
                            deferredHints.remove(sessionKey)
                        } else {
                            deferredHints[sessionKey] = remaining
                        }
                    }
                } finally {
                    connection?.close()
                }
            }

            suspend fun readAttached() {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = false,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    aliases = aliases,
                    beforeAttach = {
                        val allowed =
                            attachConsumed.compareAndSet(false, true) &&
                                stillVisible() &&
                                controlReads.currentControls(sessionKey, readToken) &&
                                session.sessionId == requestedSid &&
                                !session.directoryViewOnly &&
                                !session.previewUnavailable &&
                                session.queue.entries.isEmpty() &&
                                serverQueueHeld[sessionKey] != true &&
                                serverQueueUnconfirmed[sessionKey] != true &&
                                isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)
                        if (!allowed) throw ControlAttachSkipped()
                    },
                    onPlainDesktop = {
                        if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) &&
                            controlReads.currentControls(sessionKey, readToken)
                        ) {
                            sessionParameters[sessionKey] = SessionParameterState().withRestrictions(ControlIssue.Unsupported, null)
                            contextSummaries.remove(sessionKey)
                        }
                    },
                ) { handle ->
                    isAuthority = true
                    val attached = handle.attached
                    val connGen = handle.connectionGeneration
                    if (!controlReads.currentControls(sessionKey, readToken)) return@withAttachedAuthoritySession
                    val pending = restoreChoice(sessionKey, profile, attached.sessionId)
                    loadModelCatalog(profile, authGen, onUnauthorized = onUnauthorized)
                    val (provider, model) =
                        if (pending != null) {
                            extractSessionModelAndProvider(attached.snapshot)
                        } else {
                            extractSessionModelAndProvider(
                                attached.snapshot,
                                sessionParameters[sessionKey]?.provider?.ifBlank { fallbackProvider } ?: fallbackProvider,
                                sessionParameters[sessionKey]?.model?.ifBlank { fallbackModel } ?: fallbackModel,
                            )
                        }

                    val reasoningRes =
                        sessionControl.readReasoningEffort(handle.connection, profile, attached.sessionId, connGen)
                    val tierRes =
                        sessionControl.readServiceTier(handle.connection, profile, attached.sessionId, model, connGen)
                    val contextRes =
                        sessionControl.readContextSummary(handle.connection, profile, attached.sessionId, connGen)

                    if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                        !controlReads.currentControls(sessionKey, readToken)
                    ) {
                        return@withAttachedAuthoritySession
                    }

                    if (pending != choiceReviews.current(profile, attached.sessionId)) return@withAttachedAuthoritySession
                    val ownsContext = controlReads.currentContext(sessionKey, readToken)
                    val measured = (contextRes as? CachedProbeResult.Available)?.value?.takeIf { ownsContext }
                    val previous = sessionParameters[sessionKey]
                    val cachedModel =
                        contextSummaries[sessionKey]?.model?.takeIf {
                            previous == null || previous.provider.equals(provider, ignoreCase = true)
                        }
                    val modelHint = if (ownsContext) measured?.model else cachedModel
                    val resolvedModel = if (pending == null) model.ifBlank { modelHint.orEmpty() } else model
                    if (contextSummaries[sessionKey]?.matchesControlRoute(previous, provider, resolvedModel) == false) {
                        contextSummaries.remove(sessionKey)
                    }
                    if (ownsContext) {
                        if (measured != null && measured.belongsToModel(resolvedModel)) {
                            contextSummaries[sessionKey] = measured
                        } else if (contextRes is CachedProbeResult.Denied || contextRes == CachedProbeResult.Unsupported) {
                            contextSummaries.remove(sessionKey)
                        }
                    }
                    val contextSummary = contextSummaries[sessionKey]

                    val canSwitchReasoning = reasoningRes is CachedProbeResult.Available
                    val reasoningValue = resolveAttachedReasoningEffort(reasoningRes)
                    val tierState = (tierRes as? CachedProbeResult.Available)?.value

                    sessionParameters[sessionKey] =
                        SessionParameterState(
                            visible = true,
                            provider = provider,
                            model = resolvedModel,
                            canSwitchModel = true,
                            reasoningEffort = reasoningValue,
                            canSwitchReasoning = canSwitchReasoning,
                            reasoningIssue = reasoningRes.controlIssue(),
                            serviceTier = normalizeServiceTierForUi(tierState?.value),
                            supportedServiceTiers = tierState?.options.orEmpty(),
                            canToggleFast = tierState?.canToggleFast == true,
                            fastIssue = tierRes.controlIssue(),
                            contextIssue = if (ownsContext) contextRes.controlIssue() else previous?.contextIssue,
                            promptCacheHitPercent = computePromptCacheHitPercent(contextSummary),
                            promptCacheWarmUntilEpochSec = contextSummary?.promptCacheWarmUntilEpochSec,
                            applying = false,
                        ).forCatalog(modelCatalogFor(profile, authGen))
                    sessionParameters[sessionKey]?.let { updated ->
                        if (updated.model.isNotBlank()) {
                            saveLastKnownModel(
                                profile = profile,
                                provider = updated.provider,
                                model = updated.model,
                                reasoningEffort = updated.reasoningEffort,
                                supportedEfforts = updated.supportedReasoningEfforts,
                            )
                        }
                    }
                    if (pending != null) {
                        // Never treat the Bot default or a cached route as a successful switch.
                        val (actualProvider, actualModel) = extractSessionModelAndProvider(attached.snapshot)
                        val readback = sessionParameters.getValue(sessionKey).copy(provider = actualProvider, model = actualModel)
                        val remaining =
                            choiceReviews.compare(
                                profile,
                                attached.sessionId,
                                pending,
                                readback,
                                running = session.live?.finished == false || attached.snapshot.opt("running") == true,
                            )
                        if (remaining == null) {
                            modelSettings(session, profile).selected(actualProvider, actualModel, pending.effort)
                            deferredHints.remove(sessionKey)
                        } else {
                            deferredHints[sessionKey] = remaining
                        }
                    }
                    controlReads.finishContext(sessionKey, readToken)
                    val worktreesRes =
                        sessionControl.readWorktrees(handle.connection, profile, attached.sessionId, connGen)
                    if (worktreesRes is CachedProbeResult.Available &&
                        isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) &&
                        controlReads.currentControls(sessionKey, readToken)
                    ) {
                        worktrees[sessionKey] = worktreesRes.value
                    }
                }
            }

            fun canOpen() =
                !isAuthority &&
                    stillVisible() &&
                    session.sessionId == requestedSid &&
                    !session.directoryViewOnly &&
                    !session.previewUnavailable &&
                    isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)
            try {
                controlReads.loadControls(sessionKey, readToken, ::canOpen) {
                    if (shouldAttach && !attachConsumed.get()) readAttached() else readPassive()
                }
            } catch (_: ControlAttachSkipped) {
                return@launch
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!controlReads.currentControls(sessionKey, readToken) ||
                    !isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                    session.sessionId != requestedSid
                ) {
                    return@launch
                }
                if (error is ApiException && error.httpCode == 401) {
                    onUnauthorized(authGen)
                    return@launch
                }
                val issue = if (error is ApiException && error.httpCode == 404) ControlIssue.Missing else error.controlIssue()
                val passive = sessionParameters[sessionKey]?.takeIf { issue.canCheck } ?: SessionParameterState()
                sessionParameters[sessionKey] = passive.withRestrictions(issue, null)
                if (!issue.canCheck) contextSummaries.remove(sessionKey)
            } finally {
                controlReads.finishContext(sessionKey, readToken)
            }

            if (!isAuthority || !isAllowedFor(authGen, profile, epoch)) return@launch
            try {
                when (val rosterRes = sessionControl.readSubagentRoster(profile, visibleSessionIds.ifEmpty { null })) {
                    is CachedProbeResult.Available -> {
                        if (isAllowedFor(authGen, profile, epoch)) {
                            subagentRosters[profile] =
                                rosterRes.value.filterNot { item ->
                                    isPhysicalSessionDenied(profile, item.sessionId)
                                }
                        }
                    }
                    else -> Unit
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized(authGen)
            } catch (_: Exception) {
                // Optional v1.0.0 subagent roster read failure is non-fatal.
            }

            if (!isAllowedFor(authGen, profile, epoch)) return@launch
            try {
                when (val deliveryRes = sessionControl.readTeammateDeliveries(profile, authorizedProfiles)) {
                    is CachedProbeResult.Available -> {
                        if (isAllowedFor(authGen, profile, epoch)) teammateWaits[profile] = deliveryRes.value
                    }
                    else -> Unit
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized(authGen)
            } catch (_: Exception) {
                // Optional v1.0.0 teammate delivery read failure is non-fatal.
            }
        }
    }

    fun contextLoading(sessionKey: String): Boolean = controlReads.contextLoading(sessionKey)

    fun refreshContextSummary(
        session: SessionState,
        profile: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ) {
        if (session.sessionId.isNullOrBlank() ||
            session.previewUnavailable ||
            isPhysicalSessionDenied(profile, session.sessionId) ||
            isPhysicalSessionDenied(profile, session.storedSessionId)
        ) {
            return
        }
        val sessionKey = session.key
        val epoch = captureProfileEpoch(profile)
        if (sessionParameters[sessionKey]?.applying == true) return
        val readToken = controlReads.startContext(sessionKey)
        val sessionEpoch = captureSessionEpoch(sessionKey)
        scope.launch {
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = false,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                ) { handle ->
                    val result =
                        sessionControl.readContextSummary(
                            handle.connection,
                            profile,
                            handle.attached.sessionId,
                            handle.connectionGeneration,
                        )
                    if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                        !controlReads.currentContext(sessionKey, readToken)
                    ) {
                        return@withAttachedAuthoritySession
                    }
                    val previous = sessionParameters[sessionKey]
                    when {
                        result is CachedProbeResult.Denied || result == CachedProbeResult.Unsupported -> {
                            contextSummaries.remove(sessionKey)
                            if (contextSessionKey == sessionKey) contextSessionKey = null
                        }
                        result is CachedProbeResult.Available && result.value.belongsToModel(previous?.model.orEmpty()) ->
                            contextSummaries[sessionKey] = result.value
                        else -> return@withAttachedAuthoritySession
                    }
                    if (previous != null) {
                        val summary = contextSummaries[sessionKey]
                        sessionParameters[sessionKey] =
                            previous.copy(
                                contextIssue = result.controlIssue(),
                                promptCacheHitPercent = computePromptCacheHitPercent(summary),
                                promptCacheWarmUntilEpochSec = summary?.promptCacheWarmUntilEpochSec,
                            )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized(authGen)
            } catch (_: Exception) {
                // Optional context summary read failure is non-fatal.
            } finally {
                controlReads.finishContext(sessionKey, readToken)
            }
        }
    }

    /** A roster or a server URL cannot identify an account by itself. Never reuse a
     * model response after a new login, even if both accounts use the same Bot name. */
    private fun modelOwner(
        profile: String,
        auth: Int,
        catalog: Boolean = false,
    ): () -> Boolean {
        val epoch = captureProfileEpoch(profile)
        val services = api.services
        val gateway = api.nativeGateway
        val generation = gateway.authenticationGeneration
        val grant = modelProfiles?.avatarGrant(profile)
        val target = services.rest("/api/model/options", profile = profile)
        return {
            (!catalog || modelProfiles == null || (grant != null && modelProfiles.avatarGrant(profile) == grant)) &&
                modelOwnsStorage &&
                api.identity == modelAccount &&
                services === api.services &&
                gateway.authenticationGeneration == generation &&
                services.isCurrent(target) &&
                isAllowedFor(auth, profile, epoch)
        }
    }

    fun modelCatalogFor(
        profile: String?,
        auth: Int = currentAuthGeneration(),
    ): ModelCatalogSnapshot? {
        if (profile == null || !isCurrentAuth(auth)) return null
        return modelCatalogs[profile]?.visible(modelCatalogIssues[profile])
    }

    /** A previously admitted catalog is useful for search, never an authorization
     * to mutate a session. Guard delayed clicks and the actual write separately. */
    fun canChangeModel(
        profile: String,
        auth: Int,
    ): Boolean =
        (modelProfiles == null || modelProfiles.canStartChat(profile)) &&
            (api.services.instancePath == ServicePath.LOOPBACK || !api.services.network.disconnected) &&
            modelCatalogIssues[profile] == null &&
            modelCatalogFor(profile, auth) != null

    private fun checkModelChange(
        profile: String,
        auth: Int,
    ) {
        if (!canChangeModel(profile, auth)) throw ApiException("暂时无法切换。请核对当前模型。", 409)
    }

    fun modelAccess(
        profile: String,
        auth: Int,
        profiles: BotProfileStore,
        grant: Long?,
        onUnauthorized: (Int) -> Unit,
    ): ModelWorkspaceAccess {
        val current = modelOwner(profile, auth)
        return ModelWorkspaceAccess(
            api.services,
            profile,
            if (api.phone != null) "本机 Hermes" else api.origin.host,
            current = { (modelProfiles == null || modelProfiles === profiles) && current() },
            onUnauthorized = { onUnauthorized(auth) },
            profiles = profiles,
            grant = grant,
            catalogAdmitted = { modelCatalogFor(profile, auth) != null },
            catalogDenied = { modelCatalogIssues[profile] == ControlIssue.Denied },
        )
    }

    fun modelDefaults(profile: String): ModelPreferencesStore =
        modelDefaults.getOrPut(profile) { ModelPreferencesStore(modelPreferenceContext, accountKey, profile) }

    fun lastKnownModel(profile: String): LastKnownModelSnapshot? =
        lastKnownModels
            .getOrPut(profile) {
                LastKnownModelSnapshotStore(modelPreferenceContext, accountKey, profile)
            }.get()

    private fun saveLastKnownModel(
        profile: String,
        provider: String,
        model: String,
        reasoningEffort: String? = null,
        supportedEfforts: Collection<String> = emptyList(),
    ) {
        lastKnownModels
            .getOrPut(profile) {
                LastKnownModelSnapshotStore(modelPreferenceContext, accountKey, profile)
            }.save(
                provider = provider,
                model = model,
                reasoningEffort = reasoningEffort,
                supportedEfforts = supportedEfforts,
            )
    }

    fun modelSettings(
        session: SessionState,
        profile: String,
    ): SessionModelPreferences {
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(session.key)
        val current = modelSettings[session]
        if (current != null &&
            current.profile == profile &&
            current.sid == session.sessionId &&
            current.slot == session.composerSlot &&
            current.epoch == epoch &&
            current.sessionEpoch == sessionEpoch
        ) {
            return current
        }
        return SessionModelPreferences(
            modelDefaults(profile),
            profile,
            session.sessionId,
            session.composerSlot,
            epoch,
            sessionEpoch,
        ).also { modelSettings[session] = it }
    }

    fun modelLibrary(
        profile: String,
        authGen: Int,
    ): ModelLibrary? {
        val preferences = modelProfilePreferences ?: return null
        if (!isAllowedFor(authGen, profile) || !nativeProfileName.matches(profile)) return null
        modelLibraries[profile]?.takeIf { it.current() }?.let { return it }
        val ownsModels = modelOwner(profile, authGen, catalog = true)

        fun permitted() =
            ownsModels() &&
                modelCatalogIssues[profile] != ControlIssue.Denied &&
                (modelProfiles?.directoryVerified != false || modelCatalogFor(profile, authGen) != null)
        if (!permitted()) return null
        return ModelLibrary(preferences, profile, ::permitted).also { modelLibraries[profile] = it }
    }

    fun modelCatalogWatch(
        profile: String,
        authGen: Int,
        features: HermesFeatures,
        onUnauthorized: (Int) -> Unit,
    ): ModelCatalogWatch? {
        if (!isAllowedFor(authGen, profile) || !nativeProfileName.matches(profile)) return null
        val ownsModels = modelOwner(profile, authGen, catalog = true)

        fun permitted() =
            ownsModels() &&
                modelProfiles?.directoryVerified != false &&
                modelCatalogIssues[profile] != ControlIssue.Denied
        if (!permitted()) return null
        val route = api.nativeGateway.withProfile(profile)
        val epoch = captureProfileEpoch(profile)
        return ModelCatalogWatch(
            changes = route.modelCatalogChanges,
            auth = authGen,
            loading = { modelCatalogLoading[profile] == true },
            quota =
                if (features.providerUsage) {
                    PickerQuotaSource(
                        api.nativeGateway,
                        profile,
                        epoch,
                        services = api.services,
                        permitted = ::permitted,
                        onUnauthorized = { onUnauthorized(authGen) },
                        resources = { appContext.currentHermesResources() },
                    )
                } else {
                    null
                },
            quotaUnavailable = features.unavailable.takeUnless { features.providerUsage },
            library = modelLibrary(profile, authGen),
            signals = api.phone?.relay?.let { RelaySignals(it, profile, api.services, route.phoneProfileAccess(profile)) },
            isCurrent = { generation ->
                permitted() && generation == route.currentConnectionGeneration
            },
        )
    }

    /** A reconnected server can offer different models, even at the same address. */
    fun invalidateModelSource(profile: String) {
        catalogRequests.remove(profile)
        modelCatalogLoading.remove(profile)
        modelCatalogErrors.remove(profile)
        if (modelCatalogIssues[profile] != ControlIssue.Denied) modelCatalogIssues[profile] = ControlIssue.Checking
        if (pendingModelConfirmScope?.profile == profile) clearPendingModelConfirm()
    }

    fun loadModelCatalog(
        profile: String,
        authGen: Int,
        force: Boolean = false,
        readFirstTurnDefault: Boolean = false,
        onUnauthorized: (Int) -> Unit,
    ) {
        // Bypass only the in-memory snapshot. Normal opens keep the server's provider cache.
        if (modelProfiles != null && !modelProfiles.directoryVerified) return
        val ownsModels = modelOwner(profile, authGen, catalog = true)
        if (!ownsModels()) return
        if (!force && modelCatalogFor(profile, authGen) != null && modelCatalogIssues[profile] == null) return
        if (modelCatalogLoading[profile] == true) return
        val token = Any()
        catalogRequests[profile] = token

        fun current() = catalogRequests[profile] === token && ownsModels()
        if (modelCatalogIssues[profile] != ControlIssue.Denied &&
            (modelCatalogFor(profile, authGen) == null || modelCatalogIssues[profile] != null)
        ) {
            modelCatalogIssues[profile] = ControlIssue.Checking
        }
        modelCatalogLoading[profile] = true
        modelCatalogErrors.remove(profile)
        scope.launch {
            try {
                val publishModels: ((ModelCatalogSnapshot) -> Unit)? =
                    if (readFirstTurnDefault) {
                        { fresh ->
                            if (!current()) throw CancellationException()
                            val previous = modelCatalogFor(profile, authGen)
                            val cached =
                                previous
                                    ?.takeIf {
                                        it.currentProvider.equals(fresh.currentProvider, true) && it.currentModel == fresh.currentModel
                                    }?.defaultReasoningEffort
                            modelCatalogs[profile] = AdmittedModelCatalog(fresh.copy(defaultReasoningEffort = cached), ownsModels)
                            modelCatalogIssues.remove(profile)
                        }
                    } else {
                        null
                    }
                val snapshot =
                    sessionControl.fetchModelCatalog(
                        profile,
                        services = api.services,
                        current = ::current,
                        onFirstTurnModels = publishModels,
                    )
                if (!current()) return@launch
                modelCatalogs[profile] = AdmittedModelCatalog(snapshot, ownsModels)
                modelCatalogErrors.remove(profile)
                modelCatalogIssues.remove(profile)
                if (snapshot.currentModel.isNotBlank()) {
                    saveLastKnownModel(
                        profile = profile,
                        provider = snapshot.currentProvider,
                        model = snapshot.currentModel,
                        reasoningEffort = snapshot.defaultReasoningEffort,
                        supportedEfforts =
                            snapshot.effortsFor(
                                snapshot.currentProvider,
                                snapshot.currentModel,
                                defaultWhenSilent = true,
                            ),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!current()) return@launch
                val deferred = error as? ServiceReadDeferred
                val issue =
                    when (deferred?.issue) {
                        ServiceIssue.APP_RESTRICTED -> ControlIssue.Restricted
                        ServiceIssue.PERMISSION, ServiceIssue.AUTHENTICATION -> ControlIssue.Denied
                        ServiceIssue.OFFLINE -> ControlIssue.Offline
                        else -> error.controlIssue()
                    }
                // A timeout while checking a previously denied catalog is not a new grant.
                if (modelCatalogIssues[profile] != ControlIssue.Denied) modelCatalogIssues[profile] = issue
                if (error is ApiException && error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (issue == ControlIssue.Denied) {
                    modelLibraries.remove(profile)
                    modelCatalogs.remove(profile)
                    modelCatalogErrors[profile] = "当前账号无权读取该 Bot 的模型目录"
                } else {
                    modelCatalogErrors[profile] =
                        deferred?.message ?: issue.reason(appContext.currentHermesResources())
                }
            } finally {
                if (catalogRequests[profile] === token) {
                    catalogRequests.remove(profile)
                    modelCatalogLoading[profile] = false
                }
            }
        }
    }

    fun selectSessionModel(
        session: SessionState,
        profile: String,
        providerSlug: String,
        model: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ) {
        if (session.sessionId.isNullOrBlank() ||
            session.previewUnavailable ||
            isPhysicalSessionDenied(profile, session.sessionId) ||
            isPhysicalSessionDenied(profile, session.storedSessionId)
        ) {
            return
        }
        if (!canChangeModel(profile, authGen)) return
        val catalog = modelCatalogFor(profile, authGen) ?: return
        val sessionKey = session.key
        val current = sessionParameters[sessionKey] ?: return
        if (!current.canSwitchModel ||
            modelCatalogIssues[profile] != null ||
            current.applying ||
            !session.choiceAvailable(profile) ||
            deferredHints[sessionKey]?.let { it.review == ChoiceReview.Waiting && it.effort != null } == true ||
            compactingSessionKey == sessionKey ||
            !catalog.offers(providerSlug, model)
        ) {
            return
        }
        val requested =
            modelSettings(session, profile).restore(
                providerSlug,
                model,
                catalog.effortsFor(providerSlug, model, defaultWhenSilent = true),
                allowedServiceTiers,
            )
        val network = api.services.epochFor(api.services.socket(profile))
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(sessionKey)
        controlReads.invalidate(sessionKey)
        sessionParameters[sessionKey] = current.copy(applying = true)
        parameterErrors.remove(sessionKey)
        scope.launch {
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = true,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    onPlainDesktop = { parameterErrors[sessionKey] = "当前会话暂不支持切换模型" },
                ) { handle ->
                    val canonicalSid = handle.attached.sessionId
                    val writeKey = SessionWriteKey(accountKey, profile, canonicalSid)
                    val attempt = choiceReviews.start(profile, canonicalSid, DeferredChoice(providerSlug, model))
                    var usedRevision = 0L
                    var usedGeneration = 0L
                    val outcome =
                        writeCoordinator.mutateSessionModel(
                            key = writeKey,
                            authGeneration = api.nativeGateway.authenticationGeneration,
                            model = model,
                            provider = providerSlug,
                            allowedCatalog = catalog,
                            fetchSnapshot = {
                                val snap = sessionControl.fetchMutationSnapshot(profile, canonicalSid)
                                if (!snap.exists) {
                                    null
                                } else {
                                    usedRevision = snap.runtimeRevision
                                    usedGeneration = snap.runtimeGeneration
                                    snap.runtimeRevision to snap.runtimeGeneration
                                }
                            },
                            sendMutateWithVersion = { reqId, rev, gen, payload ->
                                recordSelection(sessionKey, attempt) {
                                    isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) &&
                                        !isPhysicalSessionDenied(profile, canonicalSid)
                                }
                                handle.connection.call(
                                    "session.mutate",
                                    JSONObject()
                                        .put("session_id", canonicalSid)
                                        .put("request_id", reqId)
                                        .put("expected_revision", rev)
                                        .put("expected_generation", gen)
                                        .put("operation", "model")
                                        .put("payload", payload),
                                    beforeSend = {
                                        checkModelChange(profile, authGen)
                                        if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                                            !session.choiceAvailable(profile) ||
                                            modelCatalogIssues[profile] != null ||
                                            modelCatalogFor(profile, authGen)?.offers(providerSlug, model) != true ||
                                            isPhysicalSessionDenied(profile, canonicalSid)
                                        ) {
                                            throw ApiException("当前会话已不可访问", 403)
                                        }
                                    },
                                )
                            },
                        )
                    if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                        return@withAttachedAuthoritySession
                    }
                    applyModelMutationOutcome(
                        session = session,
                        handle = handle,
                        network = network,
                        requested = requested,
                        outcome = outcome,
                        attempt = attempt,
                        sessionKey = sessionKey,
                        profile = profile,
                        sid = canonicalSid,
                        revision = usedRevision,
                        generation = usedGeneration,
                        authGen = authGen,
                        epoch = epoch,
                        sessionEpoch = sessionEpoch,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    parameterErrors[sessionKey] = "切换模型失败"
                }
            } catch (error: Exception) {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    parameterErrors[sessionKey] = "切换模型失败"
                }
            } finally {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    sessionParameters[sessionKey]?.let { sessionParameters[sessionKey] = it.copy(applying = false) }
                }
            }
        }
    }

    fun confirmSessionModel(
        session: SessionState,
        profile: String,
        confirmation: SessionMutationOutcome.ConfirmationRequired,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ) {
        val sid = session.sessionId?.takeIf { it.isNotBlank() } ?: return
        val activeConfirm = pendingModelConfirmFor(session)
        val confirmScope = pendingModelConfirmScope
        val sessionKey = session.key
        val validMetaTarget =
            canChangeModel(profile, authGen) &&
                activeConfirm === confirmation &&
                confirmScope != null &&
                confirmScope.profile == profile &&
                confirmScope.sessionKey == session.key &&
                modelCatalogIssues[profile] == null &&
                sessionParameters[sessionKey]?.canSwitchModel == true &&
                modelCatalogFor(profile, authGen)?.offers(confirmation.targetProvider, confirmation.targetModel) == true &&
                (
                    confirmScope.physicalSessionId == sid ||
                        confirmScope.physicalSessionId == session.storedSessionId ||
                        confirmScope.physicalSessionId in sessionAliases(profile, sid)
                )
        if (confirmScope == null || !validMetaTarget) {
            clearPendingModelConfirm()
            parameterErrors[sessionKey] = "确认信息已过期，请重新选择模型"
            return
        }
        val expectedSid = confirmScope.physicalSessionId
        val requested =
            modelSettings(session, profile).restore(
                confirmation.targetProvider,
                confirmation.targetModel,
                modelCatalogFor(profile, authGen)
                    ?.effortsFor(
                        confirmation.targetProvider,
                        confirmation.targetModel,
                        defaultWhenSilent = true,
                    ).orEmpty(),
                allowedServiceTiers,
            )
        val network = api.services.epochFor(api.services.socket(profile))
        val rev = confirmScope.revision
        val gen = confirmScope.generation
        val current = sessionParameters[sessionKey] ?: return
        if (current.applying || !session.choiceAvailable(profile) || compactingSessionKey == sessionKey) return
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = confirmScope.sessionEpoch
        controlReads.invalidate(sessionKey)
        sessionParameters[sessionKey] = current.copy(applying = true)
        clearPendingModelConfirm()
        parameterErrors.remove(sessionKey)
        scope.launch {
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = true,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    onPlainDesktop = { parameterErrors[sessionKey] = "当前会话暂不支持切换模型" },
                ) { handle ->
                    val canonicalSid = handle.attached.sessionId
                    if (expectedSid != canonicalSid) {
                        parameterErrors[sessionKey] = "确认信息已过期，请重新选择模型"
                        return@withAttachedAuthoritySession
                    }
                    val attempt =
                        choiceReviews.start(
                            profile,
                            canonicalSid,
                            DeferredChoice(confirmation.targetProvider, confirmation.targetModel),
                        )
                    val outcome =
                        writeCoordinator.confirmModelMutation(
                            confirmationHandle = confirmation.confirmationHandle,
                            key = SessionWriteKey(accountKey, profile, canonicalSid),
                            authGeneration = api.nativeGateway.authenticationGeneration,
                            currentRevision = rev,
                            currentGeneration = gen,
                            sendMutate = { reqId, payload ->
                                recordSelection(sessionKey, attempt) {
                                    isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) &&
                                        !isPhysicalSessionDenied(profile, canonicalSid)
                                }
                                handle.connection.call(
                                    "session.mutate",
                                    JSONObject()
                                        .put("session_id", canonicalSid)
                                        .put("request_id", reqId)
                                        .put("expected_revision", rev)
                                        .put("expected_generation", gen)
                                        .put("operation", "model")
                                        .put("payload", payload),
                                    beforeSend = {
                                        checkModelChange(profile, authGen)
                                        if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                                            !session.choiceAvailable(profile) ||
                                            modelCatalogIssues[profile] != null ||
                                            modelCatalogFor(
                                                profile,
                                                authGen,
                                            )?.offers(confirmation.targetProvider, confirmation.targetModel) !=
                                            true ||
                                            isPhysicalSessionDenied(profile, canonicalSid)
                                        ) {
                                            throw ApiException("当前会话已不可访问", 403)
                                        }
                                    },
                                )
                            },
                        )
                    if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                        return@withAttachedAuthoritySession
                    }
                    applyModelMutationOutcome(
                        session = session,
                        handle = handle,
                        network = network,
                        requested = requested,
                        outcome = outcome,
                        attempt = attempt,
                        sessionKey = sessionKey,
                        profile = profile,
                        sid = canonicalSid,
                        revision = rev,
                        generation = gen,
                        authGen = authGen,
                        epoch = epoch,
                        sessionEpoch = sessionEpoch,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    parameterErrors[sessionKey] = "确认切换模型失败"
                }
            } catch (error: Exception) {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    parameterErrors[sessionKey] = "确认切换模型失败"
                }
            } finally {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    sessionParameters[sessionKey]?.let { sessionParameters[sessionKey] = it.copy(applying = false) }
                }
            }
        }
    }

    private suspend fun applyModelMutationOutcome(
        session: SessionState,
        handle: AttachedSessionHandle,
        network: Long,
        requested: RestoredModelSelection,
        outcome: SessionMutationOutcome<SessionModelApplied>,
        attempt: SessionChoiceReviews.Attempt,
        sessionKey: String,
        profile: String,
        sid: String,
        revision: Long,
        generation: Long,
        authGen: Int,
        epoch: Pair<Long, Long>,
        sessionEpoch: Long,
    ) {
        if (!settleSelection(sessionKey, profile, sid, attempt, outcome)) return
        when (outcome) {
            is SessionMutationOutcome.Applied -> {
                if (outcome.deferred) {
                    parameterErrors.remove(sessionKey)
                    return
                }
                capabilityCache.invalidateSessionModel(
                    api.origin.toString(),
                    accountKey,
                    api.nativeGateway.authenticationGeneration,
                    profile,
                    sid,
                )
                val previous = sessionParameters[sessionKey] ?: return
                // Do not publish a requested model or its old effort as active. The read-only
                // pass in the current conversation will verify the authoritative pair.
                contextSummaries.remove(sessionKey)
                if (contextSessionKey == sessionKey) contextSessionKey = null
                sessionParameters[sessionKey] = previous.awaitingModelReadback()
                parameterErrors.remove(sessionKey)
                val selected = attempt.target
                val route = api.services.socket(profile)
                val attachment = handle.attached
                if (outcome.value.model != selected.model ||
                    !outcome.value.provider.equals(selected.provider, true)
                ) {
                    return
                }

                fun guard() {
                    checkModelChange(profile, authGen)
                    val catalog = modelCatalogFor(profile, authGen)
                    if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                        !session.controlsAvailable(profile) ||
                        session.key != sessionKey ||
                        session.sessionId !in setOf(sid, attachment.storedSessionId) ||
                        compactingSessionKey == sessionKey ||
                        modelCatalogIssues[profile] != null ||
                        catalog?.offers(selected.provider, selected.model) != true ||
                        requested.reasoningEffort?.let {
                            it !in
                                catalog.effortsFor(
                                    selected.provider,
                                    selected.model,
                                    defaultWhenSilent = true,
                                )
                        } == true ||
                        isAttachedSessionDenied(profile, attachment) ||
                        deferredHints[sessionKey]?.selectionId != selected.selectionId ||
                        api.services.epochFor(route) != network ||
                        !api.services.mayRead(route)
                    ) {
                        throw ApiException("操作条件已变。请核对当前模型。", 409)
                    }
                }
                val result =
                    try {
                        sessionControl.restoreSelectedModelSettings(
                            handle.connection,
                            handle.connectionGeneration,
                            profile,
                            sid,
                            outcome.value,
                            requested,
                            ::guard,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (failure is ApiException && failure.httpCode == 401) throw failure
                        ModelSettingsRestoreResult(complete = requested.fastMode == null && requested.reasoningEffort == null)
                    }
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) &&
                    !isAttachedSessionDenied(profile, attachment)
                ) {
                    val tierRes = result.tierResult
                    val reasoningRes = result.reasoningResult
                    if (tierRes != null || reasoningRes != null) {
                        sessionParameters[sessionKey]?.let { cur ->
                            var next = cur
                            if (tierRes != null) {
                                val tierState = (tierRes as? CachedProbeResult.Available)?.value
                                next =
                                    next.copy(
                                        serviceTier = normalizeServiceTierForUi(tierState?.value),
                                        supportedServiceTiers = tierState?.options.orEmpty(),
                                        canToggleFast = tierState?.canToggleFast == true,
                                        fastIssue = tierRes.controlIssue(),
                                    )
                            }
                            if (reasoningRes != null) {
                                val reasoningValue = (reasoningRes as? CachedProbeResult.Available)?.value
                                next =
                                    next.copy(
                                        reasoningEffort = reasoningValue,
                                        canSwitchReasoning = reasoningRes is CachedProbeResult.Available,
                                        reasoningIssue = reasoningRes.controlIssue(),
                                    )
                            }
                            sessionParameters[sessionKey] = next
                        }
                    }
                    if (!result.complete && (requested.fastMode != null || requested.reasoningEffort != null)) {
                        session.queueNotice = "模型切换已提交。部分偏好未确认，请核对思考和速度。"
                    }
                }
            }

            is SessionMutationOutcome.ConfirmationRequired -> {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) &&
                    !isPhysicalSessionDenied(profile, sid)
                ) {
                    pendingModelConfirm = outcome
                    pendingModelConfirmScope =
                        PendingModelConfirmScope(
                            accountKey = accountKey,
                            profile = profile,
                            sessionKey = sessionKey,
                            physicalSessionId = sid,
                            revision = revision,
                            generation = generation,
                            sessionEpoch = sessionEpoch,
                        )
                }
            }
            is SessionMutationOutcome.Conflict -> parameterErrors[sessionKey] = outcome.reason
            is SessionMutationOutcome.Rejected -> parameterErrors[sessionKey] = outcome.reason
            is SessionMutationOutcome.UnknownOutcome -> parameterErrors[sessionKey] = outcome.reason
            SessionMutationOutcome.Unavailable -> parameterErrors[sessionKey] = "当前会话暂不支持切换模型"
        }
    }

    fun selectSessionReasoning(
        session: SessionState,
        profile: String,
        effort: String?,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ) {
        if (session.sessionId.isNullOrBlank() ||
            session.previewUnavailable ||
            isPhysicalSessionDenied(profile, session.sessionId) ||
            isPhysicalSessionDenied(profile, session.storedSessionId)
        ) {
            return
        }
        val sessionKey = session.key
        val current = sessionParameters[sessionKey] ?: return
        if (!canChangeModel(profile, authGen) ||
            current.applying ||
            !session.choiceAvailable(profile) ||
            modelCatalogIssues[profile] != null ||
            deferredHints[sessionKey]?.let { it.review == ChoiceReview.Waiting && it.effort == null } == true ||
            compactingSessionKey == sessionKey ||
            !current.forCatalog(modelCatalogFor(profile, authGen)).allowsEffort(effort)
        ) {
            return
        }
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(sessionKey)
        controlReads.invalidate(sessionKey)
        sessionParameters[sessionKey] = current.copy(applying = true)
        parameterErrors.remove(sessionKey)
        scope.launch {
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = true,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    onPlainDesktop = { parameterErrors[sessionKey] = "当前会话暂不支持切换推理档位" },
                ) { handle ->
                    val canonicalSid = handle.attached.sessionId
                    val (actualProvider, actualModel) = extractSessionModelAndProvider(handle.attached.snapshot)
                    if (!actualProvider.equals(current.provider, true) || actualModel != current.model) {
                        parameterErrors[sessionKey] = "当前模型已变化。请核对后再选思考等级。"
                        return@withAttachedAuthoritySession
                    }
                    val attempt = choiceReviews.start(profile, canonicalSid, DeferredChoice(current.provider, current.model, effort))
                    val outcome =
                        sessionControl.mutateReasoningEffort(
                            connection = handle.connection,
                            profile = profile,
                            sessionId = canonicalSid,
                            effort = effort,
                            beforeMutation = {
                                recordSelection(sessionKey, attempt) {
                                    isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) &&
                                        !isPhysicalSessionDenied(profile, canonicalSid)
                                }
                            },
                            beforeSend = {
                                checkModelChange(profile, authGen)
                                if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                                    !session.choiceAvailable(profile) ||
                                    modelCatalogIssues[profile] != null ||
                                    !current.forCatalog(modelCatalogFor(profile, authGen)).allowsEffort(effort) ||
                                    isPhysicalSessionDenied(profile, canonicalSid)
                                ) {
                                    throw ApiException("当前会话已不可访问", 403)
                                }
                            },
                        )
                    if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                        session.previewUnavailable ||
                        isPhysicalSessionDenied(profile, canonicalSid)
                    ) {
                        return@withAttachedAuthoritySession
                    }
                    if (!settleSelection(sessionKey, profile, canonicalSid, attempt, outcome)) return@withAttachedAuthoritySession
                    when (outcome) {
                        is SessionMutationOutcome.Applied -> parameterErrors.remove(sessionKey)
                        is SessionMutationOutcome.Conflict -> parameterErrors[sessionKey] = outcome.reason
                        is SessionMutationOutcome.Rejected -> parameterErrors[sessionKey] = outcome.reason
                        is SessionMutationOutcome.UnknownOutcome -> parameterErrors[sessionKey] = outcome.reason
                        is SessionMutationOutcome.ConfirmationRequired -> parameterErrors[sessionKey] = outcome.summary
                        SessionMutationOutcome.Unavailable -> parameterErrors[sessionKey] = "当前会话暂不支持切换推理档位"
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    parameterErrors[sessionKey] = "未能更改思考等级"
                }
            } catch (error: Exception) {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    parameterErrors[sessionKey] = "未能更改思考等级"
                }
            } finally {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    sessionParameters[sessionKey]?.let { sessionParameters[sessionKey] = it.copy(applying = false) }
                }
            }
        }
    }

    fun toggleFastMode(
        session: SessionState,
        profile: String,
        enable: Boolean,
        authGen: Int,
        onHint: (String) -> Unit,
        onUnauthorized: (Int) -> Unit,
    ) {
        if (session.sessionId.isNullOrBlank() ||
            session.previewUnavailable ||
            isPhysicalSessionDenied(profile, session.sessionId) ||
            isPhysicalSessionDenied(profile, session.storedSessionId)
        ) {
            return
        }
        val sessionKey = session.key
        val current = sessionParameters[sessionKey] ?: return
        if (current.applying ||
            !current.canToggleFast ||
            !session.controlsAvailable(profile) ||
            compactingSessionKey == sessionKey
        ) {
            return
        }
        val targetTier = if (enable) "fast" else "normal"
        if (targetTier !in current.supportedServiceTiers) return
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(sessionKey)
        controlReads.invalidate(sessionKey)
        sessionParameters[sessionKey] = current.copy(applying = true)
        parameterErrors.remove(sessionKey)
        scope.launch {
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = true,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    onPlainDesktop = { parameterErrors[sessionKey] = "当前模型不支持极速模式" },
                ) { handle ->
                    val canonicalSid = handle.attached.sessionId
                    val (actualProvider, actualModel) = extractSessionModelAndProvider(handle.attached.snapshot)
                    if (!actualProvider.equals(current.provider, true) || actualModel != current.model) {
                        parameterErrors[sessionKey] = "当前模型已变化。请核对后再选速度。"
                        return@withAttachedAuthoritySession
                    }
                    val outcome =
                        sessionControl.setServiceTier(
                            connection = handle.connection,
                            profile = profile,
                            sessionId = canonicalSid,
                            currentModel = current.model,
                            targetTier = targetTier,
                            verifiedOptions = current.supportedServiceTiers,
                            connectionGeneration = handle.connectionGeneration,
                            beforeSend = {
                                if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                                    !session.controlsAvailable(profile) ||
                                    isPhysicalSessionDenied(profile, canonicalSid)
                                ) {
                                    throw ApiException("当前会话已不可访问", 403)
                                }
                            },
                        )
                    if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                        session.previewUnavailable ||
                        isPhysicalSessionDenied(profile, canonicalSid)
                    ) {
                        return@withAttachedAuthoritySession
                    }
                    when (outcome) {
                        is SessionMutationOutcome.Applied -> {
                            val normalized = normalizeServiceTierForUi(outcome.value.value)
                            if (normalized == targetTier) {
                                modelSettings(session, profile).selected(current.provider, current.model, tier = normalized)
                            } else {
                                parameterErrors[sessionKey] = "未能确认速度档位。请核对本次设置。"
                            }
                            sessionParameters[sessionKey]?.let { prev ->
                                sessionParameters[sessionKey] =
                                    prev.copy(
                                        serviceTier = normalized,
                                        supportedServiceTiers = outcome.value.options,
                                        canToggleFast = outcome.value.canToggleFast,
                                        applying = false,
                                    )
                            }
                        }
                        is SessionMutationOutcome.Conflict -> parameterErrors[sessionKey] = outcome.reason
                        is SessionMutationOutcome.Rejected -> parameterErrors[sessionKey] = outcome.reason
                        is SessionMutationOutcome.UnknownOutcome -> parameterErrors[sessionKey] = outcome.reason
                        is SessionMutationOutcome.ConfirmationRequired -> parameterErrors[sessionKey] = outcome.summary
                        SessionMutationOutcome.Unavailable -> parameterErrors[sessionKey] = "当前模型不支持极速模式"
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    parameterErrors[sessionKey] = "未能切换极速模式"
                }
            } catch (error: Exception) {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    parameterErrors[sessionKey] = "未能切换极速模式"
                }
            } finally {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    sessionParameters[sessionKey]?.let { sessionParameters[sessionKey] = it.copy(applying = false) }
                }
            }
        }
    }

    fun compactSession(
        session: SessionState,
        profile: String,
        authGen: Int,
        onSuccess: () -> Unit,
        onHint: (String) -> Unit,
        onUnauthorized: (Int) -> Unit,
    ) {
        if (session.sessionId.isNullOrBlank() ||
            session.previewUnavailable ||
            isPhysicalSessionDenied(profile, session.sessionId) ||
            isPhysicalSessionDenied(profile, session.storedSessionId)
        ) {
            return
        }
        if (compactingSessionKey != null ||
            !session.controlsAvailable(profile) ||
            sessionParameters[session.key]?.let { it.visible && !it.applying } != true ||
            session.key !in contextSummaries
        ) {
            return
        }
        controlReads.invalidate(session.key)
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(session.key)
        compactingSessionKey = session.key
        scope.launch {
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = true,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    onPlainDesktop = { onHint("当前会话暂不支持压缩上下文") },
                ) { handle ->
                    val canonicalSid = handle.attached.sessionId
                    val outcome =
                        sessionControl.mutateCompress(
                            connection = handle.connection,
                            profile = profile,
                            sessionId = canonicalSid,
                            beforeSend = {
                                if (!isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) ||
                                    !session.controlsAvailable(profile) ||
                                    isPhysicalSessionDenied(profile, canonicalSid)
                                ) {
                                    throw ApiException("当前会话已不可访问", 403)
                                }
                            },
                        )
                    if (!isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) ||
                        session.previewUnavailable ||
                        isPhysicalSessionDenied(profile, canonicalSid)
                    ) {
                        return@withAttachedAuthoritySession
                    }
                    when (outcome) {
                        is SessionMutationOutcome.Applied -> {
                            if (contextSessionKey == session.key) contextSessionKey = null
                            if (outcome.value != null) {
                                onSuccess()
                            } else {
                                onHint("当前没有可压缩的内容")
                            }
                        }
                        is SessionMutationOutcome.Conflict -> onHint(outcome.reason)
                        is SessionMutationOutcome.Rejected -> onHint(outcome.reason)
                        is SessionMutationOutcome.UnknownOutcome -> onHint(outcome.reason)
                        is SessionMutationOutcome.ConfirmationRequired -> onHint(outcome.summary)
                        SessionMutationOutcome.Unavailable -> onHint("当前会话暂不支持压缩上下文")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isAllowedFor(authGen, profile, epoch)) {
                    onHint("压缩上下文失败")
                }
            } catch (error: Exception) {
                if (isAllowedFor(authGen, profile, epoch)) onHint("压缩上下文失败")
            } finally {
                if (compactingSessionKey == session.key) compactingSessionKey = null
            }
        }
    }

    fun sendBtw(
        session: SessionState,
        profile: String,
        text: String,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
        transfer: SideAttachmentDelivery? = null,
    ) {
        if (session.sessionId.isNullOrBlank() ||
            session.previewUnavailable ||
            isPhysicalSessionDenied(profile, session.sessionId) ||
            isPhysicalSessionDenied(profile, session.storedSessionId)
        ) {
            transfer?.finish()
            return
        }
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return transfer?.finish() ?: Unit
        val sessionKey = session.key
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(sessionKey)
        val localId = "btw-${Api.newIdempotencyKey()}"
        val placeholder = BtwExchange(taskId = localId, question = trimmed, pending = true, cardId = localId)
        btwExchanges[sessionKey] = btwExchanges[sessionKey].orEmpty() + placeholder
        scope.launch {
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = true,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    onPlainDesktop = {
                        if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) && sessionKey in btwExchanges) {
                            btwExchanges[sessionKey] =
                                btwExchanges[sessionKey].orEmpty().map { item ->
                                    if (item.cardId == localId) {
                                        item.copy(pending = false, error = "当前会话暂不支持临时提问")
                                    } else {
                                        item
                                    }
                                }
                        }
                    },
                ) { handle ->
                    val canonicalSid = handle.attached.sessionId
                    transfer?.bind(handle.attached)
                    val result =
                        sessionControl.submitBtw(
                            connection = handle.connection,
                            profile = profile,
                            sessionId = canonicalSid,
                            connectionGeneration = handle.connectionGeneration,
                            text = trimmed,
                            correlator = btwCorrelator,
                            transfer = transfer,
                            beforeSend = {
                                if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                                    session.previewUnavailable ||
                                    isPhysicalSessionDenied(profile, canonicalSid)
                                ) {
                                    throw ApiException("当前会话已不可访问", 403)
                                }
                            },
                        )
                    if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                        session.previewUnavailable ||
                        isPhysicalSessionDenied(profile, canonicalSid) ||
                        sessionKey !in btwExchanges
                    ) {
                        return@withAttachedAuthoritySession
                    }
                    val bound = result.copy(connectionGeneration = handle.connectionGeneration, cardId = localId)
                    btwExchanges[sessionKey] =
                        btwExchanges[sessionKey].orEmpty().map { item ->
                            if (item.cardId == localId) bound else item
                        }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) && sessionKey in btwExchanges) {
                    btwExchanges[sessionKey] =
                        btwExchanges[sessionKey].orEmpty().map { item ->
                            if (item.cardId == localId) {
                                item.copy(pending = false, error = transfer?.preflightError ?: "结果未确认，请先核对原任务")
                            } else {
                                item
                            }
                        }
                }
            } catch (_: Exception) {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) && sessionKey in btwExchanges) {
                    btwExchanges[sessionKey] =
                        btwExchanges[sessionKey].orEmpty().map { item ->
                            if (item.cardId == localId) {
                                item.copy(pending = false, error = transfer?.preflightError ?: "结果未确认，请先核对原任务")
                            } else {
                                item
                            }
                        }
                }
            } finally {
                transfer?.finish()
            }
        }
    }

    fun loadToolFullOutput(
        session: SessionState,
        profile: String,
        part: Part.Tool,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ) {
        val sid = session.historySessionId ?: session.sessionId ?: return
        if (!part.truncated || session.botProfile != profile || session.stale || session.hostedRoomKey != null) return
        val messageId = findToolServerMessageId(session.displayHistory, part)
        if (messageId == null) {
            session.queueNotice = "还不能核对原工具记录，请刷新对话。"
            return
        }
        val key = part.outputKey
        val owner = TimelineLocation(session.key, null).boundTo(session)
        val sessionKey = session.key
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(sessionKey)
        val services = api.services
        val target = services.rest("/api/sessions/$sid/messages/$messageId", profile = profile)
        val route = services.epochFor(target)

        fun current() =
            owner.belongsTo(session) &&
                !session.stale &&
                isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) &&
                !isDirectoryDenied(profile) &&
                !isPhysicalSessionDenied(profile, sid) &&
                !isPhysicalSessionDenied(profile, session.sessionId) &&
                findToolServerMessageId(session.displayHistory, part) == messageId

        if (!current() || visibleToolOutput(session)[key]?.loading == true) return
        trackSessionOwner(sessionKey, profile, session.sessionId)
        val loading = ToolFullOutputUiState(truncated = true, loading = true)

        fun publish(value: ToolFullOutputUiState) {
            toolExpanded[sessionKey] = ToolOutputPage(owner, visibleToolOutput(session) + (key to value))
        }

        fun retained() = current() && visibleToolOutput(session)[key] === loading

        fun sameRoute() = api.services === services && services.epochFor(target) == route

        fun guard() {
            if (!retained() || !sameRoute()) throw ApiException("连接或原消息已变化，请重新读取。", 412)
            services.requireRead(target, manual = true)
        }

        fun failed(
            reason: String,
            large: Boolean = false,
        ) = ToolFullOutputUiState(truncated = true, error = reason, tooLarge = large)
        publish(loading)
        scope.launch {
            try {
                guard()
                val response = sessionControl.expandMessage(profile, sid, messageId, inlineImages = false, beforeSend = ::guard)
                if (!retained() || !sameRoute()) return@launch
                val outcome =
                    when (response) {
                        is ExpandedMessageResult.Loaded -> {
                            if (response.message.matchesToolResult(key)) {
                                ToolFullOutputUiState(fullText = response.message.content)
                            } else {
                                failed("无法核对原工具记录，请刷新对话。")
                            }
                        }
                        ExpandedMessageResult.NotFound -> failed("找不到原工具记录，请刷新对话。")
                        ExpandedMessageResult.Hidden -> failed("该消息内容受限，暂不展开。")
                        ExpandedMessageResult.Unsupported -> failed("当前服务不支持读取完整输出。")
                        is ExpandedMessageResult.Denied -> failed("无权读取完整输出，请检查会话权限。")
                        is ExpandedMessageResult.Failure -> failed("读取失败，请检查连接或刷新对话。", "1 MiB" in response.message)
                    }
                publish(outcome)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401 && retained() && sameRoute()) {
                    onUnauthorized(authGen)
                } else if (retained()) {
                    publish(failed("读取失败，请核对权限和连接。"))
                }
            } catch (_: Exception) {
                if (retained()) publish(failed("加载完整输出失败，请重试。"))
            } finally {
                val page = toolExpanded[sessionKey]
                if (page != null && page.rows[key] === loading) {
                    toolExpanded[sessionKey] = page.copy(rows = page.rows - key)
                }
            }
        }
    }

    fun loadSubagentThread(
        profile: String,
        parentSessionKey: String,
        subagent: Part.Subagent,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ) {
        if (!isProfileAllowed(profile)) return
        val childId = subagent.childSessionId?.takeIf { it.isNotBlank() } ?: return
        val cacheKey = subagentThreadCacheKey(accountKey, profile, parentSessionKey, childId)
        val prev = subagentThreads[cacheKey] ?: SubagentThreadUiState()
        if (prev.loading || prev.denied || isPhysicalSessionDenied(profile, childId)) return
        val epoch = captureProfileEpoch(profile)
        val threadEpoch = subagentThreadEpochs[cacheKey] ?: 0L

        fun current() =
            isAllowedFor(authGen, profile, epoch) &&
                (subagentThreadEpochs[cacheKey] ?: 0L) == threadEpoch &&
                subagentThreads[cacheKey]?.denied == false &&
                !isPhysicalSessionDenied(profile, childId)

        fun failure(outcome: SessionMessagesOutcome.Failure) {
            if (!current()) return
            val latest = subagentThreads[cacheKey] ?: return
            if (outcome.httpCode == 403 || outcome.httpCode == 404) {
                bumpSubagentThreadEpoch(cacheKey)
                clearSubagentScrollAnchor(profile, parentSessionKey, childId)
                val reason =
                    outcome.message.ifBlank {
                        if (outcome.httpCode == 403) "当前账号无权读取该子任务记录" else "该子任务记录已不可用"
                    }
                subagentThreads[cacheKey] =
                    latest.copy(
                        messages = emptyList(),
                        hasMore = false,
                        loading = false,
                        error = reason,
                        denied = true,
                    )
            } else {
                val error = if (latest.messages.isNullOrEmpty()) "暂时无法读取子任务记录" else "尚未读完全部记录。请刷新。"
                subagentThreads[cacheKey] = latest.copy(loading = false, hasMore = true, error = error)
            }
        }
        subagentThreads[cacheKey] = prev.copy(loading = true, error = null)
        scope.launch {
            try {
                readSubagentHistory(
                    cached = prev.messages,
                    current = ::current,
                    fetch = { offset -> api.getSessionMessagesOutcome(childId, profile, limit = PAGE_SIZE, offset = offset) },
                    publish = { rows, more ->
                        subagentThreads[cacheKey]?.let { latest ->
                            subagentThreads[cacheKey] = latest.copy(messages = rows, loading = more, hasMore = more)
                        }
                    },
                    failure = ::failure,
                    unauthorized = { onUnauthorized(authGen) },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure(SessionMessagesOutcome.Failure(error.message.orEmpty(), retryable = true))
            } finally {
                if (current()) {
                    val latest = subagentThreads[cacheKey]
                    if (latest?.loading == true) subagentThreads[cacheKey] = latest.copy(loading = false, hasMore = true)
                }
            }
        }
    }

    internal suspend fun hasExternalActivitySinceRewind(
        connection: NativeGatewayConnection,
        profile: String,
        canonicalSid: String,
        rewoundRevision: Long?,
        rewoundNewHeadId: Long?,
        expectedGeneration: Long?,
        history: String,
        target: Long,
        current: () -> Boolean,
    ): Boolean =
        detectExternalActivitySinceRewind(
            api = api,
            sessionControl = sessionControl,
            connection = connection,
            profile = profile,
            canonicalSid = canonicalSid,
            rewoundRevision = rewoundRevision,
            rewoundNewHeadId = rewoundNewHeadId,
            expectedGeneration = expectedGeneration,
            history = history,
            target = target,
            current = current,
        )

    private suspend fun verifyRewriteReply(
        session: SessionState,
        key: SessionWriteKey,
        targetId: Long,
        reply: DraftReply?,
        current: () -> Boolean,
    ): Boolean {
        if (reply == null) return current()
        return reply.verifyBeforeRewind(key, targetId, session.messages, current) { row ->
            val result =
                sessionControl.expandMessage(
                    key.profile,
                    key.physicalSessionId,
                    row,
                    beforeSend = { if (!current()) throw ApiException(REWIND_REPLY_UNAVAILABLE) },
                )
            (result as? ExpandedMessageResult.Loaded)?.message
        }
    }

    private fun reviewRewrite(
        session: SessionState,
        profile: String,
        target: ChatMsg,
        authGen: Int,
        epoch: Pair<Long, Long>,
        sessionEpoch: Long,
        history: TranscriptFingerprint?,
        retained: () -> Boolean,
    ): ReviewedRewrite {
        val grant = api.nativeGateway.authenticationGeneration
        val route = api.services.epochFor(api.services.rpc("session.mutate", profile, session.sessionId))
        return ReviewedRewrite(session, profile, history, target) {
            retained() &&
                grant == api.nativeGateway.authenticationGeneration &&
                route == api.services.epochFor(api.services.rpc("session.mutate", profile, session.sessionId)) &&
                isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) &&
                !isDirectoryDenied(profile) &&
                !isPhysicalSessionDenied(profile, session.sessionId) &&
                !isPhysicalSessionDenied(profile, session.historySessionId) &&
                api.services.canAttemptTask(profile, session.sessionId, "session.mutate")
        }
    }

    /** A fresh version must never authorize cutting a newer turn that the user has not seen. */
    private suspend fun reviewedSnapshot(
        review: ReviewedRewrite,
        profile: String,
        attached: NativeAttachment,
    ): SessionMutationSnapshot {
        if (!review.matches(attached)) throw ApiException(REWIND_HISTORY_CHANGED)
        val id = attached.sessionId
        val history = attached.storedSessionId
        api.services.requireRead(api.services.rest("/api/sessions/$id/mutation-snapshot", profile = profile), manual = true)
        val snapshot = sessionControl.fetchMutationSnapshot(profile, id, review::requireCurrent)
        review.requireCurrent()
        if (!snapshot.exists) throw ApiException(REWIND_HISTORY_CHANGED)
        api.services.requireRead(api.services.rest("/api/sessions/$history/messages", profile = profile), manual = true)
        val result = api.getSessionMessagesOutcome(history, profile, inlineImages = false, beforeSend = review::requireCurrent)
        review.requireCurrent()
        when (result) {
            SessionMessagesOutcome.Unauthorized -> throw ApiException("请重新登录。", 401)
            is SessionMessagesOutcome.Failure -> throw ApiException("无法核对最新记录。请刷新对话。", result.httpCode)
            is SessionMessagesOutcome.Success -> {
                val tail = mapHistory(result.messages)
                val rowId = review.target.serverId ?: throw ApiException(REWIND_HISTORY_CHANGED)
                val latest =
                    if (result.hasMore &&
                        tail.none { it.serverId == rowId } &&
                        (tail.firstNotNullOfOrNull { it.serverId } ?: 0L) > rowId
                    ) {
                        val detail =
                            sessionControl.expandMessage(profile, history, rowId, beforeSend = {
                                review.requireCurrent()
                                api.services.requireRead(
                                    api.services.rest("/api/sessions/$history/messages/$rowId", profile = profile),
                                    manual = true,
                                )
                            })
                        review.requireCurrent()
                        val message = (detail as? ExpandedMessageResult.Loaded)?.message ?: throw ApiException(REWIND_HISTORY_CHANGED)
                        mapHistory(listOf(message)) + tail
                    } else {
                        tail
                    }
                if (!review.matchesLatest(latest)) throw ApiException(REWIND_HISTORY_CHANGED)
            }
        }
        return snapshot
    }

    fun editResend(
        session: SessionState,
        profile: String,
        targetMsg: ChatMsg,
        newText: String,
        authGen: Int,
        onRewindConfirmed: (targetMessageId: Long, newHeadId: Long?) -> Unit = { _, _ -> },
        onReloadHistory: () -> Unit,
        onSubmitRewound: suspend (String, String, List<ComposerAttachment>, DraftReply?) -> Unit,
        supportsReply: () -> Boolean = { false },
        onHint: (String) -> Unit,
        onUnauthorized: (Int) -> Unit,
        isRegenerate: Boolean = false,
        attachments: List<ComposerAttachment> = emptyList(),
        attachmentsReady: Boolean =
            targetMsg.attachmentNames.isEmpty() &&
                targetMsg.attachmentIds.isEmpty() &&
                !targetMsg.hasHiddenOriginalAttachments,
        expectedHistoryFingerprint: TranscriptFingerprint? = null,
        resolveAttachments: ((ChatMsg) -> Pair<List<ComposerAttachment>, Boolean>)? = null,
        retainSelection: () -> Boolean = { true },
        finishEdit: (Boolean) -> Unit = {},
    ) {
        val historyCurrent =
            !session.showingPreview &&
                session.forkPreview.isEmpty() &&
                session.historyRequest == null &&
                !session.replaceHistoryOnNextFetch &&
                (expectedHistoryFingerprint == null || session.appliedHistory == expectedHistoryFingerprint)
        if (session.sessionId.isNullOrBlank() ||
            session.running ||
            session.directoryViewOnly ||
            session.directoryLegacy ||
            session.botProfile != profile ||
            !retainSelection() ||
            session.previewUnavailable ||
            !historyCurrent ||
            isPhysicalSessionDenied(profile, session.sessionId) ||
            isPhysicalSessionDenied(profile, session.storedSessionId)
        ) {
            finishEdit(false)
            return
        }
        val targetId = targetMsg.serverId?.takeIf { it > 0L } ?: return finishEdit(false)
        val verifiedTarget =
            session.messages.singleOrNull { it.serverId == targetId }?.takeIf { it.role == "user" }
                ?: run {
                    onHint("请稍后再编辑这条消息")
                    finishEdit(false)
                    return
                }
        if (verifiedTarget.hasHiddenOriginalAttachments || targetMsg.hasHiddenOriginalAttachments) {
            onHint("原消息的附件不完整，已取消回退，修改仍在输入框")
            return finishEdit(false)
        }
        val originalReply = targetMsg.rewriteReply(session)
        if (verifiedTarget.replyTo != targetMsg.replyTo ||
            verifiedTarget.plainText != targetMsg.plainText ||
            originalReply != null &&
            (!supportsReply() || !originalReply.matches(profile, session.sessionId))
        ) {
            onHint(REWIND_REPLY_UNAVAILABLE)
            return finishEdit(false)
        }
        val (resolvedFiles, resolvedReady) =
            if (resolveAttachments != null) {
                resolveAttachments(verifiedTarget)
            } else {
                attachments to attachmentsReady
            }
        val effectiveAttachmentsReady =
            verifiedTarget.sameRewriteSource(targetMsg) && verifiedTarget.recoverableForRewind(resolvedFiles, resolvedReady)
        if (!effectiveAttachmentsReady) {
            onHint("无法完整恢复原消息及附件，已取消回退")
            return finishEdit(false)
        }
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(session.key)
        val review =
            reviewRewrite(session, profile, verifiedTarget, authGen, epoch, sessionEpoch, expectedHistoryFingerprint, retainSelection)
        if (!review.current()) {
            onHint(REWIND_HISTORY_CHANGED)
            return finishEdit(false)
        }
        if (isRegenerate) {
            if (regeneratingSessionKey != null) return finishEdit(false)
            regeneratingSessionKey = session.key
        }
        val attachmentIds =
            if (effectiveAttachmentsReady) {
                resolvedFiles.map { it.id }
            } else {
                verifiedTarget.attachmentNames.ifEmpty {
                    if (verifiedTarget.hasHiddenOriginalAttachments) listOf("hidden-original-attachment") else emptyList()
                }
            }
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            var transferred = false
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = true,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    beforeAttach = review::requireCurrent,
                    onPlainDesktop = { onHint("当前会话暂不支持编辑重发") },
                ) { handle ->
                    val canonicalSid = handle.attached.sessionId
                    val key = SessionWriteKey(accountKey, profile, canonicalSid)

                    fun replyCurrent() =
                        review.matches(handle.attached) &&
                            (
                                originalReply == null ||
                                    supportsReply() &&
                                    originalReply.matches(session.botProfile, session.sessionId) &&
                                    originalReply.belongsToRewind(key, targetId)
                            )

                    fun targetCurrent() =
                        replyCurrent() && (resolveAttachments == null || resolveAttachments(verifiedTarget) == (resolvedFiles to true))
                    if (!verifyRewriteReply(session, key, targetId, originalReply, ::targetCurrent)) {
                        onHint(REWIND_REPLY_UNAVAILABLE)
                        return@withAttachedAuthoritySession
                    }
                    var confirmedNewHeadId: Long? = null
                    val outcome =
                        writeCoordinator.executeRewindAndResend(
                            key = key,
                            targetMessageId = targetId,
                            transcriptId = handle.attached.storedSessionId,
                            targetUid = verifiedTarget.messageUid,
                            targetIsVisibleUserRow = isRewindableUserRow(verifiedTarget),
                            userVisibleDraft = newText,
                            attachmentIds = attachmentIds,
                            attachmentsReady = effectiveAttachmentsReady,
                            localFiles = resolvedFiles,
                            reply = originalReply,
                            fetchSnapshot = {
                                val snap = reviewedSnapshot(review, profile, handle.attached)
                                if (!snap.exists) null else snap.runtimeRevision to snap.runtimeGeneration
                            },
                            sendRewind = { reqId, rev, gen, msgId ->
                                val reply =
                                    handle.connection.call(
                                        "session.mutate",
                                        rewindRequest(canonicalSid, msgId, rev, gen, reqId),
                                        beforeSend = {
                                            val stillVerifiedHistory =
                                                !session.showingPreview &&
                                                    session.forkPreview.isEmpty() &&
                                                    session.historyRequest == null &&
                                                    !session.replaceHistoryOnNextFetch &&
                                                    (
                                                        expectedHistoryFingerprint == null ||
                                                            session.appliedHistory == expectedHistoryFingerprint
                                                    )
                                            if (!isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) ||
                                                session.previewUnavailable ||
                                                !stillVerifiedHistory ||
                                                !targetCurrent() ||
                                                isPhysicalSessionDenied(profile, canonicalSid)
                                            ) {
                                                throw ApiException("当前会话已不可访问", 403)
                                            }
                                        },
                                    )
                                reply
                            },
                            checkExternalActivity = { rewoundRev, rewoundGen, rewoundHead ->
                                if (rewoundHead != null) confirmedNewHeadId = rewoundHead
                                hasExternalActivitySinceRewind(
                                    connection = handle.connection,
                                    profile = profile,
                                    canonicalSid = canonicalSid,
                                    rewoundRevision = rewoundRev,
                                    rewoundNewHeadId = rewoundHead,
                                    expectedGeneration = rewoundGen,
                                    history = handle.attached.storedSessionId,
                                    target = targetId,
                                    current = ::replyCurrent,
                                )
                            },
                            sendSubmit = { submissionId, draft, _, savedReply ->
                                if (savedReply != originalReply || !targetCurrent()) throw ApiException(REWIND_REPLY_UNAVAILABLE)
                                if (!isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) ||
                                    session.previewUnavailable ||
                                    isPhysicalSessionDenied(profile, canonicalSid)
                                ) {
                                    throw ApiException("当前会话已不可访问", 403)
                                }
                                onRewindConfirmed(targetId, confirmedNewHeadId)
                                onSubmitRewound(submissionId, draft, resolvedFiles, savedReply)
                                transferred = true
                            },
                            refreshOnce = onReloadHistory,
                        )
                    if (!isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) ||
                        session.previewUnavailable ||
                        isPhysicalSessionDenied(profile, canonicalSid)
                    ) {
                        return@withAttachedAuthoritySession
                    }
                    rewindRecoveryRevision++
                    if (!transferred &&
                        outcome !is SessionMutationOutcome.Applied &&
                        pendingRecoveryFor(session)?.rewoundConfirmed == true
                    ) {
                        // A concurrent write can change the head between the receipt and the refresh.
                        // Do not trim from a declined or indeterminate edit.
                        onReloadHistory()
                    }
                    handleRewindOutcome(session, outcome, onReloadHistory, onHint)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isAllowedFor(authGen, profile, epoch)) {
                    onHint("编辑重发失败，原稿已保留")
                }
            } catch (error: Exception) {
                if (isAllowedFor(authGen, profile, epoch)) onHint("编辑重发失败，原稿已保留")
            } finally {
                val saved = if (isRegenerate) null else pendingRecoveryFor(session)
                finishEdit(
                    transferred ||
                        saved?.let {
                            it.targetMessageId == targetId && it.draftText == newText && it.reply == originalReply
                        } == true,
                )
                if (isRegenerate && regeneratingSessionKey == session.key) {
                    regeneratingSessionKey = null
                }
            }
        }
    }

    fun regenerateLast(
        session: SessionState,
        profile: String,
        assistantMsg: ChatMsg,
        authGen: Int,
        onRewindConfirmed: (targetMessageId: Long, newHeadId: Long?) -> Unit = { _, _ -> },
        onReloadHistory: () -> Unit,
        onSubmitRewound: suspend (String, String, List<ComposerAttachment>, DraftReply?) -> Unit,
        supportsReply: () -> Boolean = { false },
        onHint: (String) -> Unit,
        onUnauthorized: (Int) -> Unit,
        resolveAttachments: (ChatMsg) -> Pair<List<ComposerAttachment>, Boolean> = { msg ->
            emptyList<ComposerAttachment>() to
                (msg.attachmentNames.isEmpty() && msg.attachmentIds.isEmpty() && !msg.hasHiddenOriginalAttachments)
        },
        expectedHistoryFingerprint: TranscriptFingerprint? = null,
        retainSelection: () -> Boolean = { true },
    ) {
        val historyCurrent =
            !session.showingPreview &&
                session.forkPreview.isEmpty() &&
                session.historyRequest == null &&
                !session.replaceHistoryOnNextFetch &&
                (expectedHistoryFingerprint == null || session.appliedHistory == expectedHistoryFingerprint)
        if (regeneratingSessionKey != null || !historyCurrent) return
        val userTarget = findPrecedingUserForRegenerate(session.messages, assistantMsg)
        if (userTarget == null) {
            onHint("未找到可重新生成的对应提问")
            return
        }
        val (attachments, attachmentsReady) = resolveAttachments(userTarget)
        if (!attachmentsReady) {
            onHint("最近一条提问包含无法恢复的附件，已取消重新生成")
            return
        }
        if (userTarget.plainText.isBlank() && attachments.isEmpty()) {
            onHint("最近一条提问无法完整重建，已取消重新生成")
            return
        }
        editResend(
            session = session,
            profile = profile,
            targetMsg = userTarget,
            newText = userTarget.plainText,
            authGen = authGen,
            onRewindConfirmed = onRewindConfirmed,
            onReloadHistory = onReloadHistory,
            onSubmitRewound = onSubmitRewound,
            supportsReply = supportsReply,
            onHint = onHint,
            onUnauthorized = onUnauthorized,
            isRegenerate = true,
            attachments = attachments,
            attachmentsReady = attachmentsReady,
            expectedHistoryFingerprint = expectedHistoryFingerprint,
            resolveAttachments = resolveAttachments,
            retainSelection = retainSelection,
        )
    }

    fun undoLastTurn(
        session: SessionState,
        profile: String,
        authGen: Int,
        onRewindConfirmed: (targetMessageId: Long, newHeadId: Long?) -> Unit,
        onReloadHistory: () -> Unit,
        onHint: (String) -> Unit,
        onUnauthorized: (Int) -> Unit,
        expectedHistoryFingerprint: TranscriptFingerprint?,
        store: ComposerDraftStore?,
        resolveAttachments: (ChatMsg) -> Pair<List<ComposerAttachment>, Boolean>,
        supportsReply: () -> Boolean,
        retainSelection: () -> Boolean,
    ) {
        val target = findLastRewindableUserMessage(session.messages)
        val targetId = target?.serverId?.takeIf { it > 0L }
        if (target == null || targetId == null || expectedHistoryFingerprint == null) {
            onHint("无法完整恢复上一轮提问。请先刷新对话。")
            return
        }
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(session.key)
        val review = reviewRewrite(session, profile, target, authGen, epoch, sessionEpoch, expectedHistoryFingerprint, retainSelection)
        val draft = ComposerCommandDraft(session, review::current)
        if (!draft.current() ||
            store == null ||
            draft.input.isNotEmpty() ||
            draft.files.isNotEmpty() ||
            draft.queue.hasSources ||
            draft.queue.entries.isNotEmpty() ||
            draft.queue.steering != null ||
            pendingRecoveryFor(session) != null
        ) {
            onHint("请先处理当前草稿或待发消息，再撤销。")
            return
        }
        val originalReply = target.rewriteReply(session)
        val (files, ready) = resolveAttachments(target)
        if (!target.recoverableForRewind(files, ready)) {
            onHint("无法恢复原附件。已保留原对话。")
            return
        }
        if (originalReply != null && !supportsReply()) return onHint(REWIND_REPLY_UNAVAILABLE)

        scope.launch {
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = true,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    beforeAttach = review::requireCurrent,
                    onPlainDesktop = { onHint("当前服务不支持撤销。") },
                ) { handle ->
                    val key = SessionWriteKey(accountKey, profile, handle.attached.sessionId)

                    fun retained() =
                        review.matches(handle.attached) &&
                            (originalReply == null || supportsReply()) &&
                            resolveAttachments(target) == (files to true)
                    val outcome =
                        writeCoordinator.runSerializedMutation(
                            key = key,
                            allowIdempotentSatisfaction = false,
                            execute = {
                                if (!draft.current() || !retained() || pendingRecoveryFor(session) != null) {
                                    throw ApiException(REWIND_HISTORY_CHANGED)
                                }
                                val snapshot = reviewedSnapshot(review, profile, handle.attached)
                                if (!verifyRewriteReply(session, key, targetId, originalReply, ::retained)) {
                                    throw ApiException(REWIND_REPLY_UNAVAILABLE)
                                }
                                if (!draft.current() ||
                                    !retained() ||
                                    !session.stageUndoDraft(target, files, originalReply, store, profile)
                                ) {
                                    throw ApiException("未能完整保存原稿。已保留原对话。")
                                }
                                val restored = ComposerCommandDraft(session, ::retained)
                                val requestId = Api.newIdempotencyKey()
                                val receipt =
                                    handle.connection.call(
                                        "session.mutate",
                                        rewindRequest(
                                            key.physicalSessionId,
                                            targetId,
                                            snapshot.runtimeRevision,
                                            snapshot.runtimeGeneration,
                                            requestId,
                                        ),
                                        beforeSend = {
                                            if (!restored.current()) throw ApiException("草稿或对话已变化，已取消撤销。")
                                        },
                                    )
                                val result =
                                    parseRewindReceipt(
                                        receipt,
                                        key,
                                        requestId,
                                        snapshot.runtimeRevision,
                                        snapshot.runtimeGeneration,
                                        targetId,
                                        handle.attached.storedSessionId,
                                        target.messageUid,
                                    ) ?: throw ApiException("撤销结果未确认。请刷新对话。", 502, maybeAccepted = true)
                                if (hasExternalActivitySinceRewind(
                                        handle.connection,
                                        profile,
                                        key.physicalSessionId,
                                        result.revision,
                                        result.newHeadId,
                                        result.executionGeneration,
                                        handle.attached.storedSessionId,
                                        targetId,
                                        restored::current,
                                    )
                                ) {
                                    throw ApiException("对话已变化。请刷新核对。", 502, maybeAccepted = true)
                                }
                                result
                            },
                            refreshOnce = { null },
                        )
                    if (!isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) ||
                        session.previewUnavailable ||
                        isPhysicalSessionDenied(profile, key.physicalSessionId)
                    ) {
                        return@withAttachedAuthoritySession
                    }
                    when (outcome) {
                        is SessionMutationOutcome.Applied -> {
                            if (review.matches(handle.attached)) {
                                onRewindConfirmed(targetId, outcome.value.newHeadId)
                                onReloadHistory()
                            } else {
                                onHint("撤销已完成。请刷新对话。")
                            }
                        }
                        is SessionMutationOutcome.Conflict -> onHint(REWIND_HISTORY_CHANGED)
                        is SessionMutationOutcome.Rejected -> onHint(outcome.reason)
                        is SessionMutationOutcome.UnknownOutcome -> onHint("撤销结果未确认。请刷新对话，核对后再操作。")
                        is SessionMutationOutcome.ConfirmationRequired -> onHint(outcome.summary)
                        SessionMutationOutcome.Unavailable -> onHint("当前服务不支持撤销。")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (!isAllowedFor(authGen, profile, epoch)) return@launch
                if (error.httpCode == 401) onUnauthorized(authGen) else onHint("无法撤销。请刷新对话并核对权限。")
            } catch (_: Exception) {
                if (isAllowedFor(authGen, profile, epoch)) onHint("无法撤销。请刷新对话。")
            }
        }
    }

    fun restorePendingRecovery(
        session: SessionState,
        profile: String,
        authGen: Int,
        retained: () -> Boolean,
        onRewindConfirmed: (targetMessageId: Long, newHeadId: Long?) -> Unit = { _, _ -> },
        onReloadHistory: () -> Unit,
        onSubmitRewound: suspend (String, String, List<ComposerAttachment>, DraftReply?) -> Unit,
        supportsReply: () -> Boolean = { false },
        onHint: (String) -> Unit,
        onUnauthorized: (Int) -> Unit,
        resolveAttachmentsByIds: (List<String>) -> Pair<List<ComposerAttachment>, Boolean> = { ids ->
            emptyList<ComposerAttachment>() to ids.isEmpty()
        },
    ) {
        if (session.sessionId.isNullOrBlank() ||
            session.previewUnavailable ||
            isPhysicalSessionDenied(profile, session.sessionId) ||
            isPhysicalSessionDenied(profile, session.storedSessionId)
        ) {
            return
        }
        val preflight = pendingRecoveryFor(session) ?: return
        if (preflight.canCheckProgressOnly || profile != session.botProfile) return
        if (preflight.requiresLocalAttachments &&
            preflight.attachmentIds.isNotEmpty() &&
            !resolveAttachmentsByIds(preflight.attachmentIds).second
        ) {
            onHint("部分原附件已不可读取，请重新选择后再发送")
            return
        }
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(session.key)
        val access = session.accessRevision
        val auth = api.nativeGateway.authenticationGeneration
        val owner = api.identity ?: return
        val history = session.historyEpoch
        val mutation = api.services.rpc("session.mutate", profile, preflight.sessionId)
        val route = api.services.epochFor(mutation)

        fun allowed() =
            retained() &&
                api.identity == owner &&
                api.nativeGateway.authenticationGeneration == auth &&
                route == api.services.epochFor(mutation) &&
                session.botProfile == profile &&
                session.sessionId == preflight.sessionId &&
                session.historySessionId == preflight.transcriptId &&
                access == session.accessRevision &&
                history == session.historyEpoch &&
                session.live?.finished != false &&
                !session.directoryViewOnly &&
                !session.showingPreview &&
                !session.previewUnavailable &&
                !session.placeholderSid &&
                isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) &&
                !isDirectoryDenied(profile) &&
                !isPhysicalSessionDenied(profile, preflight.sessionId) &&
                !isPhysicalSessionDenied(profile, preflight.transcriptId) &&
                api.services.canAttemptTask(
                    profile,
                    preflight.sessionId,
                    "session.mutate",
                )

        if (!allowed()) return onHint(REWIND_HISTORY_CHANGED)
        scope.launch {
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = true,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    beforeAttach = {
                        if (!allowed() || pendingRecoveryFor(session) != preflight) throw ApiException(REWIND_HISTORY_CHANGED)
                    },
                    onPlainDesktop = { onHint("当前会话暂不支持恢复重发") },
                ) { handle ->
                    val canonicalSid = handle.attached.sessionId
                    val key = SessionWriteKey(accountKey, profile, canonicalSid)
                    val initialRecovery = writeCoordinator.pendingRecovery(key)
                    if (!allowed() ||
                        initialRecovery != preflight ||
                        pendingRecoveryFor(session) != preflight ||
                        handle.attached.storedSessionId != preflight.transcriptId
                    ) {
                        return@withAttachedAuthoritySession
                    }
                    val initialTargetId = preflight.targetMessageId

                    fun replyCurrent() =
                        allowed() &&
                            (
                                preflight.reply == null ||
                                    supportsReply() &&
                                    preflight.reply.matches(session.botProfile, session.sessionId) &&
                                    preflight.reply.belongsToRewind(key, initialTargetId) &&
                                    isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) &&
                                    !isPhysicalSessionDenied(profile, canonicalSid) &&
                                    !session.previewUnavailable &&
                                    !session.directoryViewOnly
                            )
                    if (!verifyRewriteReply(session, key, initialTargetId, preflight.reply, ::replyCurrent)) {
                        onHint(REWIND_REPLY_UNAVAILABLE)
                        return@withAttachedAuthoritySession
                    }
                    var confirmedNewHeadId: Long? = null
                    val outcome =
                        writeCoordinator.recoverPendingRewindResend(
                            key = key,
                            expected = preflight,
                            sendRewind = { reqId, rev, gen, msgId ->
                                val reply =
                                    handle.connection.call(
                                        "session.mutate",
                                        rewindRequest(canonicalSid, msgId, rev, gen, reqId),
                                        beforeSend = {
                                            if (!replyCurrent() ||
                                                pendingRecoveryFor(session)?.rewindRequestId != preflight.rewindRequestId ||
                                                !isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) ||
                                                session.previewUnavailable ||
                                                isPhysicalSessionDenied(profile, canonicalSid)
                                            ) {
                                                throw ApiException("当前会话已不可访问", 403)
                                            }
                                        },
                                    )
                                reply
                            },
                            checkExternalActivity = { rewoundRev, rewoundGen, rewoundHead ->
                                if (rewoundHead != null) confirmedNewHeadId = rewoundHead
                                hasExternalActivitySinceRewind(
                                    connection = handle.connection,
                                    profile = profile,
                                    canonicalSid = canonicalSid,
                                    rewoundRevision = rewoundRev,
                                    rewoundNewHeadId = rewoundHead,
                                    expectedGeneration = rewoundGen,
                                    history = preflight.transcriptId,
                                    target = initialTargetId,
                                    current = ::replyCurrent,
                                )
                            },
                            sendSubmit = { submissionId, draft, savedAttachmentIds, savedReply ->
                                if (savedReply != preflight.reply || !replyCurrent()) throw ApiException(REWIND_REPLY_UNAVAILABLE)
                                if (!isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) ||
                                    session.previewUnavailable ||
                                    isPhysicalSessionDenied(profile, canonicalSid)
                                ) {
                                    throw ApiException("当前会话已不可访问", 403)
                                }
                                val (files, ready) = resolveAttachmentsByIds(savedAttachmentIds)
                                if (!ready || files.map { it.id } != savedAttachmentIds) {
                                    throw IllegalStateException("部分原附件已不可读取，请重新选择后再发送")
                                }
                                if (initialTargetId > 0L) onRewindConfirmed(initialTargetId, confirmedNewHeadId)
                                onSubmitRewound(submissionId, draft, files, savedReply)
                            },
                            verifyAttachmentsReady = { savedAttachmentIds ->
                                resolveAttachmentsByIds(savedAttachmentIds).second
                            },
                            recoverSubmittedTurn = { subId ->
                                val liveTurn = session.live
                                val pending = session.nativePending
                                (liveTurn != null && liveTurn.createKey == subId && liveTurn.native?.admissionId?.isNotBlank() == true) ||
                                    (pending != null && session.lastCreateKey == subId && pending.admissionId.isNotBlank())
                            },
                            recoverSubmittedTurnWithContext = { recovery ->
                                verifySubmittedTurnOnAuthority(session, handle, canonicalSid, recovery)
                            },
                            refreshOnce = onReloadHistory,
                        )
                    if (!isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) ||
                        session.previewUnavailable ||
                        isPhysicalSessionDenied(profile, canonicalSid)
                    ) {
                        return@withAttachedAuthoritySession
                    }
                    rewindRecoveryRevision++
                    handleRewindOutcome(session, outcome, onReloadHistory, onHint)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isAllowedFor(authGen, profile, epoch)) {
                    onHint("恢复草稿发送失败，原稿已保留")
                }
            } catch (error: Exception) {
                if (isAllowedFor(authGen, profile, epoch)) onHint("恢复草稿发送失败")
            }
        }
    }

    fun checkPendingRecoveryProgress(
        session: SessionState,
        profile: String,
        authGen: Int,
        retained: () -> Boolean,
        onReloadHistory: () -> Unit,
        onHint: (String) -> Unit,
        onUnauthorized: (Int) -> Unit,
    ) {
        if (session.sessionId.isNullOrBlank() ||
            session.previewUnavailable ||
            isPhysicalSessionDenied(profile, session.sessionId) ||
            isPhysicalSessionDenied(profile, session.storedSessionId)
        ) {
            return
        }
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(session.key)
        val access = session.accessRevision
        val canonicalSid = session.sessionId ?: return
        val history = session.historySessionId ?: return
        val auth = api.nativeGateway.authenticationGeneration
        val owner = api.identity ?: return
        val key = SessionWriteKey(accountKey, profile, canonicalSid)
        val initialRecovery = writeCoordinator.pendingRecovery(key) ?: return
        if (initialRecovery.transcriptId != history) return onHint(REWIND_HISTORY_CHANGED)

        fun allowed() =
            retained() &&
                api.identity == owner &&
                api.nativeGateway.authenticationGeneration == auth &&
                isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) &&
                session.sessionId == canonicalSid &&
                session.historySessionId == history &&
                session.accessRevision == access &&
                session.botProfile == profile &&
                !session.previewUnavailable &&
                !session.placeholderSid &&
                !session.directoryViewOnly &&
                !isDirectoryDenied(profile) &&
                !isPhysicalSessionDenied(profile, canonicalSid) &&
                !isPhysicalSessionDenied(profile, history)

        scope.launch {
            try {
                if (!allowed() || writeCoordinator.pendingRecovery(key) != initialRecovery) return@launch
                val outcome =
                    writeCoordinator.inspectPendingRewindProgress(
                        key = key,
                        expected = initialRecovery,
                        verifyRewindApplied = { recovery ->
                            verifyRewindAppliedReadOnly(profile, history, recovery.targetMessageId, ::allowed)
                        },
                        verifySubmittedTurn = { recovery ->
                            verifySubmittedTurnReadOnly(session, profile, canonicalSid, recovery, ::allowed)
                        },
                    )
                if (!allowed()) return@launch
                rewindRecoveryRevision++
                val updated = pendingRecoveryFor(session)
                if (outcome is SessionMutationOutcome.UnknownOutcome &&
                    updated?.canCopyUnverifiedDraft == true &&
                    updated.rewindRequestId == initialRecovery.rewindRequestId &&
                    updated.submitSubmissionId == initialRecovery.submitSubmissionId &&
                    updated.sessionId == initialRecovery.sessionId
                ) {
                    // Refresh from the authority. A missing row is not a receipt for our write.
                    onReloadHistory()
                }
                when (outcome) {
                    is SessionMutationOutcome.Applied -> {
                        onReloadHistory()
                    }
                    is SessionMutationOutcome.Rejected -> onHint(outcome.reason)
                    is SessionMutationOutcome.UnknownOutcome -> onHint(outcome.reason)
                    is SessionMutationOutcome.Conflict -> {
                        onReloadHistory()
                        onHint(outcome.reason)
                    }
                    is SessionMutationOutcome.ConfirmationRequired -> onHint(outcome.summary)
                    SessionMutationOutcome.Unavailable -> onHint("当前会话暂不支持核对回退进度")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (allowed()) {
                    onHint("核对进度失败，草稿已保留")
                }
            } catch (error: Exception) {
                if (allowed()) onHint("核对进度失败，草稿已保留")
            }
        }
    }

    private suspend fun verifyRewindAppliedReadOnly(
        profile: String,
        history: String,
        targetMessageId: Long,
        current: () -> Boolean,
    ): Boolean? {
        if (targetMessageId <= 0L) return null
        val target = api.services.rest("/api/sessions/$history/messages", profile = profile)
        val route = api.services.epochFor(target)

        fun guard() {
            if (!current() || api.services.epochFor(target) != route) throw NativeTurnUnconfirmed()
            api.services.requireRead(target, manual = true)
        }
        return checkRewindRowVisibility(targetMessageId) { offset ->
            guard()
            val page =
                api.getSessionMessagesOutcome(
                    history,
                    profile,
                    limit = PAGE_SIZE,
                    offset = offset,
                    inlineImages = false,
                    beforeSend = ::guard,
                )
            guard()
            page
        }
    }

    private suspend fun verifySubmittedTurnReadOnly(
        session: SessionState,
        profile: String,
        id: String,
        recovery: PendingRewindRecovery,
        current: () -> Boolean,
    ): Boolean {
        if (!current()) return false
        if (recovery.confirmedAdmissionId.isNotBlank()) return true
        val submission = recovery.submitSubmissionId.takeIf(String::isNotBlank) ?: return false
        val pending = session.nativePending?.takeIf { session.lastCreateKey == submission }
        if (pending?.admissionId?.isNotBlank() == true ||
            session.live?.let { it.createKey == submission && it.native?.admissionId?.isNotBlank() == true } == true
        ) {
            return true
        }
        // A rewrite can outlive its live editor. Recover only from a matching durable pending
        // event and an independently verified receipt. A missing witness is not a refusal.
        val target = api.services.rpc("session.events.since", profile, id)
        val route = api.services.epochFor(target)

        fun sameTarget() = current() && route == api.services.epochFor(target)
        val saved =
            if (pending?.hasSubmissionRisk == true && pending.epoch.isNotBlank()) {
                DetachedPrompt(profile, id, submission, pending)
            } else {
                val params = JSONObject().put("session_id", id).put("last_sequence", 0L)
                val page = readStoredEvents(profile, id, params, manual = true, current = ::sameTarget)
                val checkpoint = NativeCheckpoint(epoch = page.requireReplayIdentity(profile, id), maybeAccepted = true)
                val query = DetachedPrompt(profile, id, submission, checkpoint)
                val admission = query.findAdmission(page) ?: return false
                query.copy(checkpoint = checkpoint.copy(admissionId = admission))
            }
        inspectDetachedPrompt(saved, manual = true, current = ::sameTarget)
        return sameTarget()
    }

    private suspend fun verifySubmittedTurnOnAuthority(
        session: SessionState,
        handle: AttachedSessionHandle,
        canonicalSid: String,
        recovery: PendingRewindRecovery,
    ): Boolean {
        val subId = recovery.submitSubmissionId
        val confirmedAdm = recovery.confirmedAdmissionId
        val liveTurn = session.live
        val pending = session.nativePending
        val inMemoryConfirmed =
            confirmedAdm.isNotBlank() ||
                (
                    subId.isNotBlank() &&
                        liveTurn != null &&
                        liveTurn.createKey == subId &&
                        liveTurn.native?.admissionId?.isNotBlank() == true
                ) ||
                (
                    subId.isNotBlank() &&
                        pending != null &&
                        session.lastCreateKey == subId &&
                        pending.admissionId.isNotBlank()
                )
        if (inMemoryConfirmed) return true
        if (matchesSubmittedTurnInSnapshot(handle.attached.snapshot, canonicalSid, subId, confirmedAdm)) {
            return true
        }
        val info =
            runCatching {
                handle.connection.call("session.info", JSONObject().put("session_id", canonicalSid))
            }.getOrNull()
        if (matchesSubmittedTurnInSnapshot(info, canonicalSid, subId, confirmedAdm)) {
            return true
        }
        val replayEpoch = handle.attached.snapshot.clean("replay_epoch")
        val lastSeq = handle.attached.snapshot.optLong("last_sequence", 0L)
        if (replayEpoch.isNotBlank() && lastSeq > 0L) {
            val replay =
                runCatching {
                    handle.connection.call(
                        "session.events.since",
                        JSONObject()
                            .put("session_id", canonicalSid)
                            .put("replay_epoch", replayEpoch)
                            .put("last_sequence", 0L),
                    )
                }.getOrNull()
            if (matchesSubmittedTurnInReplay(replay, canonicalSid, replayEpoch, subId, confirmedAdm)) {
                return true
            }
        }
        return false
    }

    private fun handleRewindOutcome(
        session: SessionState,
        outcome: SessionMutationOutcome<RewindAndResendResult>,
        onReloadHistory: () -> Unit,
        onHint: (String) -> Unit,
    ) {
        when (outcome) {
            is SessionMutationOutcome.Applied -> session.feedback.resolve(SessionIssue.Rewrite)
            is SessionMutationOutcome.Conflict -> {
                onReloadHistory()
                onHint(outcome.reason)
            }
            is SessionMutationOutcome.Rejected -> onHint(outcome.reason)
            is SessionMutationOutcome.UnknownOutcome -> onHint(outcome.reason)
            is SessionMutationOutcome.ConfirmationRequired -> onHint(outcome.summary)
            SessionMutationOutcome.Unavailable -> onHint("当前会话暂不支持编辑重发")
        }
    }

    fun refreshRoutinesInbox(
        profiles: List<String>,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ) {
        if (profiles.isEmpty()) return
        scope.launch {
            for (profile in profiles) {
                if (!isAllowedFor(authGen, profile)) continue
                val epoch = captureProfileEpoch(profile)
                val seq = (routineRefreshSeq[profile] ?: 0L) + 1L
                routineRefreshSeq[profile] = seq
                val listGenBefore = routinesInbox.currentListGeneration(profile)
                val listSeqBefore = routinesInbox.currentListSeq(profile)
                val base = routinesSnapshots[profile] ?: routinesInbox.cachedSnapshot(profile)
                routinesSnapshots[profile] = base.copy(loading = true, error = null)
                try {
                    val fresh = routinesInbox.list(profile)
                    if (!isAllowedFor(authGen, profile, epoch) || routineRefreshSeq[profile] != seq) continue
                    routinesSnapshots[profile] = fresh
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: ApiException) {
                    if (error.httpCode == 401) {
                        onUnauthorized(authGen)
                        return@launch
                    } else if (error.httpCode == 403) {
                        routinesSnapshots.remove(profile)
                    } else if (isAllowedFor(authGen, profile, epoch) && routineRefreshSeq[profile] == seq) {
                        val latest = routinesInbox.cachedSnapshot(profile)
                        val superseded =
                            routinesInbox.currentListGeneration(profile) != listGenBefore ||
                                routinesInbox.currentListSeq(profile) != listSeqBefore
                        routinesSnapshots[profile] =
                            if (superseded) {
                                latest.copy(loading = false)
                            } else {
                                latest.copy(loading = false, error = "加载定时收件箱失败")
                            }
                    }
                } catch (error: NativeGatewayRpcException) {
                    if (error.code == 4003) {
                        routinesSnapshots.remove(profile)
                    } else if (isAllowedFor(authGen, profile, epoch) && routineRefreshSeq[profile] == seq) {
                        val latest = routinesInbox.cachedSnapshot(profile)
                        val superseded =
                            routinesInbox.currentListGeneration(profile) != listGenBefore ||
                                routinesInbox.currentListSeq(profile) != listSeqBefore
                        routinesSnapshots[profile] =
                            if (superseded) {
                                latest.copy(loading = false)
                            } else {
                                latest.copy(loading = false, error = "加载定时收件箱失败")
                            }
                    }
                } catch (_: Exception) {
                    if (isAllowedFor(authGen, profile, epoch) && routineRefreshSeq[profile] == seq) {
                        val latest = routinesInbox.cachedSnapshot(profile)
                        val superseded =
                            routinesInbox.currentListGeneration(profile) != listGenBefore ||
                                routinesInbox.currentListSeq(profile) != listSeqBefore
                        routinesSnapshots[profile] =
                            if (superseded) {
                                latest.copy(loading = false)
                            } else {
                                latest.copy(loading = false, error = "加载定时收件箱失败")
                            }
                    }
                }
            }
        }
    }

    fun setRoutineBodyDenied(
        profile: String,
        sessionId: String,
        denied: Boolean,
    ) {
        val key = routineDraftKey(profile, sessionId)
        if (denied) {
            if (isProfileAllowed(profile)) deniedRoutineBodies[key] = true
        } else {
            deniedRoutineBodies.remove(key)
        }
    }

    fun setRoutineBodyEmpty(
        profile: String,
        sessionId: String,
        empty: Boolean,
    ) {
        val key = routineDraftKey(profile, sessionId)
        if (empty) {
            if (isProfileAllowed(profile)) emptyRoutineBodies[key] = true
        } else {
            emptyRoutineBodies.remove(key)
        }
    }

    suspend fun markRoutineRead(
        item: RoutinesInboxItem,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ): Result<Unit> {
        if (!isAllowedFor(authGen, item.profile)) {
            return Result.failure(ApiException("当前账号无权操作该 Bot 收件箱", 403))
        }
        val epoch = captureProfileEpoch(item.profile)
        return try {
            fun retained() = isAllowedFor(authGen, item.profile, epoch) && !isPhysicalSessionDenied(item.profile, item.sessionId)
            routinesInbox.markRead(item.profile, item.sessionId, read = true, reviewed = item, retained = ::retained)
            if (!retained()) throw NativeTurnUnconfirmed()
            routinesSnapshots[item.profile] = routinesInbox.cachedSnapshot(item.profile)
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            if (error.httpCode == 401) {
                onUnauthorized(authGen)
            } else if (isAllowedFor(authGen, item.profile, epoch)) {
                routinesSnapshots[item.profile] = routinesInbox.cachedSnapshot(item.profile)
            }
            Result.failure(error)
        } catch (error: NativeGatewayRpcException) {
            if (isAllowedFor(authGen, item.profile, epoch)) {
                routinesSnapshots[item.profile] = routinesInbox.cachedSnapshot(item.profile)
            }
            Result.failure(error)
        } catch (error: Exception) {
            if (isAllowedFor(authGen, item.profile, epoch)) {
                routinesSnapshots[item.profile] = routinesInbox.cachedSnapshot(item.profile)
            }
            Result.failure(error)
        }
    }

    suspend fun loadRoutineBodyResult(
        item: RoutinesInboxItem,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
        onPhysicalSessionDenied: (profile: String, sessionId: String) -> Unit = { _, _ -> },
    ): Result<RoutineInboxBodyResult> {
        if (!isAllowedFor(authGen, item.profile)) {
            return Result.failure(ApiException("当前账号无权读取该 Bot 报告正文", 403))
        }
        val epoch = captureProfileEpoch(item.profile)
        val bodyKey = routineDraftKey(item.profile, item.sessionId)
        val bodyEpoch = currentRoutineBodyEpoch(bodyKey)
        val canonical = profileSessionKey(item.profile, item.sessionId)
        return when (val outcome = api.getSessionMessagesOutcome(item.sessionId, item.profile, limit = PAGE_SIZE, offset = 0)) {
            is SessionMessagesOutcome.Unauthorized -> {
                onUnauthorized(authGen)
                Result.failure(ApiException("登录已过期", 401))
            }
            is SessionMessagesOutcome.Failure -> {
                val fresh = isAllowedFor(authGen, item.profile, epoch) && currentRoutineBodyEpoch(bodyKey) == bodyEpoch
                if (!fresh) {
                    throw CancellationException("陈旧报告读取已忽略")
                }
                if (outcome.httpCode in setOf(403, 404)) {
                    ListeningQueue.forgetSession(accountKey, canonical)
                    markPhysicalSessionDenied(canonical)
                    onPhysicalSessionDenied(item.profile, item.sessionId)
                }
                if (outcome.httpCode == 403) {
                    Result.failure(ApiException(outcome.message.ifBlank { "无权读取报告正文" }, 403))
                } else {
                    Result.failure(ApiException(outcome.message.ifBlank { "读取报告正文失败" }, outcome.httpCode))
                }
            }
            is SessionMessagesOutcome.Success -> {
                val fresh = isAllowedFor(authGen, item.profile, epoch) && currentRoutineBodyEpoch(bodyKey) == bodyEpoch
                if (!fresh) {
                    throw CancellationException("陈旧报告读取已忽略")
                }
                deniedPhysicalSessions.remove(canonical)
                deniedPhysicalPrefs.edit { remove(canonical) }
                deniedRoutineBodies.remove(bodyKey)
                advanceRoutineBodyEpoch(bodyKey)
                val reply = extractLatestAssistantReplyText(outcome.messages)
                if (reply == null) {
                    emptyRoutineBodies[bodyKey] = true
                    ListeningQueue.forgetSession(accountKey, canonical)
                    Result.success(RoutineInboxBodyResult.Empty)
                } else {
                    emptyRoutineBodies.remove(bodyKey)
                    ListeningQueue.confirmSession(accountKey, canonical)
                    Result.success(RoutineInboxBodyResult.Content(reply))
                }
            }
        }
    }

    suspend fun searchRemoteSessions(
        query: String,
        profileFilter: String?,
        owners: List<TaskOwner>,
        includeExternal: Boolean,
        access: TaskAccess,
        onUnauthorized: (Int) -> Unit,
        manual: Boolean,
    ): Result<RemoteSessionResults> {
        val targets = owners.distinctBy { it.profile }.filter { profileFilter == null || it.profile == profileFilter }
        if (targets.isEmpty()) return Result.failure(ApiException("没有可搜索的 Bot。", 403))
        val allHits = mutableListOf<RemoteSessionSearchHit>()
        val directory = api.services
        val route = directory.epochFor(directory.rest("/api/sessions/search"))
        var firstError: Exception? = null
        var failures = 0
        for (owner in targets) {
            val profile = owner.profile
            val service = directory.rest("/api/sessions/search", profile = profile)

            fun current() = access.retains(owner) && api.services === directory && directory.epochFor(service) == route

            fun guard() {
                if (!current()) throw ApiException("搜索范围已变化。请重新搜索。", 412)
                directory.requireRead(service, manual)
            }
            try {
                val hits =
                    sessionControl.searchSessions(
                        profile = profile,
                        query = query,
                        includeExternalSources = includeExternal,
                        guard = ::guard,
                    )
                guard()
                allHits += hits.map { it.copy(owner = owner) }.filter { it.current(access) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is ApiException && error.httpCode == 401) {
                    if (current()) onUnauthorized(owner.login)
                    return Result.failure(error)
                }
                failures++
                if (firstError == null) firstError = error
            }
        }
        return if (failures < targets.size) {
            val hits =
                allHits
                    .filter { it.current(access) }
                    // Keep physical tips until the display has the current fork links. Never deduplicate across Bots.
                    .distinctBy { it.profile to it.sessionId }
                    .sortedByDescending { it.lastActiveAt }
            Result.success(RemoteSessionResults(hits, failures))
        } else {
            Result.failure(firstError ?: ApiException("服务器搜索暂不可用。"))
        }
    }

    suspend fun renameRemoteSession(
        item: SessionSidebarItem,
        newTitle: String,
        authGen: Int,
        retained: () -> Boolean,
        writable: () -> Boolean,
        onUpdated: (profile: String, physicalId: String, title: String) -> Unit,
        onUnauthorized: (Int) -> Unit,
    ): Result<Unit> {
        val (profile, physicalId) =
            resolveSidebarPhysicalSessionId(item)
                ?: return Result.failure(ApiException("此会话不支持云端重命名"))
        val epoch = captureProfileEpoch(profile)
        val sessionRetained = captureMutationScope(profile, item.deletionReviewKeys() + profileSessionKey(profile, physicalId))

        fun allowed() =
            isAllowedFor(authGen, profile, epoch) &&
                !isDirectoryDenied(profile) &&
                !isPhysicalSessionDenied(profile, physicalId) &&
                retained() &&
                sessionRetained()
        if (!allowed()) return Result.failure(ApiException("当前账号无权操作该 Bot 会话", 403))
        val ensureCanWrite: () -> Unit = {
            if (!allowed()) throw ApiException("当前会话已不可访问", 403)
            if (!writable()) throw ApiException("连接或权限已变化，请核对标题后再保存。")
        }
        return try {
            when (
                val outcome =
                    sessionControl.patchSession(
                        profile = profile,
                        physicalSessionId = physicalId,
                        title = newTitle,
                        beforeSend = ensureCanWrite,
                    )
            ) {
                is SessionMutationOutcome.Applied -> {
                    // A changed route blocks a new write, but cannot undo an acknowledged one.
                    if (!allowed()) return Result.failure(ApiException("当前会话已不可访问", 403))
                    onUpdated(profile, physicalId, outcome.value.title ?: newTitle.trim())
                    Result.success(Unit)
                }
                is SessionMutationOutcome.Conflict -> Result.failure(ApiException(outcome.reason, 409))
                is SessionMutationOutcome.Rejected -> Result.failure(ApiException(outcome.reason))
                is SessionMutationOutcome.UnknownOutcome -> Result.failure(ApiException(outcome.reason))
                is SessionMutationOutcome.ConfirmationRequired -> Result.failure(ApiException(outcome.summary))
                SessionMutationOutcome.Unavailable -> Result.failure(ApiException("当前服务端暂不支持重命名会话"))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            if (error.httpCode == 401) onUnauthorized(authGen)
            Result.failure(error)
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    /** Preserve the single-dialog session fence for all paths, including compressed aliases. */
    fun captureMutationScope(
        profile: String,
        keys: Set<String>,
    ): () -> Boolean {
        val retained = captureSessionRecheck(profile, keys)
        val ids = keys.mapTo(mutableSetOf()) { it.rawSessionId() }
        val epochs =
            sessionCanonicalIds
                .filter { (key, sid) -> sessionProfiles[key] == profile && sid in ids }
                .keys
                .associateWith(::captureSessionEpoch)
        return { retained() && epochs.all { (key, epoch) -> isSessionEpochCurrent(key, epoch) } }
    }

    /** The dialog already confirmed this single conversation. Use the same guards and receipts as a batch. */
    suspend fun deleteRemoteSession(
        item: SessionSidebarItem,
        authGen: Int,
        access: SessionBatchAccess,
        onHint: (String) -> Unit,
    ): Result<Unit> {
        val profile = item.resolvedProfileName()
        val owner = profile?.let(access.owner)
        if (access.controller !== sessionControl ||
            owner == null ||
            owner.account != accountKey ||
            owner.login != authGen ||
            !isAllowedFor(authGen, owner.profile, owner.profileEpoch)
        ) {
            return Result.failure(ApiException("当前账号无权操作该 Bot 会话", 403))
        }
        val target =
            BatchTarget.from(item, owner)
                ?: return Result.failure(ApiException("所选会话暂不可删除"))
        return access.deleteAfterSingleReview(target) { if (isCurrentAuth(authGen)) onHint(it) }
    }

    fun patchRemoteShelf(
        item: SessionSidebarItem,
        pinned: Boolean?,
        archived: Boolean?,
        authGen: Int,
        onUpdated: () -> Unit,
        onHint: (String) -> Unit,
        onUnauthorized: (Int) -> Unit,
        current: () -> Boolean,
        invalidate: () -> Unit,
        writable: () -> Boolean,
        onRestriction: (ControlIssue) -> Unit,
    ) {
        val (profile, physicalId) = resolveSidebarPhysicalSessionId(item) ?: return invalidate()
        if (!isAllowedFor(authGen, profile) ||
            isPhysicalSessionDenied(profile, physicalId) ||
            isDirectoryDenied(profile) ||
            !current()
        ) {
            return invalidate()
        }
        val epoch = captureProfileEpoch(profile)
        val matchingSessionEpochs =
            sessionCanonicalIds
                .filter { (key, sid) -> sessionProfiles[key] == profile && sid == physicalId }
                .keys
                .associateWith(::captureSessionEpoch)

        fun allowed() =
            current() &&
                isAllowedFor(authGen, profile, epoch) &&
                !isDirectoryDenied(profile) &&
                !isPhysicalSessionDenied(profile, physicalId) &&
                matchingSessionEpochs.all { (key, expected) -> isSessionEpochCurrent(key, expected) }
        val ensureCanWrite: () -> Unit = {
            if (!allowed()) throw ApiException("当前会话已不可访问", 403)
            if (!writable()) throw ApiException("连接或权限已变化，请重新核对")
        }
        scope.launch {
            try {
                val outcome =
                    sessionControl.patchSession(
                        profile = profile,
                        physicalSessionId = physicalId,
                        archived = archived,
                        pinned = pinned,
                        beforeSend = ensureCanWrite,
                    )
                if (!allowed()) return@launch invalidate()
                when (outcome) {
                    is SessionMutationOutcome.Applied -> {
                        onUpdated()
                    }
                    is SessionMutationOutcome.Conflict -> onHint(outcome.reason)
                    is SessionMutationOutcome.Rejected -> onHint(outcome.reason)
                    is SessionMutationOutcome.UnknownOutcome -> onHint(outcome.reason)
                    is SessionMutationOutcome.ConfirmationRequired -> onHint(outcome.summary)
                    SessionMutationOutcome.Unavailable -> {
                        onRestriction(ControlIssue.Unsupported)
                        onHint(ControlIssue.Unsupported.reason(appContext.currentHermesResources()))
                    }
                }
            } catch (cancelled: CancellationException) {
                invalidate()
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    invalidate()
                    onUnauthorized(authGen)
                } else if (allowed()) {
                    val issue = error.controlIssue()
                    if (issue == ControlIssue.Denied) onRestriction(issue)
                    onHint(issue.reason(appContext.currentHermesResources()))
                } else {
                    invalidate()
                }
            } catch (error: Exception) {
                if (allowed()) onHint("更新会话状态失败") else invalidate()
            }
        }
    }
}

internal suspend fun detectExternalActivitySinceRewind(
    api: Api,
    sessionControl: SessionControlClient,
    connection: NativeGatewayConnection,
    profile: String,
    canonicalSid: String,
    rewoundRevision: Long?,
    rewoundNewHeadId: Long?,
    expectedGeneration: Long?,
    history: String,
    target: Long,
    current: () -> Boolean,
): Boolean {
    if (rewoundRevision == null || expectedGeneration == null || expectedGeneration < 0L) return true
    val state = api.services.rpc("session.info", profile, canonicalSid)
    val messages = api.services.rest("/api/sessions/$history/messages", profile = profile)
    val snapshot = api.services.rest("/api/sessions/$canonicalSid/mutation-snapshot", profile = profile)
    val route = api.services.epochFor(state)

    fun guard(endpoint: ServiceTarget) {
        if (!current() || api.services.epochFor(state) != route) throw ApiException(REWIND_HISTORY_CHANGED)
        api.services.requireRead(endpoint, manual = true)
    }
    guard(state)
    val info =
        connection.call(
            "session.info",
            JSONObject().put("session_id", canonicalSid),
            beforeSend = { guard(state) },
        )
    guard(state)
    if (!info.actionSignalsAgree() ||
        !info.matchesActionOwner(profile, canonicalSid) ||
        info.has("running") &&
        info.opt("running") != false ||
        info.has("pending") &&
        info.optJSONArray("pending") == null
    ) {
        return true
    }
    val pending = info.optJSONArray("pending")
    if (pending != null && pending.length() > 0) return true
    val liveGen = info.nativeInteger("execution_generation")
    if (info.has("execution_generation") && liveGen != expectedGeneration) return true
    guard(messages)
    val page =
        api.getSessionMessagesOutcome(
            history,
            profile,
            limit = 1,
            offset = 0,
            inlineImages = false,
            beforeSend = { guard(messages) },
        )
    guard(messages)
    when (page) {
        is SessionMessagesOutcome.Unauthorized -> throw ApiException("登录已过期", 401)
        is SessionMessagesOutcome.Failure -> {
            if (page.httpCode == 403) {
                throw ApiException(page.message.ifBlank { "当前账号无权访问该会话" }, 403)
            }
            return true
        }
        is SessionMessagesOutcome.Success -> if (!page.provesRewindHead(history, target, rewoundNewHeadId)) return true
    }
    guard(snapshot)
    val fresh = sessionControl.fetchMutationSnapshot(profile, canonicalSid) { guard(snapshot) }
    guard(snapshot)
    return !fresh.exists ||
        fresh.sessionId != canonicalSid ||
        fresh.key.profile != profile ||
        fresh.runtimeRevision != rewoundRevision ||
        fresh.runtimeGeneration != expectedGeneration
}

private fun JSONObject?.reasoningEffortSignal(): Pair<Boolean, String?> {
    if (this == null) return false to null
    if (has("reasoning_effort")) {
        val value = (opt("reasoning_effort") as? String)?.trim()?.takeIf { it in sessionReasoningEfforts }
        return true to value
    }
    val infoObj = optJSONObject("info")
    if (infoObj?.has("reasoning_effort") == true) {
        val value = (infoObj.opt("reasoning_effort") as? String)?.trim()?.takeIf { it in sessionReasoningEfforts }
        return true to value
    }
    return false to null
}

/**
 * Resolves the authoritative attached reasoning effort from `config.get("reasoning")`.
 * Explicit empty/null replies mean provider default (`null`), `"none"` stays `"none"`,
 * and non-`Available` results never fall back to a stale local value.
 */
internal fun resolveAttachedReasoningEffort(result: CachedProbeResult<String?>): String? =
    (result as? CachedProbeResult.Available)
        ?.value
        ?.trim()
        ?.takeIf { it in sessionReasoningEfforts }

/**
 * Resolves the passive snapshot reasoning effort without letting a previous explicit value
 * override an explicit server default (`""` / `null`) or leak across model switches.
 */
internal fun resolvePassiveReasoningEffort(
    displaySnapshot: JSONObject?,
    previous: SessionParameterState?,
    provider: String,
    model: String,
): String? {
    val (hasSignal, snapshotEffort) = displaySnapshot.reasoningEffortSignal()
    val sameModel =
        previous != null &&
            previous.provider.equals(provider, ignoreCase = true) &&
            previous.model == model
    return when {
        snapshotEffort != null -> snapshotEffort
        hasSignal -> null
        sameModel -> previous?.reasoningEffort
        else -> null
    }
}

/**
 * Resolves the initial seeded reasoning effort from an attachment snapshot.
 * If the snapshot carries `reasoning_effort` (even `""` or `null`), that server value wins
 * over `verifiedFirstTurn` so an explicit default is never overwritten.
 */
internal fun resolveSeededReasoningEffort(
    snapshot: JSONObject,
    verifiedFirstTurn: FirstTurnModel?,
): String? {
    val (hasSignal, snapshotEffort) = snapshot.reasoningEffortSignal()
    return if (hasSignal) {
        snapshotEffort
    } else {
        verifiedFirstTurn?.effort?.trim()?.takeIf { it in sessionReasoningEfforts }
    }
}
