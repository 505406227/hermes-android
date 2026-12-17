package app.hermes.android

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class ListeningSource(
    val profile: String? = null,
    val roomKey: String? = null,
    val session: String? = null,
    val jobId: String? = null,
    val runId: String? = null,
) {
    fun canonicalSessionKey(): String? {
        val raw = session?.takeIf(String::isNotBlank) ?: return null
        val effectiveProfile = profile ?: raw.sessionProfile()
        return profileSessionKey(effectiveProfile, raw.rawSessionId())
    }

    fun normalizedSession(): ListeningSource = canonicalSessionKey()?.let { copy(session = it) } ?: copy(session = null)
}

internal data class ListeningItem(
    val id: String,
    val title: String,
    val paragraphs: List<String>,
    val source: ListeningSource,
    val position: Int = 0,
    val messageKey: String? = null,
    val codeIndices: Set<Int> = emptySet(),
) {
    fun withoutCode(): ListeningItem? {
        if (codeIndices.isEmpty()) return this
        val prose = SpokenPassages(paragraphs, codeIndices).prose()
        val next = position - codeIndices.count { it < position }
        if (next !in prose.indices) return null
        return copy(paragraphs = prose, position = next, codeIndices = emptySet())
    }

    fun encode(): String =
        JSONObject()
            .put("title", title)
            .put("paragraphs", JSONArray(paragraphs))
            .put("profile", source.profile)
            .put("room", source.roomKey)
            .put("session", source.session)
            .put("job", source.jobId)
            .put("run", source.runId)
            .apply {
                if (codeIndices.isNotEmpty()) put("codeIndices", JSONArray(codeIndices))
                if (!messageKey.isNullOrBlank()) {
                    put("messageKey", messageKey)
                }
            }.toString()

    companion object {
        fun decode(
            id: String,
            raw: String,
            position: Int,
        ): ListeningItem? =
            runCatching {
                val json = JSONObject(raw)
                val list = json.getJSONArray("paragraphs")
                val texts = List(list.length()) { list.getString(it) }
                require(texts.isNotEmpty() && texts.all(String::isNotBlank))
                val code = if (json.has("codeIndices")) json.getJSONArray("codeIndices") else JSONArray()
                val indices = (0 until code.length()).mapTo(mutableSetOf()) { code.getInt(it) }
                require(indices.all { it in texts.indices })
                val source =
                    ListeningSource(
                        json.optString("profile").ifBlank { null },
                        json.optString("room").ifBlank { null },
                        json.optString("session").ifBlank { null },
                        json.optString("job").ifBlank { null },
                        json.optString("run").ifBlank { null },
                    )
                val messageKey = json.optString("messageKey").ifBlank { null }
                ListeningItem(
                    id = id,
                    title = json.getString("title"),
                    paragraphs = texts,
                    source = source,
                    position = position.coerceIn(texts.indices),
                    messageKey = messageKey,
                    codeIndices = indices,
                )
            }.getOrNull()
    }
}

internal data class ListeningReportAccess(
    val cache: WorkspaceReadCache,
    val revision: Long,
)

internal data class ListeningAccess(
    val directory: NativeProfileDirectory?,
    val verified: Boolean,
    val denied: Boolean,
    val rooms: Set<String>,
    val reports: Map<String?, ListeningReportAccess>,
) {
    fun allows(source: ListeningSource): Boolean {
        val job = source.jobId
        val run = source.runId
        if (job != null) {
            val cache = reports[source.profile]?.cache ?: return false
            if (if (run == null) cache.cannotReadRuns(job) else cache.cannotReadRun(job, run)) return false
        }
        return !denied &&
            (source.profile == null || directory != null) &&
            canDisplayBotProfile(source.profile, directory, verified, denied) &&
            (source.roomKey == null || source.roomKey in rooms)
    }
}

/** One authorization for one paragraph. Pausing and replaying the same row issues a new revision. */
internal class ServerSpeechRequest(
    private val account: String,
    val item: ListeningItem,
    val generation: Long,
    private val revision: Long,
    val options: VoiceOptions,
) {
    val text = item.paragraphs[item.position].trim()

    fun profileIfCurrent(owner: String = account): String? {
        if (account != owner ||
            revision != ListeningQueue.playbackRevision ||
            options.engine != ListeningTtsEngineMode.SERVER_TTS ||
            !options.samePlayback(ListeningQueue.voiceFor(item)) ||
            text.isBlank() ||
            text.length > SERVER_TTS_MAX_TEXT_CHARS
        ) {
            return null
        }
        return ListeningQueue.speechProfile(owner, generation, item)
    }
}

