package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

internal data class NativeProfileDirectory(
    val defaultProfile: String,
    val profiles: List<String>,
    val activeProfile: String = defaultProfile,
    val summaries: Map<String, BotProfileSummary> = emptyMap(),
)

internal fun NativeProfileDirectory.restrictedTo(allowed: Set<String>): NativeProfileDirectory {
    if (profiles.all { it in allowed }) return this
    return copy(
        defaultProfile = defaultProfile.takeIf { it in allowed }.orEmpty(),
        activeProfile = activeProfile.takeIf { it in allowed }.orEmpty(),
        profiles = profiles.filter { it in allowed },
        summaries = summaries.filterKeys { it in allowed },
    )
}

internal val nativeProfileName = Regex("[a-z0-9][a-z0-9_-]{0,63}")

internal val allowedReasoningEfforts =
    setOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")

// The extended choice is a per-route chat capability, never a blanket cron or Kanban setting.
internal const val PERSISTENT_EFFORT = "persistent"
internal val sessionReasoningEfforts = allowedReasoningEfforts + PERSISTENT_EFFORT

internal val allowedServiceTiers =
    setOf("normal", "fast", "auto", "cold", "ultrafast")

internal val groupApprovalChoices = setOf("once", "deny")

internal val SAFE_WORKFLOW_COMMAND_NAMES = setOf("goal", "loop", "plan", "refine", "moa")

internal val FORBIDDEN_WORKFLOW_COMMAND_NAMES =
    setOf(
        "yolo",
        "voice",
        "approvals",
        "cron",
        "skills",
        "memory",
        "login",
        "debug",
        "autoprune",
        "pause",
        "blueprint",
        "curator",
        "kanban",
        "shell",
        "cmd",
    )

internal val FOREIGN_SESSION_SOURCES = setOf("claude", "codex")

internal const val MAX_REACTION_EMOJI_CODE_POINTS = 16
internal const val MAX_SUBAGENT_TAIL_BYTES = 16_384

private val sha256HexPattern = Regex("[0-9a-fA-F]{64}")

internal fun isValidMessageReactionEmoji(value: String): Boolean {
    if (value.isEmpty() || value != value.trim()) return false
    val count = value.codePointCount(0, value.length)
    if (count !in 1..MAX_REACTION_EMOJI_CODE_POINTS) return false
    val hasKeycap = '\u20E3' in value
    var hasEmojiSymbol = false
    var i = 0
    while (i < value.length) {
        val cp = value.codePointAt(i)
        i += Character.charCount(cp)
        if (Character.isISOControl(cp) || Character.isWhitespace(cp)) return false
        if (cp == '<'.code || cp == '>'.code || cp == '"'.code || cp == '\''.code || cp == '/'.code || cp == '\\'.code || cp == ';'.code) {
            return false
        }
        val isAsciiLetter = cp in 'a'.code..'z'.code || cp in 'A'.code..'Z'.code
        val isAsciiDigit = cp in '0'.code..'9'.code
        if (isAsciiLetter) return false
        if (isAsciiDigit && !hasKeycap) return false
        if (cp in 0x2600..0x27BF ||
            cp in 0x1F000..0x1FAFF ||
            cp in 0x2300..0x23FF ||
            cp in 0x2B00..0x2BFF ||
            cp == 0x203C ||
            cp == 0x2049 ||
            cp == 0x2122 ||
            cp == 0x2139 ||
            cp == 0x00A9 ||
            cp == 0x00AE ||
            cp == 0x20E3
        ) {
            hasEmojiSymbol = true
        }
    }
    return hasEmojiSymbol
}

internal fun isSafeOpaqueForeignSessionId(value: String): Boolean {
    if (value.isBlank() || value != value.trim() || value.length > 256) return false
    if (value == "." || value == ".." || ".." in value) return false
    if (value.any { it == '/' || it == '\\' || it == '?' || it == '#' || it.isWhitespace() || it.isISOControl() }) {
        return false
    }
    val lower = value.lowercase()
    if ("://" in lower ||
        lower.startsWith("file:") ||
        lower.startsWith("http:") ||
        lower.startsWith("https:") ||
        lower.startsWith("data:")
    ) {
        return false
    }
    if (value.length >= 2 && value[0].isLetter() && value[1] == ':') return false
    return true
}

internal fun isSafePeerHttpsTargetUrl(value: String): Boolean =
    value.isNotBlank() && parseDashboardServer(value) is DashboardServerInput.Valid

private fun foreignListParamsAllowed(params: JSONObject): Boolean =
    params.keysAre("source", "offset", "limit") &&
        (!params.has("source") || params.isNull("source") || params.opt("source") in FOREIGN_SESSION_SOURCES) &&
        (!params.has("offset") || params.strictNonNegInt("offset")) &&
        (!params.has("limit") || params.strictIntIn("limit", 1..50))

private fun foreignIdParamsAllowed(params: JSONObject): Boolean =
    params.keysAre("id") &&
        params.strictNonBlankString("id", 256) &&
        (params.opt("id") as? String)?.let(::isSafeOpaqueForeignSessionId) == true

internal fun JSONObject.profileNames(): List<String> {
    val rows = optJSONArray("profiles") ?: throw invalidProfileDirectory()
    val names =
        List(rows.length()) { index ->
            (rows.optJSONObject(index)?.opt("name") as? String)?.takeIf(nativeProfileName::matches) ?: throw invalidProfileDirectory()
        }
    if (names.toSet().size != names.size) throw invalidProfileDirectory()
    return names
}

internal fun JSONObject.profileDirectory(
    selection: JSONObject,
    names: List<String> = profileNames(),
): NativeProfileDirectory {
    fun profile(key: String): String =
        (selection.opt(key) as? String)?.takeIf(nativeProfileName::matches) ?: throw invalidProfileDirectory()

    val rows = optJSONArray("profiles") ?: throw invalidProfileDirectory()
    val summaries =
        names
            .mapIndexedNotNull { index, name ->
                val row = rows.getJSONObject(index)
                if (row.has("display_name") || row.has("bot_title")) {
                    name to
                        BotProfileSummary(
                            name,
                            row.opt("display_name") as? String ?: "",
                            row.opt("bot_title") as? String ?: "",
                            false,
                            null,
                            null,
                        )
                } else {
                    null
                }
            }.toMap()
    return NativeProfileDirectory(profile("current"), names, profile("active"), summaries)
}

