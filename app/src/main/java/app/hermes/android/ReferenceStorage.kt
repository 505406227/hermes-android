package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

private val brokenReferences = ReferenceSelection(ReferenceTarget("", "", ""), emptyList())

internal fun JSONObject.writeReferences(selection: ReferenceSelection?) {
    if (selection == null) return
    val rows = JSONArray()
    for (item in selection.items) {
        val row = JSONObject().put("id", item.id).put("title", item.title)
        item.excerpt?.let { turn ->
            row.put(
                "excerpt",
                JSONObject()
                    .put("qid", turn.questionId)
                    .put("question", turn.question)
                    .put("aid", turn.answerId)
                    .put("answer", turn.answer),
            )
        }
        rows.put(row)
    }
    put(
        "references",
        JSONObject()
            .put("profile", selection.target.profile)
            .put("project", selection.target.project)
            .put("session", selection.target.session)
            .put("items", rows),
    )
    put("referenceCount", rows.length())
}

/** A damaged reference must remain visible and removable. A message must not lose it and silently drain. */
internal fun JSONObject.readReferences(): ReferenceSelection? {
    if (!has("references") && !has("referenceCount")) return null
    val value = optJSONObject("references") ?: return brokenReferences
    val target = ReferenceTarget(value.nativeText("profile"), value.nativeText("project"), value.nativeText("session"))
    val rows = value.optJSONArray("items") ?: return brokenReferences
    if (nativeInteger("referenceCount") != rows.length().toLong()) return brokenReferences
    val items =
        List(rows.length()) { index ->
            val item = rows.optJSONObject(index) ?: return brokenReferences
            val excerpt =
                if (item.has("excerpt")) {
                    val turn = item.optJSONObject("excerpt") ?: return brokenReferences
                    ReferenceExcerpt(
                        turn.nativeInteger("qid") ?: return brokenReferences,
                        turn.nativeText("question"),
                        turn.nativeInteger("aid") ?: return brokenReferences,
                        turn.nativeText("answer"),
                    )
                } else {
                    null
                }
            SessionReference(item.nativeText("id"), item.nativeText("title"), excerpt)
        }
    return ReferenceSelection(target, items).takeIf { it.valid } ?: brokenReferences
}
