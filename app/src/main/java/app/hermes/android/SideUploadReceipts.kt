package app.hermes.android

import java.util.UUID
import org.json.JSONObject

/** No arbitrary local paths: only generated labels from file.attach and staged clip receipts. */
private val clipLabel = Regex("""clip_[a-z0-9_-]{4,96}[.][a-z0-9]+""")
private val sideLabel =
    Regex(
        """(?:side|mobile)_[0-9a-f]{32}_[\p{L}\p{N}_.-]{1,52}[.](?:txt|log|md|csv|tsv|json|docx|xlsx|pptx)"""
    )
private val drive = Regex("""[A-Za-z]:/.*""")

private fun String.normalizedPath() = replace('\\', '/')
private fun String.absolutePath() = startsWith('/') && !startsWith("//") || drive.matches(this)
private fun String.validRefPath() = validPromptAttachmentPath(this) &&
    !startsWith("//") &&
    !contains("/./") &&
    removePrefix("/").let { path -> if (drive.matches(path)) path.drop(3) else path }
        .all { it.isLetterOrDigit() || it in " /_.-" }

internal fun matchesSideClip(path: String, mime: Any?): Boolean {
    val normalized = path.normalizedPath()
    val label = normalized.substringAfterLast('/')
    val expected = sideClipMime(label.substringAfterLast('.'), mime as? String) ?: return false
    return normalized.absolutePath() &&
        validPromptAttachmentPath(path) &&
        clipLabel.matches(label) &&
        expected == mime
}

internal fun ComposerAttachment.sideUploadName(phone: Boolean): String {
    val stem = name.substringBeforeLast('.').take(52).map {
        if (it.isLetterOrDigit() || it in "._-") it else '_'
    }.joinToString("").ifBlank { "file" }
    val safe = "$stem.$sideExtension"
    if (phone && sideKind() == SideFileKind.Office) return localOfficeUploadName(safe)
    val unique = UUID.randomUUID().toString().replace("-", "")
    return "side_${unique}_$safe"
}

private fun String.refPath(): String? {
    if (!startsWith("@file:")) return null
    val token = removePrefix("@file:")
    val path = token.removeSurrounding("`")
    if (token != if (' ' in path) "`$path`" else path) return null
    val normalized = path.normalizedPath()
    return normalized.takeIf { it.validRefPath() && sideLabel.matches(it.substringAfterLast('/')) }
}

internal fun String.hasUploadedSideRef(): Boolean {
    val body = substringBefore("\n\n@file:")
    if (body == this || body.hasSideContext()) return false
    val tokens = drop(body.length + 2).lines()
    return tokens.size in 1..MAX_COMPOSER_IMAGES && tokens.all { it.refPath() != null }
}

// Never display temporary upload handles in a side question, command output or task card.
internal fun String.withoutSideUploadTokens(): String {
    if ("@file:" !in this && "mobile_" !in this && "side_" !in this) return this
    val value = if (hasUploadedSideRef()) substringBefore("\n\n@file:") else this
    return sideLabel.replace(value, "[所选附件]")
}

internal fun JSONObject.requireSideOwner(sessionId: String, owner: NativeUploadOwner) {
    if (has("error") ||
        has("ref") &&
        optJSONObject("ref") == null ||
        listOfNotNull(this, optJSONObject("ref")).any {
            it.has("session_id") &&
                it.opt("session_id") != sessionId ||
                it.has("profile") &&
                it.opt("profile") != owner.profile
        }
    ) {
        throw NativeAttachmentInvalid("无法确认回执属于当前会话，请核对原会话，草稿已保留")
    }
}

internal fun JSONObject.checkedClip(item: ComposerAttachment): JSONObject {
    val path = nativeText("path")
    val mime = sideClipMime(item.sideExtension, item.mime)
    if (opt("attached") != true ||
        nativeInteger("bytes") != item.size ||
        mime == null ||
        nativeInteger("count") != 1L ||
        opt("kind") != mime.substringBefore('/') ||
        opt("mime") != mime ||
        !matchesSideClip(path, mime) ||
        opt("name") != path.normalizedPath().substringAfterLast('/') ||
        path.substringAfterLast('.') != item.sideExtension
    ) {
        throw NativeAttachmentInvalid("音视频上传回执与所选文件不符，未提交任务")
    }
    return JSONObject().put("path", path).put("mime", mime)
}

internal fun JSONObject.checkedSideRef(name: String): String {
    val path = nativeText("path").normalizedPath()
    val token = nativeText("ref_text")
    val ref = token.refPath()
    if (opt("attached") != true ||
        opt("uploaded") != true ||
        opt("name") != name ||
        !sideLabel.matches(name) ||
        !path.absolutePath() ||
        !path.validRefPath() ||
        !path.endsWith("/attachments/$name") ||
        ref == null ||
        ref != nativeText("ref_path").normalizedPath() ||
        !(path == ref || !ref.absolutePath() && path.endsWith("/$ref")) ||
        name.startsWith("mobile_") &&
        path != "/home/phone/.hermes/attachments/$name"
    ) {
        throw NativeAttachmentInvalid("无法核对上传文件的引用，任务未提交")
    }
    return token
}

internal fun JSONObject.supportsOffice(
    office: List<ComposerAttachment>,
    phone: Boolean,
    owner: NativeUploadOwner,
    sessionId: String
): Boolean {
    if (office.isEmpty() ||
        office.any { it.sideKind() != SideFileKind.Office } ||
        opt("profile_name") != owner.profile ||
        opt("terminal_backend") != "local" ||
        has("stored_session_id") &&
        opt("stored_session_id") != sessionId
    ) {
        return false
    }
    val inventory = optJSONObject("tools") ?: return false
    val tools = mutableMapOf<String, String>()
    for (group in inventory.keys()) {
        val names = inventory.optJSONArray(group) ?: return false
        for (index in 0 until names.length()) {
            val item = (names.opt(index) as? String)?.takeIf(String::isNotBlank) ?: return false
            if (tools.put(item, group) != null) return false
        }
    }
    // The built-in read_file always handles docx/xlsx. Remote PPTX support requires an
    // optional extractor the catalog does not attest. phone_office reads uploaded IDs only.
    return if (phone) {
        owner.profile == "default" && tools["phone_office"] == "phone_documents"
    } else {
        tools["read_file"] == "file" && office.all { it.sideExtension in setOf("docx", "xlsx") }
    }
}
