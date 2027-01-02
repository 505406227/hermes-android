package app.hermes.android

import android.content.Context
import android.content.res.Resources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

internal enum class NativePromptStatus { Open, Review, Resolved, AlreadyResolved, Expired, AwaitingSettlement }

internal val nativePromptEventTypes = setOf("approval.request", "approval.settled", "clarify.request", "clarify.settled")

private val canonicalApprovalChoices = setOf("once", "deny", "session", "always")

internal fun isAnyApprovalSpaceChar(ch: Char): Boolean = ch.isWhitespace() || Character.isSpaceChar(ch)

internal fun String.trimApprovalSpaces(): String = trim(::isAnyApprovalSpaceChar)

internal fun String?.isApprovalVisuallyBlank(): Boolean = this == null || trimApprovalSpaces().isEmpty()

private fun isRedactedKeyChar(ch: Char): Boolean = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-'

private const val REDACTED_TOKEN_LITERAL = "[REDACTED]"

/** Redacted display text paired with structural concrete-target status independent of display placeholders. */
internal data class RedactedText(
    val value: String,
    val hasConcreteContent: Boolean,
)

/** Linear O(n) stripper for `[REDACTED]` (or [token]) and `key = "<token>"` spans without backtracking. */
internal fun stripRedactedTokensLinear(
    input: String,
    token: String = REDACTED_TOKEN_LITERAL,
): String {
    if (token.isEmpty()) return input
    var searchFrom = 0
    var first = input.indexOf(token, searchFrom)
    if (first < 0) return input
    val out = StringBuilder(input.length)
    var copiedUntil = 0
    while (first >= 0) {
        var tokenStart = first
        var tokenEnd = first + token.length
        var p = first - 1
        val quote =
            if (p >= copiedUntil && (input[p] == '\'' || input[p] == '"')) {
                input[p].also { p-- }
            } else {
                null
            }
        while (p >= copiedUntil && (input[p] == ' ' || input[p] == '\t')) p--
        if (p >= copiedUntil && input[p] == '=') {
            p--
            while (p >= copiedUntil && (input[p] == ' ' || input[p] == '\t')) p--
            val keyEnd = p + 1
            while (p >= copiedUntil && isRedactedKeyChar(input[p])) p--
            val keyStart = p + 1
            if (keyStart < keyEnd) {
                tokenStart = keyStart
                if (quote != null && tokenEnd < input.length && input[tokenEnd] == quote) {
                    tokenEnd++
                }
            }
        }
        out.append(input, copiedUntil, tokenStart)
        copiedUntil = tokenEnd
        searchFrom = tokenEnd
        first = input.indexOf(token, searchFrom)
    }
    out.append(input, copiedUntil, input.length)
    return out.toString()
}

private val concretePunctuationChars = setOf('@', '/', ':', '?', '#', '=', '&', '\'', '"', '-', '_', '.', ',')

private val concreteTargetSchemePrefixRegex = Regex("""^[A-Za-z][A-Za-z0-9+.-]*://""")

private fun knownApprovalRedactionSentinels(): List<String> =
    listOf(
        REDACTED_PATH_SENTINEL,
        REDACTED_CREDENTIAL_SENTINEL,
        REDACTED_LINK_SENTINEL,
        APPROVAL_OVERSIZED_PLACEHOLDER,
    )

/** Checks whether [value] contains concrete target text after removing structural or known redaction markers. */
internal fun hasConcreteApprovalText(
    value: String,
    extraCredentialTokens: List<String> = emptyList(),
    extraPathTokens: List<String> = emptyList(),
): Boolean {
    val normalized = normalizeApprovalControlsForRedaction(value).trimApprovalSpaces()
    if (normalized.isEmpty()) return false
    var stripped = normalized.replaceFirst(concreteTargetSchemePrefixRegex, "")
    stripped = stripRedactedTokensLinear(stripped, REDACTED_TOKEN_LITERAL)
    for (sentinel in knownApprovalRedactionSentinels()) {
        stripped = stripped.replace(sentinel, "")
    }
    if (extraCredentialTokens.isNotEmpty() || extraPathTokens.isNotEmpty()) {
        val extraTokens =
            buildList {
                for (token in extraCredentialTokens) {
                    if (token.isNotEmpty()) add(token to true)
                }
                for (sentinel in extraPathTokens) {
                    if (sentinel.isNotEmpty()) add(sentinel to false)
                }
            }.sortedByDescending { it.first.length }
        for ((token, isCredential) in extraTokens) {
            stripped =
                if (isCredential) {
                    stripRedactedTokensLinear(stripped, token)
                } else {
                    stripped.replace(token, "")
                }
        }
    }
    return stripped.any { !isAnyApprovalSpaceChar(it) && it !in concretePunctuationChars }
}

private fun String?.isConcreteApprovalValue(): Boolean {
    val normalized = this?.let(::normalizeApprovalControlsForRedaction)?.trimApprovalSpaces().orEmpty()
    if (normalized.isEmpty()) return false
    val stripped =
        stripRedactedTokensLinear(normalized)
            .replace(REDACTED_PATH_SENTINEL, "")
            .replace(REDACTED_CREDENTIAL_SENTINEL, "")
            .replace(APPROVAL_OVERSIZED_PLACEHOLDER, "")
            .trimApprovalSpaces()
    if (stripped.isEmpty()) return false
    return if (stripped.length != normalized.length) {
        stripped.any { !isAnyApprovalSpaceChar(it) && it !in concretePunctuationChars }
    } else {
        true
    }
}

