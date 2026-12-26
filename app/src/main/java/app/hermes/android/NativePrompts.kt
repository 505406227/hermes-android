package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

internal enum class NativePromptStatus { Open, Review, Resolved, AlreadyResolved, Expired, AwaitingSettlement }

internal val nativePromptEventTypes = setOf("approval.request", "approval.settled", "clarify.request", "clarify.settled")

private val canonicalApprovalChoices = setOf("once", "deny", "session", "always")

internal fun approvalHasConcreteAction(
    command: String,
    edit: ApprovalEditPreview?,
    kind: String?,
    path: String?,
    host: String?,
): Boolean =
    when {
        edit != null -> true
        kind.equals("access", ignoreCase = true) -> !path.isNullOrBlank()
        kind.equals("network", ignoreCase = true) -> !host.isNullOrBlank()
        else -> command.isNotBlank() || !path.isNullOrBlank() || !host.isNullOrBlank()
    }

private fun JSONObject.verifiedApprovalDevice(
    toolName: String?,
    onConflict: () -> Unit,
): ToolDevice? {
    if (toolName == null || ToolRoute.forTool(toolName) == null) return null
    val candidateKeys = listOf("args", "args_text", "arguments", "input")
    val present =
        candidateKeys.mapNotNull { key ->
            if (!has(key) || isNull(key)) return@mapNotNull null
            val args =
                when (val raw = opt(key)) {
                    is JSONObject -> raw
                    is String ->
                        raw
                            .trim()
                            .takeIf { it.startsWith('{') && it.endsWith('}') }
                            ?.let { runCatching { JSONObject(it) }.getOrNull() }
                    else -> null
                }
            args?.takeIf { it.has("device") }
        }
    if (present.isEmpty()) return null
    // Compare explicit declarations first. Mapping to ToolDevice drops non-user destinations.
    val distinct = present.map { it.opt("device") }.distinct()
    if (distinct.size > 1) {
        onConflict()
        return null
    }
    return deviceFromArguments(toolName, present.first())
}

internal fun nativeApproval(payload: JSONObject): ApprovalInfo? {
    // Only questions survive an owner restart. Consent never transfers to a new owner.
    if (payload.has("restored") && payload.opt("restored") != false) return null
    val requestId = (payload.opt("prompt_id") as? String)?.trim().orEmpty()
    if (requestId.isBlank()) return null
    if (payload.has("request_id") && !payload.isNull("request_id")) {
        val rawRequestId = (payload.opt("request_id") as? String)?.trim()
        if (rawRequestId != requestId) return null
    }
    val carriesEdit = payload.has("edit")
    val edit = payload.optJSONObject("edit")?.editPreview()
    val editUnavailable = carriesEdit && edit == null
    if (!payload.has("choices") || payload.isNull("choices")) return null
    val rawChoicesArray = payload.optJSONArray("choices") ?: return null
    var choiceTypeIssue = false
    val offered =
        buildList {
            for (index in 0 until rawChoicesArray.length()) {
                val entry = rawChoicesArray.opt(index)
                if (entry !is String || entry.isBlank()) {
                    choiceTypeIssue = true
                    continue
                }
                if (entry in canonicalApprovalChoices && entry !in this) {
                    add(entry)
                }
            }
        }
    if (offered.isEmpty()) return null

    var fieldConflict = false
    var booleanTypeIssue = false
    val sandboxObj = payload.optJSONObject("sandbox")
    if (payload.has("sandbox") && !payload.isNull("sandbox") && sandboxObj == null) {
        fieldConflict = true
    }
    if (payload.has("command") && !payload.isNull("command") && payload.opt("command") !is String) {
        fieldConflict = true
    }
    if (payload.has("description") && !payload.isNull("description") && payload.opt("description") !is String) {
        fieldConflict = true
    }

    fun readStrictString(
        obj: JSONObject?,
        key: String,
    ): String? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key)
        if (raw !is String) {
            fieldConflict = true
            return null
        }
        return raw.trim().takeIf(String::isNotEmpty)
    }

    fun scopedText(
        key: String,
        ignoreCaseCompare: Boolean = false,
        ignoreTopLevelEnvelope: String? = null,
    ): String? {
        val topRaw = readStrictString(payload, key)
        val top = topRaw?.takeUnless { ignoreTopLevelEnvelope != null && it.equals(ignoreTopLevelEnvelope, ignoreCase = true) }
        val sub = readStrictString(sandboxObj, key)
        return when {
            top != null && sub != null -> {
                if (top.equals(sub, ignoreCase = ignoreCaseCompare)) {
                    top
                } else {
                    fieldConflict = true
                    null
                }
            }
            else -> top ?: sub
        }
    }

    fun readStrictBoolean(
        obj: JSONObject?,
        key: String,
    ): Boolean? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key)
        if (raw !is Boolean) {
            booleanTypeIssue = true
            return null
        }
        return raw
    }

    fun scopedBoolean(key: String): Boolean? {
        val top = readStrictBoolean(payload, key)
        val sub = readStrictBoolean(sandboxObj, key)
        return when {
            top != null && sub != null -> {
                if (top == sub) {
                    top
                } else {
                    fieldConflict = true
                    null
                }
            }
            else -> top ?: sub
        }
    }

    val safeCommand = if (carriesEdit) "" else sanitizeApprovalFreeText(payload.nativeText("command"))
    val safeDescription =
        if (carriesEdit) {
            buildEditApprovalSafeSummary(edit, editUnavailable)
        } else {
            sanitizeApprovalFreeText(payload.nativeText("description"))
        }

    // PendingControls stamps envelope kind="approval" on SessionAuthority requests; treat it as the envelope type.
    val kind = scopedText("kind", ignoreCaseCompare = true, ignoreTopLevelEnvelope = "approval")?.take(64)
    val path = scopedText("path")?.take(2048)?.let(::sanitizeApprovalFreeText)
    val access = scopedText("access", ignoreCaseCompare = true)?.take(64)?.let(::redactApprovalCredentials)
    val host = scopedText("host", ignoreCaseCompare = true)?.take(512)?.let(::sanitizeApprovalHost)
    val risk = scopedText("risk")?.take(256)?.let(::sanitizeApprovalFreeText)
    var toolName = scopedText("tool_name")?.take(128)?.let(::redactApprovalCredentials)
    if (carriesEdit && edit != null && toolName != null) {
        val editTool = payload.optJSONObject("edit")?.opt("tool_name") as? String
        if (editTool != null && !toolName.equals(editTool, ignoreCase = false)) {
            fieldConflict = true
            toolName = null
        }
    }

    // Per v1.0.8 OpenRPC ApprovalRequestParams: access requires path and network requires host.
    if (kind.equals("access", ignoreCase = true) && path.isNullOrBlank()) return null
    if (kind.equals("network", ignoreCase = true) && host.isNullOrBlank()) return null

    // Never infer a destination from command text, paths, hostnames or a prompt id.
    val device = payload.verifiedApprovalDevice(toolName) { fieldConflict = true }

    val allowPermanentFlag = scopedBoolean("allow_permanent")
    val allowSessionFlag = scopedBoolean("allow_session")
    val smartDeniedFlag = scopedBoolean("smart_denied")
    if (allowPermanentFlag == false && "always" in offered) fieldConflict = true
    if (allowSessionFlag == false && "session" in offered) fieldConflict = true
    if (smartDeniedFlag == true && ("session" in offered || "always" in offered)) fieldConflict = true

    val hasAction = approvalHasConcreteAction(safeCommand, edit, kind, path, host)
    val expansionBlocked =
        carriesEdit ||
            fieldConflict ||
            booleanTypeIssue ||
            choiceTypeIssue ||
            !hasAction ||
            smartDeniedFlag == true
    val allowPermanent = !expansionBlocked && allowPermanentFlag == true
    val allowSession = !expansionBlocked && allowSessionFlag != false
    val choices =
        offered.filter { choice ->
            when (choice) {
                "deny" -> true
                "once" -> !editUnavailable
                "session" -> allowSession
                "always" -> allowPermanent
                else -> false
            }
        }
    if (choices.isEmpty()) return null

    return ApprovalInfo(
        requestId = requestId,
        command = safeCommand,
        description = safeDescription,
        choices = choices,
        edit = edit,
        editUnavailable = editUnavailable,
        expiresAt = payload.promptDeadline(),
        allowPermanent = allowPermanent,
        kind = kind,
        path = path,
        access = access,
        host = host,
        risk = risk,
        toolName = toolName,
        device = device,
    )
}

