package app.hermes.android

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

// ── Skills, Skill Hub & Skill Curator Models ──────────────────────────────────

@Immutable
internal data class ManagedSkillItem(
    val name: String,
    val category: String = "",
    val description: String = "",
    val enabled: Boolean = true,
    val locked: Boolean = false,
    val usage: Int = 0,
    val provenance: String = "agent",
) {
    fun toCapabilityItem(): SkillCapabilityItem =
        SkillCapabilityItem(
            name = name,
            category = category,
            description = description,
            enabled = enabled,
        )
}

@Immutable
internal data class SkillContentDocument(
    val name: String,
    val content: String,
    val pathHint: String = "",
)

@Immutable
internal data class SkillMutationResult(
    val ok: Boolean,
    val name: String = "",
    val message: String = "",
    val enabled: Boolean? = null,
    val locked: Boolean? = null,
)

@Immutable
internal data class SkillHubSource(
    val id: String,
    val label: String,
    val available: Boolean = true,
    val rateLimited: Boolean = false,
    val searchable: Boolean = true,
)

@Immutable
internal data class SkillHubEntry(
    val name: String,
    val description: String,
    val source: String,
    val identifier: String,
    val trustLevel: String,
    val repo: String? = null,
    val tags: List<String> = emptyList(),
    val category: String = "",
    val installed: Boolean = false,
)

@Immutable
internal data class SkillHubSourcesSnapshot(
    val sources: List<SkillHubSource> = emptyList(),
    val indexAvailable: Boolean = false,
    val featured: List<SkillHubEntry> = emptyList(),
    val installedIdentifiers: Set<String> = emptySet(),
)

@Immutable
internal data class SkillHubSearchResult(
    val results: List<SkillHubEntry> = emptyList(),
    val sourceCounts: Map<String, Int> = emptyMap(),
    val timedOut: List<String> = emptyList(),
    val installedIdentifiers: Set<String> = emptySet(),
)

@Immutable
internal data class SkillHubPreview(
    val name: String,
    val description: String,
    val source: String,
    val identifier: String,
    val trustLevel: String,
    val repo: String? = null,
    val tags: List<String> = emptyList(),
    val skillMd: String = "",
    val files: List<String> = emptyList(),
)

@Immutable
internal data class SkillHubScanFinding(
    val severity: String,
    val category: String,
    val file: String,
    val line: Int?,
    val description: String,
)

@Immutable
internal data class SkillHubScanResult(
    val name: String,
    val identifier: String,
    val source: String,
    val trustLevel: String,
    val verdict: String,
    val summary: String,
    val policy: String,
    val policyReason: String,
    val findings: List<SkillHubScanFinding> = emptyList(),
    val severityCounts: Map<String, Int> = emptyMap(),
)

@Immutable
internal data class CuratorStatus(
    val enabled: Boolean = true,
    val paused: Boolean = false,
    val intervalHours: Double? = null,
    val lastRunAt: String? = null,
    val minIdleHours: Double? = null,
    val staleAfterDays: Double? = null,
    val archiveAfterDays: Double? = null,
)

// ── Slash command helpers for pending approval & curator operations ───────────

internal fun CapabilityManagementClient.skillsPendingCommand(): String = "/skills pending"

internal fun CapabilityManagementClient.skillsApproveCommand(id: String? = null): String =
    if (id.isNullOrBlank()) "/skills approve" else "/skills approve ${id.trim()}"

internal fun CapabilityManagementClient.skillsRejectCommand(id: String? = null): String =
    if (id.isNullOrBlank()) "/skills reject" else "/skills reject ${id.trim()}"

internal fun CapabilityManagementClient.skillsDiffCommand(id: String? = null): String =
    if (id.isNullOrBlank()) "/skills diff" else "/skills diff ${id.trim()}"

internal fun CapabilityManagementClient.curatorRestoreCommand(skillName: String): String = "/curator restore ${skillName.trim()}"

internal fun CapabilityManagementClient.curatorListArchivedCommand(): String = "/curator list-archived"

// ── Skills CRUD & Hub ─────────────────────────────────────────────────────────