internal fun JSONObject.toRuntimeSummary(): RuntimeSummary {
    fun JSONObject.nonBlankString(key: String): String? = (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

    fun JSONObject.nonBlankScalar(key: String): String? =
        when (val value = opt(key)) {
            is String -> value.trim().takeIf { it.isNotEmpty() }
            is Int, is Long -> value.toString()
            else -> null
        }

    val instanceId = nonBlankString("instance_id")
    val authorityEpoch = nonBlankScalar("authority_epoch")
    // P0-2 redline: never retain non-canonical host paths in RuntimeSummary.profileId.
    val profileId = (opt("profile_id") as? String)?.takeIf(nativeProfileName::matches)
    val modelObj = optJSONObject("model")
    val model =
        nonBlankString("model")
            ?: modelObj?.let { it.nonBlankString("default") ?: it.nonBlankString("name") ?: it.nonBlankString("id") }
    val provider =
        nonBlankString("provider")
            ?: modelObj?.nonBlankString("provider")
    val capabilities =
        when (val raw = opt("capabilities")) {
            is JSONArray ->
                List(raw.length()) { index -> (raw.opt(index) as? String)?.trim() }
                    .filterNotNull()
                    .filter { it.isNotEmpty() }
                    .distinct()
            is JSONObject ->
                raw
                    .keys()
                    .asSequence()
                    .filter { key -> key.isNotBlank() && raw.opt(key) == true }
                    .map { it.trim() }
                    .distinct()
                    .sorted()
                    .toList()
            else -> emptyList()
        }
    return RuntimeSummary(
        instanceId = instanceId,
        authorityEpoch = authorityEpoch,
        profileId = profileId,
        model = model,
        provider = provider,
        capabilities = capabilities,
        firstTurn = firstTurnCapabilities(),
    )
}

internal fun JSONObject.onlyProfile(name: String): JSONObject {
    val rows = optJSONArray("profiles") ?: throw invalidProfileDirectory()
    val row =
        (0 until rows.length()).mapNotNull(rows::optJSONObject).singleOrNull { it.opt("name") == name }
            ?: throw NativeGatewayRpcException(4003, "profile_mismatch")
    return JSONObject().put("profiles", JSONArray().put(row))
}

private fun invalidProfileDirectory() = ApiException("暂时无法读取 Bot 列表")

internal sealed interface NativeWorkspaceAccess {
    data object Groups : NativeWorkspaceAccess

    data object PhoneTools : NativeWorkspaceAccess

    data class Profile(
        val name: String,
    ) : NativeWorkspaceAccess

    class ProjectWrite(
        val change: ProjectChange,
    ) : NativeWorkspaceAccess

    class PausedCron(
        val profile: String,
        val resumeId: String?,
    ) : NativeWorkspaceAccess

    class StoredReceipt(
        val profile: String,
        val sessionId: String,
        val admissionId: String,
    ) : NativeWorkspaceAccess

    data class InboxRead(
        val profile: String,
        val sessionId: String,
    ) : NativeWorkspaceAccess

    data class ApprovalLookup(
        val profile: String,
        val sessionId: String,
    ) : NativeWorkspaceAccess

    data class RequestLookup(
        val profile: String,
        val sessionId: String,
    ) : NativeWorkspaceAccess

    data class GroupLookup(
        val profile: String,
    ) : NativeWorkspaceAccess

    data class ParityTools(
        val profile: String,
    ) : NativeWorkspaceAccess
}

private val parityToolAllowedMethods: Set<String> =
    setOf(
        "usage.bars",
        "billing.state",
        "billing.charge",
        "billing.charge_status",
        "billing.auto_reload",
        "billing.keep_going_on_credits",
        "billing.step_up",
        "subscription.state",
        "subscription.preview",
        "subscription.change",
        "subscription.resume",
        "subscription.upgrade",
        "free_tier.status",
        "free_tier.provision",
        "free_tier.challenge_result",
        "free_tier.ack_notice",
        "free_tier.claim_nudge",
        "connectors.catalog",
        "connectors.list",
        "connectors.connect",
        "connectors.operation.status",
        "connectors.operation.wake",
        "connectors.accounts",
        "connectors.accounts.rename",
        "connectors.accounts.remove",
        "connectors.tools",
        "connectors.policy.get",
        "connectors.policy.set",
        "connection.respond",
        "display.status",
        "display.start",
        "display.stop",
        "display.install",
        "display.observe",
        "display.thumbnail",
        "display.lease.acquire",
        "display.lease.release",
        "display.switchSandboxImage",
        "vault.list",
        "vault.add",
        "vault.update",
        "vault.remove",
        "vault.sources",
        "vault.source.set",
        "vault.unlock",
        "vault.lock",
        "rollback.list",
        "rollback.diff",
        "rollback.restore",
        "skills.reload",
        "prompt.history.list",
        "prompt.history.add",
        "diagnostics.share_nous",
        "onboarding.state",
        "onboarding.start",
        "onboarding.set_run",
        "onboarding.skip",
        "session.interrupt",
        "session.control",
        "session.control.read",
        "session.mutate",
        "subagent.steer",
        "subagent.interrupt",
        "subagent.tail",
        "subagent.list",
        "process.list",
        "process.kill",
        "approval.pending",
    )

private val parityToolOptionalSessionMethods: Set<String> =
    setOf(
        "onboarding.state",
        "onboarding.start",
        "onboarding.set_run",
        "onboarding.skip",
        "session.interrupt",
        "session.control",
        "session.control.read",
        "session.mutate",
        "subagent.steer",
        "subagent.interrupt",
        "subagent.tail",
        "subagent.list",
        "process.list",
        "process.kill",
        "approval.pending",
    )

private val parityToolRequiredSessionMethods: Set<String> =
    setOf(
        "rollback.list",
        "rollback.diff",
        "rollback.restore",
    )

private fun parityToolCallAllowed(
    boundProfile: String,
    method: String,
    params: JSONObject,
): Boolean {
    if (!nativeProfileName.matches(boundProfile) || boundProfile in setOf("all", "current")) return false
    if (params.has("profile") && params.opt("profile") != boundProfile) return false
    if (params.has("session_id")) {
        if (method !in parityToolOptionalSessionMethods && method !in parityToolRequiredSessionMethods) return false
        val sid = params.opt("session_id") as? String ?: return false
        if (sid.isBlank() || sid.any(Char::isISOControl)) return false
    }
    if (method == "rollback.list") {
        return params.keysAre("session_id", "profile", "undo_since", "undo_message_id") &&
            params.strictNonBlankString("session_id")
    }
    if (method == "rollback.diff") {
        val hash = params.opt("hash") as? String ?: return false
        return params.keysAre("session_id", "hash", "profile") &&
            params.strictNonBlankString("session_id") &&
            hash.isNotBlank() &&
            hash.none(Char::isISOControl)
    }
    if (method == "rollback.restore") {
        val hash = params.opt("hash") as? String ?: return false
        val hasFile = params.has("file_path")
        val fileValue = params.opt("file_path") as? String
        if (hasFile && (fileValue.isNullOrBlank() || fileValue.any(Char::isISOControl))) return false
        val allFlag = params.opt("all")
        if (params.has("all") && allFlag !is Boolean) return false
        if (hasFile && allFlag == true) return false
        return params.keysAre("session_id", "hash", "file_path", "all", "profile") &&
            params.strictNonBlankString("session_id") &&
            hash.isNotBlank() &&
            hash.none(Char::isISOControl)
    }
    if (method in setOf("process.list", "subagent.list", "approval.pending", "session.control.read")) {
        return params.keysAre("session_id", "profile") && params.strictNonBlankString("session_id")
    }
    if (method == "process.kill") {
        return params.keysAre("session_id", "process_id", "profile") &&
            params.strictNonBlankString("session_id") &&
            params.strictNonBlankString("process_id")
    }
    if (method == "subagent.interrupt" || method == "subagent.steer" || method == "subagent.tail") {
        return params.strictNonBlankString("session_id") &&
            params.strictNonBlankString("subagent_id", 128) &&
            when (method) {
                "subagent.steer" -> params.keysAre("session_id", "subagent_id", "profile", "text") && params.strictNonBlankString("text")
                "subagent.tail" -> params.keysAre("session_id", "subagent_id", "profile", "tail_bytes")
                else -> params.keysAre("session_id", "subagent_id", "profile")
            }
    }
    if (method == "session.mutate") {
        val op = params.opt("operation") as? String ?: return false
        return op in setOf("rewind", "branch")
    }
    if (method == "config.get") {
        return params.keysAre("key", "profile") && params.opt("key") == "busy"
    }
    if (method == "config.set") {
        return params.keysAre("key", "value", "profile") &&
            params.opt("key") == "busy" &&
            params.opt("value") in setOf("interrupt", "queue", "steer")
    }
    return method in parityToolAllowedMethods
}

internal fun NativeWorkspaceAccess.allows(
    method: String,
    params: JSONObject,
): Boolean {
    if (this is NativeWorkspaceAccess.StoredReceipt) {
        return nativeProfileName.matches(profile) &&
            profile !in setOf("all", "current") &&
            validatePhysicalSessionIdForMutation(sessionId) == null &&
            admissionId.isNotBlank() &&
            method == "prompt.receipt" &&
            params.length() == 3 &&
            params.opt("session_id") == sessionId &&
            params.opt("admission_id") == admissionId &&
            params.opt("include_result") == true
    }
    if (this is NativeWorkspaceAccess.InboxRead) {
        return inboxReadCallAllowed(sessionId, method, params)
    }
    if (this is NativeWorkspaceAccess.ParityTools) {
        return parityToolCallAllowed(profile, method, params)
    }
    if (this is NativeWorkspaceAccess.ApprovalLookup) {
        return nativeProfileName.matches(profile) &&
            profile !in setOf("current", "all") &&
            relaySession.matches(sessionId) &&
            method == "approval.pending" &&
            params.length() == 1 &&
            params.opt("session_id") == sessionId
    }
    if (this is NativeWorkspaceAccess.RequestLookup) {
        if (!nativeProfileName.matches(profile) || profile in setOf("all", "current") || !relaySession.matches(sessionId)) return false
        if (method == "session.active_list") return params.length() == 0
        if (params.opt("session_id") != sessionId) return false
        if (method == "approval.pending") return params.length() == 1
        return method == "session.events.since" &&
            params.keysAre("session_id", "last_sequence", "replay_epoch") &&
            params.strictNonNegInt("last_sequence") &&
            if (params.has("replay_epoch")) {
                params.nativeText("replay_epoch").matches(Regex("[a-f0-9]{32}"))
            } else {
                params.nativeInteger("last_sequence") == 0L
            }
    }
    // All other workspace leases must never carry session_id.
    if (params.has("session_id")) return false
    return when (this) {
        NativeWorkspaceAccess.PhoneTools ->
            method == "reload.mcp" && params.length() == 1 && params.opt("confirm") == true
        NativeWorkspaceAccess.Groups -> groupCallAllowed(method, params)
        is NativeWorkspaceAccess.GroupLookup ->
            nativeProfileName.matches(profile) &&
                profile !in setOf("all", "current") &&
                method in setOf("groups.capabilities", "groups.list", "groups.log", "groups.state") &&
                !params.has("include_disbanded") &&
                groupCallAllowed(method, params)
        is NativeWorkspaceAccess.Profile -> profileCallAllowed(name, method, params)
        is NativeWorkspaceAccess.ProjectWrite -> change.accepts(method, params)
        is NativeWorkspaceAccess.PausedCron ->
            nativeProfileName.matches(profile) &&
                profile !in setOf("all", "current") &&
                when (method) {
                    "profiles.list" -> params.length() == 1 && params.opt("include_sessions") == false
                    "cron.manage" ->
                        params.length() == 2 &&
                            when (params.opt("action")) {
                                "list" -> params.opt("include_disabled") == true
                                "resume" -> resumeId != null && jobIdPattern.matches(resumeId) && params.opt("name") == resumeId
                                else -> false
                            }
                    else -> false
                }
    }
}

private fun JSONObject.keysAre(vararg fields: String): Boolean = keys().asSequence().all { it in fields }

private fun JSONObject.strictNonBlankString(
    key: String,
    maxCodePoints: Int = Int.MAX_VALUE,
): Boolean {
    val value = opt(key) as? String ?: return false
    return value.isNotBlank() && value.codePointCount(0, value.length) <= maxCodePoints
}

private fun JSONObject.strictString(
    key: String,
    maxCodePoints: Int = Int.MAX_VALUE,
): Boolean {
    val value = opt(key) as? String ?: return false
    return value.codePointCount(0, value.length) <= maxCodePoints
}

private fun JSONObject.strictUtf8String(
    key: String,
    maxBytes: Int,
): Boolean {
    val value = opt(key) as? String ?: return false
    return value.toByteArray(Charsets.UTF_8).size <= maxBytes
}

private fun JSONObject.strictNonNegInt(key: String): Boolean = nativeInteger(key)?.let { it >= 0L } == true

private fun JSONObject.strictPosInt(key: String): Boolean = nativeInteger(key)?.let { it > 0L } == true

private fun JSONObject.strictIntIn(
    key: String,
    range: IntRange,
): Boolean = nativeInteger(key)?.let { it in range.first.toLong()..range.last.toLong() } == true

private fun JSONObject.strictBool(key: String): Boolean = opt(key) is Boolean

private fun String.usesProfileSelector(): Boolean = !startsWith("profiles.") && this != "ping" && this != "runtime.describe"

internal fun boundRpcInput(
    method: String,
    input: JSONObject,
    profile: String,
): JSONObject {
    if (input.has("profile") && (input.opt("profile") != profile || !method.usesProfileSelector())) {
        throw NativeGatewayRpcException(4003, "permission_denied")
    }
    val params = JSONObject()
    input.keys().forEach { key -> if (key != "profile") params.put(key, input.get(key)) }
    if (method == "profiles.list" && !params.has("include_sessions")) params.put("include_sessions", false)
    if (method.startsWith("profiles.") && method != "profiles.list" && !params.has("name")) params.put("name", profile)
    return params
}

/** The caller selects a local target once. Only the routing layer writes the wire selector. */
internal fun nativeRoutedParams(
    method: String,
    params: JSONObject,
    profile: String,
): JSONObject {
    val wire = JSONObject()
    params.keys().forEach { key -> wire.put(key, params.get(key)) }
    if (method.usesProfileSelector()) {
        wire.put("profile", profile)
    }
    return wire
}

private fun modelOptionsParamsAllowed(
    params: JSONObject,
    allowSessionId: Boolean,
): Boolean {
    // An open picker can request on-demand usage separately. Do not refresh the catalog or change a route.
    if (params.has("picker_usage")) return !allowSessionId && params.length() == 1 && params.opt("picker_usage") == true
    val allowed =
        if (allowSessionId) {
            arrayOf("session_id", "include_unconfigured", "refresh", "explicit_only")
        } else {
            arrayOf("include_unconfigured", "refresh", "explicit_only")
        }
    if (!params.keysAre(*allowed)) return false
    if (params.has("session_id") && (!allowSessionId || !params.strictNonBlankString("session_id"))) return false
    if (params.has("include_unconfigured") && params.opt("include_unconfigured") != false) return false
    if (params.has("refresh") && !params.strictBool("refresh")) return false
    if (params.has("explicit_only") && !params.strictBool("explicit_only")) return false
    return true
}

private fun inboxReadCallAllowed(
    boundSessionId: String,
    method: String,
    params: JSONObject,
): Boolean =
    method == "inbox.read" &&
        boundSessionId.isNotBlank() &&
        params.keysAre("session_id", "read") &&
        params.opt("session_id") == boundSessionId &&
        params.strictBool("read")

private fun sessionCreateAllowed(
    authority: Boolean,
    params: JSONObject,
    createId: String,
): Boolean {
    val fields = setOf("model", "provider", "reasoning")
    if (fields.none(params::has)) return projectCreateAllowed(authority, params, createId)
    if (!authority || params.opt("source") != "cli" || !FirstTurnModel.decode(params).validFields) return false
    val base = JSONObject()
    params.keys().forEach { if (it !in fields) base.put(it, params.get(it)) }
    return projectCreateAllowed(true, base, createId)
}

private fun projectCreateAllowed(
    authority: Boolean,
    params: JSONObject,
    createId: String,
): Boolean {
    if (!params.strictNonBlankString(createId)) return false
    if (params.keysAre("source", createId)) {
        return !params.has("source") || params.opt("source") in setOf("cli", "desktop", "tui")
    }
    if (authority) {
        if (!params.keysAre("source", createId, "project_id", "cwd", "cwd_explicit") || params.opt("source") != "cli") return false
        val project = params.opt("project_id") as? String ?: return false
        if (!ProjectMembership.validId(project) || project == "__no_project__") return false
        if (!params.has("cwd") && !params.has("cwd_explicit")) return true
    } else if (!params.keysAre(createId, "cwd", "cwd_explicit")) {
        return false
    }
    return params.opt("cwd_explicit") == true && projectDirectoryPath(params.opt("cwd") as? String ?: return false)
}

internal fun chatCallAllowed(
    contract: NativeChatContract,
    method: String,
    params: JSONObject,
): Boolean {
    val authority = contract == NativeChatContract.SessionAuthority

    fun session(vararg fields: String): Boolean = params.keysAre("session_id", *fields) && params.strictNonBlankString("session_id")

    fun text(key: String): Boolean = params.strictNonBlankString(key)

    fun number(key: String): Boolean = params.strictNonNegInt(key)

    val createId = if (authority) "request_id" else "idempotency_key"
    return when (method) {
        "ping", "runtime.describe" -> params.length() == 0
        "session.create" -> sessionCreateAllowed(authority, params, createId)
        "session.resume", "session.info" -> session()
        "session.control.read" -> authority && session()
        "session.control" -> authority && params.validGoalChange()
        "approval.pending" -> !authority && session()
        "approval.received" -> !authority && session("request_id") && text("request_id")
        "prompt.submit" ->
            if (authority && params.has("interrupt_admission_id")) {
                params.validReplacementSubmit()
            } else if (authority && params.has("goal_resume")) {
                params.validGoalContinuation()
            } else if (authority) {
                session("submission_id", "text", "api_text", "attachments", "clarify_batch", "queued", "reply_to") &&
                    text("submission_id") &&
                    text("text") &&
                    (!params.has("reply_to") || params.optJSONObject("reply_to")?.replyQuote() != null) &&
                    (!params.has("api_text") || params.opt("api_text") is String) &&
                    (!params.has("attachments") || params.validPromptSubmitAttachments("attachments", sideClips = true)) &&
                    listOf("queued", "clarify_batch").all { !params.has(it) || params.strictBool(it) }
            } else {
                session("text") && text("text")
            }
        "session.interrupt" ->
            if (authority) {
                session("execution_generation", "hold_queue") &&
                    number("execution_generation") &&
                    (!params.has("hold_queue") || params.strictBool("hold_queue"))
            } else {
                session()
            }
        "approval.respond" -> {
            val minIncludeLen = if (authority) 1 else 0
            val includeAllowed =
                !params.has("include") ||
                    (
                        params.opt("choice") != "deny" &&
                            params.optJSONArray("include")?.let { arr ->
                                if (arr.length() !in minIncludeLen..256) {
                                    false
                                } else {
                                    val ids = HashSet<Long>(arr.length())
                                    (0 until arr.length()).all { idx ->
                                        val item = arr.opt(idx)
                                        (item is Int || item is Long) &&
                                            (item as Number).toLong().let { it in 1..10_000 && ids.add(it) }
                                    }
                                }
                            } == true
                    )
            params.opt("choice") in setOf("once", "session", "always", "deny") &&
                includeAllowed &&
                if (authority) {
                    // The router strips profile, then session_controls.respond requires 4 fields (+ optional include).
                    session("prompt_id", "execution_generation", "choice", "include") &&
                        text("prompt_id") &&
                        number("execution_generation")
                } else {
                    session("request_id", "choice", "reason", "include") &&
                        text("request_id") &&
                        (
                            !params.has("reason") ||
                                params.opt("choice") == "deny" &&
                                (params.opt("reason") as? String)?.let { it.denialReasonIssue() == null } == true
                        )
                }
        }
        "approval.save_rule" -> !authority && session("request_id") && text("request_id")
        "session.active_list" -> authority && params.length() == 0
        "session.list" ->
            authority &&
                params.keysAre("scope", "limit") &&
                (!params.has("scope") || params.strictNonBlankString("scope")) &&
                (!params.has("limit") || params.strictIntIn("limit", 1..200))
        "session.events.since" -> authority && session("last_sequence", "replay_epoch") && number("last_sequence") && text("replay_epoch")
        "prompt.cancel" -> authority && session("admission_id") && text("admission_id")
        "prompt.resolve_unknown" ->
            authority && session("admission_id", "execution_generation") && text("admission_id") && number("execution_generation")
        "prompt.recheck_detached_hold" ->
            authority && session("admission_id", "execution_generation") && text("admission_id") && number("execution_generation")
        "prompt.replace_queued" ->
            authority && session("admission_id", "submission_id", "text") && text("admission_id") && text("submission_id") && text("text")
        "prompt.steer_queued" -> authority && session("admission_id") && text("admission_id")
        "prompt.receipt" ->
            authority &&
                session("admission_id", "include_result") &&
                text("admission_id") &&
                (!params.has("include_result") || params.strictBool("include_result"))
        "session.steer" ->
            authority &&
                session("execution_generation", "text", "attachments") &&
                number("execution_generation") &&
                if (params.has("attachments")) {
                    params.opt("text") is String && params.validPromptSubmitAttachments("attachments")
                } else {
                    text("text")
                }
        "subagent.list" -> authority && session()
        "clarify.respond" ->
            authority &&
                session("prompt_id", "execution_generation", "answer") &&
                text("prompt_id") &&
                number("execution_generation") &&
                params.opt("answer") is String
        "clarify.lock" ->
            authority &&
                params.keysAre("request_id", "question_id", "answer") &&
                text("request_id") &&
                text("question_id") &&
                params.has("answer") &&
                (params.isNull("answer") || params.opt("answer") is String)
        "session.mutate" -> authority && sessionMutateAllowed(params)
        "model.options" -> modelOptionsParamsAllowed(params, allowSessionId = true)
        "config.get" ->
            authority &&
                session("key") &&
                params.opt("key") in setOf("show_reasoning", "reasoning", "service_tier")
        "config.set" ->
            authority &&
                session("key", "value") &&
                params.has("value") &&
                when (params.opt("key")) {
                    "show_reasoning" -> params.strictBool("value")
                    "service_tier" -> params.opt("value") in allowedServiceTiers
                    else -> false
                }
        "prompt.btw", "prompt.background" ->
            authority &&
                session("text", "attachments") &&
                params.strictNonBlankString("text", 4000) &&
                (!params.has("attachments") || params.validPromptSubmitAttachments("attachments", sideClips = true))
        "slash.exec" -> {
            val command = params.nativeText("command")
            val target = SideDestination.parse(command)
            authority &&
                session("command", "attachments") &&
                target?.slash == true &&
                command.startsWith(target.prefix + " ") &&
                command.removePrefix(target.prefix + " ").validSideText() &&
                (
                    params.validPromptSubmitAttachments("attachments", sideClips = target == SideDestination.Refine) ||
                        params.optJSONArray("attachments")?.length() == 0 &&
                        command.hasUploadedSideRef()
                )
        }
        "command.dispatch" ->
            authority &&
                session("name", "arg") &&
                (params.opt("name") as? String)?.let {
                    it in SAFE_WORKFLOW_COMMAND_NAMES && it !in FORBIDDEN_WORKFLOW_COMMAND_NAMES
                } == true &&
                (!params.has("arg") || params.isNull("arg") || params.strictString("arg", 2000))
        "handoff.request" ->
            authority &&
                session("platform") &&
                params.strictNonBlankString("platform", 64) &&
                (params.opt("platform") as? String)?.none {
                    it == '/' || it == '\\' || it.isWhitespace() || it.isISOControl()
                } == true
        "handoff.state" -> authority && session()
        "handoff.fail" ->
            authority &&
                session("error") &&
                (!params.has("error") || params.isNull("error") || params.strictString("error", 500))
        "session.redirect" ->
            authority &&
                session("execution_generation", "text") &&
                number("execution_generation") &&
                params.strictNonBlankString("text", 4000)
        "message.react" ->
            authority &&
                session("row_id", "emoji", "author") &&
                params.strictPosInt("row_id") &&
                params.opt("author") == "user" &&
                params.has("emoji") &&
                (params.isNull("emoji") || (params.opt("emoji") as? String)?.let(::isValidMessageReactionEmoji) == true)
        "subagent.tail" ->
            authority &&
                session("subagent_id", "tail_bytes") &&
                params.strictNonBlankString("subagent_id", 128) &&
                (!params.has("tail_bytes") || params.strictIntIn("tail_bytes", 1..MAX_SUBAGENT_TAIL_BYTES))
        "subagent.interrupt" ->
            authority &&
                session("subagent_id") &&
                params.strictNonBlankString("subagent_id", 128)
        "subagent.steer" ->
            authority &&
                session("subagent_id", "text") &&
                params.strictNonBlankString("subagent_id", 128) &&
                params.strictNonBlankString("text", 4000)
        "session.foreign.list" -> authority && foreignListParamsAllowed(params)
        "session.foreign.preview",
        "session.foreign.import",
        -> authority && foreignIdParamsAllowed(params)
        "session.context_breakdown",
        "session.stats",
        "prompt.resume_queue",
        "session.worktrees",
        -> authority && session()
        "subagent.roster",
        "bot_delivery.list",
        -> authority && params.length() == 0
        "file.attach" ->
            authority &&
                session("name", "data_url") &&
                uploadName(params.opt("name")) &&
                (params.opt("data_url") as? String)?.let { url ->
                    val comma = url.indexOf(',')
                    comma in 6..200 && uploadDataHeader.matches(url.substring(0, comma)) && uploadBytes(url, comma + 1)
                } == true
        "image.attach_bytes", "media.attach_bytes" ->
            authority &&
                session("filename", "content_base64") &&
                uploadName(params.opt("filename")) &&
                (method == "image.attach_bytes" || sideClipMime(params.nativeText("filename").substringAfterLast('.', "")) != null) &&
                (params.opt("content_base64") as? String)?.let { uploadBytes(it, 0) } == true
        "pdf.attach" ->
            authority &&
                session("filename", "content_base64", "first_page", "last_page") &&
                uploadName(params.opt("filename")) &&
                params.nativeText("filename").endsWith(".pdf", ignoreCase = true) &&
                (params.opt("content_base64") as? String)?.let { uploadBytes(it, 0) } == true &&
                (!params.has("first_page") || params.strictPosInt("first_page")) &&
                (!params.has("last_page") || params.strictPosInt("last_page"))
        else -> false
    }
}

private fun sessionMutateAllowed(params: JSONObject): Boolean {
    if (!params.keysAre("session_id", "request_id", "expected_revision", "expected_generation", "operation", "payload")) return false
    if (!params.strictNonBlankString("session_id")) return false
    if (!params.strictNonBlankString("request_id")) return false
    if (!params.strictNonNegInt("expected_revision")) return false
    if (!params.strictNonNegInt("expected_generation")) return false
    val payload = params.optJSONObject("payload") ?: return false
    return when (params.opt("operation")) {
        "branch" ->
            payload.keysAre("through_message_id") &&
                payload.strictPosInt("through_message_id")
        "rewind" ->
            payload.keysAre("target_message_id") &&
                payload.strictPosInt("target_message_id")
        "compress" ->
            payload.length() == 0 ||
                (payload.keysAre("focus") && payload.strictNonBlankString("focus", 500))
        "model" ->
            payload.keysAre("model", "provider", "confirm") &&
                payload.strictNonBlankString("model", 200) &&
                (!payload.has("provider") || payload.strictNonBlankString("provider", 100)) &&
                (!payload.has("confirm") || (payload.opt("confirm") as? String)?.let(sha256HexPattern::matches) == true)
        "reasoning" ->
            payload.keysAre("effort") &&
                payload.has("effort") &&
                (payload.isNull("effort") || payload.opt("effort") in sessionReasoningEfforts)
        else -> false
    }
}

private const val MAX_PROMPT_ATTACHMENT_PATH_CHARS = 1024

private fun JSONObject.validPromptSubmitAttachments(
    key: String,
    sideClips: Boolean = false,
): Boolean {
    val array = optJSONArray(key) ?: return false
    if (array.length() !in 1..(MAX_COMPOSER_IMAGES * 3)) return false
    for (index in 0 until array.length()) {
        val item = array.optJSONObject(index) ?: return false
        if (!item.keysAre("path", "mime")) return false
        val path = item.opt("path") as? String ?: return false
        val mime = item.opt("mime") as? String ?: return false
        val isAllowedMime = mime in composerImageMimes || (sideClips && matchesSideClip(path, mime))
        if (!isAllowedMime) return false
        if (!validPromptAttachmentPath(path)) return false
    }
    return true
}

internal fun validPromptAttachmentPath(path: String): Boolean {
    if (path.isBlank() || path != path.trim()) return false
    if (path.codePointCount(0, path.length) > MAX_PROMPT_ATTACHMENT_PATH_CHARS) return false
    if (path.any { it.isISOControl() || it == '?' || it == '#' }) return false
    if ("://" in path) return false
    val lower = path.lowercase()
    if (lower.startsWith("file:") || lower.startsWith("http:") || lower.startsWith("https:") || lower.startsWith("data:")) return false
    val segments = path.split('/', '\\')
    if (segments.any { it == ".." }) return false
    return true
}

private val uploadDataHeader = Regex("data:[a-zA-Z0-9.+_-]+/[a-zA-Z0-9.+_-]+;base64")

private fun uploadName(value: Any?): Boolean =
    value is String &&
        value.isNotBlank() &&
        value !in setOf(".", "..") &&
        value.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }

