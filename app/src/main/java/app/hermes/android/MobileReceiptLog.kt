package app.hermes.android

import android.content.Context
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONObject

private const val RECENT_RECEIPTS = 256

/** Local proof for a completed mobile request. Lease rotation is not a new request. */
internal data class MobileReceipt(
    val id: String,
    val request: String,
    val answer: String,
) {
    fun seal(binding: MobileBinding): String = binding.mac("receipt", binding.id, id, request, answer)

    fun checkRecord(
        binding: MobileBinding,
        profile: String,
        row: JSONObject,
    ) {
        check(row.get("profile") == profile && row.get("device_id") == binding.id && row.get("id") == id)
        check(binding.requestMac(id, row.get("operation") as String, row.getJSONObject("arguments")) == request)
        val result = row.getJSONObject("result")
        check(row.get("status") == result.get("status") && binding.mac("answer", ordered(result)) == answer)
    }
}

private fun ordered(value: Any): String =
    when (value) {
        is JSONObject ->
            value.keys().asSequence().sorted().joinToString(",", "{", "}") { name ->
                JSONObject.quote(name) + ":" + ordered(value.get(name))
            }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { ordered(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

private fun MobileBinding.mac(vararg parts: String): String =
    parts
        .joinToString("") { "${it.length}:$it" }
        .encodeUtf8()
        .hmacSha256(token.encodeUtf8())
        .hex()

/** Separate from result receipts, which withdrawal deliberately clears. No body, label or calendar id is kept. */
internal fun MobileBinding.effectKey(
    profile: String,
    task: MobileTask,
): String = mac("effect", profile, id, task.id)

private fun MobileBinding.requestMac(
    taskId: String,
    operation: String,
    arguments: JSONObject,
) = mac("request", id, taskId, operation, ordered(arguments))

/**
 * Only one report can be in flight for a profile. Keep the one request ID needed for a GET,
 * plus keyed fingerprints. Never persist location, calendar details, leases, user consent or device keys.
 */
internal class MobileReceiptLog(
    context: Context,
    scope: AccountStorageScope,
    profile: String,
) {
    private val prefs = context.applicationContext.accountPreferences("calendar_registration", scope.identity)
    private val open = "current:$profile:pending"
    private val history = "current:$profile:recent"
    val hasPending get() = prefs.contains(open)

    fun pending(binding: MobileBinding): MobileReceipt? {
        val fields = prefs.getString(open, null)?.split(':') ?: return null
        check(fields.size == 4)
        val record = MobileReceipt(fields[0], fields[1], fields[2])
        check(fields[3] == record.seal(binding))
        return record
    }

    private fun recent() = prefs.getString(history, null)?.lines().orEmpty()

    fun previous(
        binding: MobileBinding,
        task: MobileTask,
    ): MobileReceipt? {
        val prefix = binding.mac("seen", binding.id, task.id) + ":"
        val fields = recent().firstOrNull { it.startsWith(prefix) }?.split(':') ?: return null
        check(fields.size == 4)
        val receipt = MobileReceipt(task.id, fields[1], fields[2])
        check(fields[3] == receipt.seal(binding))
        check(receipt.request == binding.requestMac(task.id, task.operation, task.arguments))
        return receipt
    }

    fun prepare(
        binding: MobileBinding,
        task: MobileTask,
        answer: JSONObject,
    ): MobileReceipt =
        synchronized(prefs) {
            check(!hasPending && previous(binding, task) == null)
            check(answer.get("status") in setOf("succeeded", "failed", "unavailable"))
            val receipt =
                MobileReceipt(task.id, binding.requestMac(task.id, task.operation, task.arguments), binding.mac("answer", ordered(answer)))
            check(prefs.commitOrRestore(mapOf(open to encode(binding, receipt, receipt.id))))
            receipt
        }

    fun settle(
        binding: MobileBinding,
        receipt: MobileReceipt,
    ) = synchronized(prefs) {
        check(receipt == pending(binding))
        val item = encode(binding, receipt, binding.mac("seen", binding.id, receipt.id))
        val entries = (recent() + item).takeLast(RECENT_RECEIPTS).joinToString("\n")
        check(prefs.commitOrRestore(mapOf(open to null, history to entries)))
    }

    private fun encode(
        binding: MobileBinding,
        receipt: MobileReceipt,
        key: String,
    ) = listOf(key, receipt.request, receipt.answer, receipt.seal(binding)).joinToString(":")
}