internal fun approvalHasConcreteAction(
    command: String,
    edit: ApprovalEditPreview?,
    kind: String?,
    path: String?,
    host: String?,
): Boolean =
    when {
        edit != null -> true
        kind.equals("access", ignoreCase = true) -> path.isConcreteApprovalValue()
        kind.equals("network", ignoreCase = true) -> host.isConcreteApprovalValue()
        else -> command.isConcreteApprovalValue() || path.isConcreteApprovalValue() || host.isConcreteApprovalValue()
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
        return raw.trimApprovalSpaces().takeIf(String::isNotEmpty)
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
            ""
        } else {
            sanitizeApprovalFreeText(payload.nativeText("description"))
        }

    // PendingControls stamps envelope kind="approval" on SessionAuthority requests and carries approval_kind.
    val explicitApprovalKind = scopedText("approval_kind", ignoreCaseCompare = true)?.take(64)
    val rawKind = scopedText("kind", ignoreCaseCompare = true, ignoreTopLevelEnvelope = "approval")?.take(64)
    if (explicitApprovalKind != null && rawKind != null && !explicitApprovalKind.equals(rawKind, ignoreCase = true)) {
        fieldConflict = true
    }
    val kind = explicitApprovalKind ?: rawKind
    val path = scopedText("path")?.let { boundedSanitize(it, 2048, ::sanitizeApprovalFreeText) }
    val access = scopedText("access", ignoreCaseCompare = true)?.let { boundedSanitize(it, 64, ::sanitizeApprovalFreeText) }
    val host = scopedText("host", ignoreCaseCompare = true)?.let { boundedSanitize(it, 512, ::sanitizeApprovalHost) }
    val risk = scopedText("risk")?.let { boundedSanitize(it, 256, ::sanitizeApprovalFreeText) }
    var toolName = scopedText("tool_name")?.let { boundedSanitize(it, 128, ::sanitizeApprovalFreeText) }
    if (carriesEdit && edit != null && toolName != null) {
        val editTool = payload.optJSONObject("edit")?.opt("tool_name") as? String
        if (editTool != null && !toolName.equals(editTool, ignoreCase = false)) {
            fieldConflict = true
            toolName = null
        }
    }

    // Per v1.1.1 ApprovalRequestParams: access requires path and network requires host.
    if (kind.equals("access", ignoreCase = true) && path.isApprovalVisuallyBlank()) return null
    if (kind.equals("network", ignoreCase = true) && host.isApprovalVisuallyBlank()) return null

    // Never infer a destination from command text, paths, hostnames or a prompt id.
    val device = payload.verifiedApprovalDevice(toolName) { fieldConflict = true }

    val allowPermanentFlag = scopedBoolean("allow_permanent")
    val allowSessionFlag = scopedBoolean("allow_session")
    val smartDeniedFlag = scopedBoolean("smart_denied")
    if (allowPermanentFlag == false && "always" in offered) fieldConflict = true
    if (allowSessionFlag == false && "session" in offered) fieldConflict = true
    if (smartDeniedFlag == true && ("session" in offered || "always" in offered)) fieldConflict = true

    val runsOn = scopedText("runs_on", ignoreCaseCompare = true)?.let { boundedSanitize(it, 64, ::sanitizeApprovalFreeText) }
    val why = scopedText("why")?.let { boundedSanitize(it, 512, ::sanitizeApprovalFreeText) }
    if (payload.has("boundary") && !payload.isNull("boundary") && payload.optJSONObject("boundary") == null) fieldConflict = true
    if (payload.has("rule_proposal") && !payload.isNull("rule_proposal") && payload.optJSONObject("rule_proposal") == null) {
        fieldConflict = true
    }
    if (payload.has("effect") && !payload.isNull("effect") && payload.optJSONObject("effect") == null) fieldConflict = true
    val carriesJobs = payload.has("jobs") && !payload.isNull("jobs")
    val rawJobs = payload.optJSONArray("jobs")
    var jobsIssue = carriesJobs && rawJobs == null
    if (jobsIssue) fieldConflict = true
    val boundary =
        payload.optJSONObject("boundary")?.toApprovalBoundary(
            onBooleanIssue = { booleanTypeIssue = true },
            onFieldIssue = { fieldConflict = true },
        )
    val ruleProposal = payload.optJSONObject("rule_proposal")?.toApprovalRuleProposal { fieldConflict = true }
    val effect =
        payload.optJSONObject("effect")?.toApprovalEffect(
            onBooleanIssue = { booleanTypeIssue = true },
            onFieldIssue = { fieldConflict = true },
        )
    val jobs =
        rawJobs
            ?.toApprovalJobs {
                fieldConflict = true
                jobsIssue = true
            }.orEmpty()
    val jobsUnavailable = carriesJobs && (jobsIssue || (rawJobs != null && rawJobs.length() > 0 && jobs.isEmpty()))

    val hasAction = approvalHasConcreteAction(safeCommand, edit, kind, path, host)
    val anyOversizedField =
        listOf(path, access, host, risk, toolName, runsOn, why).any { it == APPROVAL_OVERSIZED_PLACEHOLDER } ||
            boundary?.mounts?.paths?.any { it == APPROVAL_OVERSIZED_PLACEHOLDER } == true ||
            effect?.account == APPROVAL_OVERSIZED_PLACEHOLDER ||
            effect?.recipients?.any { it == APPROVAL_OVERSIZED_PLACEHOLDER } == true ||
            effect?.unreadable?.any { it == APPROVAL_OVERSIZED_PLACEHOLDER } == true ||
            jobs.any { it.name == APPROVAL_OVERSIZED_PLACEHOLDER || it.summary == APPROVAL_OVERSIZED_PLACEHOLDER }
    val oversizedTarget =
        path == APPROVAL_OVERSIZED_PLACEHOLDER ||
            host == APPROVAL_OVERSIZED_PLACEHOLDER
    val oversizedPrimaryTarget =
        (kind.equals("access", ignoreCase = true) && path == APPROVAL_OVERSIZED_PLACEHOLDER) ||
            (kind.equals("network", ignoreCase = true) && host == APPROVAL_OVERSIZED_PLACEHOLDER) ||
            (oversizedTarget && !hasAction)
    val effectNonReusable =
        effect != null &&
            (
                effect.account.isApprovalVisuallyBlank() ||
                    effect.account == APPROVAL_OVERSIZED_PLACEHOLDER ||
                    effect.recipients.isEmpty() ||
                    effect.recipients.any { it.isApprovalVisuallyBlank() || it == APPROVAL_OVERSIZED_PLACEHOLDER } ||
                    effect.unreadable.isNotEmpty()
            )
    val expansionBlocked =
        carriesEdit ||
            fieldConflict ||
            booleanTypeIssue ||
            choiceTypeIssue ||
            !hasAction ||
            smartDeniedFlag == true ||
            effectNonReusable ||
            anyOversizedField ||
            jobs.isNotEmpty()
    val allowPermanent = !expansionBlocked && allowPermanentFlag == true
    val allowSession = !expansionBlocked && allowSessionFlag != false
    val choices =
        offered.filter { choice ->
            when (choice) {
                "deny" -> true
                "once" -> !editUnavailable && !jobsUnavailable && !oversizedPrimaryTarget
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
        runsOn = runsOn,
        boundary = boundary,
        why = why,
        ruleProposal = ruleProposal,
        effect = effect,
        jobs = jobs,
        jobsUnavailable = jobsUnavailable,
    )
}

private const val APPROVAL_SANITIZE_INPUT_LIMIT = 4096
internal const val REDACTED_PATH_SENTINEL = "[路径已隐藏]"
internal const val REDACTED_CREDENTIAL_SENTINEL = "[凭据已隐藏]"
internal const val REDACTED_LINK_SENTINEL = "[链接已隐藏]"
internal const val APPROVAL_OVERSIZED_PLACEHOLDER = "[内容过长已隐藏]"

internal fun boundedSanitize(
    raw: String,
    maxDisplay: Int,
    sanitize: (String) -> String,
): String? {
    val trimmed = raw.trimApprovalSpaces()
    if (trimmed.isEmpty()) return null
    if (trimmed.length > APPROVAL_SANITIZE_INPUT_LIMIT) return APPROVAL_OVERSIZED_PLACEHOLDER
    return sanitize(trimmed)
        .take(maxDisplay)
        .trimApprovalSpaces()
        .takeIf(String::isNotEmpty)
}

