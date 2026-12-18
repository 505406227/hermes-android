package app.hermes.android

/** A choice made in the foreground. Never deserialized from a file or a model response. */
internal data class GuideGrant(
    val readAll: Boolean = false,
    val apps: Set<String> = emptySet(),
    val controlAll: Boolean = false,
    val controls: Set<String> = emptySet(),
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
