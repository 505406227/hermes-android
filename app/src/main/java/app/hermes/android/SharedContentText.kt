package app.hermes.android

import android.content.Context
import androidx.annotation.StringRes
import org.json.JSONArray
import org.json.JSONObject

/** Resolve at display time, including when an import finishes after login or a language change. */
internal sealed interface ShareMessage {
    fun localized(
        context: Context,
        locale: HermesLocale,
    ): String
}

internal enum class ShareText(
    @StringRes val stringRes: Int,
    private val formatInt: Int? = null,
) : ShareMessage {
    TITLE(R.string.sys_misc_share_title),
    UNSUPPORTED(R.string.sys_misc_share_unsupported),
    NO_TEXT(R.string.sys_misc_share_no_text),
    ONE_PDF(R.string.sys_misc_share_one_pdf),
    NO_FILE(R.string.sys_misc_share_no_file),
    TOO_MANY(R.string.sys_misc_share_too_many, MAX_COMPOSER_IMAGES),
    FILE_COUNT(R.string.sys_misc_share_file_count),
    INVALID_SOURCE(R.string.sys_misc_share_invalid_source),
    INVALID(R.string.sys_misc_share_invalid),
    READ(R.string.sys_misc_share_read),
    SAVE(R.string.sys_misc_share_save),
    IMPORT_SAVE(R.string.sys_misc_share_import_save),
    BIND(R.string.sys_misc_share_bind),
    CLEANUP(R.string.sys_misc_share_cleanup),
    SIGN_IN(R.string.sys_misc_share_sign_in),
    CHANGED(R.string.sys_misc_share_changed),
    PHOTOS(R.string.sys_misc_share_photos, MAX_COMPOSER_IMAGES),
    GROUP(R.string.sys_misc_share_group, GROUP_ATTACHMENT_LIMIT),
    INVALID_FILE(R.string.sys_misc_share_invalid_file),
    DESTINATION(R.string.sys_misc_share_destination),
    FILE_SIZE(R.string.sys_misc_share_file_size),
    IMAGE_READ(R.string.sys_misc_share_image_read),
    ANIMATION(R.string.sys_misc_share_animation),
    FILE_PERMISSION(R.string.sys_misc_share_file_permission),
    SPACE(R.string.sys_misc_share_space),
    FILE_READ(R.string.sys_misc_share_file_read),
    MISSING(R.string.sys_misc_share_missing),
    VERSIONS(R.string.sys_misc_share_versions),
    DUPLICATE(R.string.sys_misc_share_duplicate),
    LOCAL(R.string.sys_misc_share_local),
    ACCOUNT(R.string.sys_misc_share_account),
    BOT(R.string.sys_misc_share_bot),
    UNVERIFIED(R.string.sys_misc_share_unverified),
    WRITE(R.string.sys_misc_share_write),
    QUESTION(R.string.sys_misc_share_question),
    CHOOSE_LATER(R.string.sys_misc_share_choose_later),
    SAVE_HERE(R.string.sys_misc_share_save_here),
    SAVED(R.string.sys_misc_share_saved),
    UPDATE(R.string.sys_misc_share_update),
    CHANGE(R.string.sys_misc_share_change),
    CHOOSE(R.string.sys_misc_share_choose),
    ADD(R.string.sys_misc_share_add),
    CURRENT(R.string.sys_misc_share_current),
    PRIVATE(R.string.sys_misc_share_private),
    PAGE(R.string.sys_misc_share_page),
    ASK_WHERE(R.string.sys_misc_share_ask_where),
    TEXT(R.string.sys_misc_share_text),
    IMAGES(R.string.sys_misc_share_images),
    PDF(R.string.sys_misc_share_pdf),
    ATTACHMENT(R.string.sys_misc_share_attachment),
    STALE(R.string.sys_misc_share_stale),
    SEARCH(R.string.sys_misc_share_search),
    UNAVAILABLE(R.string.sys_misc_share_unavailable),
    NO_MATCH(R.string.sys_misc_share_no_match),
    LATER(R.string.sys_misc_share_later),
    READING(R.string.sys_misc_share_reading),
    COPY(R.string.sys_misc_share_copy),
    ORIGINAL_KEPT(R.string.sys_misc_share_original_kept),
    ORIGINAL_REMOVED(R.string.sys_misc_share_original_removed),
    SOME_REMOVED(R.string.sys_misc_share_some_removed),
    UNKNOWN_ORIGINAL(R.string.sys_misc_share_unknown_original),
    ;

    override fun localized(
        context: Context,
        locale: HermesLocale,
    ): String {
        val resources = context.forHermesLocale(locale).resources
        return if (formatInt != null) {
            resources.getString(stringRes, formatInt)
        } else {
            resources.getString(stringRes)
        }
    }
}

internal data class SkippedAttachments(
    val count: Int,
    val causes: Set<ShareText>,
) : ShareMessage {
    override fun localized(
        context: Context,
        locale: HermesLocale,
    ): String {
        val resources = context.forHermesLocale(locale).resources
        val prefix = resources.getQuantityString(R.plurals.sys_misc_share_skipped_prefix, count, count)
        if (causes.isEmpty()) return prefix
        return when (locale) {
            HermesLocale.ZH_CN -> prefix + causes.joinToString("。") { it.localized(context, locale) }
            HermesLocale.JA -> prefix + causes.joinToString("") { it.localized(context, locale) }
            else -> "$prefix ${causes.joinToString(" ") { it.localized(context, locale) }}"
        }
    }

    fun encode(): JSONObject = JSONObject().put("count", count).put("causes", JSONArray(causes.map { it.name }))

    companion object {
        private val allowed =
            setOf(
                ShareText.FILE_SIZE,
                ShareText.IMAGE_READ,
                ShareText.ANIMATION,
                ShareText.FILE_PERMISSION,
                ShareText.SPACE,
                ShareText.FILE_READ,
            )

        fun decode(value: JSONObject?): SkippedAttachments? {
            val count = value?.optInt("count")?.takeIf { it in 1..MAX_COMPOSER_IMAGES } ?: return null
            val codes = value.optJSONArray("causes")
            val causes = linkedSetOf<ShareText>()
            if (codes != null) {
                for (index in 0 until minOf(count, codes.length())) {
                    val code = codes.optString(index)
                    allowed.firstOrNull { it.name == code }?.let(causes::add)
                }
            }
            return SkippedAttachments(count, causes.ifEmpty { setOf(ShareText.FILE_READ) })
        }
    }
}