/** Activity and service commands all run on the main thread. Persist the cursor separately from reply text. */
internal object ListeningQueue {
    private var saved by mutableStateOf(emptyList<ListeningItem>())
    val items: List<ListeningItem> get() = saved.filter { allowed(it.source) }

    /** One visible preview or new reply. Never written to storage or mixed with the manual queue. */
    private data class BriefPlayback(
        val owner: Any,
        val item: ListeningItem,
        val route: HeadphoneRoute?,
        val onFailure: ((String) -> Unit)?,
    )

    private var brief by mutableStateOf<BriefPlayback?>(null)
    private val playbackHead get() = brief?.item ?: saved.firstOrNull()
    internal val currentItem get() = brief?.item ?: items.firstOrNull()
    internal val inBriefPlayback get() = brief != null
    internal val headphoneRoute get() = brief?.route
    internal val requiresHeadphones get() = headphoneRoute != null

    internal fun isBriefPlayback(owner: Any) = brief?.owner === owner

    val hasHeldItems: Boolean get() = saved.any { !allowed(it.source) }
    var playing by mutableStateOf(false)
        private set
    private var feedbackText by mutableStateOf("")
    var systemVoiceProblem by mutableStateOf(false)
        private set
    var message: String
        get() = feedbackText
        private set(value) {
            feedbackText = value
            systemVoiceProblem = false
        }
    var openPanel by mutableStateOf(false)
    private var accountKey by mutableStateOf<String?>(null)
    private var storage: SharedPreferences? = null
    private var deniedSessions by mutableStateOf(emptySet<String>())
    private var access by mutableStateOf<ListeningAccess?>(null)
    internal var generation = UUID.randomUUID().leastSignificantBits
        private set

    @Volatile internal var playbackRevision = 0L
        private set
    internal var service: ListeningService? = null
    internal val signedIn get() = accountKey != null

    internal fun acceptsGeneration(value: Long?) = signedIn && value == generation

    internal fun voiceFor(item: ListeningItem): VoiceOptions = voiceFor(item.source)

    internal fun voiceFor(source: ListeningSource): VoiceOptions =
        if (signedIn && accountKey == ListeningVoiceSettings.activeAccountKey) {
            ListeningVoiceSettings.effective(source.profile)
        } else {
            VoiceOptions()
        }

    internal fun serverRequest(
        item: ListeningItem,
        expectedGeneration: Long,
    ): ServerSpeechRequest? {
        val account = accountKey ?: return null
        if (item.position !in item.paragraphs.indices) return null
        return ServerSpeechRequest(account, item, expectedGeneration, playbackRevision, voiceFor(item))
            .takeIf { it.profileIfCurrent() != null }
    }

    /** Server synthesis may only use the Bot on the exact, currently playing item. */
    internal fun speechProfile(
        owner: String,
        expectedGeneration: Long,
        item: ListeningItem,
    ): String? {
        if (owner != accountKey || !acceptsGeneration(expectedGeneration) || !playing || currentItem != item) return null
        val profile = item.source.profile ?: return null
        val explicit = item.source.session?.sessionProfile()
        return profile.takeIf { (explicit == null || explicit == profile) && allowed(item.source) }
    }

    internal fun findReply(
        source: ListeningSource,
        messageKey: String,
        paragraphs: List<String>,
    ): ListeningItem? {
        if (paragraphs.isEmpty()) return null
        val expected = source.normalizedSession()
        return items.firstOrNull { item ->
            item.source.normalizedSession() == expected &&
                (item.messageKey == messageKey || item.messageKey == null && item.paragraphs == paragraphs)
        }
    }

    private fun preferences(
        context: Context,
        accountKey: String,
    ) = context.getSharedPreferences("mo.listening." + UUID.nameUUIDFromBytes(accountKey.toByteArray()), Context.MODE_PRIVATE)

