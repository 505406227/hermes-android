package app.hermes.android

import android.content.SharedPreferences

/** Per-account manual actions. Calendar grants belong to the individual Bot and never enter this policy. */
internal data class PhoneAssistPolicy(
    val enabled: Boolean = false,
    val read: Boolean = true,
    val fill: Boolean = true,
    val shortcut: Boolean = false,
    val minutes: Int = 3,
    val pages: Int = 3,
) {
    val canRead get() = enabled && read
    val canFill get() = enabled && fill
    val canUseShortcut get() = canRead && shortcut
    val durationMs get() = (minutes.takeIf { it in 1..3 } ?: 1) * 60_000L

    fun effectiveDuration(original: Long) = minOf(durationMs, original, PhoneTaskState.DURATION_MS)

    fun permitsTask(
        reply: String?,
        controlled: Boolean,
    ): Boolean =
        when {
            controlled -> reply == null && canRead
            reply == null -> canRead
            else -> canFill
        }

    fun permits(page: PhoneAssistPage): Boolean =
        when (page) {
            is PhoneAssistPage.Pick -> permitsTask(page.reply, controlled = false)
            is PhoneAssistPage.Preview, is PhoneAssistPage.Return -> canRead
        }

    fun save(prefs: SharedPreferences): Boolean =
        prefs.commitOrRestore(
            mapOf(
                ENABLED to enabled,
                READ to read,
                FILL to fill,
                SHORTCUT to shortcut,
                MINUTES to minutes,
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
        private const val MINUTES = "phone_assist_minutes"

        fun stageMinutes(
            changes: PreferenceChanges,
            prefs: SharedPreferences,
            minutes: Int,
        ) {
            require(minutes in 1..3)
            changes.stage(prefs, mapOf(MINUTES to minutes))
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
                    minutes = prefs.getInt(MINUTES, 3).takeIf { it in 1..3 } ?: 1,
                )
            } catch (_: ClassCastException) {
                PhoneAssistPolicy(read = false, fill = false)
            }
    }
}
