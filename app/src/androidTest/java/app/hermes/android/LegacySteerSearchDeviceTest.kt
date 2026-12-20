package app.hermes.android

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacySteerSearchDeviceTest {
    @Test fun cachedUserSteersDoNotExposeOldPathMatchesSnippetsOrFullText() {
        val path = "/offline/native-inputs/${"d".repeat(64)}/upload_private.png"
        val note =
            STEER_IMAGE_PREFIX + path + ". Its content is not inlined here: look at it yourself " +
                "with vision_analyze using image_url: $path instead of asking the user to describe it.]"
        val old = "开头\n$note\n\n图注\n$note\n结尾"
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE sessions ($SEARCH_SESSION_COLUMNS)")
            db.execSQL("INSERT INTO sessions VALUES ('s','s','s','标题','[]',1,2,3,1,'cli',0,0,null)")
            db.execSQL(
                "CREATE TABLE bodies (stored_id,body_key,server_id,role,sent_at,body,folded)",
            )
            db.execSQL("CREATE TABLE transcript_previews (stored_id,page,bytes)")
            db.execSQL(
                "INSERT INTO bodies VALUES ('s','server:27',27,'user',4,?,?)",
                arrayOf(old, foldSessionSearchText(old)),
            )
            val store = AndroidSessionSearchDb(db)

            fun search(query: String) = store.findSessionHits("owner", sessionSearchTerms(query)) {}

            fun preview(kind: String) {
                val raw =
                    JSONObject()
                        .put(
                            "id",
                            27,
                        ).put("role", "user")
                        .put("display_kind", kind)
                        .put("content", old)
                val page =
                    JSONObject()
                        .put(
                            "has_more",
                            false,
                        ).put("public_bodies", true)
                        .put("messages", JSONArray().put(raw))
                db.execSQL("DELETE FROM transcript_previews")
                db.execSQL(
                    "INSERT INTO transcript_previews VALUES('s',?,1)",
                    arrayOf(page.toString()),
                )
            }
            repeat(2) {
                if (it == 1) preview("steer")
                for (hidden in listOf(
                    "native-inputs",
                    "upload_private",
                    "vision_analyze",
                    "开头 vision_analyze",
                )) {
                    assertTrue(search(hidden).isEmpty())
                }
                val hit = search("图注").single()
                assertEquals("开头 图注 结尾", hit.snippet)
                val displayed = store.readSearchMessage(requireNotNull(hit.source))!!
                assertEquals("开头\n图注\n结尾", displayed.plainText)
                assertTrue(displayed.hasHiddenOriginalAttachments)
                assertFalse(isRewindableUserRow(displayed))
            }
            preview("text")
            val ordinary = search("upload_private").single()
            assertEquals(old, store.readSearchMessage(requireNotNull(ordinary.source))!!.plainText)
        }
    }
}
