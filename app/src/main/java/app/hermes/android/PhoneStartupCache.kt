package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerChatBubbles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Single-use in-memory handoff from startup preview to the verified account workspace. */
internal data class PhoneStartupHandoff(
    val home: String,
    val accountKey: String,
    val bot: String,
    val slot: String,
    val sessionLocalSlot: String?,
    val draftText: String,
    val selection: TextRange?,
    val readingPosition: ChatReadingPosition? = null,
    val readingPositionChanged: Boolean = false,
    val editing: Boolean = false,
    val previewEpoch: String = "",
) {
    override fun toString() = "PhoneStartupHandoff(redacted)"
}

internal enum class PhoneStartupUnavailableReason {
    LOCKED,
    UNAUTHORIZED,
    NO_CACHE,
}

internal sealed interface PhoneStartupResolution {
    data class Ready(
        val destination: PhoneResumeDestination,
    ) : PhoneStartupResolution

    data class Unavailable(
        val reason: PhoneStartupUnavailableReason,
    ) : PhoneStartupResolution
}

/** Save only the local editor pointer. Never rewrite the session index or trigger pending recovery on stop. */
internal fun savePhoneStartupEditor(
    prefs: SharedPreferences,
    accountKey: String,
    drafts: ComposerDraftStore,
    editor: SessionState,
    previewEpoch: String,
) {
    val chat = ChatPreferences.of(prefs)
    chat.writing<Unit> {
        val bot = editor.botProfile ?: return@writing
        if (editor.sessionId != null ||
            editor.hostedRoomKey != null ||
            editor.stale ||
            editor.placeholderSid ||
            editor.previewUnavailable ||
            editor.directoryViewOnly ||
            editor.composerSlot != drafts.newSlot(bot) ||
            chat.contains("mo_current_room:$accountKey")
        ) {
            return@writing
        }
        val key = "mo_current_editor:$accountKey"
        val expected = newComposerSlot(bot)
        val owner = phonePreviewOwnerKey(editor.composerSlot)
        val ownerChanged = !chat.previewOwnerMatches(editor.composerSlot, previewEpoch)
        // A new permission may mark an empty editor. It cannot relabel someone else's existing text.
        if (ownerChanged && (editor.hasComposerDraft || drafts.read(editor.composerSlot).isNotEmpty())) return@writing
        if (ownerChanged || chat.getString(key, null) != expected) {
            chat
                .edit()
                .putString(key, expected)
                .putString(owner, previewEpoch)
                .remove(KEY_CURRENT)
                .apply()
        }
    }
}

private fun phonePreviewOwnerKey(slot: String) = "mo_phone_preview_owner:$slot"

private fun ChatPreferences.previewOwnerMatches(
    slot: String,
    expectedEpoch: String,
): Boolean {
    var corrupt = false
    val actual = peekRawStringNoQuarantine(phonePreviewOwnerKey(slot)) { corrupt = true }.orEmpty()
    return !corrupt && actual == expectedEpoch
}

/** Fail closed without removing the pending-verification fence when its stored type is corrupted. */
private fun readPendingPersonalAccessOrNull(prefs: SharedPreferences): Set<String>? =
    if (prefs is ChatPreferences) {
        prefs.peekRawStringSetOrFailClosed("pending")
    } else {
        try {
            prefs.getStringSet("pending", emptySet()).orEmpty()
        } catch (_: ClassCastException) {
            null
        }
    }

internal data class PhoneStartupPreviewHeader(
    val title: String,
    val subtitle: String,
)

internal fun phoneStartupPreviewHeader(
    sessionTitle: String?,
    botTitle: String,
    modelLabel: String?,
): PhoneStartupPreviewHeader {
    val cleanSession = sessionTitle?.takeIf(String::isNotBlank)
    val cleanBot = botTitle.trim().ifEmpty { "default" }
    val cleanModel = modelLabel?.trim()?.takeIf(String::isNotEmpty)
    val title = cleanSession ?: "新对话"
    val subtitle =
        buildList {
            if (cleanSession != cleanBot) add(cleanBot)
            if (cleanModel != null) {
                add(cleanModel)
            } else if (isEmpty() || cleanSession == null) {
                add("本机")
            }
        }.joinToString(" · ")
    return PhoneStartupPreviewHeader(title, subtitle)
}

internal fun phoneStartupPreviewStatus(readyForChat: Boolean): String = if (readyForChat) "草稿已保存" else "本地草稿 · 暂不可发送"

/**
 * Keep the preview editor in place once the user focuses it in the foreground (even before the
 * first character or IME animation), while still releasing cleanly on deliberate IME dismissal,
 * focus loss, backgrounding, or when untouched.
 */
internal fun isPhoneStartupPreviewEditing(
    editable: Boolean,
    foreground: Boolean,
    editorFocused: Boolean,
    imeVisible: Boolean,
    imeObservedWhileFocused: Boolean,
    hasPhysicalKeyboard: Boolean,
    composing: Boolean,
): Boolean {
    if (!editable || !foreground || !editorFocused) return false
    if (composing || imeVisible || hasPhysicalKeyboard) return true
    return !imeObservedWhileFocused
}

/**
 * Synchronously pre-bind the verified local phone destination before frame 0 renders so handoff
 * never flashes empty slot "new" or "保存草稿". Strictly read-only on disk and never grants send.
 */
