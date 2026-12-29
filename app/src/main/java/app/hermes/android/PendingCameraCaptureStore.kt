package app.hermes.android

import android.content.SharedPreferences
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

internal const val KEY_PENDING_CAMERA_CAPTURES = "mo_pending_camera_captures_v1"

internal enum class PendingCaptureStatus {
    LAUNCHED,
    CAPTURED_PENDING,
    FAILED_RETRYABLE,
}

internal data class PendingCameraCapture(
    val requestId: String,
    val captureUri: String,
    val targetSlot: String,
    val botProfile: String?,
    val sessionId: String?,
    val hostedRoomKey: String?,
    val stagedAttachment: ComposerAttachment? = null,
    val status: PendingCaptureStatus = PendingCaptureStatus.LAUNCHED,
    val failureReason: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val accountKey: String? = null,
) {
    fun matchesAccount(expectedAccountKey: String?): Boolean =
        when {
            accountKey == null -> expectedAccountKey == null
            else -> accountKey == expectedAccountKey
        }

    fun matchesDraft(target: SessionState): Boolean =
        target.composerSlot == targetSlot &&
            target.botProfile == botProfile &&
            target.historySessionId == sessionId &&
            target.hostedRoomKey == hostedRoomKey

    fun toJson(): JSONObject =
        JSONObject().apply {
            put("requestId", requestId)
            put("captureUri", captureUri)
            put("targetSlot", targetSlot)
            botProfile?.let { put("botProfile", it) }
            sessionId?.let { put("sessionId", it) }
            hostedRoomKey?.let { put("hostedRoomKey", it) }
            accountKey?.let { put("accountKey", it) }
            stagedAttachment?.let { put("stagedAttachment", listOf(it).toAttachmentJson().getJSONObject(0)) }
            put("status", status.name)
            failureReason?.let { put("failureReason", it) }
            put("createdAtMs", createdAtMs)
        }

    companion object {
        fun fromJson(obj: JSONObject): PendingCameraCapture? =
            runCatching {
                val requestId = obj.optString("requestId").takeIf { it.isNotBlank() } ?: return null
                val captureUri = obj.optString("captureUri").takeIf { it.isNotBlank() } ?: return null
                val targetSlot = obj.optString("targetSlot").takeIf { it.isNotBlank() } ?: return null
                val status =
                    PendingCaptureStatus.entries.firstOrNull { it.name == obj.optString("status") }
                        ?: PendingCaptureStatus.CAPTURED_PENDING
                val staged =
                    obj.optJSONObject("stagedAttachment")?.let { row ->
                        decodeComposerAttachments(JSONArray().put(row)).singleOrNull()
                    }
                PendingCameraCapture(
                    requestId = requestId,
                    captureUri = captureUri,
                    targetSlot = targetSlot,
                    botProfile = obj.optString("botProfile").takeIf { it.isNotBlank() },
                    sessionId = obj.optString("sessionId").takeIf { it.isNotBlank() },
                    hostedRoomKey = obj.optString("hostedRoomKey").takeIf { it.isNotBlank() },
                    stagedAttachment = staged,
                    status = status,
                    failureReason = obj.optString("failureReason").takeIf { it.isNotBlank() },
                    createdAtMs = obj.optLong("createdAtMs", 0L),
                    accountKey = obj.optString("accountKey").takeIf { it.isNotBlank() },
                )
            }.getOrNull()
    }
}

internal enum class CameraLaunchOutcome {
    LAUNCH,
    ABORT_PERSIST_FAILED,
}

internal fun decideCameraLaunch(
    hasPrefs: Boolean,
    recordLaunchSaved: Boolean,
): CameraLaunchOutcome =
    if (!hasPrefs || recordLaunchSaved) {
        CameraLaunchOutcome.LAUNCH
    } else {
        CameraLaunchOutcome.ABORT_PERSIST_FAILED
    }

internal enum class CameraResultAction {
    DISCARD_CANCELLED,
    REJECT_ACCOUNT_MISMATCH,
    FAIL_MARK_CAPTURED,
    DELIVER_TO_OWNER,
    RETAIN_FOR_ORIGINAL_DRAFT,
}