private fun JSONObject.toApprovalBoundary(
    onBooleanIssue: () -> Unit = {},
    onFieldIssue: () -> Unit = {},
): ApprovalBoundary? {
    if (has("mounts") && !isNull("mounts") && optJSONObject("mounts") == null) onFieldIssue()
    if (has("network") && !isNull("network") && optJSONObject("network") == null) onFieldIssue()
    val mountsObj = optJSONObject("mounts")
    val pathsArray = mountsObj?.optJSONArray("paths")
    if (mountsObj != null && mountsObj.has("paths") && !mountsObj.isNull("paths") && pathsArray == null) {
        onFieldIssue()
    }
    if (pathsArray != null && (pathsArray.length() > 64 || (0 until pathsArray.length()).any { pathsArray.opt(it) !is String })) {
        onFieldIssue()
    }
    val hostAccess =
        if (mountsObj == null || !mountsObj.has("host_access") || mountsObj.isNull("host_access")) {
            null
        } else {
            (mountsObj.opt("host_access") as? Boolean) ?: run {
                onBooleanIssue()
                null
            }
        }
    val host =
        (opt("host") as? String)?.trim()?.takeIf { it in setOf("tool_host", "device") } ?: run {
            onFieldIssue()
            return null
        }
    val availability =
        (opt("availability") as? String)
            ?.trim()
            ?.takeIf { it in setOf("verified", "configured", "unavailable", "unknown") }
            ?: run {
                onFieldIssue()
                return null
            }
    if (mountsObj == null) {
        onFieldIssue()
        return null
    }
    val mountScope =
        (mountsObj.opt("scope") as? String)
            ?.trim()
            ?.takeIf { it in setOf("host", "device", "listed", "unknown") }
            ?: run {
                onFieldIssue()
                return null
            }
    val mountSource =
        (mountsObj.opt("source") as? String)
            ?.trim()
            ?.takeIf { it in setOf("verified", "configured", "unknown") }
            ?: run {
                onFieldIssue()
                return null
            }
    if (mountScope == "listed" && pathsArray == null) {
        onFieldIssue()
    }
    val mountPaths =
        buildList {
            if (pathsArray != null) {
                if (pathsArray.length() > 64) onFieldIssue()
                for (index in 0 until minOf(pathsArray.length(), 64)) {
                    val raw = pathsArray.opt(index)
                    if (raw !is String || raw.trimApprovalSpaces().isEmpty()) {
                        onFieldIssue()
                        continue
                    }
                    val clean = boundedSanitize(raw, 512, ::sanitizeApprovalFreeText)
                    if (clean == null) {
                        onFieldIssue()
                        continue
                    }
                    add(clean)
                }
            }
        }
    val netObj =
        optJSONObject("network") ?: run {
            onFieldIssue()
            return null
        }
    val netPolicy =
        (netObj.opt("policy") as? String)
            ?.trim()
            ?.takeIf { it in setOf("unrestricted", "on", "off", "unknown") }
            ?: run {
                onFieldIssue()
                return null
            }
    val netSource =
        (netObj.opt("source") as? String)
            ?.trim()
            ?.takeIf { it in setOf("verified", "configured", "unknown") }
            ?: run {
                onFieldIssue()
                return null
            }
    return ApprovalBoundary(
        host = host,
        availability = availability,
        mounts =
            ApprovalBoundaryMounts(
                mountScope,
                mountSource,
                mountPaths,
                hostAccess,
                pathsTruncated = pathsArray != null && pathsArray.length() > 64,
            ),
        network = ApprovalBoundaryNetwork(netPolicy, netSource),
    )
}

private fun JSONObject.toApprovalRuleProposal(onFieldIssue: () -> Unit = {}): ApprovalRuleProposal? {
    val kind =
        (opt("kind") as? String)?.trim()?.takeIf { it == "command_patterns" } ?: run {
            onFieldIssue()
            return null
        }
    val scope =
        (opt("scope") as? String)?.trim()?.takeIf { it == "profile" } ?: run {
            onFieldIssue()
            return null
        }
    val patternKeysArray =
        optJSONArray("pattern_keys") ?: run {
            onFieldIssue()
            return null
        }
    if (patternKeysArray.length() == 0 || patternKeysArray.length() > 32) {
        onFieldIssue()
    }
    val keys =
        buildList {
            for (index in 0 until minOf(patternKeysArray.length(), 32)) {
                val raw = patternKeysArray.opt(index)
                if (raw !is String) {
                    onFieldIssue()
                    continue
                }
                val trimmed = raw.trimApprovalSpaces()
                if (trimmed.isEmpty() || trimmed.length > 256) {
                    onFieldIssue()
                    continue
                }
                val clean = sanitizeApprovalFreeText(trimmed).trimApprovalSpaces()
                if (clean.isEmpty()) {
                    onFieldIssue()
                    continue
                }
                add(clean)
            }
        }.distinct()
    if (keys.isEmpty()) {
        onFieldIssue()
        return null
    }
    return ApprovalRuleProposal(kind, scope, keys)
}

private fun JSONObject.toApprovalEffect(
    onBooleanIssue: () -> Unit = {},
    onFieldIssue: () -> Unit = {},
): ApprovalEffect? {
    val recipientsArray = optJSONArray("recipients")
    if (has("recipients") && !isNull("recipients") && recipientsArray == null) onFieldIssue()
    if (recipientsArray != null &&
        (recipientsArray.length() > 32 || (0 until recipientsArray.length()).any { recipientsArray.opt(it) !is String })
    ) {
        onFieldIssue()
    }
    val unreadableArray = optJSONArray("unreadable")
    if (has("unreadable") && !isNull("unreadable") && unreadableArray == null) onFieldIssue()
    if (unreadableArray != null &&
        (unreadableArray.length() > 32 || (0 until unreadableArray.length()).any { unreadableArray.opt(it) !is String })
    ) {
        onFieldIssue()
    }
    if (has("account") && !isNull("account") && opt("account") !is String) onFieldIssue()
    val reversible =
        if (!has("reversible") || isNull("reversible")) {
            null
        } else {
            (opt("reversible") as? Boolean) ?: run {
                onBooleanIssue()
                null
            }
        }
    val action =
        (opt("action") as? String)
            ?.trim()
            ?.takeIf { it in setOf("send", "draft", "delete") }
            ?: run {
                onFieldIssue()
                return null
            }
    val recipients =
        buildList {
            if (recipientsArray != null) {
                if (recipientsArray.length() > 32) onFieldIssue()
                for (index in 0 until minOf(recipientsArray.length(), 32)) {
                    val raw = recipientsArray.opt(index)
                    if (raw !is String || raw.trimApprovalSpaces().isEmpty()) {
                        onFieldIssue()
                        continue
                    }
                    val clean = boundedSanitize(raw, 256, ::sanitizeApprovalHost)
                    if (clean == null) {
                        onFieldIssue()
                        continue
                    }
                    add(clean)
                }
            }
        }
    val account =
        (opt("account") as? String)
            ?.let { raw -> boundedSanitize(raw, 256, ::sanitizeApprovalHost) }
    val unreadable =
        buildList {
            if (unreadableArray != null) {
                if (unreadableArray.length() > 32) onFieldIssue()
                for (index in 0 until minOf(unreadableArray.length(), 32)) {
                    val raw = unreadableArray.opt(index)
                    if (raw !is String || raw.trimApprovalSpaces().isEmpty()) {
                        onFieldIssue()
                        continue
                    }
                    val clean = boundedSanitize(raw, 512, ::sanitizeApprovalFreeText)
                    if (clean == null) {
                        onFieldIssue()
                        continue
                    }
                    add(clean)
                }
            }
        }
    return ApprovalEffect(
        action,
        recipients,
        account,
        reversible,
        unreadable,
        recipientsTruncated = recipientsArray != null && recipientsArray.length() > 32,
        unreadableTruncated = unreadableArray != null && unreadableArray.length() > 32,
    )
}

private fun JSONArray.toApprovalJobs(onIssue: () -> Unit = {}): List<ApprovalJobInfo> =
    buildList {
        if (length() > 64) onIssue()
        val seen = HashSet<Int>()
        for (i in 0 until minOf(length(), 64)) {
            val row = optJSONObject(i)
            if (row == null) {
                onIssue()
                continue
            }
            val rawIdx = row.opt("index")
            val rawLong =
                when (rawIdx) {
                    is Int -> rawIdx.toLong()
                    is Long -> rawIdx
                    else -> {
                        onIssue()
                        continue
                    }
                }
            if (rawLong !in 1L..10_000L) {
                onIssue()
                continue
            }
            val index = rawLong.toInt()
            if (!seen.add(index)) {
                onIssue()
                continue
            }
            if ((row.has("name") && !row.isNull("name") && row.opt("name") !is String) ||
                (row.has("summary") && !row.isNull("summary") && row.opt("summary") !is String)
            ) {
                onIssue()
                continue
            }
            val name = boundedSanitize(row.nativeText("name"), 128, ::sanitizeApprovalFreeText).orEmpty()
            val summary = boundedSanitize(row.nativeText("summary"), 512, ::sanitizeApprovalFreeText).orEmpty()
            add(ApprovalJobInfo(index, name, summary))
        }
    }