internal fun prebindPhoneStartupDestination(
    context: Context,
    storage: AccountStorageScope,
    prefs: SharedPreferences,
    preferences: BotProfilePreferences,
    drafts: ComposerDraftStore,
    state: ChatState,
    liveDirectory: NativeProfileDirectory?,
    phoneLock: PhoneLock = AndroidPhoneLock(context),
): Boolean {
    if (!phoneLock.unlocked()) return false
    val chat = ChatPreferences.of(prefs)
    val key = storage.key
    val roomKey = "mo_current_room:$key"
    if (chat.contains(roomKey) || chat.contains(KEY_DRAFT)) return false

    val profilesCache = BotProfileCache(context, key)
    if (profilesCache.directoryDenied) return false
    val allowedDirectory = liveDirectory ?: profilesCache.directory() ?: return false
    val allowedBots = allowedDirectory.profiles.toSet()
    if (allowedBots.isEmpty()) return false
    val directories = context.accountPreferences("sessionDirectoryAccess", key)
    val groups = context.accountPreferences("groups", key)
    val saved = readSavedSessionIndex(chat)
    val savedEditor = chat.getString("mo_current_editor:$key", null)

    fun botPermitted(bot: String): Boolean {
        if (bot !in allowedBots || directories.contains(bot)) return false
        if (liveDirectory == null && !profilesCache.hasModelPreferenceReceipt(bot)) return false
        return true
    }

    if (savedEditor != null) {
        if (drafts.initialProfile == null && state.composer.hasComposerDraft) return false
        val editorProfile = savedEditor.sessionProfile()
        if (savedEditor != newComposerSlot(editorProfile)) return false
        val bot = editorProfile ?: drafts.initialProfile ?: return false
        if (!botPermitted(bot)) return false
        val slot = drafts.newSlot(bot)
        if (groups.contains("bind:$slot")) return false
        if (liveDirectory == null) {
            val epoch = profilesCache.phonePreviewEpoch(bot) ?: return false
            if (!chat.previewOwnerMatches(slot, epoch)) return false
        }
        state.newChatFor(bot, bindInitial = true)
        state.nextBot = preferences.selected()?.takeIf(::botPermitted)
            ?: allowedDirectory.defaultProfile.takeIf(::botPermitted)
        return state.composer.botProfile == bot && state.composer.composerSlot == slot
    }

    val current = chat.getString(KEY_CURRENT, null)?.takeIf { it.isNotBlank() }
    if (current != null && saved.entries.isNotEmpty()) {
        val denied = context.accountPreferences("deniedPhysicalSessions", key)
        val personal = context.accountPreferences("personalAccess", key)
        val pendingPersonal = readPendingPersonalAccessOrNull(personal) ?: return false
        val resolution =
            resolvePhoneStartupDestination(
                unlocked = true,
                directoryDeniedAll = false,
                allowedBots = allowedBots,
                hasReceipt = { bot -> liveDirectory != null || profilesCache.hasModelPreferenceReceipt(bot) },
                initialBot = drafts.initialProfile,
                newSlotForBot = drafts::newSlot,
                editor = null,
                room = null,
                current = current,
                sessions = saved.entries,
                directoryDenied = directories::contains,
                physicalDenied = denied::contains,
                personalPending = { it in pendingPersonal },
                groupBound = { groups.contains("bind:$it") },
            )
        val target = (resolution as? PhoneStartupResolution.Ready)?.destination ?: return false
        val item = target.session ?: return false
        if (item.hasLiveCheckpoint() ||
            !item.pendingText.isNullOrBlank() ||
            !item.createKey.isNullOrBlank() ||
            !item.unmovedDraftSlot.isNullOrBlank()
        ) {
            return false
        }
        if (liveDirectory == null) {
            val epoch = profilesCache.phonePreviewEpoch(target.bot) ?: return false
            if (!chat.previewOwnerMatches(target.slot, epoch)) return false
        }
        val session = state.trackSession(item.sid, item.botProfile, item.localArchive, exactSlotOnly = true)
        if (!item.title.isNullOrBlank()) session.title = item.title
        if (item.updatedAt > 0L) session.updatedAt = item.updatedAt
        if (session.confirmedRealSid == null) session.confirmedRealSid = item.confirmedSid
        if (session.storedSessionId == null) session.storedSessionId = item.historySid
        if (item.desktopUnconfirmed) session.desktopUnconfirmed = true
        if (item.directoryLegacy) session.directoryLegacy = true
        if (item.forkQuarantined) session.forkQuarantined = true
        if (item.archived) session.archivedKnown = true
        val itemUnknownSource =
            !isVerifiedDirectSource(item.sourceChannel) && !isExternalChannelSource(item.sourceChannel)
        val deterministicExternal = pickDeterministicExternalSource(session.sourceChannel, item.sourceChannel)
        if (deterministicExternal != null) {
            session.sourceChannel = deterministicExternal
        } else if (item.sourceUnverified || itemUnknownSource) {
            session.sourceChannel = null
        } else if (session.sourceChannel.isNullOrBlank()) {
            session.sourceChannel = item.sourceChannel?.trim()
        }
        if (item.legacyUnattachable) session.attachmentState = AttachmentState.Unattachable
        session.writePolicy =
            when {
                session.placeholderSid -> SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
                session.botProfile.isNullOrBlank() -> SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing)
                session.attachmentState == AttachmentState.Unattachable -> SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
                session.forkQuarantined -> SessionWritePolicy.PendingSourceVerification
                session.archivedKnown -> SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
                isExternalChannelSource(session.sourceChannel) ->
                    SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel, externalChannelDisplayLabel(session.sourceChannel))
                item.localArchive || item.sourceUnverified -> SessionWritePolicy.PendingSourceVerification
                isVerifiedDirectSource(session.sourceChannel) -> SessionWritePolicy.Writable
                else -> SessionWritePolicy.PendingSourceVerification
            }
        session.observedNative = item.observedNative
        if (!session.forkQuarantined) {
            val readingStore = ChatReadingPositionStore(context.accountPreferences("readingPositions", key), key)
            readingStore.peekAny(item.botProfile, item.historySid, item.sid)?.let { session.readingPosition = it }
        }
        state.currentKey = session.key
        return true
    }

    if (saved.diskHasEntries || saved.entries.isNotEmpty() || saved.hasLegacyKeys || current != null) {
        return false
    }
    if (drafts.initialProfile == null && state.composer.hasComposerDraft) return false
    val bot =
        if (liveDirectory != null) {
            (preferences.selected() ?: allowedDirectory.defaultProfile).takeIf(::botPermitted)
        } else {
            if (drafts.initialProfile != null || drafts.read("new").isNotEmpty()) return false
            val single = allowedDirectory.profiles.singleOrNull() ?: return false
            if (single != allowedDirectory.defaultProfile ||
                single != allowedDirectory.activeProfile ||
                profilesCache.phonePreviewEpoch(single) != "" ||
                !botPermitted(single)
            ) {
                return false
            }
            val selected = preferences.selected()
            if (selected != null && selected != single) return false
            if (LibraryArtifactIndex(context, key).sourceOwner(single) != "") return false
            val slot = newComposerSlot(single)
            if (drafts.read(slot).isBlank() || drafts.readRewrite(slot) != null) return false
            if (!chat.previewOwnerMatches(slot, "")) return false
            single
        } ?: return false
    val slot = drafts.newSlot(bot)
    if (groups.contains("bind:$slot")) return false
    state.restoreDefaultComposer(bot, hasSavedEditor = false, groupDraft = false)
    return state.composer.botProfile == bot
}

