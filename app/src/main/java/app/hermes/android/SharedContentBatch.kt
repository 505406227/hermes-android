package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

internal data class SharedContentBatch(
    val id: String,
    val attachments: List<ComposerAttachment>,
    val text: String = "",
    val importNotice: String? = null,
    val skipped: SkippedAttachments? = null,
) {
    val itemCount: Int get() = attachments.size + if (text.isBlank()) 0 else 1

    // Older records stored only the Chinese message. Don't infer causes from the text.
    fun importMessage(
        context: Context,
        locale: HermesLocale,
    ): String? =
        skipped?.localized(context, locale) ?: importNotice?.let {
            if (locale == HermesLocale.ZH_CN || locale == HermesLocale.SYSTEM) it else ShareText.MISSING.localized(context, locale)
        }

    fun versionNotice(
        context: Context,
        draft: List<ComposerAttachment>,
        locale: HermesLocale = HermesLocale.ZH_CN,
        readable: (ComposerAttachment) -> Boolean = { true },
    ): String? {
        var repeated = false
        for (file in attachments) {
            if (draft.any { it.sameImport(file, readable) }) {
                repeated = true
            } else if (draft.any { it.name == file.name || file.sourceUri != null && it.sourceUri == file.sourceUri }) {
                return ShareText.VERSIONS.localized(context, locale)
            }
        }
        return if (repeated) ShareText.DUPLICATE.localized(context, locale) else null
    }
}

internal const val SHARED_INBOX = "mo_shared_image_inbox_v1"

/** A delivery id survives Activity recreation even after the user consumes or dismisses its batch. */
internal data class SharedContentLedger(
    val batches: List<SharedContentBatch> = emptyList(),
    val handled: List<String> = emptyList(),
    val generation: Long = 0,
) {
    fun handled(id: String): Boolean = id in handled || batches.any { it.id == id }

    fun record(id: String): SharedContentLedger = copy(handled = (handled - id + id).takeLast(64))

    fun write(editor: SharedPreferences.Editor) {
        editor.putString(SHARED_INBOX, encode())
    }

    fun encode(): String {
        val rows = JSONArray()
        for (batch in batches) {
            rows.put(
                JSONObject()
                    .put("id", batch.id)
                    .put("attachments", batch.attachments.toAttachmentJson())
                    .put("text", batch.text)
                    .putOpt("importNotice", batch.importNotice)
                    .putOpt("skipped", batch.skipped?.encode()),
            )
        }
        return JSONObject()
            .put("batches", rows)
            .put("handled", JSONArray(handled))
            .put("generation", generation)
            .toString()
    }

    companion object {
        fun read(prefs: SharedPreferences): SharedContentLedger = decode(prefs.getString(SHARED_INBOX, null))

        fun decode(raw: String?): SharedContentLedger {
            if (raw == null) return SharedContentLedger()
            val root = JSONObject(raw)
            val entries = root.getJSONArray("batches")
            val batches =
                List(entries.length()) { index ->
                    val row = entries.getJSONObject(index)
                    val files = decodeComposerAttachments(row.getJSONArray(if (row.has("attachments")) "attachments" else "images"))
                    val text = row.optString("text", "")
                    require(files.isNotEmpty() || text.isNotBlank()) { "分享记录损坏" }
                    require(files.size <= MAX_COMPOSER_IMAGES && files.all { it.isImage || it.mime == "application/pdf" }) { "分享记录损坏" }
                    SharedContentBatch(
                        row.getString("id"),
                        files,
                        text,
                        row.opt("importNotice") as? String,
                        SkippedAttachments.decode(row.optJSONObject("skipped")),
                    )
                }
            val seen = root.getJSONArray("handled")
            return SharedContentLedger(batches, List(seen.length()) { seen.getString(it) }, root.getLong("generation"))
        }
    }
}

internal fun sharedAttachmentIds(values: Map<String, *>): Set<String> =
    SharedContentLedger
        .decode(values[SHARED_INBOX] as String?)
        .batches
        .flatMap { batch -> batch.attachments.map { it.id } }
        .toSet()