    fun sync(
        context: Context,
        owner: String,
        grant: ListeningAccess,
    ) {
        if (accountKey != owner) {
            if (accountKey != null) openPanel = false
            pause()
            service?.finishPlayback()
            generation++
            val prefs = preferences(context, owner)
            storage = prefs
            accountKey = owner
            deniedSessions = prefs.getStringSet("denied", emptySet()).orEmpty().toSet()
            val ids = runCatching { JSONArray(prefs.getString("order", "[]")) }.getOrDefault(JSONArray())
            saved =
                (0 until ids.length())
                    .mapNotNull { index ->
                        val id = ids.optString(index)
                        prefs.getString("item:$id", null)?.let { ListeningItem.decode(id, it, prefs.getInt("position:$id", 0)) }
                    }.distinctBy { it.id }
            message = ""
        }
        access = grant
        omitSkippedCode()
        if (playing && playbackHead?.let { allowed(it.source) } != true) holdPlayback()
    }

    fun deactivate(owner: String) {
        if (accountKey != owner) return
        generation++
        pause()
        service?.finishPlayback()
        accountKey = null
        storage = null
        access = null
        saved = emptyList()
        deniedSessions = emptySet()
        message = ""
        openPanel = false
    }

    internal fun allowed(source: ListeningSource): Boolean {
        val sessionKey = source.canonicalSessionKey()
        return (sessionKey == null || sessionKey !in deniedSessions) && access?.allows(source) == true
    }

    fun forgetSession(
        owner: String,
        session: String,
    ) {
        if (accountKey != owner || session.isBlank()) return
        val activeItemId = currentItem?.id
        deniedSessions = deniedSessions + session
        storage?.edit { putStringSet("denied", deniedSessions) }
        val targetProfile = session.sessionProfile()
        val targetRawId = session.rawSessionId()
        val expired =
            saved.filter { item ->
                item.source.canonicalSessionKey() == session ||
                    (
                        item.source.session == null &&
                            targetRawId.isNotBlank() &&
                            item.source.profile == targetProfile &&
                            item.source.runId == targetRawId &&
                            !item.source.runId.startsWith("cron_output:")
                    )
            }
        removeAll(expired, "已移除不可访问的材料", activeItemId)
        if (expired.isEmpty() && playing && playbackHead?.let { allowed(it.source) } != true) {
            pause()
            service?.finishPlayback()
        }
    }

    fun forgetSessionForGeneration(
        expectedGeneration: Long,
        session: String,
    ) {
        val owner = accountKey ?: return
        if (!acceptsGeneration(expectedGeneration)) return
        forgetSession(owner, session)
    }

    fun forgetRoom(
        owner: String,
        key: String,
    ) {
        if (accountKey != owner) return
        val activeItemId = currentItem?.id
        access = access?.let { it.copy(rooms = it.rooms - key) }
        if (playing && brief?.item?.source?.roomKey == key) pause()
        removeAll(saved.filter { it.source.roomKey == key }, "已移除不可访问的材料", activeItemId)
    }

    fun confirmSession(
        owner: String,
        session: String,
    ) {
        if (accountKey != owner || session.isBlank() || session !in deniedSessions) return
        deniedSessions = deniedSessions - session
        storage?.edit { putStringSet("denied", deniedSessions) }
    }

    fun confirmSessionForGeneration(
        expectedGeneration: Long,
        session: String,
    ) {
        val owner = accountKey ?: return
        if (!acceptsGeneration(expectedGeneration)) return
        confirmSession(owner, session)
    }

    /** Removing code also remaps the resume position. A late parser or a restored queue uses the latest policy. */
    internal fun omitSkippedCode() {
        if (brief?.item?.let { it.codeIndices.isNotEmpty() && voiceFor(it).skipCode } == true) pause()
        val affected = saved.filter { it.codeIndices.isNotEmpty() && voiceFor(it).skipCode }
        if (affected.isEmpty()) return
        if (playbackHead in affected && playing) pause()
        val editor = storage?.edit()
        val ids = affected.mapTo(mutableSetOf()) { it.id }
        saved =
            saved.mapNotNull { item ->
                if (item.id !in ids) return@mapNotNull item
                val safe = item.withoutCode()
                if (safe == null) {
                    editor?.remove("item:" + item.id)?.remove("position:" + item.id)
                } else {
                    editor?.putString("item:" + item.id, safe.encode())?.putInt("position:" + item.id, safe.position)
                }
                safe
            }
        editor?.saveOrder()
    }