/** An exact, previously selected private destination. Do not guess a recipient from recency. */
internal class PhoneResumeDestination(
    val bot: String,
    val slot: String,
    val session: SavedSession?,
    val editable: Boolean,
) {
    // Keep all aliases for permission checks even when neither transcript can be trusted.
    val historySid = session?.takeUnless { it.forkQuarantined }?.let { it.historySid ?: it.sid }
    val historyKey = historySid?.let { profileSessionKey(bot, it) }
    val aliases =
        listOfNotNull(session?.sid, session?.historySid, session?.confirmedSid)
            .map { profileSessionKey(bot, it.rawSessionId()) }
            .distinct()
}

internal fun resolvePhoneStartupDestination(
    unlocked: Boolean,
    directoryDeniedAll: Boolean,
    allowedBots: Set<String>,
    hasReceipt: (String) -> Boolean,
    initialBot: String?,
    newSlotForBot: (String) -> String = { bot -> if (initialBot == bot) "new" else newComposerSlot(bot) },
    editor: String?,
    room: String?,
    current: String?,
    sessions: List<SavedSession>,
    directoryDenied: (String) -> Boolean,
    physicalDenied: (String) -> Boolean,
    personalPending: (String) -> Boolean = { false },
    groupBound: (String) -> Boolean = { false },
): PhoneStartupResolution {
    if (!unlocked) return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.LOCKED)
    if (directoryDeniedAll) return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.UNAUTHORIZED)
    if (room != null) return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.NO_CACHE)
    if (editor != null) {
        val editorProfile = editor.sessionProfile()
        if (editor != newComposerSlot(editorProfile)) {
            return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.NO_CACHE)
        }
        val bot =
            editorProfile ?: initialBot
                ?: return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.NO_CACHE)
        if (bot !in allowedBots || !hasReceipt(bot) || directoryDenied(bot)) {
            return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.UNAUTHORIZED)
        }
        val slot = newSlotForBot(bot)
        // A group being composed has a private editor slot until its first message is accepted.
        if (groupBound(slot)) return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.NO_CACHE)
        return PhoneStartupResolution.Ready(PhoneResumeDestination(bot, slot, null, true))
    }
    if (current.isNullOrBlank()) {
        return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.NO_CACHE)
    }
    val session =
        sessions.singleOrNull { it.localSlot == current }
            ?: return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.NO_CACHE)
    val bot =
        session.botProfile
            ?: return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.UNAUTHORIZED)
    if (session.localArchive) {
        return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.NO_CACHE)
    }
    if (bot !in allowedBots || !hasReceipt(bot) || directoryDenied(bot)) {
        return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.UNAUTHORIZED)
    }
    val writable =
        !session.legacyUnattachable &&
            !session.archived &&
            !session.forkQuarantined &&
            !session.sourceUnverified &&
            !isExternalChannelSource(session.sourceChannel) &&
            isVerifiedDirectSource(session.sourceChannel) &&
            !session.desktopUnconfirmed &&
            !session.running &&
            session.pendingText.isNullOrBlank()
    val selected = PhoneResumeDestination(bot, session.localSlot, session, writable)
    if (selected.aliases.any(physicalDenied) || selected.aliases.any(personalPending)) {
        return PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.UNAUTHORIZED)
    }
    return PhoneStartupResolution.Ready(selected)
}

