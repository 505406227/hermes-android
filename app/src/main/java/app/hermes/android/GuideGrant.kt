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

internal enum class GuideTapKind { Control, Gesture }

internal data class GuideVirtualTap(val kind: GuideTapKind, val uptime: Long)

/** At most one virtual OUTSIDE belonging to the outstanding tap. Never suppress physical input. */
internal class GuideTapEcho {
    private var sent: GuideVirtualTap? = null

    fun expect(kind: GuideTapKind, uptime: Long) {
        sent = GuideVirtualTap(kind, uptime)
    }

    fun reset() {
        sent = null
    }

    fun consume(event: GuideVirtualTap?, readingBack: Boolean): Boolean {
        val previous = sent ?: return false
        reset()
        // Android timestamps a control's OUTSIDE when our UI thread handles the notification.
        // A busy target can block performAction until well after the actual click. Match this
        // one dispatch and its bounded readback instead of guessing a delivery time.
        return readingBack && event != null && event.kind == previous.kind && event.uptime >= previous.uptime
    }
}
