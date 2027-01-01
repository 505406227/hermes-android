package app.hermes.android

import android.content.SharedPreferences
import android.content.res.Resources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Keep the original subscription until the first turn takes it. Some Desktop drafts only exist in memory. */
internal class PreparedProjectSession(
    val connection: NativeGatewayConnection,
    val attached: NativeAttachment,
    val start: ProjectOpening,
)

internal suspend fun ProjectPlacement.verify(
    owner: String,
    attached: NativeAttachment,
    control: SessionControlClient,
    guard: () -> Unit,
) {
    guard()
    if (path != null && attached.snapshot.optJSONObject("info")?.opt("cwd") != path) {
        throw ProjectOpeningError("工作目录与所选项目不符，原稿已保留")
    }
    if (!matches(owner, attached)) throw ProjectOpeningError("新会话的状态与项目不符，原稿已保留")
    if (attached.contract == NativeChatContract.PlainDesktop) return
    val snapshot =
        try {
            control.fetchMutationSnapshot(owner, attached.storedSessionId, beforeSend = guard)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (error is ApiException && error.httpCode in setOf(401, 403)) throw error
            null
        }
    guard()
    if (snapshot?.exists != true || snapshot.membership != ProjectMembership.Assigned(id)) {
        throw ProjectOpeningError("未核实新会话的项目归属，原稿已保留")
    }
}

/** No prompt, picture or instruction crosses the wire during these checks. */
internal suspend fun ProjectOpening.prepare(
    gateway: NativeGateway,
    control: SessionControlClient,
    prefs: SharedPreferences,
    profiles: BotProfileStore,
    withFiles: Boolean,
    resources: Resources,
    locale: HermesLocale,
    firstTurn: FirstTurnModel? = null,
    current: () -> Boolean,
    allowed: (NativeAttachment) -> Boolean,
): PreparedProjectSession {
    val owner = project.profile
    val guard = {
        if (gateway.authenticationGeneration != authentication ||
            runCatching { profiles.profileGrant(owner) }.getOrNull() != grant ||
            !current()
        ) {
            throw ProjectOpeningError("草稿、会话或权限已变化，请重新核对")
        }
    }
    guard()
    val records = mobileProjects(owner, gateway.callProfile(owner, "projects.list"))
    currentCoroutineContext().ensureActive()
    guard()
    if (!accepts(records.singleOrNull { it.id == project.id }?.record)) {
        throw ProjectOpeningError("项目目录已变化，请返回重新选择")
    }
    val connection = gateway.withProfile(owner).open(authentication)
    var retained = false
    try {
        guard()
        if (connection.contract == NativeChatContract.PlainDesktop) {
            if (withFiles) throw ProjectOpeningError("此聊天连接不支持附件上传，原稿已保留")
            val path = folder?.path ?: throw ProjectOpeningError("此连接需先为项目关联工作目录")
            val result = gateway.callProfile(owner, "projects.for_cwd", JSONObject().put("cwd", path))
            guard()
            if (result.opt("cwd") != path || result.optJSONObject("project")?.opt("id") != project.id) {
                throw ProjectOpeningError("此连接无法按目录识别所选项目，原稿已保留")
            }
        }
        currentCoroutineContext().ensureActive()
        val (attempt, fresh) =
            synchronized(prefs) {
                val prior = prefs.getString(reservation, null)
                val reserved = reserve(prefs, connection.contract, firstTurn, resources, locale)
                reserved to (prefs.getString(reservation, null) != prior)
            }
        val attached =
            try {
                attachNative(connection, attempt.session, attempt.request, project = this, firstTurn = firstTurn, beforeSend = guard)
            } catch (error: FirstTurnMismatch) {
                if (fresh) refused(prefs, attempt)
                throw error
            } catch (error: NativeGatewayRpcException) {
                if (error.code !in setOf(5001, -32603) && fresh) refused(prefs, attempt)
                throw error
            }
        // Bind the returned identity before the independent HTTP read (or a late editor change).
        // A retry with a known identity may resume it, but may not issue another create.
        if (gateway.authenticationGeneration == authentication) remember(prefs, attempt, attached)
        val check = {
            guard()
            if (!allowed(attached)) throw ProjectOpeningError("目标会话已存在或不可访问，原稿已保留")
        }
        placement.verify(owner, attached, control, check)
        verifyReservedModel(prefs, attempt, attached)
        currentCoroutineContext().ensureActive()
        check()
        retained = true
        return PreparedProjectSession(connection, attached, this)
    } finally {
        if (!retained) connection.close()
    }
}

/** A single SharedPreferences commit transfers the editor and consumes the confirmed receipt together. */
internal fun ChatState.admitProject(
    prefs: SharedPreferences,
    session: SessionState,
    ready: PreparedProjectSession,
    queue: ComposerQueue,
    draft: String,
    files: List<ComposerAttachment>,
    save: ((SharedPreferences.Editor) -> Unit) -> Boolean,
): Boolean {
    val start = ready.start
    val attachment = ready.attached
    val slot = localSessionSlot(start.project.profile, attachment.resumeSessionId, false)
    val store = drafts ?: ComposerDraftStore(prefs)
    val reservation = prefs.getString(start.reservation, null)
    if (reservation == null ||
        session.composerSlot != start.slot ||
        store.read(slot).isNotEmpty() ||
        store.readAttachments(slot).isNotEmpty() ||
        store.readQueue(slot) != ComposerQueue()
    ) {
        session.projectIssue = "目标会话已有草稿，请先核对项目会话"
        return false
    }
    val oldIndex =
        if (prefs is ChatPreferences) {
            prefs.peekRawStringNoQuarantine(KEY_SESSIONS)
        } else {
            try {
                prefs.getString(KEY_SESSIONS, null)
            } catch (_: ClassCastException) {
                null
            }
        }
    val oldCurrent = prefs.getString(KEY_CURRENT, null)
    session.useNativeAttachmentIdentity(attachment)
    session.sourceChannel = "local"
    order.add(session.key)
    val saved =
        save {
            it.remove(start.reservation)
            store.writeTo(it, start.slot, ComposerQueue(), "")
            store.writeTo(it, slot, queue, draft, files)
        }
    if (!saved) {
        // commit() can update the in-memory preferences even on failure.
        order.remove(session.key)
        session.sessionId = null
        session.storedSessionId = null
        session.sourceChannel = null
        val rollback =
            prefs
                .edit()
                .putString(start.reservation, reservation)
                .putString(KEY_SESSIONS, oldIndex)
                .putString(KEY_CURRENT, oldCurrent)
        store.writeTo(rollback, slot, ComposerQueue(), "")
        session.writeComposerCheckpoint(rollback, session.queue)
        rollback.apply()
        session.projectIssue = "发送记录未能保存，原稿已保留"
        return false
    }
    session.projectStart = null
    session.referenceTarget = ReferenceTarget(start.project.profile, start.project.id, attachment.storedSessionId)
    session.reloadDraftFromStore(slot = slot)
    session.projectIssue = null
    return true
}