internal fun phoneResumeDestination(
    allowedBots: Set<String>,
    initialBot: String?,
    editor: String?,
    room: String?,
    current: String?,
    sessions: List<SavedSession>,
    directoryDenied: (String) -> Boolean,
    physicalDenied: (String) -> Boolean,
): PhoneResumeDestination? =
    (
        resolvePhoneStartupDestination(
            unlocked = true,
            directoryDeniedAll = false,
            allowedBots = allowedBots,
            hasReceipt = { true },
            initialBot = initialBot,
            editor = editor,
            room = room,
            current = current,
            sessions = sessions,
            directoryDenied = directoryDenied,
            physicalDenied = physicalDenied,
        ) as? PhoneStartupResolution.Ready
    )?.destination

/** Independently revalidate the workspace owner, slot and exact draft text before applying selection or reading position. */
internal fun applyPhoneStartupHandoff(
    handoff: PhoneStartupHandoff,
    accountKey: String,
    current: SessionState,
    isComposer: Boolean,
    canDisplay: (String?) -> Boolean,
    sessionDenied: (SessionState) -> Boolean,
): Pair<Boolean, Boolean> {
    if (handoff.accountKey != accountKey ||
        !canDisplay(handoff.bot) ||
        sessionDenied(current) ||
        current.stale ||
        current.placeholderSid ||
        current.forkQuarantined ||
        current.previewUnavailable
    ) {
        return false to false
    }
    if (current.botProfile != handoff.bot || current.composerSlot != handoff.slot) {
        return false to false
    }
    val matchesDestination =
        if (handoff.sessionLocalSlot == null) {
            isComposer && current.sessionId == null && current.hostedRoomKey == null
        } else {
            !isComposer &&
                current.hostedRoomKey == null &&
                current.sessionId?.let { localSessionSlot(current.botProfile, it, current.placeholderSid) } == handoff.sessionLocalSlot
        }
    if (!matchesDestination) return false to false
    val selectionApplied =
        handoff.selection?.let { sel ->
            !current.directoryViewOnly &&
                current.rewriteText == null &&
                current.rewrite == null &&
                current.applyStartupSelection(handoff.draftText, sel)
        } == true
    val readingApplied =
        if (handoff.readingPositionChanged &&
            handoff.sessionLocalSlot != null &&
            current.sessionId != null
        ) {
            current.readingPosition = handoff.readingPosition
            true
        } else {
            false
        }
    return selectionApplied to readingApplied
}

/** Compose only visible messages. Use the same row identity and relative offset as the workspace. */
internal fun phoneHistoryAnchor(
    rows: List<ReadingRow>,
    position: ChatReadingPosition?,
): Pair<Int, Int> {
    val index = findTranscriptAnchorIndex(rows, position, null, null) ?: return rows.lastIndex.coerceAtLeast(0) to 0
    val mark = position?.candidates?.firstOrNull { it.part == null && it.row.matches(rows[index]) }
    val offset = if (position != null && mark != null) (position.scroll - mark.top).coerceAtLeast(0) else 0
    return index to offset
}

internal class PhoneStartupHistory(
    val rows: List<ChatMsg>,
    val anchors: List<ReadingRow>,
    val initialAnchorIndex: Int,
    val initialOffset: Int,
)

