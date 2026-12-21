package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.security.KeyStore
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/** One non-exportable key per enrollment. Retirement never creates a replacement. */
internal object RelayKeys {
    private fun alias(registration: RelayRegistration) = "hermes.notice." + registration.device

    @Synchronized
    fun token(
        registration: RelayRegistration,
        create: Boolean = false,
    ): String {
        val alias = alias(registration)
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key =
            store.getKey(alias, null) as? SecretKey
                ?: run {
                    check(create && registration.stage == RelayStage.Enrolling)
                    KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").run {
                        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).build())
                        generateKey()
                    }
                }
        return derive(key, registration)
    }

    fun derive(
        key: SecretKey,
        registration: RelayRegistration,
    ): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        val input = "relay-v1:" + registration.scope + ":" + registration.device
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(input.encodeToByteArray()))
    }

    @Synchronized
    fun forget(registration: RelayRegistration) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.deleteEntry(alias(registration))
    }
}

internal data class RelayItem(
    val device: String,
    val event: RelayEvent,
    val until: Long,
    val token: String? = null,
    val attempt: String? = null,
    val posted: Boolean = false,
    val confirmed: Boolean = false,
    val read: Boolean = false,
    val stamp: String? = null,
) {
    init {
        require(relayId.matches(device))
        require(token == null || relayId.matches(token))
        require(attempt == null || relayId.matches(attempt))
        require(stamp == null || relayDigest.matches(stamp))
        require(!posted || attempt != null)
        require(!confirmed || posted)
    }

    val key get() = "event:$device:" + event.id

    override fun toString() = "RelayItem(redacted)"
}

private fun RelayRegistration.encode(): String =
    JSONObject()
        .put("device", device)
        .put("profile", profile)
        .put("scope", scope)
        .put("install", target.install)
        .put("relay", target.url.toString())
        .put("results", flags.results)
        .put("requests", flags.requests)
        .put("stage", stage.name)
        .put("revision", revision)
        .put("synced", synced)
        .put("firebase", firebase?.json())
        .put("fid", fid)
        .put("lastCheck", lastCheck)
        .put("lastPost", lastPost)
        .toString()

private fun registration(raw: String): RelayRegistration {
    val obj = StrictJsonReader(raw).read() as JSONObject
    return RelayRegistration(
        device = obj.nativeText("device"),
        profile = obj.nativeText("profile"),
        scope = obj.nativeText("scope"),
        target = RelayTarget(obj.nativeText("install"), obj.nativeText("relay").toHttpUrl()),
        flags = RelayFlags(obj.get("results") as Boolean, obj.get("requests") as Boolean),
        stage = RelayStage.valueOf(obj.nativeText("stage")),
        revision = requireNotNull(obj.nativeInteger("revision")),
        synced = requireNotNull(obj.nativeInteger("synced")),
        firebase = obj.optJSONObject("firebase")?.let(RelayFirebase::read),
        fid = obj.opt("fid") as? String,
        lastCheck = requireNotNull(obj.nativeInteger("lastCheck")),
        lastPost = requireNotNull(obj.nativeInteger("lastPost")),
    )
}

private fun RelayItem.encode(): String =
    JSONObject()
        .put("device", device)
        .put("event", event.id)
        .put("session", event.session)
        .put("kind", event.kind)
        .put("seq", event.sequence)
        .put("at", event.created)
        .put("expires", event.expires)
        .put("until", until)
        .put("token", token)
        .put("attempt", attempt)
        .put("posted", posted)
        .put("confirmed", confirmed)
        .put("read", read)
        .put("stamp", stamp)
        .toString()

private fun item(raw: String): RelayItem {
    val obj = StrictJsonReader(raw).read() as JSONObject
    return RelayItem(
        obj.nativeText("device"),
        RelayEvent.read(obj),
        requireNotNull(obj.nativeInteger("until")),
        obj.opt("token") as? String,
        obj.opt("attempt") as? String,
        obj.get("posted") as Boolean,
        obj.get("confirmed") as Boolean,
        obj.get("read") as Boolean,
        obj.opt("stamp") as? String,
    )
}

