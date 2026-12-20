package app.hermes.android

/** Only for optional fields without a native capability flag. Explicit controls and RPC refusals still win. */
internal data class HermesFeatures(
    private val patch: Int? = null,
) {
    val structuredReply get() = allows(8)
    val mediaInput get() = allows(7)
    val targetedReplacement get() = allows(7)
    val promptSuggestions get() = allows(7)
    val goalEdit get() = allows(8)
    val projectSharing get() = allows(8)
    val providerUsage get() = allows(4)
    val unavailable get() = if (patch == null) "暂时无法核实服务版本" else "当前服务版本不支持"

    private fun allows(required: Int): Boolean = patch != null && patch >= required

    companion object {
        // The on-device runtime is pinned to Hermes v1.0.8, independently of the APK version.
        val embedded = HermesFeatures(8)
        private val release = Regex("""v?(\d{1,4})\.(\d{1,4})\.(\d{1,4})""")

        fun parse(version: String?): HermesFeatures {
            val values = release.matchEntire(version?.trim().orEmpty())?.groupValues ?: return HermesFeatures()
            val major = values[1].toInt()
            val minor = values[2].toInt()
            return HermesFeatures(when {
                major < 1 -> -1
                major > 1 || minor > 0 -> Int.MAX_VALUE
                else -> values[3].toInt()
            })
        }
    }
}

internal fun Wave2WorkspaceController.hermesFeatures(api: Api): HermesFeatures {
    if (api.phone != null) return HermesFeatures.embedded
    val health = serverHealthByOrigin[api.origin.toString()]
    return HermesFeatures.parse(health?.takeIf { it.state == ServerHealthState.HEALTHY || it.state == ServerHealthState.UNKNOWN }?.version)
}