internal class PhoneStartupCache(
    private val context: Context,
    val home: String,
    private val phoneLock: PhoneLock = AndroidPhoneLock(context),
) {
    val storage = AccountStorageScope.forAccount(phoneOrigin, NativeAccountIdentity(home, "device"))
    private val profiles = BotProfileCache(context, storage.key)
    private val sameDirectory = profiles.captureDirectoryAccess()
    private val groups = context.accountPreferences("groups", storage.key)
    private val denied = context.accountPreferences("deniedPhysicalSessions", storage.key)
    private val directories = context.accountPreferences("sessionDirectoryAccess", storage.key)
    private val personal = context.accountPreferences("personalAccess", storage.key)
    private val readingStore = ChatReadingPositionStore(context.accountPreferences("readingPositions", storage.key), storage.key)
    private val prefs = ChatPreferences.of(storage.chatPreferences(context))
    private val roomKey = "mo_current_room:${storage.key}"
    private val editorKey = "mo_current_editor:${storage.key}"
    private val savedEditor = prefs.getString(editorKey, null)
    private val current = prefs.getString(KEY_CURRENT, null)
    private val saved = readSavedSessionIndex(prefs)
    private val index = prefs.getString(KEY_SESSIONS, null)
    private val drafts = ComposerDraftStore(context, storage)
    private val directory = profiles.directory()
    private val botPrefs by lazy { BotProfilePreferences(prefs, storage.key) }
    private val editor = savedEditor ?: firstPrivateEditor()

    /** Some first conversations saved an explicitly Bot-qualified draft without a current pointer.
     * Only the original, single, verified owner can recover that exact slot. Never infer from recency. */
    private fun firstPrivateEditor(): String? {
        if (current != null ||
            saved.diskHasEntries ||
            saved.hasLegacyKeys ||
            prefs.contains(roomKey) ||
            prefs.contains(KEY_DRAFT) ||
            drafts.initialProfile != null ||
            drafts.read("new").isNotEmpty()
        ) {
            return null
        }
        val roster = directory ?: return null
        val bot = roster.profiles.singleOrNull() ?: return null
        if (bot != roster.defaultProfile ||
            bot != roster.activeProfile ||
            profiles.phonePreviewEpoch(bot) != "" ||
            !profiles.hasModelPreferenceReceipt(bot) ||
            directories.contains(bot)
        ) {
            return null
        }
        val slot = newComposerSlot(bot)
        if (groupBound(slot) || drafts.read(slot).isBlank() || drafts.readRewrite(slot) != null) return null
        val selected = botPrefs.selected()
        if (selected != null && selected != bot) return null
        if (LibraryArtifactIndex(context, storage.key).sourceOwner(bot) != "") return null
        return slot
    }

    private fun groupBound(slot: String): Boolean = groups.contains("bind:$slot")

    private fun personalPending(key: String): Boolean = readPendingPersonalAccessOrNull(personal)?.contains(key) ?: true

    private val resolved =
        resolvePhoneStartupDestination(
            unlocked = phoneLock.unlocked(),
            directoryDeniedAll = profiles.directoryDenied,
            allowedBots = directory?.profiles.orEmpty().toSet(),
            hasReceipt = profiles::hasModelPreferenceReceipt,
            initialBot = drafts.initialProfile,
            newSlotForBot = drafts::newSlot,
            editor = editor,
            room = prefs.getString(roomKey, null),
            current = current,
            sessions = saved.entries,
            directoryDenied = directories::contains,
            physicalDenied = denied::contains,
            personalPending = ::personalPending,
            groupBound = ::groupBound,
        )
    private val candidate = (resolved as? PhoneStartupResolution.Ready)?.destination
    private val previewEpoch = candidate?.let { profiles.phonePreviewEpoch(it.bot) }
    val resolution =
        if (candidate != null && (previewEpoch == null || !prefs.previewOwnerMatches(candidate.slot, previewEpoch))) {
            PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.UNAUTHORIZED)
        } else {
            resolved
        }
    val destination: PhoneResumeDestination? = (resolution as? PhoneStartupResolution.Ready)?.destination
    val draft: String = destination?.let { drafts.read(it.slot) }.orEmpty()
    val editable: Boolean = destination?.let { it.editable && drafts.readRewrite(it.slot) == null } == true
    val cachedModel: String? =
        destination?.let {
            profiles
                .read(it.bot)
                ?.second
                ?.model
                ?.takeIf(String::isNotBlank)
        }
    val botLabel: String? =
        destination?.let {
            profiles
                .read(it.bot)
                ?.first
                ?.label
                ?.takeIf(String::isNotBlank)
        }

    /** Receipt files and roster parsing belong to the IO snapshot. UI actions use its revocation fence. */
    fun allowed(): Boolean {
        val target = destination ?: return false
        val pointer = prefs.getString(editorKey, null)
        return phoneLock.unlocked() &&
            sameDirectory() &&
            profiles.phonePreviewEpoch(target.bot) == previewEpoch &&
            previewEpoch != null &&
            prefs.previewOwnerMatches(target.slot, previewEpoch) &&
            !directories.contains(target.bot) &&
            target.aliases.none(denied::contains) &&
            target.aliases.none(::personalPending) &&
            (
                pointer == editor ||
                    savedEditor == null &&
                    pointer == null &&
                    !prefs.contains(KEY_DRAFT) &&
                    drafts.read("new").isEmpty() &&
                    botPrefs.selected()?.let { it == target.bot } != false
            ) &&
            prefs.getString(KEY_CURRENT, null) == current &&
            prefs.getString(KEY_SESSIONS, null) == index &&
            prefs.getString(roomKey, null) == null &&
            (editor == null || drafts.newSlot(target.bot) == target.slot && !groupBound(target.slot)) &&
            (!editable || drafts.readRewrite(target.slot) == null)
    }

    /** Also invalidate an idle screen. Hold strong references for the lifetime of the preview. */
    fun observeAccess(onInvalidated: () -> Unit): AutoCloseable {
        fun recheck() {
            if (!allowed()) onInvalidated()
        }
        val directory = profiles.observeDirectory(::recheck)
        val sources = listOf(denied, directories, personal, groups, prefs)
        val visibleDraft = "mo_composer_draft:${destination?.slot}"
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { source, key ->
                // A keystroke already checks access before writing. Every other change can invalidate the owner.
                if (source !== prefs || key != visibleDraft) recheck()
            }
        sources.forEach { it.registerOnSharedPreferenceChangeListener(listener) }
        recheck()
        return AutoCloseable {
            sources.forEach { it.unregisterOnSharedPreferenceChangeListener(listener) }
            directory.close()
        }
    }

    /** Main-thread compare and write touches the visible text slot only, never a pending submission or queue. */
    fun replace(
        previous: String,
        next: String,
    ): Boolean =
        prefs.writing {
            val target = destination ?: return@writing false
            if (!editable || !allowed() || drafts.read(target.slot) != previous || drafts.readRewrite(target.slot) != null) {
                return@writing false
            }
            drafts.write(target.slot, next)
            if (savedEditor == null && editor != null && !prefs.contains(editorKey)) {
                prefs.edit().putString(editorKey, editor).apply()
            }
            true
        }

    fun saveReadingPosition(position: ChatReadingPosition?): Boolean {
        val target = destination ?: return false
        val sid = target.historySid?.takeIf(String::isNotBlank) ?: return false
        if (!allowed()) return false
        readingStore.save(target.bot, sid, position)
        return true
    }

    fun handoff(
        text: String,
        selection: TextRange?,
        readingPosition: ChatReadingPosition?,
        readingPositionChanged: Boolean,
        editing: Boolean = false,
    ): PhoneStartupHandoff? {
        val target = destination ?: return null
        if (!allowed()) return null
        return PhoneStartupHandoff(
            home = home,
            accountKey = storage.key,
            bot = target.bot,
            slot = target.slot,
            sessionLocalSlot = target.session?.localSlot,
            draftText = text,
            selection = selection.takeIf { editable },
            readingPosition = readingPosition.takeIf { target.historyKey != null },
            readingPositionChanged = readingPositionChanged && target.historyKey != null,
            editing = editing && editable,
            previewEpoch = previewEpoch ?: return null,
        )
    }

    suspend fun history(): PhoneStartupHistory? {
        val target = destination ?: return null
        val key = target.historyKey ?: return null
        if (!allowed()) return null
        val search = LocalSessionSearch(context, storage.searchDatabaseName)
        val page = search.historyPreview(key) ?: return null
        val rows = mapHistory(page.messages).filter { it.role in setOf("user", "assistant") && it.plainText.isNotBlank() }
        if (rows.isEmpty() || !allowed()) return null
        val position = readingStore.peekAny(target.bot, target.session?.historySid, target.session?.sid)
        val anchors = rows.map { ReadingRow(it.role, it.serverId, it.nativeAdmissionId, it.sentAt) }
        val (anchor, offset) = phoneHistoryAnchor(anchors, position)
        return PhoneStartupHistory(rows, anchors, anchor, offset)
    }
}