    fun add(
        source: ListeningSource,
        title: String,
        paragraphs: List<String>,
        messageKey: String? = null,
    ) = add(source, title, SpokenPassages(paragraphs), messageKey)

    fun add(
        source: ListeningSource,
        title: String,
        passages: SpokenPassages,
        messageKey: String? = null,
    ) {
        val canonicalSource = source.normalizedSession()
        if (!allowed(canonicalSource)) return
        val safe = if (voiceFor(source).skipCode && passages.codeIndices.isNotEmpty()) SpokenPassages(passages.prose()) else passages
        val paragraphs = safe.paragraphs
        val normalizedKey = messageKey?.trim()?.takeIf(String::isNotBlank)
        val alreadyQueued =
            saved.any { existing ->
                existing.source.normalizedSession() == canonicalSource &&
                    if (normalizedKey != null && !existing.messageKey.isNullOrBlank()) {
                        existing.messageKey == normalizedKey
                    } else {
                        existing.paragraphs == paragraphs
                    }
            }
        if (paragraphs.isEmpty()) {
            message = "这条内容没有可收听的正文"
        } else if (alreadyQueued) {
            message = "已在收听队列中"
        } else {
            val length = paragraphs.sumOf { it.length.toLong() }
            val retained = saved.sumOf { item -> item.paragraphs.sumOf { it.length.toLong() } }
            if (length + retained > 2_000_000L || saved.size >= 100) {
                message = "收听队列空间不足，请移除材料后重试"
            } else {
                val first = paragraphs.first().take(36)
                val item =
                    ListeningItem(
                        id = UUID.randomUUID().toString(),
                        title = title.ifBlank { first },
                        paragraphs = paragraphs,
                        codeIndices = safe.codeIndices,
                        source = canonicalSource,
                        messageKey = normalizedKey,
                    )
                saved = saved + item
                storage?.edit()?.putString("item:" + item.id, item.encode())?.saveOrder()
                message = ""
            }
        }
        openPanel = true
    }

    fun isPlayingItem(
        messageKey: String?,
        fallbackBody: String,
        fallbackTitle: String = "",
        source: ListeningSource? = null,
    ): Boolean {
        if (!playing) return false
        val active = currentItem ?: return false
        if (source != null && source.normalizedSession() != active.source.normalizedSession()) return false
        val normalizedKey = messageKey?.trim()?.takeIf(String::isNotBlank)
        val activeKey = active.messageKey?.trim()?.takeIf(String::isNotBlank)
        if (normalizedKey != null && activeKey != null) {
            return activeKey == normalizedKey
        }
        val cleanedParagraphs = spokenPassages(fallbackBody, skipCode = active.codeIndices.isEmpty()).paragraphs
        val trimmedTitle = fallbackTitle.trim()
        val cleanedTitle =
            trimmedTitle
                .takeIf(String::isNotBlank)
                ?.let { raw -> listeningParagraphs(raw).firstOrNull()?.take(36) ?: raw }
                .orEmpty()
        val activeCleanTitle =
            listeningParagraphs(active.title).firstOrNull()?.take(36) ?: active.title.trim()
        if (cleanedParagraphs.isNotEmpty()) {
            if (active.paragraphs != cleanedParagraphs) return false
            if (cleanedTitle.isNotEmpty() && activeCleanTitle.isNotEmpty()) {
                val firstHead = cleanedParagraphs.first().take(36)
                if (active.title != trimmedTitle &&
                    activeCleanTitle != cleanedTitle &&
                    activeCleanTitle != firstHead
                ) {
                    return false
                }
            }
            return true
        }
        return cleanedTitle.isNotEmpty() && (active.title == trimmedTitle || activeCleanTitle == cleanedTitle)
    }

    internal fun clearMessage(onlyIfContains: String? = null) {
        if (onlyIfContains == null || message.contains(onlyIfContains)) {
            message = ""
        }
    }

    private fun SharedPreferences.Editor.saveOrder() {
        putString("order", JSONArray(saved.map { it.id }).toString()).apply()
    }