internal fun buildEditApprovalSafeSummary(
    edit: ApprovalEditPreview?,
    editUnavailable: Boolean,
): String {
    if (editUnavailable || edit == null) {
        return "文件修改预览不完整（仅允许拒绝）"
    }
    val targets =
        if (edit.isPatch) {
            val checked = sanitizePatchHeadersDetailed(edit.newText)
            if (!checked.allHeadersSafe || checked.verifiedTargets.isEmpty()) {
                return "文件修改预览不完整（仅允许拒绝）"
            }
            checked.verifiedTargets
        } else {
            val rawTargets =
                if (edit.paths.isNotEmpty()) {
                    edit.paths
                } else {
                    edit.path
                        .split(',')
                        .map(String::trim)
                        .filter(String::isNotEmpty)
                }
            rawTargets.mapNotNull(::sanitizeApprovalPath).distinct()
        }
    return when {
        targets.isEmpty() -> "文件修改审批（路径已隐藏）"
        targets.size == 1 -> "修改文件 ${targets.first()}"
        else -> {
            val head = targets.take(2).joinToString("、")
            val suffix = if (targets.size > 2) " 等" else ""
            "修改 ${targets.size} 个文件：$head$suffix"
        }
    }
}

internal fun approvalSafeSummary(
    command: String,
    description: String,
    edit: ApprovalEditPreview?,
    editUnavailable: Boolean,
): String =
    if (edit != null || editUnavailable) {
        buildEditApprovalSafeSummary(edit, editUnavailable)
    } else {
        sanitizeApprovalFreeText(description).ifBlank { sanitizeApprovalFreeText(command) }
    }

internal fun Part.Approval.safeSummary(): String = approvalSafeSummary(command, description, edit, editUnavailable)

internal fun ApprovalInfo.safeSummary(): String = approvalSafeSummary(command, description, edit, editUnavailable)

