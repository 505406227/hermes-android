package app.hermes.android

import android.content.SharedPreferences

internal const val MANUAL_ASSIST_DURATION_MS = 180_000L

/** Per-account manual actions. Calendar grants belong to the individual Bot and never enter this policy. */
internal data class PhoneAssistPolicy(
    val enabled: Boolean = false,
    val read: Boolean = true,
    val fill: Boolean = true,
    val shortcut: Boolean = false,
    val pages: Int = 3,
) {
    val canRead get() = enabled && read
    val canFill get() = enabled && fill
    val canUseShortcut get() = canRead && shortcut

    fun effectiveDuration(original: Long) = minOf(original, MANUAL_ASSIST_DURATION_MS)

    fun permitsTask(reply: String?): Boolean = if (reply == null) canRead else canFill

    fun permits(page: PhoneAssistPage): Boolean =
        when (page) {
            is PhoneAssistPage.Pick ->
                if (page.guide != null) {
                    page.reply == null
                } else if (page.reply != null) {
                    canFill && page.replySource != null && !page.replySource.isRevoked
                } else {
                    canRead
                }
            is PhoneAssistPage.Preview, is PhoneAssistPage.Return -> canRead
        }

    fun save(prefs: SharedPreferences): Boolean =
        prefs.commitOrRestore(
            mapOf(
                ENABLED to enabled,
                READ to read,
                FILL to fill,
                SHORTCUT to shortcut,
                PAGES to pages,
            ),
        )

    companion object {
        private const val ENABLED = "allow_dashboard_phone_assist"
        private const val READ = "phone_assist_read"
        private const val FILL = "phone_assist_fill"
        private const val SHORTCUT = "phone_assist_shortcut"
        val pageChoices = listOf(1, 3, 5, 10)
        private const val PAGES = "phone_assist_pages"

        fun affectsPolicy(key: String?) =
            when (key) {
                null, ENABLED, READ, FILL, SHORTCUT, PAGES -> true
                else -> false
            }

        fun affectsFill(key: String?) = key == null || key == ENABLED || key == FILL

        fun load(prefs: SharedPreferences): PhoneAssistPolicy =
            try {
                val enabled = prefs.getBoolean(ENABLED, false)
                PhoneAssistPolicy(
                    enabled = enabled,
                    read = prefs.getBoolean(READ, true),
                    fill = prefs.getBoolean(FILL, true),
                    // Existing opt-ins could already read from the Android accessibility button.
                    shortcut = prefs.getBoolean(SHORTCUT, enabled),
                    pages = prefs.getInt(PAGES, 3).takeIf { it in pageChoices } ?: 1,
                )
            } catch (_: ClassCastException) {
                PhoneAssistPolicy(read = false, fill = false)
            }
    }
}
