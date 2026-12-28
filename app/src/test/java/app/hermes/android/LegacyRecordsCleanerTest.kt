package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

private class SimpleRowCursor(
    private val columns: List<String>,
    private val rows: List<List<Any?>>,
) : SearchRowCursor {
    private var idx = -1

    override val columnCount: Int get() = columns.size
    override val position: Int get() = idx

    override fun moveToFirst(): Boolean {
        idx = 0
        return rows.isNotEmpty()
    }

    override fun moveToNext(): Boolean {
        idx++
        return idx < rows.size
    }

    override fun isNull(columnIndex: Int): Boolean = rows[idx][columnIndex] == null

    override fun getString(columnIndex: Int): String = rows[idx][columnIndex]?.toString().orEmpty()

    override fun getInt(columnIndex: Int): Int = (rows[idx][columnIndex] as? Number)?.toInt() ?: 0

    override fun getLong(columnIndex: Int): Long = (rows[idx][columnIndex] as? Number)?.toLong() ?: 0L

    override fun close() = Unit
}

private class CorruptAliasReadDb : SessionSearchDb {
    private val rows =
        listOf(
            listOf<Any?>(
                "mo-bot/5:alpha/old-valid",
                "old-valid",
                "old-valid",
                "Normal Old Chat",
                """["old-valid"]""",
                1_000L,
                2_000L,
                4,
                1,
                "",
                0,
                0,
                null,
            ),
            listOf<Any?>(
                "mo-bot/5:alpha/corrupt-json",
                "corrupt-json",
                "corrupt-json",
                "Broken Row",
                "{not-json",
                3_000L,
                4_000L,
                1,
                1,
                "",
                0,
                0,
                null,
            ),
        )

    override fun rawQuery(
        sql: String,
        selectionArgs: Array<String>?,
    ): SearchRowCursor {
        val q = sql.trim()
        return when {
            q.startsWith("SELECT 1 FROM directory_preview WHERE position=0") ->
                SimpleRowCursor(listOf("ok"), listOf(listOf(1)))
            q.startsWith("SELECT $SEARCH_SESSION_COLUMNS FROM sessions") ->
                SimpleRowCursor(SEARCH_SESSION_COLUMNS.split(','), rows)
            else -> error("Unexpected query: $q")
        }
    }

    override fun delete(
        table: String,
        whereClause: String?,
        whereArgs: Array<String>?,
    ): Int = error("Read-only alias isolation must never delete rows")

    override fun replaceOrThrow(
        table: String,
        values: Map<String, Any?>,
    ) = Unit

    override fun execSQL(
        sql: String,
        bindArgs: Array<Any>,
    ) = Unit

    override fun beginTransaction() = Unit

    override fun setTransactionSuccessful() = Unit

    override fun endTransaction() = Unit
}

class LegacyRecordsCleanerTest {
    private val validV2 =
        JSONArray()
            .put(encodeSavedSession(SavedSession(sid = "old-valid", botProfile = "alpha", updatedAt = 2_000L)))
            .put(
                encodeSavedSession(
                    SavedSession(
                        sid = "readonly-legacy",
                        botProfile = "beta",
                        legacyUnattachable = true,
                        updatedAt = 1_500L,
                    ),
                ),
            ).toString()

    @Test
    fun corruptAliasRowIsSkippedWithoutCrashingOrDeletingValidSessions() {
        val db = CorruptAliasReadDb()
        assertEquals(listOf("old-valid"), db.searchEntries().map { it.sessionId })
        assertEquals(listOf("old-valid"), db.readDirectoryPreview().map { it.sessionId })
    }

    @Test
    fun orphanedLastRunIsEligibleOnlyWithoutSessionIdWithValidV2AndNoReferences() {
        val snap =
            inspectOrphanedLastRunKey(
                chatFileName = "mo.chat.account-test",
                chatAll =
                    mapOf(
                        KEY_SESSIONS to validV2,
                        "last_run_id" to "run-orphan-1",
                        "mo_composer_draft:new" to "ordinary draft",
                    ),
            )
        assertNotNull(snap)
        assertEquals("run-orphan-1", snap!!.rawValue)
        assertEquals(
            "last_run_id".encodeToByteArray().size.toLong() + "run-orphan-1".encodeToByteArray().size.toLong(),
            snap.logicalBytes,
        )

        val noV2Snap =
            inspectOrphanedLastRunKey(
                chatFileName = "mo.chat.account-test",
                chatAll = mapOf("last_run_id" to "run-orphan-2"),
            )
        assertNotNull(noV2Snap)
        assertEquals("run-orphan-2", noV2Snap!!.rawValue)
    }

    @Test
    fun protectsSingleSlotSessionUnknownV2FormatsNonStringsAndReferencedRunIds() {
        assertNull(
            inspectOrphanedLastRunKey(
                "mo.chat.account-test",
                mapOf(KEY_SESSIONS to validV2, "session_id" to "s-1", "last_run_id" to "run-1"),
            ),
        )
        assertNull(
            inspectOrphanedLastRunKey(
                "mo.chat.account-test",
                mapOf("session_id" to "s-1", "last_run_id" to "run-1"),
            ),
        )
        assertNull(
            inspectOrphanedLastRunKey(
                "mo.chat.account-test",
                mapOf(KEY_SESSIONS to validV2, "last_run_id" to "old-valid"),
            ),
        )
        assertNull(
            inspectOrphanedLastRunKey(
                "mo.chat.account-test",
                mapOf(KEY_SESSIONS to validV2, "last_run_id" to "run-ref", "mo_composer_draft:new" to "check run-ref later"),
            ),
        )
        assertNull(
            inspectOrphanedLastRunKey(
                "mo.chat.account-test",
                mapOf("last_run_id" to "run-set", "refs" to setOf("a", "run-set")),
            ),
        )
        val unknownV2 = JSONArray().put(JSONObject().put("future_schema", 99)).toString()
        assertNull(
            inspectOrphanedLastRunKey(
                "mo.chat.account-test",
                mapOf(KEY_SESSIONS to unknownV2, "last_run_id" to "run-orphan-3"),
            ),
        )
        assertNull(
            inspectOrphanedLastRunKey(
                "mo.chat.account-test",
                mapOf(KEY_SESSIONS to "{not-an-array", "last_run_id" to "run-orphan-4"),
            ),
        )
        assertNull(
            inspectOrphanedLastRunKey(
                "mo.chat.account-test",
                mapOf(KEY_SESSIONS to validV2, "last_run_id" to 12345L),
            ),
        )
    }
}
