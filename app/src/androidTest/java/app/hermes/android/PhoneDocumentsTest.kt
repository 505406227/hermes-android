package app.hermes.android

import android.content.Context
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID
import java.util.zip.ZipInputStream

class PhoneDocumentsTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun readingChangesAreScopedAndRestorable() {
        val name = "test-" + UUID.randomUUID()
        val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        try {
            val settings = BotProfilePreferences(preferences, "account")
            val stock = settings.prompts("alpha")
            val first = runBlocking { preparePhonePrompt(context, stock, true) }
            assertEquals(stock.readingTags, first.text)
            val params = NativeCheckpoint(phonePrompt = first.forMessage(false)).submitParams("session", "原文", "id", false)
            assertEquals("原文", params.getString("text"))
            assertEquals(
                runBlocking { previewPhoneField(context, stock, PhonePromptField.MOBILE_READING) } + "\n\n原文",
                params.getString("api_text"),
            )
            val edited = stock.withReadingPart(ReadingPart.Format, """<length max="90"/>""")
                .toggleReadingPart(ReadingPart.Device, false)
            settings.savePrompts(edited, "alpha")
            val reloaded = BotProfilePreferences(preferences, "account")
            assertEquals(edited, reloaded.prompts("alpha"))
            assertEquals(stock, reloaded.prompts("beta"))
            val transmitted = runBlocking { preparePhonePrompt(context, edited, true) }.text
            assertEquals(transmitted, runBlocking { previewPhoneField(context, edited, PhonePromptField.MOBILE_READING) })
            assertTrue(transmitted.contains("<length "))
            assertFalse(transmitted.contains("<client "))
            assertEquals("", runBlocking { preparePhonePrompt(context, edited, false) }.text)
            reloaded.savePrompts(edited.restoreReadingPreset(), "alpha")
            assertEquals(stock, reloaded.prompts("alpha"))
            settings.savePrompts(PhonePrompts(), "alpha")
            assertEquals("", reloaded.prompts("alpha").forTurn(true))
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test
    fun fileCardCanResolveOnlyPrivateResults() {
        val id = UUID.randomUUID().toString().replace("-", "")
        val dir = java.io.File(context.noBackupFilesDir, "hermes-home/.hermes/android-exports")
        val file = java.io.File(dir, "$id.xlsx")
        val meta = java.io.File(dir, "$id.json")
        try {
            dir.mkdirs()
            file.writeBytes(byteArrayOf(80, 75, 3, 4))
            meta.writeText("""{"title":"例子","format":"xlsx","bytes":4}""")
            val resolved = requireNotNull(officeFile(context.noBackupFilesDir, id))
            assertEquals("例子.xlsx", resolved.name)
            assertEquals(4, runBlocking { resolved.load() }.size)
            assertEquals(null, officeFile(context.noBackupFilesDir, "../$id"))
        } finally {
            file.delete()
            meta.delete()
        }
    }

    @Test
    fun localConversionNeedsNoAccountOrProvider() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val text = "# 纪要\n\n下周安排\n\n|分组|数量|\n|---|---|\n|文件|18|\n|001|=2+2|"
        val tables = assistantRichBlocks(text).mapNotNull { it.table }
        assertEquals(1, tables.size)
        for ((format, part) in listOf(
            OfficeFormat.Word to "word/document.xml",
            OfficeFormat.Excel to "xl/worksheets/sheet1.xml",
            OfficeFormat.Slides to "ppt/slides/slide1.xml",
        )) {
            val bytes = runBlocking { convertOffice(context, officeRequest(format, "纪要", text, tables)) }
            val parts = mutableMapOf<String, String>()
            ZipInputStream(bytes.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    parts[entry.name] = zip.readBytes().decodeToString()
                }
            }
            assertTrue("Missing $part", part in parts)
            val xml = parts.getValue(part)
            if (format == OfficeFormat.Excel) {
                assertTrue(xml.contains("<v>18</v>"))
                assertTrue(xml.contains("=2+2"))
                assertFalse(xml.contains("<f>"))
                assertTrue(xml.contains("001"))
            } else {
                assertTrue(xml.contains("下周安排"))
            }
        }
    }
}
