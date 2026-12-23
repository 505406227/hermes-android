package app.hermes.android

/** The index stores RFC 4180 records. Only older imported previews may still use Markdown. */
internal fun libraryTable(item: SafeLibraryArtifact): AssistantTable? {
    if (item.kind != LibraryArtifactKind.TABLE || item.previewOnly) return null
    val payload = item.payloadText
    if (payload.isBlank() || containsForbiddenHostPath(payload)) return null
    if (payload.trimStart().startsWith('|')) {
        assistantRichBlocks(payload).singleOrNull()?.table?.let { return it }
    }
    return delimitedLibraryTable(payload, ',', bounded = false)
}

internal fun delimitedLibraryTable(
    payload: String,
    separator: Char,
    bounded: Boolean = true,
): AssistantTable? {
    val rows = csvCells(payload, separator, bounded) ?: return null
    val columns = rows.first().size

    fun runs(row: List<String>) = row.map { listOf(AssistantRun(it)) }
    return AssistantTable(
        header = runs(rows.first()),
        rows = rows.drop(1).map(::runs),
        rightAligned = List(columns) { false },
        rowEnds = List(rows.size) { payload.length },
    )
}

private fun csvCells(
    payload: String,
    separator: Char,
    bounded: Boolean,
): List<List<String>>? {
    val result = mutableListOf<List<String>>()
    val row = mutableListOf<String>()
    val value = StringBuilder()
    var quoted = false
    var closed = false
    var i = 0

    fun finishRow(): Boolean {
        if (bounded && (row.size >= 24 || result.size >= 64)) return false
        row.add(value.toString())
        value.clear()
        if (result.isNotEmpty() && row.size != result.first().size) return false
        result.add(row.toList())
        row.clear()
        return true
    }

    while (i < payload.length) {
        val char = payload[i++]
        when {
            quoted && char != '"' -> value.append(char)
            quoted && payload.getOrNull(i) == '"' -> {
                value.append('"')
                i++
            }
            quoted -> {
                quoted = false
                closed = true
            }
            char == separator -> {
                if (bounded && row.size >= 23) return null
                row.add(value.toString())
                value.clear()
                closed = false
            }
            char == '\r' || char == '\n' -> {
                if (char == '\r' && payload.getOrNull(i) == '\n') i++
                if (!finishRow()) return null
                closed = false
            }
            closed -> return null
            char == '"' && value.isEmpty() -> quoted = true
            char == '"' -> return null
            else -> value.append(char)
        }
    }
    if (quoted) return null
    if (value.isNotEmpty() || closed || row.isNotEmpty()) {
        if (!finishRow()) return null
    }
    return result.takeIf { it.isNotEmpty() }
}
