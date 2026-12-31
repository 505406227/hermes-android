package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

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
internal fun MobileBinding.effectKeyForRequestId(
    profile: String,
    requestId: String,
): String = mac("effect", profile, id, requestId)

internal fun MobileBinding.effectKey(
    profile: String,
    task: MobileTask,
): String = effectKeyForRequestId(profile, task.id)

private fun MobileBinding.requestMac(
    taskId: String,
    operation: String,
    arguments: JSONObject,
) = mac("request", id, taskId, operation, ordered(arguments))

/** In-memory selection only. A reused id must not inherit a previous result or dismissal. */
internal data class ReviewableReceipt(
    val profile: String,
    val deviceId: String,
    val id: String,
    val registrationEpoch: Long,
    private val receiptEpoch: String?,
    private val sealedRow: String,
) {
    override fun toString() = "ReviewableReceipt"
}

/**
 * A foreground or background claim can finish out of order. Keep only the IDs needed for a GET
 * and keyed fingerprints. Never persist location, calendar details, leases, user consent or device keys.
 */
internal class MobileReceiptLog(
    private val prefs: SharedPreferences,
    private val profile: String,
) {
    constructor(context: Context, scope: AccountStorageScope, profile: String) :
        this(context.applicationContext.accountPreferences("calendar_registration", scope.identity), profile)

    private companion object {
        val executing = ConcurrentHashMap<String, Pair<String, String>>()
    }

    private val open = "current:$profile:pending"
    private val history = "current:$profile:recent"
    private val dismissed = "current:$profile:dismissed"
    private val epochKey = "current:$profile:receipt_epoch"
    private val epoch = prefs.getString(epochKey, null)

    private fun isDismissed(
        binding: MobileBinding,
        taskId: String,
    ): Boolean = "${binding.id}:$taskId" in prefs.getString(dismissed, null)?.lines().orEmpty()

    private fun current() =
        prefs.getString(epochKey, null) == epoch &&
            prefs.getString("current:$profile:state", null) !in setOf("retired", "repairing")

    val hasPending get() = prefs.contains(open)

    fun pending(binding: MobileBinding): MobileReceipt? = outstanding(binding).firstOrNull()

    fun outstanding(binding: MobileBinding): List<MobileReceipt> =
        prefs.getString(open, null)?.lines().orEmpty().map { line ->
            val fields = line.split(':')
            check(fields.size == 4)
            val record = MobileReceipt(fields[0], fields[1], fields[2])
            check(fields[3] == record.seal(binding))
            record
        }

    /** After clearTemporary the registration state is gone but the original device id is retained. */
    fun reviewable(): List<ReviewableReceipt> =
        try {
            synchronized(prefs) {
                val registration = MobileRegistration(prefs, profile, false)
                val device = registration.deviceId ?: return@synchronized emptyList()
                if (!current() || prefs.getString("current:$profile:state", null) !in setOf(null, "registered")) {
                    return@synchronized emptyList()
                }
                val generation = registration.sessionEpoch
                prefs.getString(open, null)?.lines().orEmpty().mapNotNull { line ->
                    val id = line.substringBefore(':')
                    if (id.isBlank() || executing.containsValue(device to id)) return@mapNotNull null
                    ReviewableReceipt(profile, device, id, generation, epoch, line)
                }
            }
        } catch (_: ClassCastException) {
            // A damaged pending slot still blocks intake. Do not open or discard it from chat.
            emptyList()
        }

    fun forVerification(
        binding: MobileBinding,
        selected: ReviewableReceipt?,
    ): List<MobileReceipt> =
        synchronized(prefs) {
            val records = outstanding(binding)
            if (selected == null) return@synchronized records
            check(binding.id == selected.deviceId && selected in reviewable())
            listOf(records.single { it.id == selected.id })
        }

    fun dismissReviewed(
        binding: MobileBinding,
        selected: ReviewableReceipt,
    ): Boolean =
        synchronized(prefs) {
            if (selected !in reviewable()) return@synchronized false
            // Verify the original sealed result and consume exactly this row under the same lock.
            forVerification(binding, selected)
            MobileRegistration(prefs, profile, false).dismissUnverifiedReceipt(selected.id, binding.id)
        }

    /** Lease rotation does not authorize running an interrupted or already completed device task twice. */
    fun reserve(
        binding: MobileBinding,
        task: MobileTask,
    ): String? =
        synchronized(prefs) {
            if (!current() ||
                outstanding(binding).any { it.id == task.id } ||
                previous(binding, task) != null ||
                isDismissed(binding, task.id)
            ) {
                return null
            }
            binding.effectKey(profile, task).takeIf { executing.putIfAbsent(it, binding.id to task.id) == null }
        }

    fun release(key: String) {
        if (executing.remove(key) != null && hasPending) MobileRegistration.notifyChanged()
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
        parallel: Boolean = false,
    ): MobileReceipt =
        synchronized(prefs) {
            check(current())
            val pending = outstanding(binding)
            check(
                (parallel || pending.isEmpty()) &&
                    pending.none { it.id == task.id } &&
                    previous(binding, task) == null &&
                    !isDismissed(binding, task.id),
            )
            check(answer.get("status") in setOf("succeeded", "failed", "unavailable"))
            val receipt =
                MobileReceipt(task.id, binding.requestMac(task.id, task.operation, task.arguments), binding.mac("answer", ordered(answer)))
            val entries = (pending + receipt).joinToString("\n") { encode(binding, it, it.id) }
            check(prefs.commitOrRestore(mapOf(open to entries)))
            receipt
        }

    fun settle(
        binding: MobileBinding,
        receipt: MobileReceipt,
        selected: ReviewableReceipt? = null,
    ) = synchronized(prefs) {
        check(current())
        if (selected != null) {
            check(binding.id == selected.deviceId && receipt.id == selected.id && selected in reviewable())
        }
        val pending = outstanding(binding)
        check(receipt in pending)
        val remaining = (pending - receipt).joinToString("\n") { encode(binding, it, it.id) }
        val item = encode(binding, receipt, binding.mac("seen", binding.id, receipt.id))
        val entries = (recent() + item).takeLast(RECENT_RECEIPTS).joinToString("\n")
        val nextOpen = remaining.takeIf { it.isNotEmpty() }
        val updates = mutableMapOf<String, Any?>(open to nextOpen, history to entries)
        val clearOrphan = nextOpen == null && prefs.getString("current:$profile:state", null) == null
        if (clearOrphan) updates["current:$profile"] = null
        check(prefs.commitOrRestore(updates))
        if (clearOrphan || !executing.containsValue(binding.id to receipt.id)) MobileRegistration.notifyChanged()
    }

    private fun encode(
        binding: MobileBinding,
        receipt: MobileReceipt,
        key: String,
    ) = listOf(key, receipt.request, receipt.answer, receipt.seal(binding)).joinToString(":")
}