@Composable
internal fun PhoneStartupPreview(
    home: String,
    configuredModel: String? = null,
    canSwitchRemote: Boolean = false,
    onSwitchRemote: (() -> Unit)? = null,
    questions: SharedContentInbox? = null,
    phoneLock: PhoneLock? = null,
    onHandoffChanged: (PhoneStartupHandoff?) -> Unit = {},
    authorized: (String) -> Boolean = { true },
    onEnterChat: (() -> Unit)? = null,
    fillHeight: Boolean = false,
    active: () -> Boolean,
) {
    val context = LocalContext.current.applicationContext
    val lock = phoneLock ?: remember(context) { AndroidPhoneLock(context) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentActive by rememberUpdatedState(active)
    val currentOnHandoff by rememberUpdatedState(onHandoffChanged)
    val currentAuthorized by rememberUpdatedState(authorized)
    val lifecycle = lifecycleOwner.lifecycle
    var foreground by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var unlocked by remember(home, lock) { mutableStateOf(lock.unlocked()) }
    var revision by remember(home, lock) { mutableIntStateOf(0) }
    var cache by remember(home, lock) { mutableStateOf<PhoneStartupCache?>(null) }
    var history by remember(home, lock) { mutableStateOf<PhoneStartupHistory?>(null) }
    var unavailable by remember(home, lock) { mutableStateOf<PhoneStartupUnavailableReason?>(null) }

    fun clear(reason: PhoneStartupUnavailableReason? = null) {
        cache = null
        history = null
        unavailable = reason
        currentOnHandoff(null)
    }

    fun deniedReason() =
        if (unlocked && lock.unlocked()) PhoneStartupUnavailableReason.UNAUTHORIZED else PhoneStartupUnavailableReason.LOCKED

    DisposableEffect(home, lock, lifecycle) {
        val watch =
            lock.observe {
                unlocked = false
                revision++
                clear(PhoneStartupUnavailableReason.LOCKED)
            }
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                        if (foreground) {
                            foreground = false
                            revision++
                            clear()
                        }
                    }
                    Lifecycle.Event.ON_RESUME -> {
                        // Reread receipts even when returning without a screen-off broadcast.
                        unlocked = lock.unlocked()
                        foreground = true
                    }
                    else -> Unit
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            watch.close()
            lifecycle.removeObserver(observer)
            if (!currentActive()) currentOnHandoff(null)
        }
    }
    val isActive = active()
    LaunchedEffect(home, lock, revision, foreground, unlocked, isActive) {
        if (!foreground || !isActive || !unlocked) {
            clear(if (!unlocked) PhoneStartupUnavailableReason.LOCKED else null)
            return@LaunchedEffect
        }
        val started = revision

        fun current() = started == revision && currentActive() && foreground && unlocked
        try {
            val loaded =
                withContext(Dispatchers.IO) {
                    val snapshot = PhoneStartupCache(context, home, lock)
                    val resolution = snapshot.resolution
                    if (resolution is PhoneStartupResolution.Unavailable) {
                        return@withContext Triple(snapshot, null, resolution.reason)
                    }
                    val page = snapshot.history()
                    Triple(snapshot, page, null)
                }
            if (!current()) return@LaunchedEffect
            val (snapshot, page, reason) = loaded
            if (reason != null) {
                clear(reason)
                return@LaunchedEffect
            }
            val bot = checkNotNull(snapshot.destination).bot
            if (!currentAuthorized(bot) || !snapshot.allowed()) {
                clear(deniedReason())
                return@LaunchedEffect
            }
            unavailable = null
            cache = snapshot
            history = page
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A damaged preview must never prevent the verified account from opening.
            if (current()) clear(PhoneStartupUnavailableReason.NO_CACHE)
        }
    }

    if (!isActive || !foreground) return
    val preview = cache
    val target = preview?.destination
    val revoked = target != null && !authorized(target.bot)
    if (preview == null || target == null || revoked) {
        if (revoked) LaunchedEffect(preview) { if (cache === preview) clear(deniedReason()) }
        val reason = if (revoked) PhoneStartupUnavailableReason.UNAUTHORIZED else unavailable
        if (reason == PhoneStartupUnavailableReason.LOCKED) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(
                    Modifier.fillMaxWidth().testTag("local-cached-locked").padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("设备已锁定", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "解锁后才会显示本机草稿和历史记录。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (canSwitchRemote && onSwitchRemote != null) {
                        TextButton(
                            onClick = onSwitchRemote,
                            modifier = Modifier.testTag("local-switch-remote"),
                        ) {
                            Text("切到远端")
                        }
                    }
                }
            }
            return
        }
        val tag =
            when (reason) {
                PhoneStartupUnavailableReason.UNAUTHORIZED -> "local-cached-unavailable"
                PhoneStartupUnavailableReason.NO_CACHE -> "local-cached-empty"
                null -> "local-cached-loading"
            }
        Column(
            modifier =
                (if (fillHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth())
                    .testTag(tag),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesShimmerBox(modifier = Modifier.size(34.dp), shape = CircleShape)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.42f).height(14.dp), shape = RoundedCornerShape(6.dp))
                    HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.28f).height(10.dp), shape = RoundedCornerShape(6.dp))
                }
            }
            if (fillHeight) {
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    HermesShimmerChatBubbles(modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.weight(1f))
                }
            } else {
                HermesShimmerChatBubbles(modifier = Modifier.fillMaxWidth())
            }
            HermesShimmerBox(
                modifier = Modifier.fillMaxWidth().height(76.dp),
                shape = RoundedCornerShape(HermesDesign.dimens.radii.composer),
            )
            if (canSwitchRemote && onSwitchRemote != null) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    TextButton(
                        onClick = onSwitchRemote,
                        modifier = Modifier.heightIn(min = HandTarget).testTag("local-switch-remote"),
                    ) {
                        Text("切到远端")
                    }
                }
            }
            if (reason != null && unlocked && questions != null) {
                FirstQuestion(questions)
            }
        }
        return
    }

    val botTitle = preview.botLabel ?: target.bot
    val modelLabel = preview.cachedModel ?: configuredModel?.takeIf(String::isNotBlank)
    var fieldValue by remember(preview) {
        mutableStateOf(TextFieldValue(preview.draft, TextRange(preview.draft.length)))
    }
    var userTouchedSelection by remember(preview) { mutableStateOf(false) }
    var capturedReading by remember(preview) { mutableStateOf<ChatReadingPosition?>(null) }
    var readingChanged by remember(preview) { mutableStateOf(false) }

    var editorFocused by remember(preview) { mutableStateOf(false) }
    var imeObservedWhileFocused by remember(preview) { mutableStateOf(false) }
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val keyboard = LocalConfiguration.current
    val hasPhysicalKeyboard =
        keyboard.keyboard == Configuration.KEYBOARD_QWERTY &&
            keyboard.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
    val currentImeVisible by rememberUpdatedState(imeVisible)
    val currentPhysicalKeyboard by rememberUpdatedState(hasPhysicalKeyboard)
    LaunchedEffect(preview, editorFocused, imeVisible) {
        if (!editorFocused) {
            imeObservedWhileFocused = false
        } else if (imeVisible) {
            imeObservedWhileFocused = true
        }
    }

    fun isEditing() =
        isPhoneStartupPreviewEditing(
            editable = preview.editable,
            foreground = foreground,
            editorFocused = editorFocused,
            imeVisible = currentImeVisible,
            imeObservedWhileFocused = imeObservedWhileFocused,
            hasPhysicalKeyboard = currentPhysicalKeyboard,
            composing = fieldValue.composition != null,
        )

    fun visible() = cache === preview && foreground && unlocked && currentActive() && currentAuthorized(target.bot)

    fun invalidatePreview() {
        if (cache === preview) clear(deniedReason())
    }

    fun publishHandoff() {
        if (!visible()) return
        val activeEditing = isEditing()
        val selection = fieldValue.selection.takeIf { preview.editable && (userTouchedSelection || activeEditing) }
        currentOnHandoff(
            if (selection != null || readingChanged) {
                preview.handoff(
                    text = fieldValue.text,
                    selection = selection,
                    readingPosition = capturedReading,
                    readingPositionChanged = readingChanged,
                    editing = activeEditing && selection != null,
                )
            } else {
                null
            },
        )
    }

    // Do not replace a focused editor or composing IME. A deliberate keyboard dismissal ends the edit.
    val editingNow = isEditing()
    LaunchedEffect(preview, editingNow) {
        if (userTouchedSelection || editingNow || readingChanged) {
            publishHandoff()
        } else if (visible()) {
            currentOnHandoff(null)
        }
    }
    LaunchedEffect(preview, readingChanged, capturedReading) {
        if (!readingChanged) return@LaunchedEffect
        publishHandoff()
        delay(250L)
        if (visible()) preview.saveReadingPosition(capturedReading)
    }
    DisposableEffect(preview) {
        val observer = preview.observeAccess(::invalidatePreview)
        onDispose {
            observer.close()
            if (readingChanged && visible()) preview.saveReadingPosition(capturedReading)
        }
    }

    val scheme = MaterialTheme.colorScheme
    val header = phoneStartupPreviewHeader(target.session?.title, botTitle, modelLabel)
    val statusText = phoneStartupPreviewStatus(readyForChat = onEnterChat != null)
    val composerShape = RoundedCornerShape(HermesDesign.dimens.radii.composer)

    Column(
        (if (fillHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth()).testTag("local-cached"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(scheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                HermesIconGlyph(
                    icon = HermesIcon.Bot,
                    contentDescription = null,
                    size = 18.dp,
                    tint = scheme.primary,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    header.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    header.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val activeHistory = history
        if (activeHistory != null) {
            val page = activeHistory
            val list = remember(preview, page) { LazyListState(page.initialAnchorIndex, page.initialOffset) }
            val scrollConnection =
                remember(preview, page, list) {
                    object : NestedScrollConnection {
                        private var touched = false

                        override fun onPostScroll(
                            consumed: Offset,
                            available: Offset,
                            source: NestedScrollSource,
                        ): Offset {
                            if (consumed.y == 0f) return Offset.Zero
                            if (source == NestedScrollSource.UserInput) touched = true
                            if (!touched) return Offset.Zero
                            val info = list.layoutInfo
                            val marks =
                                info.visibleItemsInfo.map { item ->
                                    ReadingMark(page.anchors[item.index], null, item.offset, item.size)
                                }
                            val position = captureReadingPosition(marks, 0, info.viewportEndOffset)
                            if (position == null && list.canScrollForward) return Offset.Zero
                            capturedReading = if (list.canScrollForward) position else null
                            readingChanged = true
                            return Offset.Zero
                        }
                    }
                }
            ReadingDensity {
                LazyColumn(
                    modifier =
                        (if (fillHeight) Modifier.fillMaxWidth().weight(1f) else Modifier.fillMaxWidth().heightIn(max = 260.dp))
                            .testTag("local-cached-history")
                            .nestedScroll(scrollConnection),
                    state = list,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(page.rows.size) { index ->
                        val row = page.rows[index]
                        val mine = row.role == "user"
                        val spacing = HermesDesign.dimens.spacing
                        val bubbleMaxWidth = if (LocalDensity.current.fontScale >= 1.3f) 600.dp else 480.dp
                        Box(
                            Modifier.fillMaxWidth(),
                            contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart,
                        ) {
                            val surface =
                                if (mine) {
                                    Modifier
                                        .widthIn(max = bubbleMaxWidth)
                                        .clip(userMessageShape(row.interjectionLabel == INTERJECT_LABEL))
                                        .background(scheme.primaryContainer)
                                        .padding(horizontal = spacing.bubbleHorizontal, vertical = spacing.bubbleVertical)
                                } else {
                                    Modifier.assistantReadingSurface()
                                }
                            Text(
                                row.plainText,
                                modifier = surface.semantics { stateDescription = if (mine) "我" else "Hermes" },
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (mine) scheme.onPrimaryContainer else scheme.onSurface,
                            )
                        }
                    }
                }
            }
        } else if (fillHeight) {
            Spacer(Modifier.weight(1f))
        }
        if (preview.editable) {
            val messageScale = LocalHermesAppearance.current.readingSize.factor
            val bodyStyle = MaterialTheme.typography.bodyMedium
            val inputStyle =
                bodyStyle.copy(
                    color = scheme.onSurface,
                    fontSize = bodyStyle.fontSize * messageScale,
                    lineHeight = bodyStyle.lineHeight * messageScale,
                    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
                )
            Surface(
                shape = composerShape,
                color = scheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 12.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BasicTextField(
                        value = fieldValue,
                        onValueChange = { next ->
                            if (!visible()) {
                                invalidatePreview()
                                return@BasicTextField
                            }
                            if (next.text != fieldValue.text) {
                                if (preview.replace(fieldValue.text, next.text)) {
                                    fieldValue = next
                                    userTouchedSelection = true
                                    publishHandoff()
                                } else {
                                    invalidatePreview()
                                }
                            } else if (preview.allowed()) {
                                fieldValue = next
                                userTouchedSelection = true
                                publishHandoff()
                            } else {
                                invalidatePreview()
                            }
                        },
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 46.dp)
                                .testTag("local-cached-draft")
                                .onFocusChanged {
                                    editorFocused = it.isFocused
                                    if (!it.isFocused) imeObservedWhileFocused = false
                                },
                        textStyle = inputStyle,
                        cursorBrush = SolidColor(scheme.primary),
                        maxLines = 6,
                        decorationBox = { inner ->
                            Box(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                if (fieldValue.text.isEmpty()) {
                                    Text("输入草稿", style = inputStyle, color = scheme.onSurfaceVariant)
                                }
                                inner()
                            }
                        },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = statusText,
                            modifier = Modifier.weight(1f).testTag("local-cached-status"),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (onEnterChat != null) scheme.primary else scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (onEnterChat != null) {
                            Button(
                                onClick = onEnterChat,
                                shape = CircleShape,
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
                                modifier = Modifier.heightIn(min = 48.dp).testTag("local-enter-chat"),
                            ) {
                                Text("进入对话", maxLines = 1)
                            }
                        }
                    }
                }
            }
        } else {
            Surface(
                shape = composerShape,
                color = scheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HermesIconGlyph(
                        icon = HermesIcon.Lock,
                        contentDescription = null,
                        size = 16.dp,
                        tint = scheme.onSurfaceVariant,
                    )
                    Text(
                        "当前会话暂不可编辑，就绪后可继续查看。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