private data class EditApprovalSummaryTemplates(
    val incomplete: String,
    val pathHidden: String,
    val singleFile: (String) -> String,
    val listJoin: (String, String) -> String,
    val filesMore: (String) -> String,
    val filesSummary: (Int, String) -> String,
) {
    companion object {
        fun fromResources(resources: Resources): EditApprovalSummaryTemplates =
            EditApprovalSummaryTemplates(
                incomplete = resources.getString(R.string.approval_edit_preview_incomplete),
                pathHidden = resources.getString(R.string.approval_edit_path_hidden),
                singleFile = { target -> resources.getString(R.string.approval_edit_single_file, target) },
                listJoin = { acc, item -> resources.getString(R.string.approval_list_join, acc, item) },
                filesMore = { head -> resources.getString(R.string.approval_edit_files_more, head) },
                filesSummary = { count, files ->
                    resources.getQuantityString(R.plurals.approval_edit_files_summary, count, count, files)
                },
            )
    }
}

private fun buildEditApprovalSafeSummaryCore(
    edit: ApprovalEditPreview?,
    editUnavailable: Boolean,
    templates: EditApprovalSummaryTemplates,
): String {
    if (editUnavailable || edit == null) {
        return templates.incomplete
    }
    val targets =
        if (edit.isPatch) {
            val checked = sanitizePatchHeadersDetailed(edit.newText)
            if (!checked.allHeadersSafe || checked.verifiedTargets.isEmpty()) {
                return templates.incomplete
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
        targets.isEmpty() -> templates.pathHidden
        targets.size == 1 -> templates.singleFile(targets.first())
        else -> {
            val head = targets.take(2).reduce(templates.listJoin)
            val display = if (targets.size > 2) templates.filesMore(head) else head
            templates.filesSummary(targets.size, display)
        }
    }
}

internal fun buildEditApprovalSafeSummary(
    edit: ApprovalEditPreview?,
    editUnavailable: Boolean,
    resources: Resources,
): String = buildEditApprovalSafeSummaryCore(edit, editUnavailable, EditApprovalSummaryTemplates.fromResources(resources))

internal fun buildEditApprovalSafeSummary(
    edit: ApprovalEditPreview?,
    editUnavailable: Boolean,
    context: Context,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String = buildEditApprovalSafeSummary(edit, editUnavailable, context.forHermesLocale(locale).resources)

internal fun approvalSafeSummary(
    command: String,
    description: String,
    edit: ApprovalEditPreview?,
    editUnavailable: Boolean,
    resources: Resources,
): String =
    if (edit != null || editUnavailable) {
        buildEditApprovalSafeSummary(edit, editUnavailable, resources)
    } else {
        sanitizeApprovalFreeText(description).ifBlank { sanitizeApprovalFreeText(command) }
    }

internal fun approvalSafeSummary(
    command: String,
    description: String,
    edit: ApprovalEditPreview?,
    editUnavailable: Boolean,
    context: Context,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String = approvalSafeSummary(command, description, edit, editUnavailable, context.forHermesLocale(locale).resources)

internal fun Part.Approval.safeSummary(resources: Resources): String =
    approvalSafeSummary(command, description, edit, editUnavailable, resources)

internal fun Part.Approval.safeSummary(
    context: Context,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String = approvalSafeSummary(command, description, edit, editUnavailable, context, locale)

internal fun ApprovalInfo.safeSummary(resources: Resources): String =
    approvalSafeSummary(command, description, edit, editUnavailable, resources)

internal fun ApprovalInfo.safeSummary(
    context: Context,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String = approvalSafeSummary(command, description, edit, editUnavailable, context, locale)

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
        !matchesReceiptProfileAliases(profile) ||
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
private val pemPrivateKeyRegex =
    Regex("-----BEGIN [A-Z0-9 ]{0,32}PRIVATE KEY-----[\\s\\S]*?(?:-----END [A-Z0-9 ]{0,32}PRIVATE KEY-----|$)")
private const val ADDRESS_WS = "\\s\\u0085\\u00A0\\u1680\\u180E\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000"

private val sensitiveKeyStems =
    listOf(
        "api_key",
        "api-key",
        "apikey",
        "access_token",
        "access-token",
        "accesstoken",
        "refresh_token",
        "refresh-token",
        "refreshtoken",
        "auth_token",
        "auth-token",
        "authtoken",
        "bearer_token",
        "bearer-token",
        "bearertoken",
        "private_key",
        "private-key",
        "privatekey",
        "client_secret",
        "client-secret",
        "clientsecret",
        "secret_key",
        "secret-key",
        "secretkey",
        "session_key",
        "session-key",
        "sessionkey",
        "password",
        "passwd",
        "token",
        "secret",
        "credential",
    )

private fun sentWord(word: String): String = word.toCharArray().joinToString("\\u0000?")

private val sensitiveKeySentinelPattern = sensitiveKeyStems.joinToString("|") { sentWord(it) }
private val headerLeadSentinelRegex =
    Regex(
        "(?i)\\u0000((?:${sentWord("Authorization")}|${sentWord("X-API-Key")}|" +
            "${sentWord("X-Auth-Token")}|${sentWord("X-Access-Token")}|${sentWord("Api-Key")})" +
            "[$ADDRESS_WS\\u0000]*:)",
    )
private val knownSecretLeadSentinelRegex =
    Regex(
        "\\u0000((?i:${sentWord("sk-")}|${sentWord("ghp_")}|${sentWord("gho_")}|" +
            "${sentWord("ghu_")}|${sentWord("ghs_")}|${sentWord("ghr_")}|" +
            "${sentWord("github_pat_")}|${sentWord("xox")}|${sentWord("AKIA")}|" +
            "${sentWord("AIza")}|${sentWord("eyJ")}))",
    )
private val authHeaderSentinelRegex =
    Regex(
        "(?i)(^|[$ADDRESS_WS\\u0000;,({:\"'`])" +
            "(${sentWord("Authorization")}[$ADDRESS_WS\\u0000]*:[$ADDRESS_WS\\u0000]*)" +
            "(${sentWord("Bearer")}|${sentWord("Basic")}|${sentWord("Token")}|${sentWord("Digest")})" +
            "([$ADDRESS_WS\\u0000]+)(?=[^$ADDRESS_WS\\u0000\"'`,;])",
    )
private val standaloneSchemeSentinelRegex =
    Regex(
        "(?i)(^|[$ADDRESS_WS\\u0000;,({:\"'`])" +
            "(${sentWord("Bearer")}|${sentWord("Basic")})" +
            "([$ADDRESS_WS\\u0000]+)(?=[A-Za-z0-9._~+/=-])",
    )
private const val SENTINEL_HWS = " \\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\\u0000"
private const val SENTINEL_KEY_PREFIX =
    "(?:[-_]\\u0000?){0,8}(?:(?:[A-Za-z0-9]\\u0000?){1,32}(?:[-_]\\u0000?){1,4}){0,16}"

private val dashedFlagSentinelRegex =
    Regex(
        "(?i)(^|[$ADDRESS_WS\\u0000;,({:\"'`])" +
            "((?:-\\u0000?-\\u0000?|-\\u0000?)(?:$SENTINEL_KEY_PREFIX)(?:$sensitiveKeySentinelPattern))" +
            "([$SENTINEL_HWS]*=[$SENTINEL_HWS]*|[$ADDRESS_WS\\u0000]+)" +
            "(?=[^$ADDRESS_WS\\u0000`;|&)])",
    )
private val assignKeySentinelRegex =
    Regex(
        "(?i)(^|[$ADDRESS_WS\\u0000;,({:\"'`])" +
            "((?:$SENTINEL_KEY_PREFIX)(?:$sensitiveKeySentinelPattern))" +
            "([$SENTINEL_HWS]*=[$SENTINEL_HWS]*)" +
            "(?=[^$ADDRESS_WS\\u0000`;|&)])",
    )
private val authHeaderRegex =
    Regex("(?i)\\b(Authorization[$ADDRESS_WS]*:[$ADDRESS_WS]*(?:(?:Bearer|Basic|Token|Digest)[$ADDRESS_WS]+)?)([^$ADDRESS_WS\"'`,;]{4,})")
private val apiKeyHeaderRegex =
    Regex("(?i)\\b((?:X-API-Key|X-Auth-Token|X-Access-Token|Api-Key)[$ADDRESS_WS]*:[$ADDRESS_WS]*)([^$ADDRESS_WS\"'`,;]{4,})")
private val bearerTokenRegex =
    Regex("(?i)\\b(Bearer|Basic)[$ADDRESS_WS]+([A-Za-z0-9._~+/=-]{8,})")
private val sensitiveQueryParamRegex =
    Regex(
        "(?i)([?&](?:api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|id[_-]?token|token|secret|client[_-]?secret|private[_-]?key|password|passwd|pwd|session[_-]?key|sig|signature)=)([^&$ADDRESS_WS\"'`]+)",
    )
private val sensitiveEqualsAssignRegex =
    Regex(
        "(?i)(^|[\\s\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000;,({\"'`:])((?:--?)?(?:[A-Za-z0-9_-]{0,32}[-_])?(?:api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|bearer[_-]?token|private[_-]?key|client[_-]?secret|secret[_-]?key|session[_-]?key|password|passwd|token|secret|credential))([ \\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000]*=[ \\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000]*)(?:\"([^\"\\r\\n]*)\"|'([^'\\r\\n]*)'|([^\\s\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\"'`;|&)]+))",
    )
private val sensitiveFlagSpaceRegex =
    Regex(
        "(?i)(^|[\\s\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000;,({\"'`:])(--?(?:[A-Za-z0-9_-]{0,32}[-_])?(?:api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|bearer[_-]?token|private[_-]?key|client[_-]?secret|secret[_-]?key|session[_-]?key|password|passwd|token|secret|credential))([ \\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000]+)(?:\"([^\"\\r\\n]*)\"|'([^'\\r\\n]*)'|([^\\s\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\"'`;|&)]+))",
    )
private val sensitiveJsonSecretRegex =
    Regex(
        "(?i)(\"(?:[A-Za-z0-9_-]{0,32}[-_])?(?:api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|private[_-]?key|client[_-]?secret|secret[_-]?key|password|passwd|token|secret)\"[$ADDRESS_WS]*:[$ADDRESS_WS]*)\"([^\"\\r\\n]+)\"",
    )
private val knownSecretTokenRegex =
    Regex(
        "\\b(?:sk-(?:proj-|ant-|live-|test-)?[A-Za-z0-9_-]{16,}|(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|AKIA[0-9A-Z]{16}|AIza[0-9A-Za-z_-]{20,}|eyJ[A-Za-z0-9_-]{10,}\\.eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,})\\b",
    )

private val urlTrailingPunct = setOf('"', '\'', '`', ',', ';', ')', ']', '}')
private val addressTrailingPunct = setOf(')', ']', '}', ',', ';', '"', '\'', '`')
private val addressHardDelims = setOf('/', '\\', '?', '#', '|', '&', '<', '>', '=')
private val addressUsernameStop = setOf('@', '(', ')', '[', ']', '{', '}', ',', ';', '"', '\'', '`', ':')

private fun isApprovalSpaceSeparator(cp: Int): Boolean =
    cp == 0x000B ||
        cp == 0x000C ||
        cp == 0x0085 ||
        cp == 0x180E ||
        cp == 0x2028 ||
        cp == 0x2029 ||
        cp in 0x2061..0x2064 ||
        cp == 0x2800 ||
        cp == 0x3164 ||
        cp == 0xFFA0 ||
        cp == 0x115F ||
        cp == 0x1160 ||
        cp == 0x17B4 ||
        cp == 0x17B5

private fun isApprovalDroppedControl(cp: Int): Boolean =
    cp in 0x0000..0x0008 ||
        cp in 0x000E..0x001F ||
        cp in 0x007F..0x009F ||
        cp == 0x00AD ||
        cp == 0x034F ||
        cp == 0x061C ||
        cp in 0x200B..0x200F ||
        cp in 0x202A..0x202E ||
        cp == 0x2060 ||
        cp in 0x2065..0x206F ||
        cp in 0xFE00..0xFE0F ||
        cp == 0xFEFF ||
        Character.getType(cp) == Character.FORMAT.toInt() ||
        cp in 0xE0000..0xE007F ||
        cp in 0xE0100..0xE01EF

// Check invisible/line separators before Character.FORMAT so U+2061..U+2064 become spaces instead of gluing tokens.
internal fun normalizeApprovalControlsForRedaction(raw: String): String {
    var i = 0
    var needsChange = false
    while (i < raw.length) {
        val cp = raw.codePointAt(i)
        if (isApprovalSpaceSeparator(cp) || isApprovalDroppedControl(cp)) {
            needsChange = true
            break
        }
        i += Character.charCount(cp)
    }
    if (!needsChange) return raw
    return buildString(raw.length) {
        var idx = 0
        while (idx < raw.length) {
            val cp = raw.codePointAt(idx)
            when {
                isApprovalSpaceSeparator(cp) -> append(' ')
                isApprovalDroppedControl(cp) -> Unit
                else -> appendCodePoint(cp)
            }
            idx += Character.charCount(cp)
        }
    }
}

private fun collapseApprovalControlsToSentinel(raw: String): String {
    var i = 0
    var needsChange = false
    while (i < raw.length) {
        val cp = raw.codePointAt(i)
        if (isApprovalSpaceSeparator(cp) || isApprovalDroppedControl(cp)) {
            needsChange = true
            break
        }
        i += Character.charCount(cp)
    }
    if (!needsChange) return raw
    return buildString(raw.length) {
        var idx = 0
        var lastWasSentinel = false
        while (idx < raw.length) {
            val cp = raw.codePointAt(idx)
            when {
                isApprovalSpaceSeparator(cp) -> {
                    append(' ')
                    lastWasSentinel = false
                }
                isApprovalDroppedControl(cp) -> {
                    if (!lastWasSentinel) {
                        append('\u0000')
                        lastWasSentinel = true
                    }
                }
                else -> {
                    appendCodePoint(cp)
                    lastWasSentinel = false
                }
            }
            idx += Character.charCount(cp)
        }
    }
}

private fun isUrlSchemeChar(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '+' || ch == '.' || ch == '-'

private fun isUrlSchemeStart(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'

private fun redactUrlUserInfoLinear(
    text: String,
    credentialPlaceholder: String = REDACTED_TOKEN_LITERAL,
    pathPlaceholder: String = REDACTED_PATH_SENTINEL,
): String {
    if (!text.contains("://")) return text
    val len = text.length
    val out = StringBuilder(len)
    var copiedUntil = 0
    var searchFrom = 0
    var pendingFragStart = -1
    var pendingFragEnd = -1
    var noFragCheckedUntil = -1
    while (searchFrom < len) {
        val sep = text.indexOf("://", searchFrom)
        if (pendingFragStart >= 0 && (sep < 0 || sep >= pendingFragStart)) {
            if (copiedUntil < pendingFragStart) {
                out.append(text, copiedUntil, pendingFragStart)
            }
            copiedUntil = pendingFragEnd
            searchFrom = maxOf(searchFrom, pendingFragEnd)
            pendingFragStart = -1
            pendingFragEnd = -1
            if (sep >= 0 && sep < copiedUntil) {
                searchFrom = copiedUntil
                continue
            }
        }
        if (sep < 0) break
        var schemeStart = sep
        while (schemeStart > copiedUntil && isUrlSchemeChar(text[schemeStart - 1])) {
            schemeStart--
        }
        val schemeLen = sep - schemeStart
        val validScheme =
            schemeLen >= 1 &&
                isUrlSchemeStart(text[schemeStart]) &&
                (schemeStart == 0 || !isUrlSchemeChar(text[schemeStart - 1]))
        if (!validScheme) {
            searchFrom = sep + 3
            continue
        }
        val openQuote =
            if (schemeStart > 0 && text[schemeStart - 1] in setOf('"', '\'', '`')) {
                text[schemeStart - 1]
            } else {
                null
            }
        val authStart = sep + 3
        var authEnd = authStart
        while (authEnd < len) {
            val ch = text[authEnd]
            if (isAnyApprovalSpaceChar(ch) || ch == '/' || ch == '?' || ch == '#' || ch == '<' || ch == '>' || ch == openQuote) {
                break
            }
            authEnd++
        }
        var lastAt = -1
        for (idx in authEnd - 1 downTo authStart) {
            if (text[idx] == '@') {
                lastAt = idx
                break
            }
        }
        var firstColon = -1
        if (lastAt >= authStart) {
            for (idx in authStart until lastAt) {
                if (text[idx] == ':') {
                    firstColon = idx
                    break
                }
            }
        }
        if (firstColon < authStart || firstColon + 1 >= lastAt) {
            searchFrom = maxOf(authEnd, sep + 3)
            continue
        }
        var hostEnd = authEnd
        if (openQuote == null) {
            while (hostEnd > lastAt + 1 && text[hostEnd - 1] in urlTrailingPunct) {
                hostEnd--
            }
        }
        out.append(text, copiedUntil, authStart)
        out.append("$credentialPlaceholder@")
        out.append(text, lastAt + 1, hostEnd)
        var cursor = hostEnd
        if (hostEnd < authEnd && authEnd < len && text[authEnd] in setOf('/', '?', '#')) {
            out.append(text, hostEnd, authEnd)
            cursor = authEnd
        }
        if (cursor == authEnd && cursor < len && text[cursor] == '/') {
            var pathEnd = cursor
            while (pathEnd < len) {
                val ch = text[pathEnd]
                if (isAnyApprovalSpaceChar(ch) || ch == '?' || ch == '#' || ch == '<' || ch == '>' || ch == openQuote) {
                    break
                }
                pathEnd++
            }
            var trimmedPathEnd = pathEnd
            if (openQuote == null) {
                while (trimmedPathEnd > cursor + 1 && text[trimmedPathEnd - 1] in urlTrailingPunct) {
                    trimmedPathEnd--
                }
            }
            out.append("/$pathPlaceholder")
            if (trimmedPathEnd < pathEnd) {
                out.append(text, trimmedPathEnd, pathEnd)
            }
            cursor = pathEnd
        }
        if (cursor < len && text[cursor] == '?') {
            if (pendingFragStart < 0 && cursor >= noFragCheckedUntil) {
                var qEnd = cursor
                while (qEnd < len) {
                    val ch = text[qEnd]
                    if (isAnyApprovalSpaceChar(ch) || ch == '#' || ch == '<' || ch == '>' || ch == openQuote) {
                        break
                    }
                    qEnd++
                }
                if (qEnd < len && text[qEnd] == '#') {
                    var fragEnd = qEnd
                    while (fragEnd < len) {
                        val ch = text[fragEnd]
                        if (isAnyApprovalSpaceChar(ch) || ch == '<' || ch == '>' || ch == openQuote) {
                            break
                        }
                        fragEnd++
                    }
                    pendingFragStart = qEnd
                    pendingFragEnd = fragEnd
                } else {
                    noFragCheckedUntil = qEnd
                }
            }
        } else if (cursor < len && text[cursor] == '#') {
            while (cursor < len) {
                val ch = text[cursor]
                if (isAnyApprovalSpaceChar(ch) || ch == '<' || ch == '>' || ch == openQuote) {
                    break
                }
                cursor++
            }
        }
        copiedUntil = cursor
        searchFrom = maxOf(cursor, sep + 3)
    }
    if (copiedUntil == 0) return text
    out.append(text, copiedUntil, len)
    return out.toString()
}

private fun redactSingleAddressSegment(
    seg: String,
    out: StringBuilder,
    credentialPlaceholder: String = REDACTED_TOKEN_LITERAL,
) {
    val lastAt = seg.lastIndexOf('@')
    if (lastAt <= 0) {
        out.append(seg)
        return
    }
    var hostEnd = seg.length
    while (hostEnd > lastAt + 1 && seg[hostEnd - 1] in addressTrailingPunct) {
        hostEnd--
    }
    var searchStart = 0
    for (idx in 0 until minOf(lastAt, seg.length - 6)) {
        if (seg[idx] == ':' || seg[idx] == '@') break
        val boundaryOk = idx == 0 || !seg[idx - 1].isLetterOrDigit()
        if (boundaryOk && seg.regionMatches(idx, "mailto:", 0, 7, ignoreCase = true)) {
            searchStart = idx + 7
            break
        }
    }
    var firstColon = -1
    for (idx in searchStart until lastAt) {
        if (seg[idx] == ':') {
            firstColon = idx
            break
        }
    }
    if (firstColon < searchStart || firstColon + 1 >= lastAt) {
        out.append(seg)
        return
    }
    var usernameStart = searchStart
    for (idx in firstColon - 1 downTo searchStart) {
        if (seg[idx] in addressUsernameStop) {
            usernameStart = idx + 1
            break
        }
    }
    out.append(seg, 0, usernameStart)
    out.append(credentialPlaceholder)
    out.append(seg, lastAt, hostEnd)
    out.append(seg, hostEnd, seg.length)
}

private fun redactAddressChunkLinear(
    chunk: String,
    out: StringBuilder,
    credentialPlaceholder: String = REDACTED_TOKEN_LITERAL,
) {
    val lastAtInChunk = chunk.lastIndexOf('@')
    if (lastAtInChunk < 0 || !chunk.contains(':')) {
        out.append(chunk)
        return
    }
    var segStart = 0
    var leftAt = -1
    var hasDotAfterAt = false
    var lastHostEnd = -1
    for (idx in chunk.indices) {
        val ch = chunk[idx]
        if (ch == '@') {
            leftAt = idx
            hasDotAfterAt = false
            lastHostEnd = idx + 1
            continue
        }
        if (leftAt >= segStart) {
            if (ch == '.') hasDotAfterAt = true
            if (ch !in addressTrailingPunct) lastHostEnd = idx + 1
        }
        if ((ch == ',' || ch == ';') && leftAt >= segStart && idx < lastAtInChunk) {
            val isLocalhost =
                lastHostEnd - (leftAt + 1) == 9 &&
                    chunk.regionMatches(leftAt + 1, "localhost", 0, 9, ignoreCase = true)
            if (hasDotAfterAt || isLocalhost) {
                redactSingleAddressSegment(chunk.substring(segStart, idx), out, credentialPlaceholder)
                out.append(ch)
                segStart = idx + 1
                leftAt = -1
                hasDotAfterAt = false
                lastHostEnd = -1
            }
        }
    }
    redactSingleAddressSegment(chunk.substring(segStart), out, credentialPlaceholder)
}

private fun redactAddressUserInfoLinear(
    text: String,
    credentialPlaceholder: String = REDACTED_TOKEN_LITERAL,
): String {
    if (!text.contains(':') || !text.contains('@')) return text
    val out = StringBuilder(text.length)
    val len = text.length
    var i = 0
    while (i < len) {
        if (isAnyApprovalSpaceChar(text[i])) {
            out.append(text[i])
            i++
            continue
        }
        val tokStart = i
        var hasColon = false
        var hasAt = false
        while (i < len && !isAnyApprovalSpaceChar(text[i])) {
            val ch = text[i]
            if (ch == ':') hasColon = true
            if (ch == '@') hasAt = true
            i++
        }
        if (!hasColon || !hasAt) {
            out.append(text, tokStart, i)
            continue
        }
        var partStart = tokStart
        for (j in tokStart until i) {
            if (text[j] in addressHardDelims) {
                if (partStart < j) {
                    redactAddressChunkLinear(text.substring(partStart, j), out, credentialPlaceholder)
                }
                out.append(text[j])
                partStart = j + 1
            }
        }
        if (partStart < i) {
            redactAddressChunkLinear(text.substring(partStart, i), out, credentialPlaceholder)
        }
    }
    return out.toString()
}

private fun isSafeSecretPlaceholder(
    value: String,
    credentialPlaceholder: String = REDACTED_TOKEN_LITERAL,
): Boolean =
    value.isEmpty() ||
        value == REDACTED_TOKEN_LITERAL ||
        value == credentialPlaceholder ||
        value.startsWith("$")

private fun redactApprovalCredentialsCore(
    normalized: String,
    credentialPlaceholder: String = REDACTED_TOKEN_LITERAL,
    pathPlaceholder: String = REDACTED_PATH_SENTINEL,
): String {
    var text = pemPrivateKeyRegex.replace(normalized) { credentialPlaceholder }
    text = redactUrlUserInfoLinear(text, credentialPlaceholder, pathPlaceholder)
    text =
        authHeaderRegex.replace(text) { m ->
            val secret = m.groupValues[2]
            if (isSafeSecretPlaceholder(secret, credentialPlaceholder)) {
                m.value
            } else {
                "${m.groupValues[1]}$credentialPlaceholder"
            }
        }
    text =
        apiKeyHeaderRegex.replace(text) { m ->
            val secret = m.groupValues[2]
            if (isSafeSecretPlaceholder(secret, credentialPlaceholder)) {
                m.value
            } else {
                "${m.groupValues[1]}$credentialPlaceholder"
            }
        }
    text =
        bearerTokenRegex.replace(text) { m ->
            val secret = m.groupValues[2]
            if (isSafeSecretPlaceholder(secret, credentialPlaceholder)) {
                m.value
            } else {
                "${m.groupValues[1]} $credentialPlaceholder"
            }
        }
    text =
        sensitiveQueryParamRegex.replace(text) { m ->
            val secret = m.groupValues[2]
            if (isSafeSecretPlaceholder(secret, credentialPlaceholder)) {
                m.value
            } else {
                "${m.groupValues[1]}$credentialPlaceholder"
            }
        }
    text =
        sensitiveEqualsAssignRegex.replace(text) { m ->
            val doubleQuoted = m.groups[4]?.value
            val singleQuoted = m.groups[5]?.value
            val bare = m.groups[6]?.value
            val value = doubleQuoted ?: singleQuoted ?: bare.orEmpty()
            if (isSafeSecretPlaceholder(value, credentialPlaceholder)) {
                m.value
            } else {
                val redacted =
                    when {
                        doubleQuoted != null -> "\"$credentialPlaceholder\""
                        singleQuoted != null -> "'$credentialPlaceholder'"
                        else -> credentialPlaceholder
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
            if (isSafeSecretPlaceholder(value, credentialPlaceholder) || (bare != null && bare.startsWith("-"))) {
                m.value
            } else {
                val redacted =
                    when {
                        doubleQuoted != null -> "\"$credentialPlaceholder\""
                        singleQuoted != null -> "'$credentialPlaceholder'"
                        else -> credentialPlaceholder
                    }
                "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}$redacted"
            }
        }
    text =
        sensitiveJsonSecretRegex.replace(text) { m ->
            val value = m.groupValues[2]
            if (isSafeSecretPlaceholder(value, credentialPlaceholder)) {
                m.value
            } else {
                "${m.groupValues[1]}\"$credentialPlaceholder\""
            }
        }
    text = knownSecretTokenRegex.replace(text) { credentialPlaceholder }
    return text
}

internal fun redactApprovalCredentials(
    raw: String,
    credentialPlaceholder: String = REDACTED_TOKEN_LITERAL,
    pathPlaceholder: String = REDACTED_PATH_SENTINEL,
): String {
    if (raw.isEmpty()) return raw
    val sentinelText = collapseApprovalControlsToSentinel(raw)
    if (sentinelText.indexOf('\u0000') < 0) {
        return redactApprovalCredentialsCore(sentinelText, credentialPlaceholder, pathPlaceholder)
    }
    var expanded = headerLeadSentinelRegex.replace(sentinelText) { m -> " ${m.groupValues[1]}" }
    expanded = knownSecretLeadSentinelRegex.replace(expanded) { m -> " ${m.groupValues[1]}" }
    expanded =
        authHeaderSentinelRegex.replace(expanded) { m ->
            val lead = if (m.groupValues[1] == "\u0000") " " else m.groupValues[1]
            val rawSep = m.groupValues[4]
            val sep = if (rawSep.any { it != '\u0000' }) rawSep.replace("\u0000", "") else " "
            "$lead${m.groupValues[2]}${m.groupValues[3]}$sep"
        }
    expanded =
        standaloneSchemeSentinelRegex.replace(expanded) { m ->
            val lead = if (m.groupValues[1] == "\u0000") " " else m.groupValues[1]
            val rawSep = m.groupValues[3]
            val sep = if (rawSep.any { it != '\u0000' }) rawSep.replace("\u0000", "") else " "
            "$lead${m.groupValues[2]}$sep"
        }
    expanded =
        dashedFlagSentinelRegex.replace(expanded) { m ->
            val lead = if (m.groupValues[1] == "\u0000") " " else m.groupValues[1]
            val rawSep = m.groupValues[3]
            val sep = if (rawSep.any { it != '\u0000' }) rawSep.replace("\u0000", "") else " "
            "$lead${m.groupValues[2]}$sep"
        }
    expanded =
        assignKeySentinelRegex.replace(expanded) { m ->
            val lead = if (m.groupValues[1] == "\u0000") " " else m.groupValues[1]
            val rawSep = m.groupValues[3]
            val sep = if (rawSep.any { it != '\u0000' }) rawSep.replace("\u0000", "") else " "
            "$lead${m.groupValues[2]}$sep"
        }
    val boundaryFixed = expanded.replace("\u0000", "")
    val redactedBoundary = redactApprovalCredentialsCore(boundaryFixed, credentialPlaceholder, pathPlaceholder)
    val spaced = sentinelText.replace('\u0000', ' ')
    val redactedSpaced = redactApprovalCredentialsCore(spaced, credentialPlaceholder, pathPlaceholder)
    return if (countRedactedMarkers(redactedSpaced, credentialPlaceholder) >
        countRedactedMarkers(redactedBoundary, credentialPlaceholder)
    ) {
        redactedSpaced
    } else {
        redactedBoundary
    }
}

private fun countRedactedMarkers(
    text: String,
    marker: String = REDACTED_TOKEN_LITERAL,
): Int {
    if (marker.isEmpty()) return 0
    var count = 0
    var idx = 0
    while (idx >= 0) {
        val next = text.indexOf(marker, idx)
        if (next < 0) break
        count++
        idx = next + marker.length
    }
    return count
}

private const val PUA_START = 0xE000
private const val PUA_END = 0xF8FF

private fun isLowerHexChar(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f'

private fun pickRedactionMarkers(input: String): Pair<String, String> {
    val used = BooleanArray(PUA_END - PUA_START + 1)
    for (ch in input) {
        val code = ch.code
        if (code in PUA_START..PUA_END) {
            used[code - PUA_START] = true
        }
    }
    val single = ArrayList<String>(2)
    for (idx in used.indices) {
        if (!used[idx]) {
            single.add((PUA_START + idx).toChar().toString())
            if (single.size == 2) return single[0] to single[1]
        }
    }
    // Single-char PUA pool is nearly exhausted; pick two distinct bracketed markers that are
    // strictly disjoint (neither contains the other) and absent from [input] in O(N).
    val blocked = HashSet<String>()
    var idx = 0
    val len = input.length
    while (idx + 3 < len) {
        val lead = input[idx]
        if ((lead == '\uE000' || lead == '\uE001') && input[idx + 1] == '\uE002') {
            var end = idx + 2
            while (end < len && isLowerHexChar(input[end])) {
                end++
            }
            if (end > idx + 2 && end < len && input[end] == '\uE003') {
                blocked.add(input.substring(idx + 2, end))
                idx = end + 1
            } else {
                idx = end
            }
        } else {
            idx++
        }
    }
    var suffix = 0
    while (suffix.toString(16) in blocked) {
        suffix++
    }
    val hex = suffix.toString(16)
    return "\uE000\uE002$hex\uE003" to "\uE001\uE002$hex\uE003"
}

private fun replaceMarkersLongerFirst(
    text: String,
    credMarker: String,
    credReplacement: String,
    pathMarker: String,
    pathReplacement: String,
): String =
    if (pathMarker.length > credMarker.length) {
        text
            .replace(pathMarker, pathReplacement)
            .replace(credMarker, credReplacement)
    } else {
        text
            .replace(credMarker, credReplacement)
            .replace(pathMarker, pathReplacement)
    }

internal fun redactApprovalCredentialsAndAddresses(
    raw: String,
    credentialPlaceholder: String = REDACTED_TOKEN_LITERAL,
    pathPlaceholder: String = REDACTED_PATH_SENTINEL,
): String =
    redactAddressUserInfoLinear(
        redactApprovalCredentials(raw, credentialPlaceholder, pathPlaceholder),
        credentialPlaceholder,
    )

internal fun redactApprovalCredentialsAndAddressesStructured(
    raw: String,
    credentialPlaceholder: String = REDACTED_TOKEN_LITERAL,
    pathPlaceholder: String = REDACTED_PATH_SENTINEL,
): RedactedText {
    val (credMarker, pathMarker) = pickRedactionMarkers(raw)
    val structural = redactApprovalCredentialsAndAddresses(raw, credMarker, pathMarker)
    val display =
        replaceMarkersLongerFirst(
            structural,
            credMarker,
            credentialPlaceholder,
            pathMarker,
            pathPlaceholder,
        )
    return RedactedText(
        value = display,
        hasConcreteContent =
            hasConcreteApprovalText(
                structural,
                extraCredentialTokens = listOf(credMarker),
                extraPathTokens = listOf(pathMarker),
            ),
    )
}

internal fun sanitizeApprovalHostStructured(
    raw: String,
    credentialPlaceholder: String = REDACTED_TOKEN_LITERAL,
    hostCredentialPlaceholder: String = REDACTED_CREDENTIAL_SENTINEL,
    pathPlaceholder: String = REDACTED_PATH_SENTINEL,
): RedactedText {
    val (credMarker, pathMarker) = pickRedactionMarkers(raw)
    val preRedacted = redactApprovalCredentialsAndAddresses(raw, credMarker, pathMarker).trimApprovalSpaces()
    val structural = sanitizeFreeTextHostPathsWith(preRedacted, credMarker, pathMarker)
    val displayPreRedacted =
        replaceMarkersLongerFirst(
            preRedacted,
            credMarker,
            credentialPlaceholder,
            pathMarker,
            pathPlaceholder,
        )
    val display =
        if (structural == preRedacted) {
            displayPreRedacted
        } else {
            sanitizeFreeTextHostPathsWith(displayPreRedacted, hostCredentialPlaceholder, pathPlaceholder)
        }
    return RedactedText(
        value = display,
        hasConcreteContent =
            hasConcreteApprovalText(
                structural,
                extraCredentialTokens = listOf(credMarker),
                extraPathTokens = listOf(pathMarker),
            ),
    )
}

internal fun sanitizeApprovalHost(raw: String): String =
    sanitizeFreeTextHostPaths(
        redactApprovalCredentialsAndAddresses(raw)
            .trimApprovalSpaces(),
    )

internal fun sanitizeApprovalFreeText(raw: String): String = sanitizeFreeTextHostPaths(redactApprovalCredentialsAndAddresses(raw))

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

internal fun JSONArray?.promptStrings(limit: Int = Int.MAX_VALUE): List<String> =
    if (this == null || limit <= 0) {
        emptyList()
    } else {
        buildList {
            for (index in 0 until length()) {
                if (size >= limit) break
                val text = (opt(index) as? String)?.takeIf(String::isNotBlank) ?: continue
                add(text)
            }
        }
    }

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

internal fun Part.Approval.canExpandScope(): Boolean =
    edit == null && !editUnavailable && !jobsUnavailable && jobs.isEmpty() && hasConcreteAction()

// The gateway supplies choices, but no reliable tool or device ID. Never infer scope from text.
internal fun Part.Approval.canRespond(
    choice: String,
    contract: NativeChatContract?,
    include: List<Int>? = null,
): Boolean =
    resolved == null &&
        !promptExpired() &&
        choice in choices &&
        (include == null || (choice != "deny" && jobs.isNotEmpty())) &&
        when (choice) {
            "deny" -> true
            "once" ->
                !editUnavailable &&
                    !jobsUnavailable &&
                    (
                        jobs.isEmpty() ||
                            (
                                when (contract) {
                                    NativeChatContract.SessionAuthority -> !include.isNullOrEmpty()
                                    NativeChatContract.PlainDesktop -> include != null
                                    null -> false
                                } &&
                                    include != null &&
                                    include.size == include.toSet().size &&
                                    include.all { idx -> jobs.any { it.index == idx } }
                            )
                    )
            "session" -> contract == NativeChatContract.SessionAuthority && canExpandScope()
            "always" -> contract != null && allowPermanent && canExpandScope()
            else -> false
        }

// Session Authority v1.1.1 gateway/session_controls.py accepts four fields plus optional include.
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
        !matchesReceiptProfileAliases(profile) ||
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
    include: List<Int>? = null,
    beforeSend: () -> Unit = {},
): NativePromptStatus {
    require(prompt.canRespond(choice, contract, include))
    require(reason.isNullOrBlank() || choice == "deny" && prompt.offersDenialReason(contract))
    val cleanReason =
        if (choice == "deny") {
            reason.checkedDenialReason()
        } else {
            null
        }
    val validInclude =
        if (include == null) {
            if (contract == NativeChatContract.SessionAuthority && prompt.jobs.isNotEmpty() && choice != "deny") {
                throw IllegalArgumentException("SessionAuthority requires non-empty include for batched job approvals")
            }
            null
        } else {
            require(choice != "deny")
            require(prompt.jobs.isNotEmpty())
            require(include.size <= 256)
            if (contract == NativeChatContract.SessionAuthority) require(include.isNotEmpty())
            val allowed = prompt.jobs.mapTo(HashSet()) { it.index }
            val distinct = include.distinct()
            require(distinct.size == include.size && distinct.all { it in 1..10_000 && it in allowed })
            distinct
        }
    if (contract == NativeChatContract.PlainDesktop) {
        val params =
            JSONObject()
                .put("session_id", sessionId)
                .put("request_id", prompt.requestId)
                .put("choice", choice)
                .apply {
                    if (cleanReason != null) put("reason", cleanReason)
                    if (validInclude != null) put("include", JSONArray(validInclude))
                }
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
        include = validInclude,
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
    include: List<Int>? = null,
    beforeSend: () -> Unit = {},
): NativePromptStatus {
    require(sessionId.isNotBlank() && generation >= 0 && id.isNotBlank())
    val params =
        JSONObject()
            .put("session_id", sessionId)
            .put("execution_generation", generation)
            .put("prompt_id", id)
            .put(field, value)
            .apply {
                if (include != null) put("include", JSONArray(include))
            }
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