internal fun desktopApproval(payload: JSONObject): ApprovalInfo? {
    val id = (payload.opt("request_id") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (payload.has("prompt_id") && !payload.isNull("prompt_id")) {
        val existingPromptId = (payload.opt("prompt_id") as? String)?.trim()
        if (existingPromptId != id) return null
    }
    val card = JSONObject(payload.toString()).put("prompt_id", id)
    val rawChoices =
        if (!card.has("choices") || card.isNull("choices")) {
            JSONArray(listOf("once", "deny"))
        } else {
            card.optJSONArray("choices") ?: return null
        }
    val filtered = JSONArray()
    for (index in 0 until rawChoices.length()) {
        val value = rawChoices.opt(index)
        if (value == "session") continue
        filtered.put(value)
    }
    card.put("choices", filtered)
    return nativeApproval(card)
}

/** Desktop keeps unacknowledged approvals in the session queue even with server requests disabled. */
internal suspend fun NativeGatewayConnection.pollDesktopApprovals(
    sessionId: String,
    turn: LiveTurn,
) {
    val params = JSONObject().put("session_id", sessionId)
    while (true) {
        try {
            val rows = call("approval.pending", params).optJSONArray("approvals") ?: return
            for (index in 0 until rows.length()) {
                val approval = rows.optJSONObject(index)?.let(::desktopApproval) ?: continue
                if (turn.finished || turn.native?.connection !== this || subscription?.sessionId != sessionId) return
                turn.addApproval(approval)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: NativeGatewayRpcException) {
            if (error.code == -32601 || error.reason == "permission_denied") return
        } catch (_: ApiException) {
            if (ended.isCompleted) return
        }
        delay(3_000)
    }
}

internal const val TEMPORARY_HOLD_NOTICE = "已暂停，但暂停状态未保存。Hermes 重启后，排队消息可能自动发出。"

internal fun JSONObject.temporaryQueueHold(
    sessionId: String,
    generation: Long?,
): Boolean =
    generation != null &&
        opt("hold_stored") == false &&
        optJSONObject("ref")?.opt("session_id") == sessionId &&
        nativeInteger("execution_generation") == generation

/** A desktop acknowledgement uses status, an authority acknowledgement identifies a generation. */
internal fun JSONObject.acknowledgesInterrupt(
    contract: NativeChatContract,
    profile: String,
    sessionId: String,
    generation: Long?,
): Boolean {
    if (!matchesActionOwner(profile, sessionId) ||
        listOf("accepted", "success", "interrupted").any { has(it) && opt(it) != true } ||
        has("status") &&
        opt("status") == "not_interrupted"
    ) {
        return false
    }
    return when (contract) {
        NativeChatContract.PlainDesktop -> opt("status") == "interrupted"
        NativeChatContract.SessionAuthority ->
            generation != null &&
                generation >= 0 &&
                optJSONObject("ref")?.opt("session_id") == sessionId &&
                nativeInteger("execution_generation") == generation
    }
}

/** True only when this owner explicitly reported a volatile queue hold for this turn. */
internal suspend fun NativeGatewayConnection.interruptTurn(
    sessionId: String,
    generation: Long?,
    holdQueue: Boolean = false,
    beforeSend: () -> Unit = {},
): Boolean {
    val params = JSONObject().put("session_id", sessionId)
    if (contract == NativeChatContract.SessionAuthority) {
        params.put("execution_generation", requireNotNull(generation))
        if (holdQueue) params.put("hold_queue", true)
    }
    val result = call("session.interrupt", params, beforeSend)
    if (!result.acknowledgesInterrupt(contract, profile, sessionId, generation)) {
        throw NativeTurnUnconfirmed()
    }
    return contract == NativeChatContract.SessionAuthority && holdQueue && result.temporaryQueueHold(sessionId, generation)
}

private val windowsDrivePrefix = Regex("^[A-Za-z]:[\\\\/].*")
private val approvalSpoofOrControlChars =
    Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\u061C]")
private val pemPrivateKeyRegex =
    Regex("-----BEGIN [A-Z0-9 ]{0,32}PRIVATE KEY-----[\\s\\S]*?(?:-----END [A-Z0-9 ]{0,32}PRIVATE KEY-----|$)")
private val urlUserInfoRegex =
    Regex(
        """(?i)\b((?:https?|ftps?|sftp|ssh|postgres(?:ql)?|mysql|mariadb|redis|rediss|mongodb(?:\+srv)?|amqps?|wss?)://)[^/\s:@]{1,128}:[^/\s?#"'`<>]{1,256}@([^/\s@?#"'`<>]*)(/[^\s?#"'`<>]*)?(\?[^\s#"'`<>]*)?(?:#[^\s"'`<>]*)?""",
    )
private val bareUserInfoRegex =
    Regex(
        "^([^/\\s:@]{1,128}):([^/\\s\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000?#\"'`<>]{1,256})@([^/\\s\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000@?#\"'`<>]*(?:[/?#\\s\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\"'`<>][\\s\\S]*)?)$",
    )
private val authHeaderRegex =
    Regex("(?i)\\b(Authorization\\s*:\\s*(?:(?:Bearer|Basic|Token|Digest)\\s+)?)([^\\s\"'`,;]{4,})")
private val apiKeyHeaderRegex =
    Regex("(?i)\\b((?:X-API-Key|X-Auth-Token|X-Access-Token|Api-Key)\\s*:\\s*)([^\\s\"'`,;]{4,})")
private val bearerTokenRegex =
    Regex("(?i)\\b(Bearer|Basic)\\s+([A-Za-z0-9._~+/=-]{8,})")
private val sensitiveQueryParamRegex =
    Regex(
        "(?i)([?&](?:api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|id[_-]?token|token|secret|client[_-]?secret|private[_-]?key|password|passwd|pwd|session[_-]?key|sig|signature)=)([^&\\s\"'`]+)",
    )
private val sensitiveEqualsAssignRegex =
    Regex(
        "(?i)(^|[\\s\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000;,({])((?:--?)?(?:[A-Za-z0-9_-]{0,32}[-_])?(?:api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|bearer[_-]?token|private[_-]?key|client[_-]?secret|secret[_-]?key|session[_-]?key|password|passwd|token|secret|credential))([ \\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000]*=[ \\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000]*)(?:\"([^\"\\r\\n]*)\"|'([^'\\r\\n]*)'|([^\\s\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\"'`;|&)]+))",
    )
private val sensitiveFlagSpaceRegex =
    Regex(
        "(?i)(^|[\\s\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000;,({])(--?(?:[A-Za-z0-9_-]{0,32}[-_])?(?:api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|bearer[_-]?token|private[_-]?key|client[_-]?secret|secret[_-]?key|session[_-]?key|password|passwd|token|secret|credential))([ \\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000]+)(?:\"([^\"\\r\\n]*)\"|'([^'\\r\\n]*)'|([^\\s\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\"'`;|&)]+))",
    )
private val sensitiveJsonSecretRegex =
    Regex(
        "(?i)(\"(?:[A-Za-z0-9_-]{0,32}[-_])?(?:api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|private[_-]?key|client[_-]?secret|secret[_-]?key|password|passwd|token|secret)\"\\s*:\\s*)\"([^\"\\r\\n]+)\"",
    )
private val knownSecretTokenRegex =
    Regex(
        "\\b(?:sk-(?:proj-|ant-|live-|test-)?[A-Za-z0-9_-]{16,}|(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|AKIA[0-9A-Z]{16}|AIza[0-9A-Za-z_-]{20,}|eyJ[A-Za-z0-9_-]{10,}\\.eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,})\\b",
    )

private fun isSafeSecretPlaceholder(value: String): Boolean = value.isEmpty() || value == "[REDACTED]" || value.startsWith("$")

internal fun redactApprovalCredentials(raw: String): String {
    if (raw.isEmpty()) return raw
    var text = approvalSpoofOrControlChars.replace(raw, "")
    text = pemPrivateKeyRegex.replace(text) { "[REDACTED]" }
    text =
        urlUserInfoRegex.replace(text) { m ->
            // Remove the complete userinfo and private path before the generic URL
            // scrubber. Leave query fields for the credential filters below.
            val path = if (m.groups[3] == null) "" else "/[路径已隐藏]"
            "${m.groupValues[1]}[REDACTED]@${m.groupValues[2]}$path${m.groupValues[4]}"
        }
    text =
        authHeaderRegex.replace(text) { m ->
            val secret = m.groupValues[2]
            if (isSafeSecretPlaceholder(secret)) m.value else "${m.groupValues[1]}[REDACTED]"
        }
    text =
        apiKeyHeaderRegex.replace(text) { m ->
            val secret = m.groupValues[2]
            if (isSafeSecretPlaceholder(secret)) m.value else "${m.groupValues[1]}[REDACTED]"
        }
    text =
        bearerTokenRegex.replace(text) { m ->
            val secret = m.groupValues[2]
            if (isSafeSecretPlaceholder(secret)) m.value else "${m.groupValues[1]} [REDACTED]"
        }
    text =
        sensitiveQueryParamRegex.replace(text) { m ->
            val secret = m.groupValues[2]
            if (isSafeSecretPlaceholder(secret)) m.value else "${m.groupValues[1]}[REDACTED]"
        }
    text =
        sensitiveEqualsAssignRegex.replace(text) { m ->
            val doubleQuoted = m.groups[4]?.value
            val singleQuoted = m.groups[5]?.value
            val bare = m.groups[6]?.value
            val value = doubleQuoted ?: singleQuoted ?: bare.orEmpty()
            if (isSafeSecretPlaceholder(value)) {
                m.value
            } else {
                val redacted =
                    when {
                        doubleQuoted != null -> "\"[REDACTED]\""
                        singleQuoted != null -> "'[REDACTED]'"
                        else -> "[REDACTED]"
                    }
                "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}$redacted"
            }
        }
    text =
        sensitiveFlagSpaceRegex.replace(text) { m ->
            val doubleQuoted = m.groups[4]?.value
            val singleQuoted = m.groups[5]?.value
            val bare = m.groups[6]?.value
            val value = doubleQuoted ?: singleQuoted ?: bare.orEmpty()
            if (isSafeSecretPlaceholder(value) || (bare != null && bare.startsWith("-"))) {
                m.value
            } else {
                val redacted =
                    when {
                        doubleQuoted != null -> "\"[REDACTED]\""
                        singleQuoted != null -> "'[REDACTED]'"
                        else -> "[REDACTED]"
                    }
                "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}$redacted"
            }
        }
    text =
        sensitiveJsonSecretRegex.replace(text) { m ->
            val value = m.groupValues[2]
            if (isSafeSecretPlaceholder(value)) m.value else "${m.groupValues[1]}\"[REDACTED]\""
        }
    text = knownSecretTokenRegex.replace(text) { "[REDACTED]" }
    return text
}

internal fun sanitizeApprovalHost(raw: String): String {
    val redacted = redactApprovalCredentials(raw).trim()
    return bareUserInfoRegex.replace(redacted) { m ->
        "[REDACTED]@${m.groupValues[3]}"
    }
}

internal fun sanitizeApprovalFreeText(raw: String): String = sanitizeFreeTextHostPaths(redactApprovalCredentials(raw))

internal fun sanitizeEditPreviewSinglePath(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.any(Char::isISOControl)) return null
    val decoded =
        if (trimmed.startsWith('"')) {
            unquoteSingleGitPath(trimmed) ?: return null
        } else {
            trimmed
        }
    val normalized = decoded.replace('\\', '/')
    val segments = normalized.split('/').filter { it.isNotEmpty() }
    val startsWithHostRoot = segments.size >= 2 && segments.first().lowercase() in HOST_ABSOLUTE_FIRST_SEGMENTS
    val isHostAbsolute =
        normalized.startsWith("/") ||
            normalized.startsWith("~/") ||
            decoded == "~" ||
            windowsDrivePrefix.matches(decoded) ||
            normalized.startsWith("//") ||
            startsWithHostRoot
    val hasTraversal = segments.any { it == ".." || it == "." }
    if (!isHostAbsolute && !hasTraversal) {
        if (normalized == "." || ':' in normalized) return null
        return normalized
    }
    val base = segments.lastOrNull() ?: return null
    if (base == "." || base == ".." || ':' in base) return null
    return base
}

