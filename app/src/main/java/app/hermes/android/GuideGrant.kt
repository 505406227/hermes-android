package app.hermes.android

/** A choice made in the foreground. Never deserialized from a file or a model response. */
internal data class GuideGrant(
    val readAll: Boolean = false,
    val apps: Set<String> = emptySet(),
    val controlAll: Boolean = false,
    val controls: Set<String> = emptySet(),
    val commentary: Boolean = false,
    val fill: Boolean = false,
) {
    val valid: Boolean
        get() = (readAll || apps.isNotEmpty()) &&
            apps.none(String::isBlank) && controls.none(String::isBlank) &&
            (readAll || (!controlAll && apps.containsAll(controls))) &&
            (!fill || controlAll || controls.isNotEmpty())

    fun canRead(pkg: String) = pkg.isNotBlank() && (readAll || pkg in apps)

    fun canControl(pkg: String) = canRead(pkg) && ((readAll && controlAll) || pkg in controls)

    override fun toString() = "GuideGrant(redacted)"
}

/** At most one matching virtual OUTSIDE. Hardware input always means that the user took over. */
internal class GuideTapEcho {
    private var sent: Long? = null

    fun expect(uptime: Long) {
        sent = uptime
    }

    fun reset() {
        sent = null
    }

    fun consume(virtualEventTime: Long?): Boolean {
        val previous = sent ?: return false
        reset()
        // Event timestamps and uptimeMillis use the same clock. A busy main thread may
        // receive the callback much later than the event itself.
        return virtualEventTime != null && virtualEventTime - previous in 0L..700L
    }
}
