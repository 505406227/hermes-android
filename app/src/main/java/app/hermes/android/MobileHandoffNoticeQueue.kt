package app.hermes.android

import java.util.UUID

/** The owner is a process-local watch. It changes on account, binding or profile grant replacement. */
internal data class MobileHandoffNotice<Owner : Any>(
    val owner: Owner,
    val authentication: Long,
    val epoch: Long,
    val revision: Long,
    val count: Int,
    val expiresAt: Long,
) {
    override fun toString() = "MobileHandoffNotice(redacted)"
}

/** A single background connector slot, one replaceable notification and no persistent route. */
internal class MobileHandoffNoticeQueue<Owner : Any>(
    private val publish: (String, Long) -> Boolean,
    private val release: (String) -> Unit,
    private val hide: () -> Unit,
) {
    private var posted: MobileHandoffNotice<Owner>? = null
    private var token: String? = null
    private var selected: MobileHandoffNotice<Owner>? = null

    fun refresh(
        current: MobileHandoffNotice<Owner>?,
        background: Boolean,
        now: Long,
    ) {
        if (current == null || current.count <= 0 || current.expiresAt <= now) {
            clear()
            return
        }
        if (selected != current) selected = null
        if (selected != null || posted == current) return
        val replacing = posted != null
        token?.let(release)
        token = null
        posted = null
        if (background) {
            val next = UUID.randomUUID().toString()
            if (publish(next, current.expiresAt - now)) {
                posted = current
                token = next
                return
            }
            release(next)
        }
        if (replacing) hide()
    }

    fun take(
        handle: String,
        current: MobileHandoffNotice<Owner>?,
        now: Long,
    ): MobileHandoffNotice<Owner>? {
        if (handle != token) return null
        val target = posted
        clear()
        if (target == null || target != current || target.expiresAt <= now) return null
        selected = target
        return target
    }

    fun stillSelected(
        target: MobileHandoffNotice<Owner>,
        current: MobileHandoffNotice<Owner>?,
        now: Long,
    ): Boolean = target === selected && target == current && target.expiresAt > now

    fun clear() {
        selected = null
        token?.let(release)
        if (posted != null) hide()
        posted = null
        token = null
    }
}
