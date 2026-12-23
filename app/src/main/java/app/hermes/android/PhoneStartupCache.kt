package app.hermes.android

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** An exact, previously selected private destination. Do not guess a recipient from recency. */
internal class PhoneResumeDestination(
    val bot: String,
    val slot: String,
    val session: SavedSession?,
    val editable: Boolean,
) {
    val historyKey = session?.let { profileSessionKey(bot, it.historySid ?: it.sid) }
    val aliases = listOfNotNull(session?.sid, session?.historySid, session?.confirmedSid)
        .map { profileSessionKey(bot, it.rawSessionId()) }.distinct()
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
): PhoneResumeDestination? {
    if (room != null) return null
    if (editor != null) {
        val bot = editor.sessionProfile() ?: initialBot ?: return null
        if (editor != newComposerSlot(editor.sessionProfile()) || bot !in allowedBots || directoryDenied(bot)) return null
        return PhoneResumeDestination(bot, if (initialBot == bot) "new" else newComposerSlot(bot), null, true)
    }
    val session = sessions.singleOrNull { it.localSlot == current } ?: return null
    val bot = session.botProfile ?: return null
    if (session.localArchive || bot !in allowedBots || directoryDenied(bot)) return null
    val writable = !shouldLockColdStartSessionViewOnly(session) && !session.directoryNeedsAttach &&
        !session.desktopUnconfirmed && !session.running && session.pendingText.isNullOrBlank()
    val selected = PhoneResumeDestination(bot, session.localSlot, session, writable)
    if (selected.aliases.any(physicalDenied)) return null
    return selected
}

private class PhoneStartupCache(
    private val context: Context,
    home: String,
) {
    private val storage = AccountStorageScope.forAccount(phoneOrigin, NativeAccountIdentity(home, "device"))
    private val profiles = BotProfileCache(context, storage.key)
    private val denied = context.accountPreferences("deniedPhysicalSessions", storage.key)
    private val directories = context.accountPreferences("sessionDirectoryAccess", storage.key)
    private val prefs = storage.chatPreferences(context)
    private val roomKey = "mo_current_room:${storage.key}"
    private val editorKey = "mo_current_editor:${storage.key}"
    private val editor = prefs.getString(editorKey, null)
    private val current = prefs.getString(KEY_CURRENT, null)
    private val index = prefs.getString(KEY_SESSIONS, null)
    private val drafts = ComposerDraftStore(context, storage)
    val destination = phoneResumeDestination(
        profiles.directory()?.profiles.orEmpty().toSet(),
        drafts.initialProfile,
        editor,
        prefs.getString(roomKey, null),
        current,
        readSavedSessionIndex(prefs).entries,
        directories::contains,
        denied::contains,
    )
    val draft = destination?.let { drafts.read(it.slot) }.orEmpty()
    val editable = destination?.let { it.editable && drafts.readRewrite(it.slot) == null } == true

    fun allowed(): Boolean {
        val target = destination ?: return false
        return !profiles.directoryDenied && !directories.contains(target.bot) && target.aliases.none(denied::contains) &&
            prefs.getString(editorKey, null) == editor && prefs.getString(KEY_CURRENT, null) == current &&
            prefs.getString(KEY_SESSIONS, null) == index && prefs.getString(roomKey, null) == null &&
            target.bot in profiles.directory()?.profiles.orEmpty()
    }

    /** Main-thread compare and write touches the visible text slot only, never a pending submission or queue. */
    fun replace(previous: String, next: String): Boolean =
        synchronized(prefs) {
            val target = destination ?: return false
            if (!editable || !allowed() || drafts.read(target.slot) != previous || drafts.readRewrite(target.slot) != null) return false
            if (editor != null && drafts.newSlot(target.bot) != target.slot) return false
            drafts.write(target.slot, next)
            true
        }

    suspend fun history(): Pair<List<ChatMsg>, Int>? {
        val target = destination ?: return null
        val key = target.historyKey ?: return null
        val search = LocalSessionSearch(context, storage.searchDatabaseName)
        val page = search.historyPreview(key) ?: return null
        val rows = mapHistory(page.messages).filter { it.role in setOf("user", "assistant") && it.plainText.isNotBlank() }
        if (rows.isEmpty() || !allowed()) return null
        val position = ChatReadingPositionStore(context.accountPreferences("readingPositions", storage.key), storage.key)
            .peekAny(target.bot, target.session?.historySid, target.session?.sid)
        val anchors = rows.map { ReadingRow(it.role, it.serverId, it.nativeAdmissionId, it.sentAt) }
        return rows to (findTranscriptAnchorIndex(anchors, position, null, null) ?: rows.lastIndex)
    }
}

@Composable
internal fun PhoneStartupPreview(
    home: String,
    active: () -> Boolean,
) {
    val context = LocalContext.current.applicationContext
    var cache by remember(home) { mutableStateOf<PhoneStartupCache?>(null) }
    var history by remember(home) { mutableStateOf<Pair<List<ChatMsg>, Int>?>(null) }
    LaunchedEffect(home) {
        try {
            val snapshot = withContext(Dispatchers.IO) {
                PhoneStartupCache(context, home).takeIf { it.allowed() }
            } ?: return@LaunchedEffect
            if (!active()) return@LaunchedEffect
            cache = snapshot
            val page = withContext(Dispatchers.IO) { snapshot.history() }
            if (active() && snapshot.allowed()) history = page else cache = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A corrupt or unavailable preview never prevents the verified account from opening.
        }
    }
    val preview = cache ?: return
    val target = preview.destination ?: return
    if (!active()) return
    var value by remember(preview) { mutableStateOf(preview.draft) }
    Column(
        Modifier.fillMaxWidth().testTag("local-cached"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            target.session?.title?.takeIf(String::isNotBlank) ?: target.bot,
            style = MaterialTheme.typography.titleMedium,
        )
        history?.let { (rows, anchor) ->
            val state = rememberLazyListState(initialFirstVisibleItemIndex = anchor)
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 260.dp).testTag("local-cached-history"),
                state = state,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(rows.size) { index ->
                    val row = rows[index]
                    val mine = row.role == "user"
                    val scheme = MaterialTheme.colorScheme
                    val spacing = HermesDesign.dimens.spacing
                    Box(
                        Modifier.fillMaxWidth(),
                        contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart,
                    ) {
                        val surface = if (mine) {
                            Modifier.widthIn(max = 300.dp)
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
        if (preview.editable) {
            OutlinedTextField(
                value = value,
                onValueChange = {
                    if (active() && preview.replace(value, it)) value = it else cache = null
                },
                modifier = Modifier.fillMaxWidth().testTag("local-cached-draft"),
                label = { Text("本机草稿 · ${target.bot}") },
                shape = MaterialTheme.shapes.large,
                maxLines = 6,
            )
        }
    }
}
