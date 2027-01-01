package app.hermes.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

/**
 * 工作区持久化协调器：拥有会话索引落盘、分叉隔离与草稿表读写。
 * 只持有 [prefs]、[accountKey] 与最小状态读取/回调接口，不持有 `ChatState`、`Activity` 或 `MutableState`。
 */
internal class WorkspacePersistenceCoordinator(
    private val prefs: SharedPreferences,
    private val accountKey: String,
    private val isLogged: () -> Boolean,
    private val isRestored: () -> Boolean,
    private val currentSession: () -> SessionState,
    private val composerSession: () -> SessionState,
    private val sessionOrder: () -> List<String>,
    private val sessions: () -> Map<String, SessionState>,
    private val saveReadingPosition: (SessionState) -> Unit,
    private val returningCheckpoints: () -> Set<ReturnedCheckpoint>,
    private val commitReturnedDraftsIfWaiting: (writeIndex: (SharedPreferences.Editor) -> Unit) -> Boolean?,
) {
    private val draftStorage = ChatPreferences.of(prefs)

    /** 内存里所有“有 sid”的会话 → 落盘条目（没有 sid 的草稿会话写不进去，由草稿槽位兜底） */
    fun memorySavedSessions(): List<SavedSession> = sessionRowsForPersist(sessionOrder(), sessions())

    /**
     * 落盘（v2），返回 **这次是否真的写了盘**（P1-4：调用方据此决定能不能删草稿槽位）。
     *
     * 两种语义（P0-1）：
     * - restore 已完成（或盘上本来没有列表）→ 用内存列表整表覆盖；
     * - restore 未完成且盘上已有条目（含旧单槽迁移条目）→ 读盘做并集：保留旧条目，把内存里带 sid 的条目
     *   按 Bot+sid 合并写回，并在同一次 Editor 提交里清理旧单槽键。
     */
    @SuppressLint("ApplySharedPref")
    fun persist(
        sync: Boolean = false,
        editComposer: ((SharedPreferences.Editor) -> Unit)? = null,
    ): Boolean {
        // 未登录（401 之后到重新验证之间）不落盘：内存里只剩空白会话，
        // 写回去会把待恢复的会话列表冲掉
        if (!isLogged()) return false
        saveReadingPosition(currentSession())
        val memory = memorySavedSessions()
        return draftStorage.withPreferenceWriter {
            val returning = returningCheckpoints()
            val snapshot = readSavedSessionIndex(prefs)
            val remaining =
                if (returning.isEmpty()) {
                    snapshot
                } else {
                    snapshot.copy(
                        displacedDrafts = snapshot.displacedDrafts.filterNot { it.displacedCheckpoint() in returning },
                        unplacedEdits = snapshot.unplacedEdits.filterNot { it.displacedCheckpoint() in returning },
                    )
                }
            val merged =
                persistPlan(
                    restored = isRestored(),
                    diskHasEntries = snapshot.diskHasEntries,
                    disk = snapshot.entries.withoutReturnedCheckpoints(returning),
                    memory = memory,
                    replacedDesktopRows = sessions().values.mapNotNullTo(mutableSetOf()) { it.replacedDesktopRow },
                ) ?: return@withPreferenceWriter false
            val curSid =
                currentSession().unmovedDraftSlot?.takeIf(String::isNotBlank)
                    ?: currentSession()
                        .sessionId
                        ?.takeIf { it.isNotBlank() }
                        ?.let { localSessionSlot(currentSession().botProfile, it, currentSession().placeholderSid) }

            fun writeIndex(e: SharedPreferences.Editor) {
                e.putString("mo_current_room:" + accountKey, currentSession().hostedRoomKey)
                e.putString(
                    "mo_current_editor:" + accountKey,
                    newComposerSlot(currentSession().botProfile).takeIf { currentSession() === composerSession() },
                )
                writeSavedSessionIndex(e, merged, remaining, draftStorage = draftStorage)
                // 并集写回时不拿“还没有 sid 的当前会话”去清掉磁盘上的当前指针
                if (curSid == null) {
                    if (shouldOverwriteSessionList(isRestored(), snapshot.diskHasEntries)) e.remove(KEY_CURRENT)
                } else {
                    e.putString(KEY_CURRENT, curSid)
                }
                editComposer?.invoke(e)
            }
            commitReturnedDraftsIfWaiting(::writeIndex)?.let { return@withPreferenceWriter it }
            val e = draftStorage.edit()
            writeIndex(e)
            if (sync) {
                return@withPreferenceWriter e.commit()
            }
            e.apply()
            return@withPreferenceWriter true
        }
    }

    fun quarantineForkSession(s: SessionState) {
        val wasQuarantined = s.forkQuarantined
        s.applyQuarantinedWritePolicy()
        if (!wasQuarantined) persist(sync = true)
    }

    // Before a SID is assigned this table may contain the only copy of each original message.
    fun loadDrafts(): List<PendingDraft> = readDraftTableWithout(prefs, "")

    /**
     * 草稿落盘（P2-8/P1-8）：createSession 还没有 sid 时 persist() 写不进任何会话条目，
     * 所以这条窗口单独用一个槽位，且用 commit() 同步落盘 —— 紧接着就是网络请求，
     * apply() 的异步窗口正好覆盖“请求发出后立刻被杀”的情形。
     * [slot] 唯一定位本次发送（用幂等键），clear 只清自己的槽位。
     */
    fun persistDraft(
        slot: String,
        text: String,
        key: String,
        native: Boolean = false,
        attachments: List<ComposerAttachment> = emptyList(),
        profile: String? = null,
        phonePrompt: String = "",
        phonePromptFingerprint: String? = null,
        phonePromptFirst: Boolean = false,
        fromQueue: Boolean = false,
        locationUse: PhoneLocationPrecision? = null,
        firstTurn: FirstTurnModel? = null,
        separateDraft: Boolean = false,
        onPersisted: ((PendingDraft) -> Unit)? = null,
        editComposer: ((SharedPreferences.Editor) -> Unit)? = null,
    ): Boolean {
        return draftStorage.withPreferenceWriter {
            val draft =
                PendingDraft(
                    text,
                    key,
                    System.currentTimeMillis(),
                    slot,
                    native,
                    attachments,
                    profile,
                    phonePrompt,
                    phonePromptFingerprint,
                    phonePromptFirst,
                    fromQueue,
                    locationUse,
                    firstTurn,
                    separateDraft,
                )
            val editor = draftStorage.edit()
            val written = editor.putDraftSlot(draftStorage, draft) ?: return@withPreferenceWriter false
            editComposer?.invoke(editor)
            val committed = editor.commit()
            if (committed) onPersisted?.invoke(written)
            committed
        }
    }

    @SuppressLint("ApplySharedPref")
    fun clearDraft(
        slot: String,
        expected: PendingDraft? = null,
    ): Unit =
        draftStorage.withPreferenceWriter<Unit> {
            if (!prefs.contains(KEY_DRAFT)) return@withPreferenceWriter
            val current = loadDrafts().singleOrNull { it.slot == slot } ?: return@withPreferenceWriter
            if (expected != null && current != expected) return@withPreferenceWriter
            val editor = draftStorage.edit()
            editor.removeMatchingDrafts(draftStorage, listOf(current))
            editor.commit()
        }

    /**
     * 只清“该槽位存的确实是这条文本”的槽位（P2）：防止同槽位已被新文本覆盖后，
     * 旧发送完成把新编辑的唯一持久副本删掉。
     */
    fun clearDraftIfText(
        slot: String,
        text: String,
    ) = prefs.withPreferenceWriter {
        val draft = loadDrafts().firstOrNull { it.slot == slot }
        if (draftSlotHoldsText(draft, text)) clearDraft(slot)
    }
}