internal fun decideCameraResult(
    saved: Boolean,
    hasOutputUri: Boolean,
    hasPrefsAndRequestId: Boolean,
    originAccountKey: String?,
    currentAccountKey: String?,
    markCapturedSucceeded: Boolean,
    ownerMatches: Boolean,
): CameraResultAction {
    if (!saved || !hasOutputUri) return CameraResultAction.DISCARD_CANCELLED
    if (originAccountKey != currentAccountKey) {
        return CameraResultAction.REJECT_ACCOUNT_MISMATCH
    }
    if (hasPrefsAndRequestId && !markCapturedSucceeded) {
        return CameraResultAction.FAIL_MARK_CAPTURED
    }
    return if (ownerMatches) {
        CameraResultAction.DELIVER_TO_OWNER
    } else {
        CameraResultAction.RETAIN_FOR_ORIGINAL_DRAFT
    }
}

internal fun verifyCaptureHandoffTarget(
    cap: PendingCameraCapture?,
    requestId: String,
    expectedAccountKey: String?,
    expectedRequestId: String?,
): Boolean {
    if (cap == null) return false
    if (expectedRequestId != null && expectedRequestId != requestId) return false
    if (cap.requestId != requestId) return false
    return cap.matchesAccount(expectedAccountKey)
}

internal fun recoverableCapturesForDraft(
    records: List<PendingCameraCapture>,
    target: SessionState,
    expectedAccountKey: String? = null,
    hasNonEmptyCapture: (String) -> Boolean,
    hasStagedBlob: (ComposerAttachment) -> Boolean = { false },
): List<PendingCameraCapture> =
    records.filter { cap ->
        cap.matchesAccount(expectedAccountKey) &&
            cap.matchesDraft(target) &&
            when (cap.status) {
                PendingCaptureStatus.CAPTURED_PENDING,
                PendingCaptureStatus.FAILED_RETRYABLE,
                -> true
                PendingCaptureStatus.LAUNCHED ->
                    hasNonEmptyCapture(cap.captureUri) ||
                        (cap.stagedAttachment != null && hasStagedBlob(cap.stagedAttachment))
            }
    }

internal sealed interface CaptureHandoffResult {
    data class Succeeded(
        val attachment: ComposerAttachment,
        val captureUri: String,
    ) : CaptureHandoffResult

    data class RetryableFailure(
        val reason: String,
        val capture: PendingCameraCapture,
    ) : CaptureHandoffResult

    data object NotFoundOrMismatch : CaptureHandoffResult
}

internal fun retainedPendingCameraCaptureAttachmentIds(values: Map<String, *>): Set<String> {
    val raw = values[KEY_PENDING_CAMERA_CAPTURES] as? String ?: return emptySet()
    val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptySet()
    val ids = mutableSetOf<String>()
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val stagedId = obj.optJSONObject("stagedAttachment")?.opt("id") as? String
        if (!stagedId.isNullOrBlank()) ids.add(stagedId)
    }
    return ids
}

/**
 * Durable per-account camera capture handoff store.
 * Keeps in-flight / failed / process-death camera photos bound strictly to their original draft
 * (never written to SHARED_INBOX) and only allows deleting the capture original after atomic
 * draft commit succeeds or explicit user discard.
 */