    private fun removeAll(
        expired: List<ListeningItem>,
        feedback: String,
        activeItemId: String? = currentItem?.id,
    ) {
        if (expired.isEmpty()) return
        val removed = expired.mapTo(mutableSetOf()) { it.id }
        val stopsCurrent =
            playbackHead?.id in removed ||
                (activeItemId != null && activeItemId in removed)
        if (stopsCurrent) {
            pause()
            service?.finishPlayback()
        }
        saved = saved.filterNot { it.id in removed }
        if (playing && playbackHead?.let { allowed(it.source) } != true) {
            pause()
            service?.finishPlayback()
        }
        message = feedback
        val editor = storage?.edit() ?: return
        for (id in removed) editor.remove("item:$id").remove("position:$id")
        editor.saveOrder()
    }

    fun remove(item: ListeningItem) {
        removeAll(listOf(item), "已从收听队列移除")
    }

    // The recorder and the external recognizer share one microphone lease. It holds no Activity or draft.
    private var dictation: Any? = null

    internal fun beginDictation(token: Any): Boolean {
        if (dictation != null) return false
        dictation = token
        if (playing) pause()
        return true
    }

    internal fun endDictation(token: Any) {
        if (dictation === token) dictation = null
    }

    private fun playbackBlocked(): Boolean {
        if (dictation == null) return false
        message = "口述结束后可继续朗读"
        return true
    }

    // Manual taps and automatic reply playback have different permission checks. Neither
    // adds an entry to the persisted queue or starts a second message at the end.
    internal class MessageRequest(val generation: Long)

    private var pendingMessage: MessageRequest? = null

    internal fun requestMessage(): MessageRequest = MessageRequest(generation).also { pendingMessage = it }

    internal fun beginMessage(
        request: MessageRequest,
        source: ListeningSource,
        title: String,
        passages: SpokenPassages,
        messageKey: String?,
        onFailure: (String) -> Unit,
    ): Boolean {
        if (request !== pendingMessage || !acceptsGeneration(request.generation)) return false
        pendingMessage = null
        if (source.session?.sessionProfile()?.let { it != source.profile } == true || !allowed(source)) return false
        if (playbackBlocked()) {
            onFailure(message)
            return false
        }
        val content = if (voiceFor(source).skipCode && passages.codeIndices.isNotEmpty()) SpokenPassages(passages.prose()) else passages
        if (content.paragraphs.none(String::isNotBlank)) {
            onFailure("这条消息没有可朗读的正文")
            return false
        }
        val item =
            ListeningItem(
                id = UUID.randomUUID().toString(),
                title = title.ifBlank { content.paragraphs.first().take(36) },
                paragraphs = content.paragraphs,
                codeIndices = content.codeIndices,
                source = source.normalizedSession(),
                messageKey = messageKey?.trim()?.takeIf(String::isNotBlank),
            )
        if (playing) pause()
        brief = BriefPlayback(request, item, null, onFailure)
        playbackRevision++
        playing = true
        message = ""
        return true
    }

    internal fun playMessage(
        context: Context,
        request: MessageRequest,
        source: ListeningSource,
        title: String,
        passages: SpokenPassages,
        messageKey: String?,
        onFailure: (String) -> Unit,
    ) {
        if (beginMessage(request, source, title, passages, messageKey, onFailure)) {
            launchPlayback(context, checkNotNull(brief).item.id)
        }
    }

    internal fun beginBriefPlayback(
        account: String,
        expectedGeneration: Long,
        owner: Any,
        item: ListeningItem,
        onFailure: ((String) -> Unit)? = null,
    ): Boolean {
        if (account != accountKey ||
            account != ListeningVoiceSettings.activeAccountKey ||
            !acceptsGeneration(expectedGeneration) ||
            dictation != null ||
            playing ||
            inBriefPlayback ||
            item.position != 0 ||
            item.id.isBlank() ||
            item.paragraphs.none(String::isNotBlank) ||
            saved.any { it.id == item.id } ||
            !allowed(item.source)
        ) {
            return false
        }
        val voice = voiceFor(item)
        val source = item.source
        val isReply = source.session != null
        if (source.roomKey != null || source.jobId != null || source.runId != null) return false
        if (isReply && (voice.autoRead == AutoRead.Off || item.messageKey.isNullOrBlank())) return false
        if (voice.skipCode && item.codeIndices.isNotEmpty()) return false
        if (source.profile.isNullOrBlank() && (isReply || voice.engine == ListeningTtsEngineMode.SERVER_TTS)) return false
        if (isReply &&
            source.session
                .orEmpty()
                .rawSessionId()
                .isBlank()
        ) {
            return false
        }
        if (source.session?.sessionProfile()?.let { it != source.profile } == true) return false
        val route = if (isReply && voice.autoRead == AutoRead.Headphones) HeadphoneRoute() else null
        brief = BriefPlayback(owner, item, route, onFailure)
        playbackRevision++
        playing = true
        message = ""
        return true
    }