internal suspend fun CapabilityManagementClient.listSkills(profile: String): List<ManagedSkillItem> {
    validateCapabilityProfile(profile)
    val parsed = executeJson("GET", "/api/skills", profile = profile)
    val rows =
        parsed as? JSONArray
            ?: (parsed as? JSONObject)?.optJSONArray("skills")
            ?: throw invalidCapabilityPayload()
    return buildList {
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val name = row.optStringTrim("name").takeIf { it.isNotEmpty() } ?: continue
            add(
                ManagedSkillItem(
                    name = name,
                    category = row.optStringTrim("category"),
                    description = row.optStringTrim("description"),
                    enabled = row.opt("enabled") as? Boolean ?: true,
                    locked = row.opt("locked") as? Boolean ?: false,
                    usage = row.optNonNegInt("usage"),
                    provenance = row.optStringTrim("provenance").ifBlank { "agent" },
                ),
            )
        }
    }
}

internal suspend fun CapabilityManagementClient.getSkillContent(
    profile: String,
    name: String,
): SkillContentDocument {
    validateCapabilityProfile(profile)
    val cleanName = requireNonBlankField(name, "技能名称")
    val json =
        executeJson(
            method = "GET",
            path = "/api/skills/content",
            profile = profile,
            query = mapOf("name" to cleanName),
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return SkillContentDocument(
        name = json.optStringTrim("name").ifBlank { cleanName },
        content = json.opt("content") as? String ?: throw invalidCapabilityPayload(),
        pathHint = sanitizeFreeTextHostPaths(json.optStringTrim("path")),
    )
}

internal suspend fun CapabilityManagementClient.createSkill(
    profile: String,
    name: String,
    content: String,
    category: String? = null,
): SkillMutationResult {
    validateCapabilityProfile(profile)
    val cleanName = requireNonBlankField(name, "技能名称")
    require(content.isNotBlank()) { "技能内容不能为空" }
    val body =
        JSONObject()
            .put("name", cleanName)
            .put("content", content)
            .put("profile", profile)
            .apply {
                val cleanCat = category?.trim().orEmpty()
                if (cleanCat.isNotEmpty()) put("category", cleanCat)
            }
    val json = executeJson("POST", "/api/skills", profile = profile, body = body) as? JSONObject ?: throw invalidCapabilityPayload()
    val ok = json.opt("success") as? Boolean ?: json.opt("ok") as? Boolean ?: true
    return SkillMutationResult(
        ok = ok,
        name = json.optStringTrim("name").ifBlank { cleanName },
        message = sanitizeFreeTextHostPaths(json.optStringTrim("message").ifBlank { json.optStringTrim("error") }),
    )
}

internal suspend fun CapabilityManagementClient.updateSkillContent(
    profile: String,
    name: String,
    content: String,
): SkillMutationResult {
    validateCapabilityProfile(profile)
    val cleanName = requireNonBlankField(name, "技能名称")
    val body =
        JSONObject()
            .put("name", cleanName)
            .put("content", content)
            .put("profile", profile)
    val json =
        withSkillConflictHandling {
            executeJson("PUT", "/api/skills/content", profile = profile, body = body)
        } as? JSONObject ?: throw invalidCapabilityPayload()
    val ok = json.opt("success") as? Boolean ?: json.opt("ok") as? Boolean ?: true
    return SkillMutationResult(
        ok = ok,
        name = json.optStringTrim("name").ifBlank { cleanName },
        message = sanitizeFreeTextHostPaths(json.optStringTrim("message").ifBlank { json.optStringTrim("error") }),
    )
}

internal suspend fun CapabilityManagementClient.toggleSkill(
    profile: String,
    name: String,
    enabled: Boolean,
): SkillMutationResult {
    validateCapabilityProfile(profile)
    val cleanName = requireNonBlankField(name, "技能名称")
    val body =
        JSONObject()
            .put("name", cleanName)
            .put("enabled", enabled)
            .put("profile", profile)
    val json =
        withSkillConflictHandling {
            executeJson("PUT", "/api/skills/toggle", profile = profile, body = body)
        } as? JSONObject ?: throw invalidCapabilityPayload()
    return SkillMutationResult(
        ok = json.opt("ok") as? Boolean ?: true,
        name = json.optStringTrim("name").ifBlank { cleanName },
        enabled = json.opt("enabled") as? Boolean ?: enabled,
    )
}

internal suspend fun CapabilityManagementClient.lockSkill(
    profile: String,
    name: String,
    locked: Boolean,
): SkillMutationResult {
    validateCapabilityProfile(profile)
    val cleanName = requireNonBlankField(name, "技能名称")
    val body =
        JSONObject()
            .put("name", cleanName)
            .put("locked", locked)
            .put("profile", profile)
    val json =
        withSkillConflictHandling {
            executeJson("PUT", "/api/skills/lock", profile = profile, body = body)
        } as? JSONObject ?: throw invalidCapabilityPayload()
    return SkillMutationResult(
        ok = json.opt("ok") as? Boolean ?: true,
        name = json.optStringTrim("name").ifBlank { cleanName },
        locked = json.opt("locked") as? Boolean ?: locked,
    )
}

internal suspend fun CapabilityManagementClient.reloadSkills(profile: String): SkillMutationResult {
    val reply =
        executeRpc(
            profile = profile,
            method = "skills.reload",
            isWrite = true,
            missingRpcMessage = "当前连接未开启实时网关，无法热重载技能",
        )
    return SkillMutationResult(
        ok = reply.opt("ok") as? Boolean ?: true,
        message = sanitizeFreeTextHostPaths(reply.optStringTrim("message").ifBlank { reply.optStringTrim("output") }),
    )
}

internal suspend fun CapabilityManagementClient.getSkillsWriteApproval(profile: String): Boolean {
    validateCapabilityProfile(profile)
    val config = executeJson("GET", "/api/config", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
    val skillsCfg = config.optJSONObject("skills")
    return skillsCfg?.opt("write_approval") as? Boolean ?: false
}

internal suspend fun CapabilityManagementClient.setSkillsWriteApproval(
    profile: String,
    enabled: Boolean,
): Boolean {
    validateCapabilityProfile(profile)
    val body =
        JSONObject()
            .put("config", JSONObject().put("skills", JSONObject().put("write_approval", enabled)))
            .put("profile", profile)
    executeJson("PUT", "/api/config", profile = profile, body = body)
    return enabled
}

internal suspend fun CapabilityManagementClient.listSkillHubSources(profile: String): SkillHubSourcesSnapshot {
    validateCapabilityProfile(profile)
    val json =
        executeJson("GET", "/api/skills/hub/sources", profile = profile) as? JSONObject
            ?: throw invalidCapabilityPayload()
    val installed = parseInstalledMapKeys(json.optJSONObject("installed"))
    val sources =
        json
            .optJSONArray("sources")
            .mapObjects { row ->
                SkillHubSource(
                    id = row.optStringTrim("id"),
                    label = row.optStringTrim("label").ifBlank { row.optStringTrim("id") },
                    available = row.opt("available") as? Boolean ?: true,
                    rateLimited = row.opt("rate_limited") as? Boolean ?: false,
                    searchable = row.opt("searchable") as? Boolean ?: true,
                )
            }.filter { it.id.isNotEmpty() }
    val featured = json.optJSONArray("featured").mapObjects { parseSkillHubEntry(it, installed) }
    return SkillHubSourcesSnapshot(
        sources = sources,
        indexAvailable = json.opt("index_available") as? Boolean ?: false,
        featured = featured,
        installedIdentifiers = installed,
    )
}

internal suspend fun CapabilityManagementClient.listOfficialSkills(profile: String): List<SkillHubEntry> {
    validateCapabilityProfile(profile)
    val json =
        executeJson("GET", "/api/skills/hub/official", profile = profile) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return json.optJSONArray("skills").mapObjects { parseSkillHubEntry(it, emptySet()) }
}

internal suspend fun CapabilityManagementClient.searchSkillHub(
    profile: String,
    query: String,
    source: String = "all",
    limit: Int = 20,
): SkillHubSearchResult {
    validateCapabilityProfile(profile)
    val cleanQuery = query.trim()
    if (cleanQuery.isEmpty()) return SkillHubSearchResult()
    val json =
        executeJson(
            method = "GET",
            path = "/api/skills/hub/search",
            profile = profile,
            query =
                mapOf(
                    "q" to cleanQuery,
                    "source" to source.ifBlank { "all" },
                    "limit" to limit.coerceIn(1, 50).toString(),
                ),
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    val installed = parseInstalledMapKeys(json.optJSONObject("installed"))
    val countsObj = json.optJSONObject("source_counts")
    val counts =
        buildMap {
            if (countsObj != null) {
                for (k in countsObj.keys()) {
                    put(k, countsObj.optNonNegInt(k))
                }
            }
        }
    return SkillHubSearchResult(
        results = json.optJSONArray("results").mapObjects { parseSkillHubEntry(it, installed) },
        sourceCounts = counts,
        timedOut = json.optJSONArray("timed_out").toTrimmedStringList(),
        installedIdentifiers = installed,
    )
}

internal suspend fun CapabilityManagementClient.previewSkillHub(
    profile: String,
    identifier: String,
): SkillHubPreview {
    validateCapabilityProfile(profile)
    val cleanId = requireNonBlankField(identifier, "技能标识")
    val json =
        withSkillConflictHandling {
            executeJson(
                method = "GET",
                path = "/api/skills/hub/preview",
                profile = profile,
                query = mapOf("identifier" to cleanId),
            )
        } as? JSONObject ?: throw invalidCapabilityPayload()
    return SkillHubPreview(
        name = json.optStringTrim("name").ifBlank { cleanId },
        description = json.optStringTrim("description"),
        source = json.optStringTrim("source"),
        identifier = json.optStringTrim("identifier").ifBlank { cleanId },
        trustLevel = json.optStringTrim("trust_level").ifBlank { "community" },
        repo = json.optNullableString("repo"),
        tags = json.optJSONArray("tags").toTrimmedStringList(),
        skillMd = json.opt("skill_md") as? String ?: "",
        files = json.optJSONArray("files").toTrimmedStringList(),
    )
}

internal suspend fun CapabilityManagementClient.scanSkillHub(
    profile: String,
    identifier: String,
): SkillHubScanResult {
    validateCapabilityProfile(profile)
    val cleanId = requireNonBlankField(identifier, "技能标识")
    val json =
        withSkillConflictHandling {
            executeJson(
                method = "GET",
                path = "/api/skills/hub/scan",
                profile = profile,
                query = mapOf("identifier" to cleanId),
            )
        } as? JSONObject ?: throw invalidCapabilityPayload()
    val findings =
        json.optJSONArray("findings").mapObjects { row ->
            SkillHubScanFinding(
                severity = row.optStringTrim("severity"),
                category = row.optStringTrim("category"),
                file = row.optStringTrim("file"),
                line = row.optNullableInt("line"),
                description = row.optStringTrim("description"),
            )
        }
    val sevObj = json.optJSONObject("severity_counts")
    val sevCounts =
        buildMap {
            if (sevObj != null) {
                for (k in sevObj.keys()) {
                    put(k, sevObj.optNonNegInt(k))
                }
            }
        }
    return SkillHubScanResult(
        name = json.optStringTrim("name").ifBlank { cleanId },
        identifier = json.optStringTrim("identifier").ifBlank { cleanId },
        source = json.optStringTrim("source"),
        trustLevel = json.optStringTrim("trust_level"),
        verdict = json.optStringTrim("verdict"),
        summary = json.optStringTrim("summary"),
        policy = json.optStringTrim("policy"),
        policyReason = json.optStringTrim("policy_reason"),
        findings = findings,
        severityCounts = sevCounts,
    )
}

internal suspend fun CapabilityManagementClient.installSkillHub(
    profile: String,
    identifier: String,
): BackgroundActionReceipt {
    validateCapabilityProfile(profile)
    val cleanId = requireNonBlankField(identifier, "技能标识")
    val body = JSONObject().put("identifier", cleanId).put("profile", profile)
    val json =
        withSkillConflictHandling {
            executeJson("POST", "/api/skills/hub/install", profile = profile, body = body)
        } as? JSONObject ?: throw invalidCapabilityPayload()
    return parseBackgroundActionReceipt(json)
}

internal suspend fun CapabilityManagementClient.uninstallSkillHub(
    profile: String,
    name: String,
): BackgroundActionReceipt {
    validateCapabilityProfile(profile)
    val cleanName = requireNonBlankField(name, "技能名称")
    val body = JSONObject().put("name", cleanName).put("profile", profile)
    val json =
        executeJson("POST", "/api/skills/hub/uninstall", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return parseBackgroundActionReceipt(json)
}

internal suspend fun CapabilityManagementClient.updateSkillsHub(profile: String): BackgroundActionReceipt {
    validateCapabilityProfile(profile)
    val body = JSONObject().put("profile", profile)
    val json =
        executeJson("POST", "/api/skills/hub/update", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return parseBackgroundActionReceipt(json)
}

// ── Skill Curator ─────────────────────────────────────────────────────────────

internal suspend fun CapabilityManagementClient.getCuratorStatus(profile: String): CuratorStatus {
    validateCapabilityProfile(profile)
    val json = executeJson("GET", "/api/curator", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
    return CuratorStatus(
        enabled = json.opt("enabled") as? Boolean ?: true,
        paused = json.opt("paused") as? Boolean ?: false,
        intervalHours = json.optNullableDouble("interval_hours"),
        lastRunAt = json.optNullableString("last_run_at"),
        minIdleHours = json.optNullableDouble("min_idle_hours"),
        staleAfterDays = json.optNullableDouble("stale_after_days"),
        archiveAfterDays = json.optNullableDouble("archive_after_days"),
    )
}

internal suspend fun CapabilityManagementClient.setCuratorPaused(
    profile: String,
    paused: Boolean,
): Boolean {
    validateCapabilityProfile(profile)
    val body = JSONObject().put("paused", paused)
    val json =
        executeJson("PUT", "/api/curator/paused", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return json.opt("paused") as? Boolean ?: paused
}

internal suspend fun CapabilityManagementClient.runCuratorNow(profile: String): BackgroundActionReceipt {
    validateCapabilityProfile(profile)
    val json =
        executeJson("POST", "/api/curator/run", profile = profile, body = JSONObject()) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return parseBackgroundActionReceipt(json)
}

// ── Skills Private Helpers ────────────────────────────────────────────────────

internal suspend fun <T> withSkillConflictHandling(block: suspend () -> T): T =
    try {
        block()
    } catch (error: ApiException) {
        if (error.httpCode == 409) {
            val detail = boundedSanitize(error.message.orEmpty(), 240, ::sanitizeApprovalFreeText).orEmpty()
            val message =
                if (detail.isNotEmpty() &&
                    detail != "HTTP 409" &&
                    detail != "操作冲突或该设置由管理员锁定" &&
                    detail != APPROVAL_OVERSIZED_PLACEHOLDER
                ) {
                    "该技能已被撤回或存在冲突：$detail"
                } else {
                    "该技能已被撤回或存在同名冲突，请刷新后核对"
                }
            throw ApiException(message = message, httpCode = 409, retryable = false)
        }
        throw error
    }

private fun parseInstalledMapKeys(obj: JSONObject?): Set<String> {
    if (obj == null) return emptySet()
    val set = LinkedHashSet<String>()
    for (k in obj.keys()) {
        set.add(k)
    }
    return set
}

private fun parseSkillHubEntry(
    row: JSONObject,
    installedSet: Set<String>,
): SkillHubEntry {
    val identifier = row.optStringTrim("identifier")
    return SkillHubEntry(
        name = row.optStringTrim("name").ifBlank { identifier },
        description = row.optStringTrim("description"),
        source = row.optStringTrim("source"),
        identifier = identifier,
        trustLevel = row.optStringTrim("trust_level").ifBlank { "community" },
        repo = row.optNullableString("repo"),
        tags = row.optJSONArray("tags").toTrimmedStringList(),
        category = row.optStringTrim("category"),
        installed = (row.opt("installed") as? Boolean) ?: (identifier.isNotEmpty() && identifier in installedSet),
    )
}