internal object PendingCameraCaptureStore {
    private fun readRecords(prefs: SharedPreferences): List<PendingCameraCapture> {
        val raw = prefs.getString(KEY_PENDING_CAMERA_CAPTURES, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                PendingCameraCapture.fromJson(obj)?.let(::add)
            }
        }
    }

    private fun writeRecords(
        editor: SharedPreferences.Editor,
        records: List<PendingCameraCapture>,
    ) {
        if (records.isEmpty()) {
            editor.remove(KEY_PENDING_CAMERA_CAPTURES)
        } else {
            val arr = JSONArray()
            records.forEach { arr.put(it.toJson()) }
            editor.putString(KEY_PENDING_CAMERA_CAPTURES, arr.toString())
        }
    }

    fun allPending(prefs: ChatPreferences): List<PendingCameraCapture> = prefs.writing { readRecords(prefs) }

    fun pendingForDraft(
        prefs: ChatPreferences,
        target: SessionState,
        expectedAccountKey: String? = null,
        hasNonEmptyCapture: (String) -> Boolean = { false },
        hasStagedBlob: (ComposerAttachment) -> Boolean = { false },
    ): List<PendingCameraCapture> =
        prefs.writing {
            recoverableCapturesForDraft(
                records = readRecords(prefs),
                target = target,
                expectedAccountKey = expectedAccountKey,
                hasNonEmptyCapture = hasNonEmptyCapture,
                hasStagedBlob = hasStagedBlob,
            )
        }

    fun recordLaunch(
        prefs: ChatPreferences,
        capture: PendingCameraCapture,
    ): Boolean =
        prefs.writing {
            val current = readRecords(prefs).filterNot { it.requestId == capture.requestId }
            val editor = prefs.edit()
            writeRecords(editor, current + capture.copy(status = PendingCaptureStatus.LAUNCHED))
            editor.commit()
        }

    fun markCaptured(
        prefs: ChatPreferences,
        requestId: String,
        expectedAccountKey: String? = null,
    ): PendingCameraCapture? =
        prefs.writing {
            val current = readRecords(prefs)
            val existing = current.firstOrNull { it.requestId == requestId } ?: return@writing null
            if (!existing.matchesAccount(expectedAccountKey)) return@writing null
            val updated = existing.copy(status = PendingCaptureStatus.CAPTURED_PENDING, failureReason = null)
            val editor = prefs.edit()
            writeRecords(editor, current.map { if (it.requestId == requestId) updated else it })
            if (editor.commit()) updated else null
        }

    fun attachStagedBlob(
        prefs: ChatPreferences,
        requestId: String,
        staged: ComposerAttachment,
    ): PendingCameraCapture? =
        prefs.writing {
            val current = readRecords(prefs)
            val existing = current.firstOrNull { it.requestId == requestId } ?: return@writing null
            val updated = existing.copy(stagedAttachment = staged)
            val editor = prefs.edit()
            writeRecords(editor, current.map { if (it.requestId == requestId) updated else it })
            if (editor.commit()) updated else null
        }

    fun markFailedRetryable(
        prefs: ChatPreferences,
        requestId: String,
        reason: String,
    ): PendingCameraCapture? =
        prefs.writing {
            val current = readRecords(prefs)
            val existing = current.firstOrNull { it.requestId == requestId } ?: return@writing null
            val updated = existing.copy(status = PendingCaptureStatus.FAILED_RETRYABLE, failureReason = reason)
            val editor = prefs.edit()
            writeRecords(editor, current.map { if (it.requestId == requestId) updated else it })
            if (editor.commit()) updated else null
        }

    fun removeRecord(
        prefs: ChatPreferences,
        requestId: String,
        expectedAccountKey: String? = null,
    ): PendingCameraCapture? =
        prefs.writing {
            val current = readRecords(prefs)
            val target = current.firstOrNull { it.requestId == requestId } ?: return@writing null
            if (!target.matchesAccount(expectedAccountKey)) return@writing null
            val editor = prefs.edit()
            writeRecords(editor, current.filterNot { it.requestId == requestId })
            if (editor.commit()) target else null
        }

    /**
     * Atomically writes the captured photo into the target draft and removes the pending record
     * in a single preferences transaction. On any failure, restores both halves and keeps the
     * original capture file and staged blob intact as [PendingCaptureStatus.FAILED_RETRYABLE].
     */
    fun handOffToTargetDraft(
        prefs: ChatPreferences,
        requestId: String,
        target: SessionState,
        store: ComposerAttachmentStore,
        canEdit: (SessionState) -> Boolean = { true },
        expectedAccountKey: String? = null,
        expectedRequestId: String? = null,
    ): CaptureHandoffResult =
        prefs.writing {
            if (expectedRequestId != null && expectedRequestId != requestId) {
                return@writing CaptureHandoffResult.NotFoundOrMismatch
            }
            val current = readRecords(prefs)
            val cap = current.firstOrNull { it.requestId == requestId }
            if (cap == null || !verifyCaptureHandoffTarget(cap, requestId, expectedAccountKey, expectedRequestId)) {
                return@writing CaptureHandoffResult.NotFoundOrMismatch
            }
            val staged =
                cap.stagedAttachment
                    ?: return@writing markFailureAndReturn(
                        prefs,
                        current,
                        cap,
                        "照片尚未导入完成，请重试。",
                    )
            if (!cap.matchesDraft(target) || !canEdit(target)) {
                return@writing markFailureAndReturn(
                    prefs,
                    current,
                    cap,
                    "原会话暂时无法编辑，照片已保留，可稍后重试。",
                )
            }
            val before = target.draftAttachments
            val merged = before.addingImports(listOf(staged), store::hasFile)
            val group = target.hostedRoomKey != null
            val availableSlots =
                if (group) {
                    (GROUP_ATTACHMENT_LIMIT - before.size).coerceAtLeast(0)
                } else {
                    (MAX_COMPOSER_IMAGES - before.count { it.isImage }).coerceAtLeast(0)
                }
            val addedSlots =
                if (group) {
                    merged.size - before.size
                } else {
                    merged.count { it.isImage } - before.count { it.isImage }
                }
            if (addedSlots > availableSlots) {
                val msg = if (group) GROUP_ATTACHMENT_NOTICE else PHOTO_LIMIT_NOTICE
                return@writing markFailureAndReturn(prefs, current, cap, msg)
            }
            if (!target.fitsComposerAttachments(merged)) {
                val msg = target.queueNotice ?: "照片暂无法加入草稿，已为你保留。"
                return@writing markFailureAndReturn(prefs, current, cap, msg)
            }
            val remaining = current.filterNot { it.requestId == requestId }
            val editor = prefs.edit()
            if (!target.writeComposerCheckpoint(editor, target.queue, target.input, merged)) {
                return@writing markFailureAndReturn(prefs, current, cap, "未能写入草稿，照片已保留，请重试。")
            }
            writeRecords(editor, remaining)
            val committed =
                runCatching { editor.commit() }.getOrDefault(false)
            if (!committed) {
                val failed = cap.copy(status = PendingCaptureStatus.FAILED_RETRYABLE, failureReason = "保存草稿失败，照片已保留，请重试。")
                val restoredList = current.map { if (it.requestId == requestId) failed else it }
                prefs.commitRevocation {
                    target.writeComposerCheckpoint(this, target.queue, target.input, before)
                    writeRecords(this, restoredList)
                }
                return@writing CaptureHandoffResult.RetryableFailure(failed.failureReason.orEmpty(), failed)
            }
            target.setSavedComposer(target.queue, target.input, merged)
            runCatching { store.discardCapture(Uri.parse(cap.captureUri)) }
            CaptureHandoffResult.Succeeded(staged, cap.captureUri)
        }

    private fun markFailureAndReturn(
        prefs: ChatPreferences,
        current: List<PendingCameraCapture>,
        cap: PendingCameraCapture,
        reason: String,
    ): CaptureHandoffResult.RetryableFailure {
        val failed = cap.copy(status = PendingCaptureStatus.FAILED_RETRYABLE, failureReason = reason)
        val editor = prefs.edit()
        writeRecords(editor, current.map { if (it.requestId == requestId(cap)) failed else it })
        editor.commit()
        return CaptureHandoffResult.RetryableFailure(reason, failed)
    }

    private fun requestId(cap: PendingCameraCapture): String = cap.requestId

    fun discardByUser(
        prefs: ChatPreferences,
        requestId: String,
        store: ComposerAttachmentStore,
        expectedAccountKey: String? = null,
    ): Boolean {
        val removed = removeRecord(prefs, requestId, expectedAccountKey = expectedAccountKey) ?: return false
        removed.stagedAttachment?.let { runCatching { store.discard(it) } }
        runCatching { store.discardCapture(Uri.parse(removed.captureUri)) }
        return true
    }
}