internal fun sanitizeEditPreviewPathList(raw: String): String? {
    val parts = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) return null
    val cleaned = parts.map { sanitizeEditPreviewSinglePath(it) ?: return null }
    return cleaned.joinToString(", ")
}

internal fun sanitizePatchHeaderPath(
    token: String,
    expectedPrefix: PatchGitPrefix = PatchGitPrefix.None,
): String {
    val trimmed = token.trim()
    if (trimmed == "/dev/null" || trimmed.isEmpty()) return trimmed
    val decoded = unquoteSingleGitPath(trimmed) ?: return ""
    val safe = extractSafeRelativePatchPath(decoded, expectedPrefix) ?: return ""
    val normalized = decoded.replace('\\', '/')
    val expected = expectedPrefix.literal
    val emitPrefix =
        if (expected != null &&
            ((normalized.startsWith(expected) && normalized.length > expected.length) || safe.startsWith(expected))
        ) {
            expected
        } else {
            ""
        }
    return formatGitHeaderPath(emitPrefix, safe)
}

internal data class SanitizedPatchResult(
    val sanitized: String,
    val allHeadersSafe: Boolean,
    val verifiedTargets: List<String>,
)

internal fun sanitizePatchHeaders(patch: String): String = sanitizePatchHeadersChecked(patch).first

/**
 * Sanitizes patch file/hunk headers and reports whether every encountered header parsed safely,
 * each file section's `diff --git` / `rename` / `copy` / `---` / `+++` paths are mutually consistent,
 * and the patch body itself declares at least one verified non-`/dev/null` target file.
 * Returns `Pair(sanitizedPatch, allHeadersSafe)`: `allHeadersSafe` is `false` when any file header
 * (`diff --git`, `---`/`+++` pair, `*** Update/Add/Delete/Move`, `rename`, `copy`) or hunk header (`@@`)
 * is malformed, unpaired, pairs `/dev/null` with `/dev/null`, contradicts another header in the same
 * file section, references an unsafe/unverifiable path, or when the patch body yields zero verified target files.
 */
internal fun sanitizePatchHeadersChecked(patch: String): Pair<String, Boolean> =
    sanitizePatchHeadersDetailed(patch).let { it.sanitized to it.allHeadersSafe }

