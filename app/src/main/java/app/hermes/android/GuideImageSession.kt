package app.hermes.android

import app.hermes.android.gateway.GuideImage
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal const val GUIDE_IMAGE_FILENAME = "selection.jpg"

internal fun JSONObject.supportsGuideImageSession(): Boolean {
    val create = optJSONObject("session_create") ?: return false
    val sources = create.optJSONArray("sources") ?: return false
    val parameters = create.optJSONArray("parameters") ?: return false
    val fields = (0 until parameters.length()).mapNotNull { parameters.opt(it) as? String }.toSet()
    return (0 until sources.length()).any { sources.opt(it) == "oneshot" } &&
        fields.containsAll(listOf("source", "request_id", "toolsets", "ignore_rules", "max_turns"))
}

internal fun guideImageParams(chosen: FirstTurnModel?): JSONObject =
    JSONObject()
        .put("request_id", Api.newIdempotencyKey())
        .put("source", "oneshot")
        .put("hidden", true)
        .put("toolsets", JSONArray())
        .put("ignore_rules", true)
        .put("max_turns", 1)
        .also { chosen?.writeTo(it) }

/** No upload until the selected profile confirms a new empty session with no tools. */
internal class GuideImageSession(
    profile: String,
    chosen: FirstTurnModel?,
    reply: JSONObject,
) {
    val id = reply.nativeText("session_id")
    private val profileId: String
    private val model: String
    private val provider: String

    init {
        check(id.isNotBlank() && reply.opt("stored_session_id") == id && reply.nativeText("subscription_id").isNotBlank())
        check(reply.nativeText("replay_epoch").isNotBlank() && reply.nativeInteger("last_sequence") == 0L)
        check(reply.nativeInteger("message_count") == 0L && reply.opt("running") == false &&
            reply.optJSONArray("pending")?.length() == 0 && reply.opt("queue_held") != true)
        val info = reply.getJSONObject("info")
        profileId = info.nativeText("profile_id")
        model = info.nativeText("model")
        provider = info.nativeText("provider")
        check(profileId.isNotBlank() && info.opt("profile_name") == profile && info.opt("source") == "oneshot")
        check(model.isNotBlank() && provider.isNotBlank() && info.nativeInteger("tool_count") == 0L &&
            info.optJSONArray("enabled_toolsets")?.length() == 0)
        val launch = info.getJSONObject("launch_request")
        check(launch.opt("source") == "oneshot" && launch.optJSONArray("toolsets")?.length() == 0 &&
            launch.opt("ignore_rules") == true && launch.nativeInteger("max_turns") == 1L)
        chosen?.verify(NativeAttachment(id, id, reply))
    }

    fun admission(receipt: JSONObject): String {
        val ref = receipt.getJSONObject("ref")
        check(ref.opt("profile_id") == profileId && ref.opt("session_id") == id)
        check(receipt.opt("status") in setOf("queued", "started", "terminal"))
        return receipt.nativeText("admission_id").also { check(it.isNotBlank()) }
    }

    fun answer(receipt: JSONObject): String? {
        if (receipt.opt("status") != "terminal" || receipt.opt("outcome") != "completed") return null
        val result = receipt.optJSONObject("result") ?: return null
        if (result.opt("session_id") != id || result.opt("model") != model ||
            !provider.equals(result.nativeText("provider"), ignoreCase = true) ||
            result.opt("completed") != true || result.opt("failed") != false || result.opt("interrupted") != false ||
            result.opt("partial") != false || !result.isNull("error") && result.opt("error") != ""
        ) return null
        return result.nativeText("final_response").trim().takeIf { it.isNotEmpty() }
    }
}

/** Canonical llm.oneshot and prompt.btw only accept text. Keep the crop out of chats and local drafts. */
internal suspend fun NativeGatewayConnection.askGuideImage(
    owner: NativeUploadOwner,
    chosen: FirstTurnModel?,
    text: String,
    image: ByteArray,
    guard: () -> Unit,
): String? = withTimeoutOrNull(45_000L) {
    check(guideImage && contract == NativeChatContract.SessionAuthority && owner.profile == profile)
    verifyUploadOwner(owner)
    if (GuideImage.read(image) == null) return@withTimeoutOrNull null
    val caps = call("runtime.describe", JSONObject(), guard)
    if (!caps.supportsGuideImageSession()) return@withTimeoutOrNull null
    chosen?.checkGuideSelection(profile, contract) { method, params ->
        if (method == "runtime.describe") caps else call(method, params, guard)
    }
    val session = GuideImageSession(profile, chosen, call("session.create", guideImageParams(chosen), guard))
    verifiedGuideSession = session.id
    val file = ComposerAttachment(Api.newIdempotencyKey(), GUIDE_IMAGE_FILENAME, "image/jpeg", image.size.toLong())
    val checkpoint = NativeCheckpoint(attachments = listOf(file), uploads = NativeUploadState(owner = owner))
        .stageAttachments(
            session.id,
            rpc = { method, params -> uploadAttachment(owner, method, params, guard) },
            read = { image }, retry = null, save = { true }, allowUpload = { guard(); true },
        )
    val submitted = submitPrompt(
        checkpoint, owner, session.id, GUIDE_INSTRUCTIONS + "\n" + text, Api.newIdempotencyKey(), batch = false, beforeSend = guard,
    )
    val admission = session.admission(submitted)
    val ref = JSONObject().put("session_id", session.id).put("admission_id", admission)
    val request = JSONObject(ref.toString()).put("include_result", true)
    var finished = false
    try {
        var wait = 200L
        var receipt: JSONObject
        while (true) {
            guard()
            receipt = call("prompt.receipt", request, guard)
            check(session.admission(receipt) == admission)
            if (receipt.opt("status") == "terminal") {
                finished = true
                guard()
                break
            }
            delay(wait)
            wait = (wait * 2).coerceAtMost(800L)
        }
        session.answer(receipt)
    } finally {
        // Never replay a submission. Only cancel the admission confirmed by this socket.
        if (!finished) withContext(NonCancellable) {
            withTimeoutOrNull(1200L) {
                try {
                    call("prompt.cancel", ref)
                } catch (_: Exception) {
                    // An offline server can still finish the isolated turn.
                }
            }
        }
    }
}