internal fun branchPrefsFor(
    context: Context,
    prefs: SharedPreferences,
    accountKey: String,
    profile: String?,
): SharedPreferences =
    if (profile == null) {
        prefs
    } else {
        context.getSharedPreferences("mo.branches.$accountKey.$profile".replace('/', '_'), Context.MODE_PRIVATE)
    }

@Composable
internal fun rememberWorkspacePersistenceCoordinator(
    prefs: SharedPreferences,
    state: ChatState,
    accountKey: String,
    saveReadingPosition: (SessionState) -> Unit,
): WorkspacePersistenceCoordinator {
    val latestSaveReadingPosition by rememberUpdatedState(saveReadingPosition)
    return remember(prefs, state, accountKey) {
        WorkspacePersistenceCoordinator(
            prefs = prefs,
            accountKey = accountKey,
            isLogged = { state.logged },
            isRestored = { state.restored },
            currentSession = { state.current },
            composerSession = { state.composer },
            sessionOrder = { state.order },
            sessions = { state.sessions },
            saveReadingPosition = { latestSaveReadingPosition(it) },
            returningCheckpoints = state.returnedDrafts::returningCheckpoints,
            commitReturnedDraftsIfWaiting = { writeIndex ->
                if (state.returnedDrafts.waiting) {
                    state.returnedDrafts.commit(prefs, state.drafts, writeIndex)
                } else {
                    null
                }
            },
        )
    }
}