internal fun sanitizePatchHeadersDetailed(patch: String): SanitizedPatchResult {
    if (patch.isEmpty()) return SanitizedPatchResult(patch, allHeadersSafe = false, verifiedTargets = emptyList())
    var remainingOld = 0
    var remainingNew = 0
    var v4aEnvelopeOpen = false
    var v4aInFileHunk = false
    var allHeadersSafe = true
    var pendingOldHeader: UnifiedOldHeaderState? = null
    val section = PatchFileSectionState()
    val verifiedTargets = linkedSetOf<String>()
    val sanitized =
        patch
            .lineSequence()
            .mapNotNull { rawLine ->
                val line = rawLine.trimEnd('\r')
                if (remainingOld > 0 || remainingNew > 0) {
                    when {
                        line.startsWith("\\ No newline") -> return@mapNotNull line
                        line.startsWith("+") && remainingNew > 0 -> {
                            remainingNew--
                            return@mapNotNull line
                        }
                        line.startsWith("-") && remainingOld > 0 -> {
                            remainingOld--
                            return@mapNotNull line
                        }
                        line.startsWith(" ") && remainingOld > 0 && remainingNew > 0 -> {
                            remainingOld--
                            remainingNew--
                            return@mapNotNull line
                        }
                        line.isEmpty() && remainingOld > 0 && remainingNew > 0 -> {
                            remainingOld--
                            remainingNew--
                            return@mapNotNull line
                        }
                        else -> {
                            remainingOld = 0
                            remainingNew = 0
                        }
                    }
                }
                val isPlusHeader = line.startsWith("+++ ") && !line.startsWith("++++")
                if (pendingOldHeader != null && !isPlusHeader) {
                    allHeadersSafe = false
                    pendingOldHeader = null
                }
                when {
                    line == "*** Begin Patch" -> {
                        v4aEnvelopeOpen = true
                        v4aInFileHunk = false
                        section.reset()
                        line
                    }
                    line == "*** End Patch" -> {
                        if (!v4aEnvelopeOpen) allHeadersSafe = false
                        v4aEnvelopeOpen = false
                        v4aInFileHunk = false
                        section.reset()
                        line
                    }
                    line.startsWith("@@") -> {
                        if (!section.hasVerifiedTargetInSection || verifiedTargets.isEmpty()) {
                            allHeadersSafe = false
                        }
                        val parsedHunk = parseStrictUnifiedHunkHeader(line)
                        if (parsedHunk != null) {
                            remainingOld = parsedHunk.oldCount
                            remainingNew = parsedHunk.newCount
                            v4aInFileHunk = false
                            section.onHunk()
                            parsedHunk.sanitizedHeader
                        } else {
                            val sanitizedHunk =
                                sanitizePatchHunkHeaderLine(line, allowV4aAnchor = v4aEnvelopeOpen && v4aInFileHunk)
                            if (sanitizedHunk == INVALID_PATCH_HUNK_HEADER) {
                                allHeadersSafe = false
                            } else {
                                section.onHunk()
                            }
                            sanitizedHunk
                        }
                    }
                    line.startsWith("--- ") && !line.startsWith("----") -> {
                        v4aInFileHunk = false
                        if (!section.prepareForUnifiedMinus()) {
                            allHeadersSafe = false
                        }
                        val pathPart = line.removePrefix("--- ").substringBefore('\t').trim()
                        if (pathPart == "/dev/null") {
                            pendingOldHeader = UnifiedOldHeaderState.DevNull
                            "--- /dev/null"
                        } else {
                            val normalizedMinus = extractNormalizedPatchHeaderPath(pathPart, PatchGitPrefix.Old)
                            val cleaned = sanitizePatchHeaderPath(pathPart, PatchGitPrefix.Old).takeIf(String::isNotEmpty)
                            if (normalizedMinus == null || cleaned == null) {
                                pendingOldHeader = UnifiedOldHeaderState.Unsafe
                                allHeadersSafe = false
                                null
                            } else {
                                pendingOldHeader = UnifiedOldHeaderState.SafePath(normalizedMinus)
                                "--- $cleaned"
                            }
                        }
                    }
                    isPlusHeader -> {
                        v4aInFileHunk = false
                        val oldHeader = pendingOldHeader
                        pendingOldHeader = null
                        val pathPart = line.removePrefix("+++ ").substringBefore('\t').trim()
                        if (pathPart == "/dev/null") {
                            if (oldHeader !is UnifiedOldHeaderState.SafePath ||
                                !section.recordUnifiedPair(oldHeader.normalizedPath, "/dev/null")
                            ) {
                                allHeadersSafe = false
                                null
                            } else {
                                verifiedTargets += oldHeader.normalizedPath
                                "+++ /dev/null"
                            }
                        } else {
                            val normalizedPlus = extractNormalizedPatchHeaderPath(pathPart, PatchGitPrefix.New)
                            val cleaned = sanitizePatchHeaderPath(pathPart, PatchGitPrefix.New).takeIf(String::isNotEmpty)
                            if (normalizedPlus == null || cleaned == null) {
                                allHeadersSafe = false
                                null
                            } else {
                                val oldPath =
                                    when (oldHeader) {
                                        UnifiedOldHeaderState.DevNull -> "/dev/null"
                                        is UnifiedOldHeaderState.SafePath -> oldHeader.normalizedPath
                                        UnifiedOldHeaderState.Unsafe, null -> null
                                    }
                                if (oldPath == null || !section.recordUnifiedPair(oldPath, normalizedPlus)) {
                                    allHeadersSafe = false
                                    null
                                } else {
                                    if (oldPath != "/dev/null") verifiedTargets += oldPath
                                    verifiedTargets += normalizedPlus
                                    "+++ $cleaned"
                                }
                            }
                        }
                    }
                    line.startsWith("diff --git ") -> {
                        v4aInFileHunk = false
                        when (val parsed = parseDiffGitHeader(line)) {
                            is DiffGitHeaderParseResult.Safe -> {
                                if (!section.startDiffGit(parsed.oldPath, parsed.newPath)) {
                                    allHeadersSafe = false
                                    null
                                } else {
                                    if (parsed.oldPath != "/dev/null") verifiedTargets += parsed.oldPath
                                    if (parsed.newPath != "/dev/null") verifiedTargets += parsed.newPath
                                    val left =
                                        if (parsed.oldPath == "/dev/null") {
                                            "/dev/null"
                                        } else {
                                            formatGitHeaderPath("a/", parsed.oldPath)
                                        }
                                    val right =
                                        if (parsed.newPath == "/dev/null") {
                                            "/dev/null"
                                        } else {
                                            formatGitHeaderPath("b/", parsed.newPath)
                                        }
                                    "diff --git $left $right"
                                }
                            }
                            DiffGitHeaderParseResult.HiddenUnsafePath,
                            DiffGitHeaderParseResult.Malformed,
                            -> {
                                section.reset()
                                allHeadersSafe = false
                                null
                            }
                        }
                    }
                    line.startsWith("*** Update File:") -> {
                        val rawTarget = line.removePrefix("*** Update File:").trim()
                        val normalized = extractNormalizedPatchHeaderPath(rawTarget, PatchGitPrefix.None)
                        val cleaned = sanitizeSingleDirectivePath("*** Update File: ", rawTarget)
                        if (normalized == null || cleaned == null || !v4aEnvelopeOpen) {
                            section.reset()
                            allHeadersSafe = false
                        } else {
                            section.startV4aUpdateFile(normalized)
                            verifiedTargets += normalized
                        }
                        v4aInFileHunk = v4aEnvelopeOpen && normalized != null && cleaned != null
                        cleaned
                    }
                    line.startsWith("*** Add File:") -> {
                        val rawTarget = line.removePrefix("*** Add File:").trim()
                        val normalized = extractNormalizedPatchHeaderPath(rawTarget, PatchGitPrefix.None)
                        val cleaned = sanitizeSingleDirectivePath("*** Add File: ", rawTarget)
                        if (normalized == null || cleaned == null || !v4aEnvelopeOpen) {
                            section.reset()
                            allHeadersSafe = false
                        } else {
                            section.startV4aAddFile(normalized)
                            verifiedTargets += normalized
                        }
                        v4aInFileHunk = v4aEnvelopeOpen && normalized != null && cleaned != null
                        cleaned
                    }
                    line.startsWith("*** Delete File:") -> {
                        val rawTarget = line.removePrefix("*** Delete File:").trim()
                        val normalized = extractNormalizedPatchHeaderPath(rawTarget, PatchGitPrefix.None)
                        val cleaned = sanitizeSingleDirectivePath("*** Delete File: ", rawTarget)
                        if (normalized == null || cleaned == null || !v4aEnvelopeOpen) {
                            section.reset()
                            allHeadersSafe = false
                        } else {
                            section.startV4aDeleteFile(normalized)
                            verifiedTargets += normalized
                        }
                        v4aInFileHunk = v4aEnvelopeOpen && normalized != null && cleaned != null
                        cleaned
                    }
                    line.startsWith("*** Move to:") -> {
                        val rawTarget = line.removePrefix("*** Move to:").trim()
                        val normalized = extractNormalizedPatchHeaderPath(rawTarget, PatchGitPrefix.None)
                        val cleaned = sanitizeSingleDirectivePath("*** Move to: ", rawTarget)
                        if (normalized == null || cleaned == null || !v4aEnvelopeOpen || !section.onV4aMoveTo(normalized)) {
                            allHeadersSafe = false
                            null
                        } else {
                            verifiedTargets += normalized
                            v4aInFileHunk = true
                            cleaned
                        }
                    }
                    line.startsWith("rename from ") -> {
                        val rawTarget = line.removePrefix("rename from ")
                        val normalized = extractNormalizedPatchHeaderPath(rawTarget, PatchGitPrefix.None)
                        val cleaned = sanitizeSingleDirectivePath("rename from ", rawTarget)
                        if (normalized == null || cleaned == null || !section.onRenameFrom(normalized)) {
                            allHeadersSafe = false
                            null
                        } else {
                            verifiedTargets += normalized
                            cleaned
                        }
                    }
                    line.startsWith("rename to ") -> {
                        val rawTarget = line.removePrefix("rename to ")
                        val normalized = extractNormalizedPatchHeaderPath(rawTarget, PatchGitPrefix.None)
                        val cleaned = sanitizeSingleDirectivePath("rename to ", rawTarget)
                        if (normalized == null || cleaned == null || !section.onRenameTo(normalized)) {
                            allHeadersSafe = false
                            null
                        } else {
                            verifiedTargets += normalized
                            cleaned
                        }
                    }
                    line.startsWith("copy from ") -> {
                        val rawTarget = line.removePrefix("copy from ")
                        val normalized = extractNormalizedPatchHeaderPath(rawTarget, PatchGitPrefix.None)
                        val cleaned = sanitizeSingleDirectivePath("copy from ", rawTarget)
                        if (normalized == null || cleaned == null || !section.onCopyFrom(normalized)) {
                            allHeadersSafe = false
                            null
                        } else {
                            verifiedTargets += normalized
                            cleaned
                        }
                    }
                    line.startsWith("copy to ") -> {
                        val rawTarget = line.removePrefix("copy to ")
                        val normalized = extractNormalizedPatchHeaderPath(rawTarget, PatchGitPrefix.None)
                        val cleaned = sanitizeSingleDirectivePath("copy to ", rawTarget)
                        if (normalized == null || cleaned == null || !section.onCopyTo(normalized)) {
                            allHeadersSafe = false
                            null
                        } else {
                            verifiedTargets += normalized
                            cleaned
                        }
                    }
                    line.startsWith("new file mode ") -> {
                        if (!section.onNewFileMode()) allHeadersSafe = false
                        line
                    }
                    line.startsWith("deleted file mode ") -> {
                        if (!section.onDeletedFileMode()) allHeadersSafe = false
                        line
                    }
                    else -> {
                        if (v4aInFileHunk && (line.startsWith("+") || line.startsWith("-") || line.startsWith(" "))) {
                            section.onHunk()
                        }
                        line
                    }
                }
            }.joinToString("\n")
    if (pendingOldHeader != null || v4aEnvelopeOpen || verifiedTargets.isEmpty()) {
        allHeadersSafe = false
    }
    return SanitizedPatchResult(
        sanitized = sanitized,
        allHeadersSafe = allHeadersSafe,
        verifiedTargets = verifiedTargets.toList(),
    )
}