private fun uploadBytes(
    data: String,
    start: Int,
): Boolean {
    val size = data.length - start
    if (size < 4 || size % 4 != 0 || size > ((MAX_COMPOSER_ATTACHMENT_BYTES + 2) / 3) * 4) return false
    val end =
        if (data.endsWith("==")) {
            data.length - 2
        } else if (data.endsWith('=')) {
            data.length - 1
        } else {
            data.length
        }
    return (start until end).all {
        data[it] in 'A'..'Z' ||
            data[it] in 'a'..'z' ||
            data[it] in '0'..'9' ||
            data[it] == '+' ||
            data[it] == '/'
    }
}

internal fun allowsBotAvatarEdit(params: JSONObject): Boolean {
    if (params.opt("asset") != "avatar") return false
    if (params.has("clear")) return params.keysAre("name", "asset", "clear") && params.opt("clear") == true
    if (!params.keysAre("name", "asset", "data")) return false
    val data = params.opt("data") as? String ?: return false
    if (data.length !in 12..((BOT_AVATAR_MAX_BYTES + 2) / 3 * 4) || data.length % 4 != 0) return false
    val bytes =
        try {
            java.util.Base64
                .getDecoder()
                .decode(data)
        } catch (_: IllegalArgumentException) {
            return false
        }
    return bytes.size in 8..BOT_AVATAR_MAX_BYTES &&
        bytes.copyOf(8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
}

private fun profileCallAllowed(
    name: String,
    method: String,
    params: JSONObject,
): Boolean {
    if (method == "projects.list") return params.length() == 0
    if (method == "projects.for_cwd") return params.keysAre("cwd") && projectDirectoryPath(params.opt("cwd") as? String ?: return false)
    if (method == "projects.tree") {
        return params.keysAre("per_project_limit", "session_limit") &&
            params.strictIntIn("per_project_limit", 1..6) &&
            params.strictIntIn("session_limit", 1..2000)
    }
    if (method == "projects.project_sessions") {
        return params.keysAre("project_id", "limit", "cursor") &&
            params.strictNonBlankString("project_id", 4096) &&
            params.strictIntIn("limit", 1..100) &&
            (!params.has("cursor") || params.strictNonBlankString("cursor", 4096))
    }
    if (method == "profiles.list") return params.keysAre("include_sessions") && params.opt("include_sessions") == false
    if (method == "model.options") return modelOptionsParamsAllowed(params, allowSessionId = false)
    if (method == "inbox.list") return params.keysAre("limit") && params.strictIntIn("limit", 1..200)
    if (method == "session.foreign.list") return foreignListParamsAllowed(params)
    if (method == "session.foreign.preview" || method == "session.foreign.import") return foreignIdParamsAllowed(params)
    if (method == "subagent.roster" || method == "bot_delivery.list" || method == "session.active_list") return params.length() == 0
    if (method == "config.get") return params.keysAre("key") && params.opt("key") in setOf("approvals.mode", "reasoning")
    if (method == "config.set") {
        return params.keysAre("key", "value") &&
            params.opt("key") == "approvals.mode" &&
            BotApprovalMode.entries.any { it.wire == params.opt("value") }
    }
    if (params.opt("name") != name) return false
    return when (method) {
        "profiles.describe" -> params.keysAre("name")
        "profiles.get_asset" -> params.keysAre("name", "asset") && params.opt("asset") == "avatar"
        "profiles.set_asset" -> allowsBotAvatarEdit(params)
        "profiles.configure" ->
            when {
                params.has("model") ->
                    params.keysAre("name", "provider", "model", "confirm_expensive_model") &&
                        listOf("model", "provider").all { params.strictNonBlankString(it) } &&
                        (!params.has("confirm_expensive_model") || params.opt("confirm_expensive_model") == true)
                params.has("description") -> params.keysAre("name", "description") && params.opt("description") is String
                params.has("soul") -> params.keysAre("name", "soul") && params.opt("soul") is String
                else ->
                    params.keysAre("name", "ui_meta", "ui_meta_expected_revisions") &&
                        params.optJSONObject("ui_meta")?.let { it.keysAre("hermes-bots") && it.optJSONObject("hermes-bots") != null } ==
                        true &&
                        params.optJSONObject("ui_meta_expected_revisions")?.let {
                            it.keysAre("hermes-bots") &&
                                it.strictNonNegInt("hermes-bots")
                        } ==
                        true
            }
        else -> false
    }
}

private fun groupCallAllowed(
    method: String,
    params: JSONObject,
): Boolean {
    if (method == "groups.capabilities") return params.length() == 0
    if (method == "groups.list") {
        return params.keysAre("limit", "offset", "include_disbanded") &&
            (!params.has("limit") || params.strictIntIn("limit", 1..200)) &&
            (!params.has("offset") || params.strictNonNegInt("offset")) &&
            (!params.has("include_disbanded") || params.strictBool("include_disbanded"))
    }
    if (method == "groups.peer.revoke") return params.keysAre("grant") && params.strictNonBlankString("grant", 4096)
    if (!params.strictNonBlankString("room_id")) return false
    return when (method) {
        "groups.create" ->
            params.keysAre("room_id", "name", "members") &&
                params.strictNonBlankString("name", 200) &&
                params.validGroupMembers("members")
        "groups.state" ->
            params.keysAre("room_id", "include_disbanded") &&
                (!params.has("include_disbanded") || params.strictBool("include_disbanded"))
        "groups.log" ->
            params.keysAre("room_id", "since_seq", "limit", "include_disbanded") &&
                (!params.has("since_seq") || params.strictNonNegInt("since_seq")) &&
                (!params.has("limit") || params.strictIntIn("limit", 1..200)) &&
                (!params.has("include_disbanded") || params.strictBool("include_disbanded"))
        "groups.send" ->
            params.keysAre("room_id", "event_id", "payload") &&
                params.strictNonBlankString("event_id") &&
                params.validGroupSendPayload("payload")
        "groups.attachment.upload" ->
            params.keysAre("room_id", "upload_id", "kind", "name", "mime", "data_base64") &&
                params.strictNonBlankString("upload_id") &&
                params.opt("kind") in setOf("image", "pdf", "file") &&
                uploadName(params.opt("name")) &&
                params.strictNonBlankString("mime", 200) &&
                (params.opt("data_base64") as? String)?.let { uploadBytes(it, 0) } == true
        "groups.attachment.download" ->
            params.keysAre("room_id", "event_id", "attachment_id") &&
                params.strictNonBlankString("event_id") &&
                params.strictNonBlankString("attachment_id")
        "groups.stop", "groups.disband" ->
            params.keysAre("room_id", "cancel_id") &&
                params.strictNonBlankString("cancel_id")
        "groups.retry", "groups.discard" ->
            params.keysAre("room_id", "member_id", "task_id", "execution_generation") &&
                params.strictNonBlankString("member_id") &&
                params.strictNonBlankString("task_id") &&
                params.strictPosInt("execution_generation")
        "groups.approve" ->
            params.keysAre("room_id", "member_id", "task_id", "execution_generation", "choice", "request_id") &&
                params.strictNonBlankString("member_id") &&
                params.strictNonBlankString("task_id") &&
                params.strictPosInt("execution_generation") &&
                params.opt("choice") in groupApprovalChoices &&
                params.strictNonBlankString("request_id")
        "groups.rename" ->
            params.keysAre("room_id", "event_id", "name") &&
                params.strictNonBlankString("event_id") &&
                params.strictNonBlankString("name", 200)
        "groups.members.update" ->
            params.keysAre("room_id", "event_id", "expected_revision", "members") &&
                params.strictNonBlankString("event_id") &&
                params.strictNonNegInt("expected_revision") &&
                params.validGroupMembers("members", retainOriginal = true)
        "groups.context" ->
            params.keysAre("room_id", "event_id", "purpose", "notes", "routing", "lead_member_id") &&
                params.strictNonBlankString("event_id") &&
                params.has("purpose") &&
                params.strictString("purpose", 500) &&
                params.has("notes") &&
                params.strictUtf8String("notes", 4096) &&
                (!params.has("routing") || params.strictNonBlankString("routing", 64)) &&
                (!params.has("lead_member_id") || params.strictNonBlankString("lead_member_id", 128))
        "groups.continue" ->
            params.keysAre("room_id", "discussion_event_id") &&
                params.strictNonBlankString("discussion_event_id", 200)
        "groups.peer.invite" ->
            params.keysAre("room_id", "member_id", "home_install_id", "authority_gateway_id", "authority_epoch", "ttl_seconds") &&
                params.strictNonBlankString("member_id", 128) &&
                params.peerInstallation() != null &&
                params.opt("home_install_id") == params.opt("authority_gateway_id") &&
                params.strictPosInt("authority_epoch") &&
                params.strictIntIn("ttl_seconds", 60..86400)
        "groups.peer.register" ->
            params.keysAre("room_id", "member_id", "target_url", "target_profile", "catalog", "grant") &&
                params.strictNonBlankString("member_id", 128) &&
                params.strictNonBlankString("grant", 4096) &&
                params
                    .optJSONObject("catalog")
                    ?.let {
                        groupPeerCatalog(it, groupText(params, "target_profile"))?.endpoint
                    }?.let { it == params.opt("target_url") } == true
        else -> false
    }
}

private fun JSONObject.validGroupMembers(
    key: String,
    retainOriginal: Boolean = false,
): Boolean {
    val array = optJSONArray(key) ?: return false
    if (array.length() !in 2..6) return false
    val profiles = HashSet<String>(array.length())
    val memberIds = HashSet<String>(array.length())
    val handles = HashSet<String>(array.length())
    for (index in 0 until array.length()) {
        val row = array.optJSONObject(index) ?: return false
        if (!row.keysAre("member_id", "profile", "handle", "display_name", "target")) return false
        val memberId = (row.opt("member_id") as? String)?.takeIf(String::isNotBlank) ?: return false
        val profile = (row.opt("profile") as? String)?.takeIf(nativeProfileName::matches) ?: return false
        val handle = (row.opt("handle") as? String)?.takeIf(String::isNotBlank) ?: return false
        if ((!retainOriginal || row.has("display_name")) && !row.strictNonBlankString("display_name", 200)) return false
        val target = row.optJSONObject("target") ?: return false
        val installation =
            when (target.opt("kind")) {
                "local" -> {
                    if (!target.keysAre("kind", "profile") || target.opt("profile") != profile) return false
                    ""
                }
                "peer" -> {
                    if (!target.keysAre("kind", "peer_id", "installation_id", "profile", "capability_digest")) return false
                    groupPeerPin(target, profile)?.installation ?: return false
                }
                else -> return false
            }
        if (!profiles.add("$installation/${profile.lowercase()}") ||
            !memberIds.add(memberId.lowercase()) ||
            !handles.add(handle.lowercase()) ||
            handle.lowercase() in setOf("all", "everyone")
        ) {
            return false
        }
    }
    return true
}

private fun JSONObject.validGroupSendPayload(key: String): Boolean {
    val payload = optJSONObject(key) ?: return false
    if (!payload.keysAre("text", "thread_id", "attachments")) return false
    val text = payload.opt("text") as? String ?: return false
    if (text.toByteArray(Charsets.UTF_8).size > 65536) return false
    if (!payload.strictNonBlankString("thread_id")) return false
    val attachments =
        if (payload.has("attachments")) {
            val array = payload.optJSONArray("attachments") ?: return false
            if (array.length() > 8) return false
            var totalBytes = 0L
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: return false
                if (!item.keysAre("attachment_id", "kind", "name", "mime", "size")) return false
                if (!item.strictNonBlankString("attachment_id")) return false
                if (item.opt("kind") !in setOf("image", "pdf", "file")) return false
                if (!uploadName(item.opt("name"))) return false
                if (!item.strictNonBlankString("mime", 200)) return false
                val size = item.nativeInteger("size") ?: return false
                if (size !in 1L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong()) return false
                totalBytes += size
            }
            if (totalBytes > 25_000_000L) return false
            array.length()
        } else {
            0
        }
    return text.isNotBlank() || attachments > 0
}
