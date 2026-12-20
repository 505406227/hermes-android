package app.hermes.android

import android.content.Context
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
import org.json.JSONObject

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
    private val onContractObserved: (String, NativeChatContract) -> Unit = { _, _ -> },
) {
    val capabilityCache = GatewayCapabilityCache()
    private val recoveryStore = SharedPreferencesRewindRecoveryStore(context.applicationContext)
    private val routineDraftPrefs = context.applicationContext.accountPreferences("routineReplyDrafts", accountKey)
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
    val toolExpanded = mutableStateMapOf<String, Map<String, ToolFullOutputUiState>>()
    val subagentRosters = mutableStateMapOf<String, List<SubagentRosterItem>>()
    val worktrees = mutableStateMapOf<String, List<SafeWorktreeItem>>()
    val teammateWaits = mutableStateMapOf<String, List<TeammateDeliveryWait>>()
    val modelCatalogs = mutableStateMapOf<String, ModelCatalogSnapshot>()
    val modelCatalogLoading = mutableStateMapOf<String, Boolean>()
    val modelCatalogErrors = mutableStateMapOf<String, String>()
    val modelCatalogIssues = mutableStateMapOf<String, ControlIssue>()
    private val catalogRequests = mutableMapOf<String, Any>()
    val serverQueueHeld = mutableStateMapOf<String, Boolean>()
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
        if (isDirectoryDenied(profile) == denied) return
        if (denied) {
            deliveryRevocations.revoke(profile)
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
        deniedPhysicalSessions[canonical] = true
        chatDraftPrefs?.dropSideSelections { it == canonical }
        deniedPhysicalPrefs.edit { putBoolean(canonical, true) }
        api.sentPhotos()?.forget(profile, setOf(raw))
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
            sessionParameters.keys.removeAll(localKeysToBump)
            deferredHints.keys.removeAll(localKeysToBump)
            contextSummaries.keys.removeAll(localKeysToBump)
            btwExchanges.keys.removeAll(localKeysToBump)
            toolExpanded.keys.removeAll(localKeysToBump)
            worktrees.keys.removeAll(localKeysToBump)
            serverQueueHeld.keys.removeAll(localKeysToBump)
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
        chatDraftPrefs?.dropSideSelections { it.sessionProfile() == profile }
        profileEpochs[profile] = (profileEpochs[profile] ?: 0L) + 1L
        writeCoordinator.invalidateProfile(accountKey, profile)
        modelCatalogs.remove(profile)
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
            for (sessionKey in ownedSessions) {
                controlReads.invalidate(sessionKey)
                parameterErrors.remove(sessionKey)
                if (contextSessionKey == sessionKey) contextSessionKey = null
                sessionParameters[sessionKey] = SessionParameterState(visible = false)
                deferredHints.remove(sessionKey)
                contextSummaries.remove(sessionKey)
                worktrees.remove(sessionKey)
                btwExchanges.remove(sessionKey)
                serverQueueHeld.remove(sessionKey)
                serverQueueSupportsHold.remove(sessionKey)
                serverQueueResuming.remove(sessionKey)
                serverQueueError.remove(sessionKey)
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

    internal suspend fun <T> withAttachedAuthoritySession(
        session: SessionState,
        profile: String,
        allowSessionControl: Boolean,
        authGen: Int,
        epoch: Pair<Long, Long> = captureProfileEpoch(profile),
        sessionEpoch: Long? = null,
        aliases: Set<String> = sessionAliases(profile, session.sessionId),
        onPlainDesktop: () -> Unit = {},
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
            val attached = attachNative(connection, sid, requestId = "", aliases = aliases)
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
        teammateWaits.clear()
        modelCatalogs.clear()
        modelCatalogLoading.clear()
        modelCatalogErrors.clear()
        modelCatalogIssues.clear()
        catalogRequests.clear()
        serverQueueHeld.clear()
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
            serverQueueHeld.keys.removeAll(revokedSessions)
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

    fun saveRoutineReplyDraft(
        profile: String,
        sessionId: String,
        text: String,
    ) {
        if (!canAccessLocalInput(profile, sessionId)) return
        val key = routineDraftKey(profile, sessionId)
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
            serverQueueHeld.keys.removeAll(matchingKeys)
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

    fun recordAttachmentSnapshot(
        sessionKey: String,
        attached: NativeAttachment,
        profile: String? = null,
    ) {
        trackSessionOwner(sessionKey, profile, attached.sessionId)
        serverQueueSupportsHold[sessionKey] = attached.supportsHoldQueue
        serverQueueHeld[sessionKey] = attached.queueHeld
        if (!attached.queueHeld) serverQueueError.remove(sessionKey)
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
        writeCoordinator.dismissPendingRecovery(SessionWriteKey(accountKey, profile, recovery.sessionId))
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
            writeCoordinator.completeSubmittedRecovery(SessionWriteKey(accountKey, profile, sid), submissionId)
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
        if (rec.canCheckProgressOnly || !isLogged() || !isProfileAllowed(session.botProfile ?: return false)) return false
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
        if (!session.replaceDraft(expected, restoredAttachments)) {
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
        val readToken = controlReads.startControls(sessionKey)
        val sessionEpoch = captureSessionEpoch(sessionKey)
        if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) return
        trackSessionOwner(sessionKey, profile)
        restoreChoice(sessionKey, profile, sessionCanonicalIds[sessionKey] ?: requestedSid)
        scope.launch {
            var isAuthority = false

            suspend fun read() {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = false,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    aliases = aliases,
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
                    val worktreesRes =
                        sessionControl.readWorktrees(handle.connection, profile, attached.sessionId, connGen)

                    if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                        !controlReads.currentControls(sessionKey, readToken)
                    ) {
                        return@withAttachedAuthoritySession
                    }

                    if (pending != choiceReviews.current(profile, attached.sessionId)) return@withAttachedAuthoritySession
                    val measured = (contextRes as? CachedProbeResult.Available)?.value
                    val resolvedModel = if (pending == null) model.ifBlank { measured?.model.orEmpty() } else model
                    val previous = sessionParameters[sessionKey]
                    if (previous != null && (previous.provider != provider || previous.model != resolvedModel)) {
                        contextSummaries.remove(sessionKey)
                    }
                    if (controlReads.currentContext(sessionKey, readToken)) {
                        if (measured != null && measured.belongsToModel(resolvedModel)) {
                            contextSummaries[sessionKey] = measured
                        } else if (contextRes is CachedProbeResult.Denied || contextRes == CachedProbeResult.Unsupported) {
                            contextSummaries.remove(sessionKey)
                        }
                    }
                    val contextSummary = contextSummaries[sessionKey]
                    if (worktreesRes is CachedProbeResult.Available) {
                        worktrees[sessionKey] = worktreesRes.value
                    }

                    val canSwitchReasoning = reasoningRes is CachedProbeResult.Available
                    val reasoningValue = (reasoningRes as? CachedProbeResult.Available)?.value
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
                            contextIssue = contextRes.controlIssue(),
                            promptCacheHitPercent = computePromptCacheHitPercent(contextSummary),
                            promptCacheWarmUntilEpochSec = contextSummary?.promptCacheWarmUntilEpochSec,
                            applying = false,
                        ).forCatalog(modelCatalogs[profile])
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
                        if (remaining == null) deferredHints.remove(sessionKey) else deferredHints[sessionKey] = remaining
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
                controlReads.loadControls(sessionKey, readToken, ::canOpen, ::read)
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
                    if (result is CachedProbeResult.Denied || result == CachedProbeResult.Unsupported) {
                        contextSummaries.remove(sessionKey)
                        if (contextSessionKey == sessionKey) contextSessionKey = null
                    }
                    if (result is CachedProbeResult.Available &&
                        result.value.belongsToModel(sessionParameters[sessionKey]?.model.orEmpty())
                    ) {
                        contextSummaries[sessionKey] = result.value
                        sessionParameters[sessionKey]?.let { prev ->
                            sessionParameters[sessionKey] =
                                prev.copy(
                                    promptCacheHitPercent = computePromptCacheHitPercent(result.value),
                                    promptCacheWarmUntilEpochSec = result.value.promptCacheWarmUntilEpochSec,
                                )
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized(authGen)
            } catch (_: Exception) {
                // Optional context summary read failure is non-fatal.
            }
        }
    }

    fun modelCatalogWatch(
        profile: String,
        authGen: Int,
        features: HermesFeatures,
        onUnauthorized: (Int) -> Unit,
    ): ModelCatalogWatch? {
        if (!isAllowedFor(authGen, profile) || !nativeProfileName.matches(profile)) return null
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
                        permitted = { isAllowedFor(authGen, profile, epoch) },
                        onUnauthorized = { onUnauthorized(authGen) },
                    )
                } else {
                    null
                },
            quotaUnavailable = features.unavailable.takeUnless { features.providerUsage },
            isCurrent = { generation ->
                isAllowedFor(authGen, profile) && generation == route.currentConnectionGeneration
            },
        )
    }

    /** A reconnected server can offer different models, even at the same address. */
    fun invalidateModelSource(profile: String) {
        catalogRequests.remove(profile)
        modelCatalogLoading.remove(profile)
        modelCatalogErrors.remove(profile)
        modelCatalogIssues[profile] = ControlIssue.Checking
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
        if (!isAllowedFor(authGen, profile)) return
        if (!force && modelCatalogs[profile] != null && modelCatalogIssues[profile] == null) return
        if (modelCatalogLoading[profile] == true) return
        val epoch = captureProfileEpoch(profile)
        val token = Any()
        catalogRequests[profile] = token

        fun current() = catalogRequests[profile] === token && isAllowedFor(authGen, profile, epoch)
        if (modelCatalogs[profile] == null || modelCatalogIssues[profile] != null) modelCatalogIssues[profile] = ControlIssue.Checking
        modelCatalogLoading[profile] = true
        modelCatalogErrors.remove(profile)
        scope.launch {
            try {
                val publishModels: ((ModelCatalogSnapshot) -> Unit)? =
                    if (readFirstTurnDefault) {
                        { fresh ->
                            if (!current()) throw CancellationException()
                            val previous = modelCatalogs[profile]
                            val cached = previous?.takeIf {
                                it.currentProvider.equals(fresh.currentProvider, true) && it.currentModel == fresh.currentModel
                            }?.defaultReasoningEffort
                            modelCatalogs[profile] = fresh.copy(defaultReasoningEffort = cached)
                            modelCatalogIssues.remove(profile)
                        }
                    } else {
                        null
                    }
                val snapshot = sessionControl.fetchModelCatalog(profile, onFirstTurnModels = publishModels)
                if (!current()) return@launch
                modelCatalogs[profile] = snapshot
                modelCatalogErrors.remove(profile)
                modelCatalogIssues.remove(profile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!current()) return@launch
                val issue = error.controlIssue()
                modelCatalogIssues[profile] = issue
                if (error is ApiException && error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (issue == ControlIssue.Denied) {
                    modelCatalogs.remove(profile)
                    modelCatalogErrors[profile] = "当前账号无权读取该 Bot 的模型目录"
                } else {
                    modelCatalogErrors[profile] = issue.reason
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
        val catalog = modelCatalogs[profile] ?: return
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
                                        if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                                            !session.choiceAvailable(profile) ||
                                            modelCatalogIssues[profile] != null ||
                                            modelCatalogs[profile]?.offers(providerSlug, model) != true ||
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
            activeConfirm === confirmation &&
                confirmScope != null &&
                confirmScope.profile == profile &&
                confirmScope.sessionKey == session.key &&
                modelCatalogIssues[profile] == null &&
                sessionParameters[sessionKey]?.canSwitchModel == true &&
                modelCatalogs[profile]?.offers(confirmation.targetProvider, confirmation.targetModel) == true &&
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
                                        if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                                            !session.choiceAvailable(profile) ||
                                            modelCatalogIssues[profile] != null ||
                                            modelCatalogs[profile]?.offers(confirmation.targetProvider, confirmation.targetModel) != true ||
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

    private fun applyModelMutationOutcome(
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
        if (current.applying ||
            !session.choiceAvailable(profile) ||
            modelCatalogIssues[profile] != null ||
            deferredHints[sessionKey]?.let { it.review == ChoiceReview.Waiting && it.effort == null } == true ||
            compactingSessionKey == sessionKey ||
            !current.forCatalog(modelCatalogs[profile]).allowsEffort(effort)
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
                                if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch) ||
                                    !session.choiceAvailable(profile) ||
                                    modelCatalogIssues[profile] != null ||
                                    !current.forCatalog(modelCatalogs[profile]).allowsEffort(effort) ||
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

    fun resumeServerQueue(
        session: SessionState,
        profile: String,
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
        if (serverQueueResuming[sessionKey] == true) return
        val held = serverQueueHeld[sessionKey] == true
        if (!held) return
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(sessionKey)
        serverQueueResuming[sessionKey] = true
        serverQueueError.remove(sessionKey)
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
                        if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                            serverQueueHeld[sessionKey] = false
                            onHint("暂时无法恢复队列")
                        }
                    },
                ) { handle ->
                    if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) return@withAttachedAuthoritySession
                    if (!handle.attached.queueHeld) {
                        serverQueueHeld[sessionKey] = false
                        serverQueueError.remove(sessionKey)
                        return@withAttachedAuthoritySession
                    }
                    val canonicalSid = handle.attached.sessionId
                    val outcome =
                        sessionControl.resumeHeldQueue(
                            handle.connection,
                            canonicalSid,
                            snapshotQueueHeld = true,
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
                        isPhysicalSessionDenied(profile, canonicalSid)
                    ) {
                        return@withAttachedAuthoritySession
                    }
                    when (outcome) {
                        is SessionMutationOutcome.Applied -> {
                            serverQueueHeld[sessionKey] = false
                            serverQueueError.remove(sessionKey)
                        }
                        is SessionMutationOutcome.Conflict -> serverQueueError[sessionKey] = outcome.reason
                        is SessionMutationOutcome.Rejected -> serverQueueError[sessionKey] = outcome.reason
                        is SessionMutationOutcome.UnknownOutcome -> serverQueueError[sessionKey] = outcome.reason
                        is SessionMutationOutcome.ConfirmationRequired -> serverQueueError[sessionKey] = outcome.summary
                        SessionMutationOutcome.Unavailable -> {
                            serverQueueHeld[sessionKey] = false
                            onHint("暂时无法恢复队列")
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    serverQueueError[sessionKey] = "恢复队列失败，请重试"
                }
            } catch (error: Exception) {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    serverQueueError[sessionKey] = "恢复队列失败，请重试"
                }
            } finally {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    serverQueueResuming[sessionKey] = false
                }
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
        val callId = part.callId.takeIf { it.isNotBlank() } ?: return
        val messageId = findToolServerMessageId(session.displayHistory, part) ?: return
        if (!isProfileAllowed(profile) ||
            session.previewUnavailable ||
            isPhysicalSessionDenied(profile, sid) ||
            isPhysicalSessionDenied(profile, session.sessionId)
        ) {
            return
        }
        val sessionKey = session.key
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(sessionKey)
        trackSessionOwner(sessionKey, profile, session.sessionId)
        val existing = toolExpanded[sessionKey].orEmpty()
        if (existing[callId]?.loading == true) return

        fun putState(next: ToolFullOutputUiState) {
            val map = toolExpanded[sessionKey].orEmpty().toMutableMap()
            map[callId] = next
            toolExpanded[sessionKey] = map
        }

        putState(ToolFullOutputUiState(truncated = true, loading = true))
        scope.launch {
            try {
                when (val result = sessionControl.expandMessage(profile, sid, messageId, inlineImages = false)) {
                    is ExpandedMessageResult.Loaded -> {
                        if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) return@launch
                        putState(
                            ToolFullOutputUiState(
                                truncated = false,
                                fullText = result.message.content,
                                loading = false,
                            ),
                        )
                    }
                    ExpandedMessageResult.NotFound -> {
                        if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) return@launch
                        putState(
                            ToolFullOutputUiState(
                                truncated = true,
                                error = "该条完整输出在服务端已不可用",
                            ),
                        )
                    }
                    ExpandedMessageResult.Hidden -> {
                        if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) return@launch
                        putState(ToolFullOutputUiState(truncated = true, error = "该消息内容受限，暂不展开"))
                    }
                    ExpandedMessageResult.Unsupported -> {
                        if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) return@launch
                        putState(ToolFullOutputUiState(truncated = true, error = "当前服务端暂不支持展开完整输出"))
                    }
                    is ExpandedMessageResult.Denied -> {
                        if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) return@launch
                        putState(ToolFullOutputUiState(truncated = true, error = result.reason.ifBlank { "无权读取该条完整输出" }))
                    }
                    is ExpandedMessageResult.Failure -> {
                        if (!isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) return@launch
                        putState(
                            ToolFullOutputUiState(
                                truncated = true,
                                error = result.message,
                                tooLarge = "1 MiB" in result.message,
                            ),
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    putState(ToolFullOutputUiState(truncated = true, error = "加载失败"))
                }
            } catch (_: Exception) {
                if (isSessionAllowed(authGen, profile, epoch, sessionKey, sessionEpoch)) {
                    putState(ToolFullOutputUiState(truncated = true, error = "加载完整输出失败，请重试"))
                }
            }
        }
    }

    fun toggleSubagentThread(
        profile: String,
        parentSessionKey: String,
        subagent: Part.Subagent,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ) {
        if (!isProfileAllowed(profile)) return
        val childKey = subagent.childSessionId?.takeIf { it.isNotBlank() } ?: subagent.subagentId
        val cacheKey = subagentThreadCacheKey(accountKey, profile, parentSessionKey, childKey)
        val prev = subagentThreads[cacheKey] ?: SubagentThreadUiState()
        val opening = !prev.open
        subagentThreads[cacheKey] = prev.copy(open = opening)
        if (opening && prev.messages == null && !prev.loading) {
            loadSubagentThread(
                profile = profile,
                parentSessionKey = parentSessionKey,
                subagent = subagent,
                authGen = authGen,
                onUnauthorized = onUnauthorized,
            )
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
        val prev = subagentThreads[cacheKey] ?: SubagentThreadUiState(open = true)
        if (prev.loading || prev.denied || isPhysicalSessionDenied(profile, childId)) return
        val epoch = captureProfileEpoch(profile)
        val threadEpoch = subagentThreadEpochs[cacheKey] ?: 0L
        fun current() = isAllowedFor(authGen, profile, epoch) &&
            (subagentThreadEpochs[cacheKey] ?: 0L) == threadEpoch &&
            subagentThreads[cacheKey]?.denied == false && !isPhysicalSessionDenied(profile, childId)

        fun failure(outcome: SessionMessagesOutcome.Failure) {
            if (!current()) return
            val latest = subagentThreads[cacheKey] ?: return
            if (outcome.httpCode == 403 || outcome.httpCode == 404) {
                bumpSubagentThreadEpoch(cacheKey)
                clearSubagentScrollAnchor(profile, parentSessionKey, childId)
                val reason = outcome.message.ifBlank {
                    if (outcome.httpCode == 403) "当前账号无权读取该子任务记录" else "该子任务记录已不可用"
                }
                subagentThreads[cacheKey] = latest.copy(
                    messages = emptyList(), hasMore = false, loading = false, error = reason, denied = true,
                )
            } else {
                val error = if (latest.messages.isNullOrEmpty()) outcome.message.ifBlank { "暂时无法读取子任务记录" } else null
                subagentThreads[cacheKey] = latest.copy(loading = false, hasMore = true, error = error)
            }
        }
        subagentThreads[cacheKey] = prev.copy(open = true, loading = true, error = null)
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
        )

    private suspend fun verifyRewriteReply(
        session: SessionState,
        key: SessionWriteKey,
        targetId: Long,
        reply: DraftReply?,
        current: () -> Boolean,
    ): Boolean {
        if (reply == null) return true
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
        finishEdit: (Boolean) -> Unit = {},
    ) {
        val historyCurrent =
            !session.showingPreview &&
                session.forkPreview.isEmpty() &&
                session.historyRequest == null &&
                !session.replaceHistoryOnNextFetch &&
                (expectedHistoryFingerprint == null || session.appliedHistory == expectedHistoryFingerprint)
        if (session.sessionId.isNullOrBlank() ||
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
            session.messages.lastOrNull { it.serverId == targetId && it.role == "user" }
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
        val explicitIdsValid =
            if (verifiedTarget.attachmentNames.isEmpty()) {
                verifiedTarget.attachmentIds.none { it.isBlank() } &&
                    resolvedFiles.map { it.id } == verifiedTarget.attachmentIds
            } else {
                verifiedTarget.attachmentIds.size == verifiedTarget.attachmentNames.size &&
                    verifiedTarget.attachmentIds.none { it.isBlank() } &&
                    resolvedFiles.map { it.id } == verifiedTarget.attachmentIds
            }
        val effectiveAttachmentsReady =
            resolvedReady &&
                verifiedTarget.sameRewriteSource(targetMsg) &&
                explicitIdsValid
        if (!effectiveAttachmentsReady) {
            onHint("无法完整恢复原消息及附件，已取消回退")
            return finishEdit(false)
        }
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(session.key)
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
                    onPlainDesktop = { onHint("当前会话暂不支持编辑重发") },
                ) { handle ->
                    val canonicalSid = handle.attached.sessionId
                    val key = SessionWriteKey(accountKey, profile, canonicalSid)

                    fun replyCurrent() =
                        originalReply == null ||
                            supportsReply() &&
                            originalReply.matches(session.botProfile, session.sessionId) &&
                            originalReply.belongsToRewind(key, targetId) &&
                            isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) &&
                            !isPhysicalSessionDenied(profile, canonicalSid) &&
                            !session.previewUnavailable &&
                            !session.directoryViewOnly

                    fun targetCurrent() =
                        replyCurrent() &&
                            session.messages
                                .singleOrNull {
                                    it.serverId == targetId && it.role == "user"
                                }?.sameRewriteSource(verifiedTarget) == true
                    if (!verifyRewriteReply(session, key, targetId, originalReply, ::targetCurrent)) {
                        onHint(REWIND_REPLY_UNAVAILABLE)
                        return@withAttachedAuthoritySession
                    }
                    var confirmedNewHeadId: Long? = null
                    val outcome =
                        writeCoordinator.executeRewindAndResend(
                            key = key,
                            targetMessageId = targetId,
                            targetIsVisibleUserRow = isRewindableUserRow(verifiedTarget),
                            userVisibleDraft = newText.trim(),
                            attachmentIds = attachmentIds,
                            attachmentsReady = effectiveAttachmentsReady,
                            localFiles = resolvedFiles,
                            reply = originalReply,
                            fetchSnapshot = {
                                val snap = sessionControl.fetchMutationSnapshot(profile, canonicalSid)
                                if (!snap.exists) null else snap.runtimeRevision to snap.runtimeGeneration
                            },
                            sendRewind = { reqId, rev, gen, msgId ->
                                val reply =
                                    handle.connection.call(
                                        "session.mutate",
                                        JSONObject()
                                            .put("session_id", canonicalSid)
                                            .put("request_id", reqId)
                                            .put("expected_revision", rev)
                                            .put("expected_generation", gen)
                                            .put("operation", "rewind")
                                            .put("payload", JSONObject().put("target_message_id", msgId)),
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
                                parseRewindReceipt(reply, key)?.let { confirmedNewHeadId = it.newHeadId }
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
                                )
                            },
                            sendSubmit = { submissionId, draft, _, savedReply ->
                                if (savedReply != originalReply || !replyCurrent()) throw ApiException(REWIND_REPLY_UNAVAILABLE)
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
                    if (outcome !is SessionMutationOutcome.Applied && pendingRecoveryFor(session)?.rewoundConfirmed == true) {
                        onRewindConfirmed(targetId, confirmedNewHeadId)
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
                            it.targetMessageId == targetId && it.draftText == newText.trim() && it.reply == originalReply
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
        )
    }

    fun undoLastTurn(
        session: SessionState,
        profile: String,
        authGen: Int,
        onRewindConfirmed: (targetMessageId: Long, newHeadId: Long?) -> Unit = { _, _ -> },
        onReloadHistory: () -> Unit,
        onHint: (String) -> Unit,
        onUnauthorized: (Int) -> Unit,
        expectedHistoryFingerprint: TranscriptFingerprint? = null,
    ) {
        val historyCurrent =
            !session.showingPreview &&
                session.forkPreview.isEmpty() &&
                session.historyRequest == null &&
                !session.replaceHistoryOnNextFetch &&
                (expectedHistoryFingerprint == null || session.appliedHistory == expectedHistoryFingerprint)
        if (session.sessionId.isNullOrBlank() ||
            session.previewUnavailable ||
            !historyCurrent ||
            isPhysicalSessionDenied(profile, session.sessionId) ||
            isPhysicalSessionDenied(profile, session.storedSessionId)
        ) {
            return
        }
        val target = findLastRewindableUserMessage(session.messages)
        val targetId = target?.serverId?.takeIf { it > 0L }
        if (target == null || targetId == null) {
            onHint("当前没有可撤销的上一轮消息")
            return
        }
        val epoch = captureProfileEpoch(profile)
        val sessionEpoch = captureSessionEpoch(session.key)
        scope.launch {
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = true,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    onPlainDesktop = { onHint("当前会话暂不支持撤销") },
                ) { handle ->
                    val canonicalSid = handle.attached.sessionId
                    val key = SessionWriteKey(accountKey, profile, canonicalSid)
                    val outcome =
                        writeCoordinator.runSerializedMutation(
                            key = key,
                            allowIdempotentSatisfaction = false,
                            execute = {
                                val snap = sessionControl.fetchMutationSnapshot(profile, canonicalSid)
                                if (!snap.exists) {
                                    throw IllegalStateException("当前会话暂不支持撤销")
                                }
                                val reply =
                                    handle.connection.call(
                                        "session.mutate",
                                        JSONObject()
                                            .put("session_id", canonicalSid)
                                            .put("request_id", Api.newIdempotencyKey())
                                            .put("expected_revision", snap.runtimeRevision)
                                            .put("expected_generation", snap.runtimeGeneration)
                                            .put("operation", "rewind")
                                            .put("payload", JSONObject().put("target_message_id", targetId)),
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
                                                session.messages.singleOrNull { it.serverId == targetId }?.sameRewriteSource(
                                                    target,
                                                ) != true ||
                                                isPhysicalSessionDenied(profile, canonicalSid)
                                            ) {
                                                throw ApiException("当前会话已不可访问", 403)
                                            }
                                        },
                                    )
                                parseRewindReceipt(reply, key)
                                    ?: throw ApiException("历史回退回执缺少确认字段，请刷新核对", 502, maybeAccepted = true)
                            },
                            refreshOnce = {
                                onReloadHistory()
                                null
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
                            onRewindConfirmed(targetId, outcome.value.newHeadId)
                            val restoredText = target.plainText.trim()
                            if (restoredText.isNotEmpty() && session.input.isBlank()) {
                                session.input = restoredText
                            }
                            onReloadHistory()
                        }
                        is SessionMutationOutcome.Conflict -> onHint(outcome.reason)
                        is SessionMutationOutcome.Rejected -> onHint(outcome.reason)
                        is SessionMutationOutcome.UnknownOutcome -> onHint(outcome.reason)
                        is SessionMutationOutcome.ConfirmationRequired -> onHint(outcome.summary)
                        SessionMutationOutcome.Unavailable -> onHint("当前会话暂不支持撤销")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isAllowedFor(authGen, profile, epoch)) {
                    onHint("撤销失败")
                }
            } catch (error: Exception) {
                if (isAllowedFor(authGen, profile, epoch)) onHint("撤销失败")
            }
        }
    }

    fun restorePendingRecovery(
        session: SessionState,
        profile: String,
        authGen: Int,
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
        scope.launch {
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = true,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    onPlainDesktop = { onHint("当前会话暂不支持恢复重发") },
                ) { handle ->
                    val canonicalSid = handle.attached.sessionId
                    val key = SessionWriteKey(accountKey, profile, canonicalSid)
                    val initialRecovery = writeCoordinator.pendingRecovery(key)
                    if (initialRecovery != preflight || pendingRecoveryFor(session) != preflight) return@withAttachedAuthoritySession
                    val initialTargetId = preflight.targetMessageId

                    fun replyCurrent() =
                        preflight.reply == null ||
                            supportsReply() &&
                            preflight.reply.matches(session.botProfile, session.sessionId) &&
                            preflight.reply.belongsToRewind(key, initialTargetId) &&
                            isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) &&
                            !isPhysicalSessionDenied(profile, canonicalSid) &&
                            !session.previewUnavailable &&
                            !session.directoryViewOnly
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
                                        JSONObject()
                                            .put("session_id", canonicalSid)
                                            .put("request_id", reqId)
                                            .put("expected_revision", rev)
                                            .put("expected_generation", gen)
                                            .put("operation", "rewind")
                                            .put("payload", JSONObject().put("target_message_id", msgId)),
                                        beforeSend = {
                                            if (!replyCurrent() ||
                                                !isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) ||
                                                session.previewUnavailable ||
                                                isPhysicalSessionDenied(profile, canonicalSid)
                                            ) {
                                                throw ApiException("当前会话已不可访问", 403)
                                            }
                                        },
                                    )
                                parseRewindReceipt(reply, key)?.let { confirmedNewHeadId = it.newHeadId }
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
                                if (!ready) {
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
        onRewindConfirmed: (targetMessageId: Long, newHeadId: Long?) -> Unit = { _, _ -> },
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
        scope.launch {
            try {
                withAttachedAuthoritySession(
                    session = session,
                    profile = profile,
                    allowSessionControl = true,
                    authGen = authGen,
                    epoch = epoch,
                    sessionEpoch = sessionEpoch,
                    onPlainDesktop = { onHint("当前会话暂不支持核对回退进度") },
                ) { handle ->
                    val canonicalSid = handle.attached.sessionId
                    val key = SessionWriteKey(accountKey, profile, canonicalSid)
                    val initialRecovery = writeCoordinator.pendingRecovery(key)
                    val initialTargetId = initialRecovery?.targetMessageId ?: 0L
                    val outcome =
                        writeCoordinator.inspectPendingRewindProgress(
                            key = key,
                            verifyRewindApplied = { recovery ->
                                verifyRewindAppliedReadOnly(profile, canonicalSid, recovery.targetMessageId)
                            },
                            verifySubmittedTurn = { recovery ->
                                verifySubmittedTurnOnAuthority(session, handle, canonicalSid, recovery)
                            },
                        )
                    if (!isSessionAllowed(authGen, profile, epoch, session.key, sessionEpoch) ||
                        session.previewUnavailable ||
                        isPhysicalSessionDenied(profile, canonicalSid)
                    ) {
                        return@withAttachedAuthoritySession
                    }
                    rewindRecoveryRevision++
                    val updated = pendingRecoveryFor(session)
                    if (initialTargetId > 0L && initialRecovery?.rewoundConfirmed != true && updated?.rewoundConfirmed == true) {
                        onRewindConfirmed(initialTargetId, updated.rewoundNewHeadId)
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
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                } else if (isAllowedFor(authGen, profile, epoch)) {
                    onHint("核对进度失败，草稿已保留")
                }
            } catch (error: Exception) {
                if (isAllowedFor(authGen, profile, epoch)) onHint("核对进度失败，草稿已保留")
            }
        }
    }

    private suspend fun verifyRewindAppliedReadOnly(
        profile: String,
        canonicalSid: String,
        targetMessageId: Long,
    ): Boolean? {
        if (targetMessageId <= 0L) return null
        var offset = 0
        repeat(10) {
            when (val page = api.getSessionMessagesOutcome(canonicalSid, profile, limit = PAGE_SIZE, offset = offset)) {
                is SessionMessagesOutcome.Unauthorized -> throw ApiException("登录已过期", 401)
                is SessionMessagesOutcome.Failure -> {
                    if (page.httpCode == 403 || page.httpCode == 404) {
                        throw ApiException(page.message.ifBlank { "当前账号无权访问该会话" }, page.httpCode)
                    }
                    return null
                }
                is SessionMessagesOutcome.Success -> {
                    if (page.messages.any { it.serverId == targetMessageId }) {
                        return false
                    }
                    val oldestId = page.messages.mapNotNull { it.serverId }.minOrNull()
                    if (page.messages.isEmpty() || !page.hasMore || (oldestId != null && oldestId < targetMessageId)) {
                        return true
                    }
                    offset += page.messages.size
                }
            }
        }
        return null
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
            routinesInbox.markRead(item.profile, item.sessionId, read = true)
            if (isAllowedFor(authGen, item.profile, epoch)) {
                routinesSnapshots[item.profile] = routinesInbox.cachedSnapshot(item.profile)
            }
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
        profiles: List<String>,
        includeExternal: Boolean,
        authGen: Int,
        onUnauthorized: (Int) -> Unit,
    ): Result<List<RemoteSessionSearchHit>> {
        val authorized = profiles.toSet()
        val targets =
            if (profileFilter != null) {
                if (profileFilter in authorized) listOf(profileFilter) else emptyList()
            } else {
                profiles
            }
        if (targets.isEmpty()) return Result.success(emptyList())
        val allHits = mutableListOf<RemoteSessionSearchHit>()
        var firstError: Exception? = null
        var anySucceeded = false
        for (profile in targets) {
            if (!isAllowedFor(authGen, profile)) return Result.failure(CancellationException("登录状态已变化"))
            val epoch = captureProfileEpoch(profile)
            try {
                val hits =
                    sessionControl.searchSessions(
                        profile = profile,
                        query = query,
                        includeExternalSources = includeExternal,
                        authorizedProfiles = authorized,
                    )
                if (!isAllowedFor(authGen, profile, epoch)) continue
                allHits += hits
                anySucceeded = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    onUnauthorized(authGen)
                    return Result.failure(error)
                }
                if (firstError == null) firstError = error
            } catch (error: Exception) {
                if (firstError == null) firstError = error
            }
        }
        return if (anySucceeded) {
            Result.success(
                allHits
                    .distinctBy { "${it.profile}\u0000${it.sessionId}" }
                    .sortedByDescending { it.lastActiveAt },
            )
        } else {
            Result.failure(firstError ?: ApiException("云端搜索暂不可用"))
        }
    }

    suspend fun renameRemoteSession(
        item: SessionSidebarItem,
        newTitle: String,
        authGen: Int,
        onUpdated: (profile: String, physicalId: String, title: String) -> Unit,
        onUnauthorized: (Int) -> Unit,
    ): Result<Unit> {
        val (profile, physicalId) =
            resolveSidebarPhysicalSessionId(item)
                ?: return Result.failure(ApiException("此会话不支持云端重命名"))
        if (!isAllowedFor(authGen, profile) || isPhysicalSessionDenied(profile, physicalId)) {
            return Result.failure(ApiException("当前账号无权操作该 Bot 会话", 403))
        }
        val epoch = captureProfileEpoch(profile)
        val matchingSessionEpochs =
            sessionCanonicalIds
                .filter { (key, sid) -> sessionProfiles[key] == profile && sid == physicalId }
                .keys
                .associateWith(::captureSessionEpoch)
        val ensureCanWrite: () -> Unit = {
            if (!isAllowedFor(authGen, profile, epoch) ||
                isPhysicalSessionDenied(profile, physicalId) ||
                matchingSessionEpochs.any { (key, expected) -> !isSessionEpochCurrent(key, expected) }
            ) {
                throw ApiException("当前会话已不可访问", 403)
            }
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
                    if (!isAllowedFor(authGen, profile, epoch) ||
                        isPhysicalSessionDenied(profile, physicalId) ||
                        matchingSessionEpochs.any { (key, expected) -> !isSessionEpochCurrent(key, expected) }
                    ) {
                        return Result.failure(ApiException("登录状态已变化", 401))
                    }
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

    suspend fun deleteRemoteSession(
        item: SessionSidebarItem,
        authGen: Int,
        onDeleted: (profile: String, deletedIds: Set<String>) -> Unit,
        onUnauthorized: (Int) -> Unit,
    ): Result<Unit> {
        if (!assessSessionDelete(item, null).canDelete) return Result.failure(ApiException("所选会话暂不可删除"))
        val (profile, physicalId) =
            resolveSidebarPhysicalSessionId(item)
                ?: return Result.failure(ApiException("此会话不支持删除"))
        if (!isAllowedFor(authGen, profile) || isPhysicalSessionDenied(profile, physicalId)) {
            return Result.failure(ApiException("当前账号无权操作该 Bot 会话", 403))
        }
        val epoch = captureProfileEpoch(profile)
        val matchingSessionEpochs =
            sessionCanonicalIds
                .filter { (key, sid) -> sessionProfiles[key] == profile && sid == physicalId }
                .keys
                .associateWith(::captureSessionEpoch)
        val ensureCanWrite: () -> Unit = {
            if (!isAllowedFor(authGen, profile, epoch) ||
                isPhysicalSessionDenied(profile, physicalId) ||
                matchingSessionEpochs.any { (key, expected) -> !isSessionEpochCurrent(key, expected) }
            ) {
                throw ApiException("当前会话已不可访问", 403)
            }
        }
        return try {
            val outcome =
                sessionControl.deleteSession(
                    profile = profile,
                    physicalSessionId = physicalId,
                    knownPinned = item.cloudPinned,
                    pinnedDeleteConfirmed = true,
                    beforeSend = ensureCanWrite,
                )
            when (outcome) {
                is SessionMutationOutcome.Applied -> {
                    if (!isAllowedFor(authGen, profile, epoch) ||
                        isPhysicalSessionDenied(profile, physicalId) ||
                        matchingSessionEpochs.any { (key, expected) -> !isSessionEpochCurrent(key, expected) }
                    ) {
                        return Result.failure(ApiException("登录状态已变化", 401))
                    }
                    val deletedIds = outcome.value.deletedIds.ifEmpty { setOf(physicalId) }
                    forgetDeletedSessions(profile, deletedIds, authGen = authGen, onUnauthorized = onUnauthorized)
                    onDeleted(profile, deletedIds)
                    Result.success(Unit)
                }
                is SessionMutationOutcome.Conflict -> Result.failure(ApiException(outcome.reason, 409))
                is SessionMutationOutcome.Rejected -> Result.failure(ApiException(outcome.reason))
                is SessionMutationOutcome.UnknownOutcome -> Result.failure(ApiException(outcome.reason))
                is SessionMutationOutcome.ConfirmationRequired -> Result.failure(ApiException(outcome.summary))
                SessionMutationOutcome.Unavailable -> Result.failure(ApiException("当前服务端暂不支持删除会话"))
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
                        onHint(ControlIssue.Unsupported.reason)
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
                    onHint(issue.reason)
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
): Boolean {
    if (rewoundRevision == null || expectedGeneration == null || expectedGeneration < 0L) return true
    val fresh = sessionControl.fetchMutationSnapshot(profile, canonicalSid)
    if (!fresh.exists) return true
    if (fresh.runtimeRevision > rewoundRevision) return true
    if (fresh.runtimeGeneration != expectedGeneration) return true
    val info = connection.call("session.info", JSONObject().put("session_id", canonicalSid))
    if (info.optBoolean("running", false)) return true
    val pending = info.optJSONArray("pending")
    if (pending != null && pending.length() > 0) return true
    val liveGen = info.nativeInteger("execution_generation")
    if (liveGen != null && liveGen != expectedGeneration) return true
    when (val page = api.getSessionMessagesOutcome(canonicalSid, profile, limit = 1, offset = 0)) {
        is SessionMessagesOutcome.Unauthorized -> throw ApiException("登录已过期", 401)
        is SessionMessagesOutcome.Failure -> {
            if (page.httpCode == 403) {
                throw ApiException(page.message.ifBlank { "当前账号无权访问该会话" }, 403)
            }
            return true
        }
        is SessionMessagesOutcome.Success -> {
            val latestServerId = page.messages.mapNotNull { it.serverId }.maxOrNull()
            if (rewoundNewHeadId != null) {
                if (latestServerId != null && latestServerId > rewoundNewHeadId) return true
            } else if (page.messages.isNotEmpty()) {
                return true
            }
        }
    }
    return false
}