private fun extractNormalizedPatchHeaderPath(
    rawTarget: String,
    expectedPrefix: PatchGitPrefix = PatchGitPrefix.None,
): String? {
    val decoded = unquoteSingleGitPath(rawTarget) ?: return null
    return extractSafeRelativePatchPath(decoded, expectedPrefix)
}

private fun sanitizeSingleDirectivePath(
    prefix: String,
    rawTarget: String,
): String? {
    val safe = extractNormalizedPatchHeaderPath(rawTarget, PatchGitPrefix.None) ?: return null
    return "$prefix${formatGitHeaderPath("", safe)}"
}

private fun JSONObject.editPreview(): ApprovalEditPreview? {
    val rawPath = (opt("path") as? String)?.takeIf { it.isNotBlank() } ?: return null
    val path = sanitizeEditPreviewPathList(rawPath) ?: return null
    val old = opt("old_text")
    if (!has("old_text") || (old !== JSONObject.NULL && old !is String)) return null
    val new = opt("new_text") as? String ?: return null
    val tool = opt("tool_name") as? String ?: return null
    if (tool !in setOf("write_file", "patch")) return null
    val args = optJSONObject("arguments") ?: return null
    val mode = args.opt("mode")
    if (tool == "patch" && mode != null && mode !== JSONObject.NULL && mode !in setOf("patch", "replace")) return null
    val rawPaths = optJSONArray("paths") ?: return null
    val rawPathStrings = rawPaths.promptStrings()
    if (rawPathStrings.size != rawPaths.length()) return null
    val paths = rawPathStrings.map { sanitizeEditPreviewSinglePath(it) ?: return null }
    val isPatch = tool == "patch" && mode == "patch"
    if (isPatch) {
        val checked = sanitizePatchHeadersDetailed(new)
        if (!checked.allHeadersSafe || checked.verifiedTargets.isEmpty()) return null
        val verifiedTargets = checked.verifiedTargets
        val declaredMatchesVerifiedBasenames =
            paths.size == verifiedTargets.size &&
                verifiedTargets.indices.all { idx ->
                    val declared = paths[idx]
                    val verifiedBase = verifiedTargets[idx].substringAfterLast('/')
                    '/' !in declared && declared == verifiedBase && rawPathStrings[idx].trim() != declared
                } &&
                path == paths.joinToString(", ")
        val effectivePaths = if (declaredMatchesVerifiedBasenames) paths else verifiedTargets
        val effectivePath = if (declaredMatchesVerifiedBasenames) path else verifiedTargets.joinToString(", ")
        return ApprovalEditPreview(effectivePath, effectivePaths, old as? String, checked.sanitized, true)
    }
    return ApprovalEditPreview(path, paths, old as? String, new, false)
}

private fun JSONArray?.promptStrings(): List<String> =
    this
        ?.let { array ->
            (0 until array.length()).mapNotNull { (array.opt(it) as? String)?.takeIf(String::isNotBlank) }
        }.orEmpty()

internal fun nativeSingleClarification(payload: JSONObject): Part.Clarify? {
    val id = payload.clean("prompt_id")
    val question = payload.toClarifyQuestion(id) ?: return null
    return Part.Clarify(
        id,
        listOf(question),
        batch = false,
        expiresAt = payload.promptDeadline(),
        restored = payload.opt("restored") == true,
    )
}

internal data class NativeReverseClarification(
    val sessionId: String,
    val prompt: Part.Clarify,
)