/** No invitation, bearer, raw message, recipient or preview is persisted. Account separation
 * is checked before lookup, before sending and once more before showing or opening an item. */
internal class PushRelayStore(
    val prefs: SharedPreferences,
    private val evidence: DeliveryEvidence? = null,
    private val cancel: (String) -> Unit = {},
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("hermes_notification_relay_v1", Context.MODE_PRIVATE),
        DeliveryEvidence(context, "notification-relay", "devices"),
        { RelayNotifications.cancel(context, it) },
    )

    private fun deviceKey(id: String) = "device:$id"

    private fun raw(id: String): RelayRegistration? =
        runCatching {
            prefs.getString(deviceKey(id), null)?.let(::registration)?.takeIf { it.device == id }
        }.getOrNull()

    fun latest(device: String): RelayRegistration? = synchronized(prefs) { raw(device) }

    fun all(): List<RelayRegistration> =
        synchronized(prefs) {
            prefs.all.keys
                .filter { it.startsWith("device:") }
                .mapNotNull { raw(it.removePrefix("device:")) }
        }

    fun enabled(
        account: DashboardAccount,
        profile: String,
    ): RelayRegistration? =
        all().singleOrNull { it.profile == profile && it.belongsTo(account) && it.stage == RelayStage.Active && current(it) }

    private fun RelayRegistration.sameGrant(expected: RelayRegistration) =
        revision == expected.revision &&
            stage == expected.stage &&
            target == expected.target &&
            scope == expected.scope &&
            profile == expected.profile

    fun current(expected: RelayRegistration): Boolean =
        synchronized(prefs) {
            val actual = raw(expected.device) ?: return@synchronized false
            actual.sameGrant(expected) &&
                (actual.stage != RelayStage.Active || evidence?.matches(actual.device, actual.scope) != false)
        }

    fun reserve(next: RelayRegistration): Boolean =
        synchronized(prefs) {
            require(next.stage == RelayStage.Enrolling)
            if (all().any { it.device == next.device || it.scope == next.scope && it.stage != RelayStage.Retiring }) {
                return@synchronized false
            }
            prefs.commitOrRestore(mapOf(deviceKey(next.device) to next.encode()))
        }

    fun activate(pending: RelayRegistration): RelayRegistration =
        synchronized(prefs) {
            check(pending.stage == RelayStage.Enrolling && current(pending))
            val next = pending.copy(stage = RelayStage.Active, synced = pending.revision)
            check(evidence?.grant(next.device, next.scope) != false)
            check(prefs.commitOrRestore(mapOf(deviceKey(next.device) to next.encode())))
            next
        }

    /** A fast off-on cycle still sends the disabled revision before re-enabling.
     * This prevents events from a disabled interval leaking into the new grant. */
    fun update(
        expected: RelayRegistration,
        flags: RelayFlags = expected.flags,
        firebase: RelayFirebase? = expected.firebase,
        fid: String? = expected.fid.takeIf { firebase == expected.firebase },
    ): RelayRegistration =
        synchronized(prefs) {
            check(expected.stage == RelayStage.Active && current(expected))
            val current = requireNotNull(raw(expected.device))
            val synchronizedFlags = current.revision == current.synced
            val nextFlags =
                RelayFlags(
                    flags.results && (current.flags.results || synchronizedFlags),
                    flags.requests && (current.flags.requests || synchronizedFlags),
                )
            if (nextFlags == current.flags && current.firebase == firebase && current.fid == fid) return@synchronized current
            val next = current.copy(flags = nextFlags, firebase = firebase, fid = fid, revision = current.revision + 1)
            check(prefs.commitOrRestore(mapOf(deviceKey(next.device) to next.encode())))
            clearItems(next.device) { !next.flags.allows(it.event) }
            if (!next.flags.requests) clearSeen(next.device, true)
            if (!next.flags.results) clearSeen(next.device, false)
            if (!next.flags.results) clearGroups(next.device)
            next
        }

    fun markSynced(expected: RelayRegistration): RelayRegistration =
        synchronized(prefs) {
            check(expected.stage == RelayStage.Active && current(expected))
            val next = requireNotNull(raw(expected.device)).copy(synced = expected.revision, lastCheck = System.currentTimeMillis())
            check(prefs.commitOrRestore(mapOf(deviceKey(next.device) to next.encode())))
            next
        }

    /** A stale poll or failed probe cannot retire a successor revision.
     * Explicit account and user revocations always retire the latest grant. */
    fun retire(expected: RelayRegistration): RelayRegistration? =
        synchronized(prefs) {
            if (raw(expected.device)?.sameGrant(expected) == true) retire(expected.device) else null
        }

    /** Stop delivery before any network call. Only the original endpoint and
     * independent per-device key can be used to retry retirement offline. */
    fun retire(device: String): RelayRegistration? =
        synchronized(prefs) {
            val old = raw(device) ?: return@synchronized null
            if (old.stage == RelayStage.Retiring) return@synchronized old
            val next =
                old.copy(
                    stage = RelayStage.Retiring,
                    flags = RelayFlags(false, false),
                    firebase = null,
                    fid = null,
                    revision = old.revision + 1,
                )
            evidence?.revoke(device)
            prefs.commitRevocation { putString(deviceKey(device), next.encode()) }
            clearItems(device)
            clearSeen(device, true)
            clearSeen(device, false)
            clearGroups(device)
            next
        }

    fun forget(expected: RelayRegistration): Boolean =
        synchronized(prefs) {
            if (expected.stage != RelayStage.Retiring || !current(expected)) return@synchronized false
            clearItems(expected.device)
            clearGroups(expected.device)
            prefs.commitRevocation { remove(deviceKey(expected.device)) }
        }

    private fun getItem(key: String): RelayItem? =
        runCatching {
            prefs.getString(key, null)?.let(::item)?.takeIf { it.key == key }
        }.getOrNull()

    fun items(device: String): List<RelayItem> =
        synchronized(prefs) {
            prefs.all.keys
                .filter { it.startsWith("event:$device:") }
                .mapNotNull(::getItem)
        }

    private fun clearItems(
        device: String,
        matching: (RelayItem) -> Boolean = { true },
    ) {
        val expired = items(device).filter(matching)
        if (expired.isEmpty()) return
        expired.forEach { it.token?.let(cancel) }
        prefs.commitRevocation { expired.forEach { remove(it.key) } }
    }

    private fun seenPrefix(
        device: String,
        prompt: Boolean,
    ) = "seen:$device:$prompt:"

    private fun clearSeen(
        device: String,
        prompt: Boolean,
        now: Long = Long.MAX_VALUE,
    ) {
        val prefix = seenPrefix(device, prompt)
        val keys = prefs.all.filter { (key, value) -> key.startsWith(prefix) && (value !is Long || value <= now) }.keys
        if (keys.isNotEmpty()) prefs.commitRevocation { keys.forEach { remove(it) } }
    }

    fun prune(
        device: String,
        now: Long,
    ) = synchronized(prefs) {
        clearItems(device) { it.until <= now }
        clearSeen(device, true, now)
        clearSeen(device, false, now)
    }

    /** A focused card or answer can be read before the encrypted hint
     * arrives. Keep just its scoped digest for the hint's maximum lifetime. */
    fun seen(
        entry: RelayRegistration,
        prompt: Boolean,
        stamps: Set<String>,
        now: Long,
    ): Boolean =
        synchronized(prefs) {
            if (!current(entry) || entry.stage != RelayStage.Active || stamps.isEmpty()) return@synchronized false
            if (if (prompt) !entry.flags.requests else !entry.flags.results) return@synchronized false
            require(stamps.all(relayDigest::matches))
            val prefix = seenPrefix(entry.device, prompt)
            val fresh = stamps.filter { prefs.getLong(prefix + it, 0) <= now }
            if (fresh.isEmpty()) return@synchronized false
            val matched = items(entry.device).filter { it.event.prompt == prompt && !it.read && it.stamp != null && it.stamp in stamps }
            matched.forEach { it.token?.let(cancel) }
            val expiry = now + if (prompt) 1800 else 86400
            prefs.commitRevocation {
                fresh.forEach { putLong(prefix + it, expiry) }
                matched.forEach { putString(it.key, it.copy(token = null, read = true).encode()) }
            }
            matched.isNotEmpty()
        }

    fun bind(
        entry: RelayRegistration,
        item: RelayItem,
        stamp: String,
        now: Long,
        read: Boolean = false,
    ): RelayItem? =
        synchronized(prefs) {
            if (!visible(entry, item) || item.until <= now) return@synchronized null
            if (item.stamp != null && item.stamp != stamp) return@synchronized null
            val seen = read || prefs.getLong(seenPrefix(entry.device, item.event.prompt) + stamp, 0) > now
            val bound = item.copy(stamp = stamp, read = seen, token = item.token.takeUnless { seen })
            if (seen) item.token?.let(cancel)
            if (item != bound && !prefs.commitOrRestore(mapOf(bound.key to bound.encode()))) return@synchronized null
            bound
        }

    fun merge(
        expected: RelayRegistration,
        page: RelayPage,
        now: Long,
    ): List<RelayItem> =
        synchronized(prefs) {
            check(expected.stage == RelayStage.Active && current(expected))
            val ready = mutableListOf<RelayItem>()
            val changes = linkedMapOf<String, String?>()
            val cancelled = mutableListOf<String>()
            for ((event, state) in page.events) {
                val fresh = RelayItem(expected.device, event, now + event.expires - page.serverTime)
                val old = getItem(fresh.key)
                check(old == null || old.event == event)
                if (state == RelayDisposition.Read || !expected.flags.allows(event)) {
                    if (old != null) {
                        changes[old.key] = null
                        old.token?.let(cancelled::add)
                    }
                    continue
                }
                val item = old?.copy(until = minOf(old.until, fresh.until)) ?: fresh
                if (item != old) changes[item.key] = item.encode()
                val recoverable = state == RelayDisposition.Ready || state == RelayDisposition.Mine && item.attempt != null
                if (recoverable && !item.read && !item.posted && item.token == null && item.until > now) ready.add(item)
            }
            if (changes.isNotEmpty()) check(prefs.commitOrRestore(changes))
            cancelled.forEach(cancel)
            ready
        }

    fun reviews(
        expected: RelayRegistration,
        page: RelayPage,
        now: Long,
    ): Map<RelayItem, Boolean> =
        synchronized(prefs) {
            val ready = merge(expected, page, now).toSet()
            // The other device also needs the stable subject to record a
            // visible row. Posted approvals must be withdrawn on settlement.
            items(expected.device)
                .filter { item ->
                    item.event in page.events && !item.read && item.until > now &&
                        (item in ready || item.event.prompt || item.stamp == null)
                }.associateWith { it in ready }
        }

    fun visible(
        registration: RelayRegistration,
        item: RelayItem,
    ) = synchronized(prefs) {
        val stored = getItem(item.key) ?: return@synchronized false
        item.device == registration.device &&
            registration.stage == RelayStage.Active &&
            registration.flags.allows(item.event) &&
            current(registration) &&
            stored.event == item.event &&
            stored.token == item.token &&
            stored.attempt == item.attempt &&
            stored.stamp == item.stamp &&
            stored.posted == item.posted &&
            !stored.read
    }

    /** Commit the attempt BEFORE the network call. A process killed with an
     * outstanding HTTPS grant can only replay this same unpublished attempt. */
    fun beginClaim(
        expected: RelayRegistration,
        item: RelayItem,
    ): RelayItem? =
        synchronized(prefs) {
            if (!visible(expected, item) || item.token != null || item.posted) return@synchronized null
            if (item.attempt != null) return@synchronized item
            val reserved = item.copy(attempt = relayNonce())
            if (prefs.commitOrRestore(mapOf(reserved.key to reserved.encode()))) reserved else null
        }

    /** The token marks the Android boundary. If the process dies HERE, use
     * only an existing, matching notification as proof. A dismissed notice
     * is indistinguishable from a crash inside notify(), so never re-alert. */
    fun publish(
        expected: RelayRegistration,
        item: RelayItem,
        post: (RelayItem) -> Boolean,
    ): RelayItem? =
        synchronized(prefs) {
            if (!visible(expected, item) || item.token != null || item.posted || item.attempt == null) return@synchronized null
            val reserved = item.copy(token = relayNonce())
            if (!prefs.commitOrRestore(mapOf(item.key to reserved.encode()))) return@synchronized null
            if (!post(reserved)) {
                // An explicit refusal *before* notify() is safe to retry.
                if (visible(expected, reserved)) prefs.commitOrRestore(mapOf(item.key to item.encode()))
                return@synchronized null
            }
            confirmPublished(expected, reserved)
        }

    fun confirmPublished(
        expected: RelayRegistration,
        item: RelayItem,
    ): RelayItem? =
        synchronized(prefs) {
            if (!visible(expected, item) || item.token == null || item.attempt == null || item.posted) return@synchronized null
            val key = deviceKey(expected.device)
            val posted = item.copy(posted = true)
            val updated = requireNotNull(raw(expected.device)).copy(lastPost = System.currentTimeMillis())
            if (prefs.commitOrRestore(mapOf(posted.key to posted.encode(), key to updated.encode()))) posted else null
        }

    fun posted(item: RelayItem) =
        synchronized(prefs) {
            val fresh = getItem(item.key) ?: return@synchronized
            if (fresh.posted && fresh.attempt == item.attempt) {
                prefs.commitOrRestore(mapOf(fresh.key to fresh.copy(confirmed = true).encode()))
            }
        }

    fun take(
        entry: RelayRegistration,
        token: String,
    ): RelayItem? =
        synchronized(prefs) {
            val item = items(entry.device).singleOrNull { it.token == token } ?: return@synchronized null
            if (!item.posted || !visible(entry, item)) return@synchronized null
            val consumed = item.copy(token = null)
            if (!prefs.commitRevocation { putString(consumed.key, consumed.encode()) }) return@synchronized null
            cancel(token)
            consumed
        }

    fun discard(item: RelayItem) =
        synchronized(prefs) {
            if (getItem(item.key) == item) {
                item.token?.let(cancel)
                prefs.commitRevocation { remove(item.key) }
            }
        }

    fun enqueueGroup(
        entry: RelayRegistration,
        key: String,
    ) = synchronized(prefs) {
        current(entry) && entry.flags.results && prefs.commitOrRestore(mapOf("group:${entry.device}:$key" to true))
    }

    fun groups(device: String): List<String> =
        synchronized(prefs) {
            val start = "group:$device:"
            prefs.all.keys
                .filter { it.startsWith(start) }
                .map { it.removePrefix(start) }
        }

    fun finishGroup(
        device: String,
        key: String,
    ) = synchronized(prefs) { prefs.commitRevocation { remove("group:$device:$key") } }

    private fun clearGroups(device: String) {
        val pending = groups(device)
        if (pending.isNotEmpty()) prefs.commitRevocation { pending.forEach { remove("group:$device:$it") } }
    }
}