    internal fun playBriefly(
        context: Context,
        account: String,
        expectedGeneration: Long,
        owner: Any,
        item: ListeningItem,
        onFailure: ((String) -> Unit)? = null,
    ): Boolean {
        if (!beginBriefPlayback(account, expectedGeneration, owner, item, onFailure)) return false
        return launchPlayback(context, item.id)
    }

    internal fun endBriefPlayback(owner: Any) {
        if (isBriefPlayback(owner)) pause()
    }

    fun play(
        context: Context,
        id: String,
    ) {
        val item = items.find { it.id == id } ?: return
        if (playbackBlocked()) return
        if (inBriefPlayback) pause()
        promote(item)
        if (!resumeCurrent(id)) return
        launchPlayback(context, id)
    }

    private fun launchPlayback(
        context: Context,
        id: String,
    ): Boolean =
        try {
            val command = Intent(context, ListeningService::class.java).putExtra("item", id).putExtra(LISTENING_GENERATION, generation)
            ContextCompat.startForegroundService(context, command)
            true
        } catch (_: RuntimeException) {
            fail("暂时无法开始收听，请在 ${context.getString(R.string.app_name)} 内重试")
            false
        }

    internal fun resumeCurrent(id: String?): Boolean {
        if (inBriefPlayback) return false
        val current = items.firstOrNull() ?: return false
        if (current.id != id || playbackBlocked()) return false
        playbackRevision++
        promote(current)
        playing = true
        message = ""
        return true
    }

    private fun promote(item: ListeningItem) {
        if (saved.firstOrNull()?.id == item.id) return
        saved = listOf(item) + saved.filterNot { it.id == item.id }
        storage?.edit()?.saveOrder()
    }

    private fun holdPlayback() {
        pause()
        service?.finishPlayback()
        message = "已暂停，确认材料的访问权限后可继续收听"
    }

    fun pause() {
        pendingMessage = null
        playbackRevision++
        playing = false
        if (inBriefPlayback) {
            brief = null
            service?.finishPlayback()
        } else {
            service?.pausePlayback()
        }
    }

    internal fun fail(reason: String, systemVoice: Boolean = false) {
        playbackRevision++
        playing = false
        val onFailure = brief?.onFailure
        brief = null
        if (onFailure == null) {
            message = reason
            systemVoiceProblem = systemVoice
        }
        service?.finishPlayback()
        onFailure?.invoke(reason)
    }

    internal fun stopped(
        player: ListeningService,
        owner: Long?,
    ) {
        if (service === player) {
            service = null
            if (generation == owner) {
                playbackRevision++
                playing = false
                brief = null
            }
        }
    }

    internal fun completeParagraph(
        id: String,
        position: Int,
    ): Boolean {
        val current = playbackHead ?: return false
        if (!playing || current.id != id || current.position != position) return false
        if (!allowed(current.source)) {
            holdPlayback()
            return false
        }
        playbackRevision++
        val next = position + 1
        brief?.let { single ->
            if (next < current.paragraphs.size) {
                brief = single.copy(item = current.copy(position = next))
            } else {
                brief = null
                playing = false
            }
            return true
        }
        if (next < current.paragraphs.size) {
            saved = listOf(current.copy(position = next)) + saved.drop(1)
            storage?.edit { putInt("position:$id", next) }
        } else {
            saved = saved.drop(1)
            storage
                ?.edit()
                ?.remove("item:$id")
                ?.remove("position:$id")
                ?.saveOrder()
        }
        val nextItem = items.firstOrNull()
        if (nextItem == null) {
            playing = false
            message = if (saved.isEmpty()) "队列已听完" else "等待确认材料的访问权限"
        } else {
            promote(nextItem)
        }
        return true
    }
}