internal fun JSONObject.nativeReverseClarification(): NativeReverseClarification? {
    if (opt("method") != "clarify" || opt("jsonrpc") != "2.0" || has("result") || has("error")) return null
    val id = (opt("id") as? String)?.takeIf { it.startsWith("srq-") && it.length > 4 } ?: return null
    val params = optJSONObject("params") ?: return null
    val sessionId = params.clean("session_id").takeIf(String::isNotBlank) ?: return null
    val array = params.optJSONArray("questions") ?: return null
    val questions =
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { it.toClarifyQuestion(it.clean("qid")) }
        }
    if (questions.isEmpty() || questions.size != array.length() || questions.map { it.qid }.distinct().size != questions.size) return null
    val locked = params.optJSONObject("answers")
    if (params.has("answers") && locked == null) return null
    if (locked != null &&
        locked.keys().asSequence().any { key ->
            questions.none { it.qid == key } || (!locked.isNull(key) && locked.opt(key) !is String)
        }
    ) {
        return null
    }
    val answers = questions.filter { locked?.has(it.qid) == true }.associate { it.qid to it.decodeAnswer(locked?.opt(it.qid)) }
    return NativeReverseClarification(sessionId, Part.Clarify(id, questions, batch = true, lockedAnswers = answers))
}

internal const val CLARIFY_RECOMMENDED_LABEL = "(Recommended)"

internal fun String.clarifyChoiceValue(): String = removeSuffix(CLARIFY_RECOMMENDED_LABEL).trim()

private fun JSONObject.toClarifyQuestion(id: String): ClarifyQuestion? {
    val question = nativeText("question")
    if (id.isBlank() || question.isBlank()) return null
    val choices = optJSONArray("choices").promptStrings().filter { it.clarifyChoiceValue().length in 1..8000 }
    return ClarifyQuestion(id, question, choices, opt("multi_select") == true && choices.isNotEmpty())
}

private fun ClarifyQuestion.decodeAnswer(value: Any?): List<String>? {
    val raw = (value as? String)?.takeIf(String::isNotBlank) ?: return null
    return if (multiSelect) {
        runCatching { JSONArray(raw).promptStrings() }.getOrElse { listOf(raw) }
    } else {
        listOf(raw)
    }
}

private fun ClarifyQuestion.normalizeAnswer(values: List<String>?): List<String>? {
    require(multiSelect || values.orEmpty().size <= 1)
    return values
        .orEmpty()
        .mapNotNull { value ->
            val cooked = if (value in choices) value.clarifyChoiceValue() else value.trim()
            cooked.takeIf(String::isNotEmpty)
        }.takeIf { it.isNotEmpty() }
}

private fun ClarifyQuestion.encodeAnswer(normalized: List<String>?): String? =
    normalized?.let {
        if (multiSelect) JSONArray(it).toString() else it.single()
    }

internal fun LiveTurn.lockClarification(
    requestId: String,
    qid: String,
    answer: List<String>?,
) {
    parts =
        parts.map { part ->
            if (part is Part.Clarify && part.requestId == requestId && part.questions.any { it.qid == qid }) {
                part.copy(lockedAnswers = part.lockedAnswers + (qid to answer))
            } else {
                part
            }
        }
}

internal fun LiveTurn.resolveClarification(
    requestId: String,
    result: String,
) {
    clarifyDrafts.remove(requestId)
    clarifyPositions.remove(requestId)
    awaitingClarify.remove(requestId)
    promptFeedback.remove(requestId)
    parts =
        parts.map { part ->
            if (part is Part.Clarify &&
                part.requestId == requestId &&
                (part.resolved == null || (part.resolved == "expired" && result == "resolved"))
            ) {
                part.copy(resolved = result)
            } else {
                part
            }
        }
}

internal fun LiveTurn.showClarification(prompt: Part.Clarify) {
    val previous = parts.filterIsInstance<Part.Clarify>().firstOrNull { it.requestId == prompt.requestId }
    if (previous == null) {
        parts = parts + prompt
    } else if (previous.resolved == null) {
        if (previous.questions != prompt.questions || previous.batch != prompt.batch) {
            // A request id is not transferable to different questions, even when the qids are reused.
            resolveClarification(prompt.requestId, "expired")
            return
        }
        val updated =
            prompt.copy(
                lockedAnswers = previous.lockedAnswers + prompt.lockedAnswers,
                expiresAt = listOfNotNull(previous.expiresAt, prompt.expiresAt).minOrNull(),
                restored = previous.restored || prompt.restored,
            )
        parts = parts.map { if (it === previous) updated else it }
    }
}

internal fun Part.Approval.hasConcreteAction(): Boolean = approvalHasConcreteAction(command, edit, kind, path, host)

internal fun Part.Approval.canExpandScope(): Boolean = edit == null && !editUnavailable && hasConcreteAction()

// The gateway supplies choices, but no reliable tool or device ID. Never infer scope from text.
internal fun Part.Approval.canRespond(
    choice: String,
    contract: NativeChatContract?,
): Boolean =
    resolved == null &&
        !promptExpired() &&
        choice in choices &&
        when (choice) {
            "deny" -> true
            "once" -> !editUnavailable
            "session" -> contract == NativeChatContract.SessionAuthority && canExpandScope()
            "always" -> contract != null && allowPermanent && canExpandScope()
            else -> false
        }

// Session Authority v1.0.8 gateway/session_controls.py accepts exactly four response fields.
// A denial explanation is a separate Desktop capability for access and network cards.
internal fun Part.Approval.offersDenialReason(contract: NativeChatContract?): Boolean =
    contract == NativeChatContract.PlainDesktop && kind?.lowercase() in setOf("access", "network")

private fun JSONObject.resolvedFlag(): Boolean =
    when (opt("resolved")) {
        true, 1, 1L -> true
        false, 0, 0L -> false
        else -> throw invalidPromptReply()
    }

/** Neither contract requires a ref or echoed decision. Every supplied echo must describe this action. */
private fun JSONObject.checkPromptReceipt(
    profile: String,
    session: String,
    id: String,
    generation: Long?,
    status: String,
    choice: String? = null,
    reason: String? = null,
    answer: Any? = null,
    question: String? = null,
) {
    val ref = optJSONObject("ref")
    if (!matchesActionOwner(profile, session) ||
        !actionSignalsAgree() ||
        has("ref") &&
        ref?.opt("session_id") != session ||
        ref?.has("ref") == true
    ) {
        throw invalidPromptReply()
    }
    val resolved =
        when (status) {
            "resolved", "already_resolved" -> true
            "expired" -> false
            "ok" -> question != null && optJSONArray("remaining")?.length() == 0
            else -> throw invalidPromptReply()
        }
    for (row in listOfNotNull(this, ref)) {
        if (row.has("execution_generation") &&
            (generation == null || row.nativeInteger("execution_generation") != generation) ||
            row.has("request_id") &&
            row.opt("request_id") != id ||
            row.has("prompt_id") &&
            row.opt("prompt_id") != id ||
            row.has("question_id") &&
            (question == null || row.opt("question_id") != question) ||
            row.has("acknowledged") &&
            row.opt("acknowledged") != true ||
            row.has("status") &&
            row.opt("status") != status ||
            row.has("resolved") &&
            row.resolvedFlag() != resolved ||
            row.has("choice") &&
            (choice == null || row.opt("choice") != choice) ||
            row.has("reason") &&
            row.opt("reason") != reason ||
            row.has("all") &&
            row.opt("all") != false ||
            row.has("answer") &&
            (answer == null || row.opt("answer") != answer) ||
            row.has("remaining") &&
            (
                question == null ||
                    row.optJSONArray("remaining")?.toString() != optJSONArray("remaining")?.toString()
            )
        ) {
            throw invalidPromptReply()
        }
    }
}

internal suspend fun NativeGatewayConnection.respondNativeApproval(
    sessionId: String,
    generation: Long?,
    prompt: Part.Approval,
    choice: String,
    reason: String? = null,
    beforeSend: () -> Unit = {},
): NativePromptStatus {
    require(prompt.canRespond(choice, contract))
    require(reason.isNullOrBlank() || choice == "deny" && prompt.offersDenialReason(contract))
    val cleanReason =
        if (choice == "deny") {
            reason.checkedDenialReason()
        } else {
            null
        }
    if (contract == NativeChatContract.PlainDesktop) {
        val params =
            JSONObject()
                .put("session_id", sessionId)
                .put("request_id", prompt.requestId)
                .put("choice", choice)
                .apply { if (cleanReason != null) put("reason", cleanReason) }
        val result = call("approval.respond", params, beforeSend)
        val resolved = result.resolvedFlag()
        result.checkPromptReceipt(
            profile,
            sessionId,
            prompt.requestId,
            generation,
            if (resolved) "resolved" else "expired",
            choice = choice,
            reason = cleanReason,
        )
        return if (resolved) NativePromptStatus.Resolved else NativePromptStatus.Expired
    }
    return respondToPrompt(
        "approval.respond",
        sessionId,
        requireNotNull(generation),
        prompt.requestId,
        "choice",
        choice,
        beforeSend = beforeSend,
    )
}

internal suspend fun NativeGatewayConnection.submitNativeClarification(
    sessionId: String,
    generation: Long,
    prompt: Part.Clarify,
    answers: Map<String, List<String>?>,
    skipAll: Boolean = false,
    beforeLock: () -> Unit = {},
    onLocked: (String, List<String>?) -> Unit = { _, _ -> },
): NativePromptStatus {
    require(sessionId.isNotBlank() && generation >= 0 && prompt.resolved == null)
    if (prompt.promptExpired()) return NativePromptStatus.Expired
    val expected = prompt.questions.map { it.qid }.toSet()
    require(expected.isNotEmpty() && answers.keys.all { it in expected } && (skipAll || answers.isNotEmpty()))
    if (!prompt.batch) {
        val question = prompt.questions.single()
        val answer = if (skipAll) null else question.normalizeAnswer(answers[question.qid])
        val status =
            respondToPrompt(
                "clarify.respond",
                sessionId,
                generation,
                prompt.requestId,
                "answer",
                question.encodeAnswer(answer).orEmpty(),
                beforeSend = beforeLock,
            )
        if (status == NativePromptStatus.Resolved) onLocked(question.qid, answer)
        return status
    }
    if (skipAll) {
        if (!ownsClarificationBatch(prompt.requestId, sessionId, generation)) return NativePromptStatus.Expired
        skipClarificationBatch(prompt.requestId, sessionId, generation, beforeLock)
        return NativePromptStatus.AwaitingSettlement
    }
    // The last unanswered question settles the batch immediately. Send intentional revisions first.
    val pending = (expected - prompt.lockedAnswers.keys).toMutableSet()
    val updates = prompt.questions.filter { it.qid in answers }.sortedBy { it.qid !in prompt.lockedAnswers }
    for (question in updates) {
        val answer = question.normalizeAnswer(answers[question.qid])
        if (!ownsClarificationBatch(prompt.requestId, sessionId, generation)) return NativePromptStatus.Expired
        val encoded = question.encodeAnswer(answer) ?: JSONObject.NULL
        val reply =
            call(
                "clarify.lock",
                JSONObject()
                    .put("request_id", prompt.requestId)
                    .put("question_id", question.qid)
                    .put("answer", encoded),
                beforeSend = beforeLock,
            )
        val status = reply.opt("status") as? String ?: throw invalidPromptReply()
        reply.checkPromptReceipt(profile, sessionId, prompt.requestId, generation, status, answer = encoded, question = question.qid)
        if (status == "expired") return NativePromptStatus.Expired
        val remaining = reply.optJSONArray("remaining") ?: throw invalidPromptReply()
        val ids = remaining.promptStrings()
        if (status != "ok" ||
            ids.size != remaining.length() ||
            ids.distinct().size != ids.size ||
            ids.any { it !in expected || it == question.qid }
        ) {
            throw invalidPromptReply()
        }
        onLocked(question.qid, answer)
        pending.remove(question.qid)
        if (ids.isEmpty()) return if (pending.isEmpty()) NativePromptStatus.Resolved else NativePromptStatus.AlreadyResolved
        // Another viewer may have changed this batch between two replies. Re-read before sending any more.
        if (ids.toSet() != pending) return NativePromptStatus.Open
    }
    return NativePromptStatus.Open
}

private suspend fun NativeGatewayConnection.respondToPrompt(
    method: String,
    sessionId: String,
    generation: Long,
    id: String,
    field: String,
    value: String,
    beforeSend: () -> Unit = {},
): NativePromptStatus {
    require(sessionId.isNotBlank() && generation >= 0 && id.isNotBlank())
    val params =
        JSONObject()
            .put("session_id", sessionId)
            .put("execution_generation", generation)
            .put("prompt_id", id)
            .put(field, value)
    val reply =
        try {
            call(method, params, beforeSend)
        } catch (error: NativeGatewayRpcException) {
            if (error.reason == "stale_generation" || error.reason == "not_found") {
                return NativePromptStatus.Expired
            }
            throw error
        }
    val status = reply.opt("status") as? String ?: throw invalidPromptReply()
    if (reply.opt("prompt_id") != id) throw invalidPromptReply()
    reply.checkPromptReceipt(
        profile,
        sessionId,
        id,
        generation,
        status,
        choice = value.takeIf { field == "choice" },
        answer = value.takeIf { field == "answer" },
    )
    return when (status) {
        "resolved" -> NativePromptStatus.Resolved
        "already_resolved" -> NativePromptStatus.AlreadyResolved
        else -> throw invalidPromptReply()
    }
}

private fun invalidPromptReply() = ApiException("暂时无法确认回复是否送达", maybeAccepted = true)
