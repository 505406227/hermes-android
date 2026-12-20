package app.hermes.android

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeliveryVersionsTest {
    @Test
    fun officeNeedsCompleteEntriesAndCentralDirectory() {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for (name in listOf("[Content_Types].xml", "word/document.xml")) {
                zip.putNextEntry(ZipEntry(name))
                zip.write("<document/>".encodeToByteArray())
                zip.closeEntry()
            }
        }
        val office = bytes.toByteArray()
        assertTrue(office.completeOffice("docx"))
        assertFalse(office.completeOffice("pptx"))
        for (cut in listOf(4, office.size / 2, office.size - 22, office.size - 1)) {
            assertFalse(office.copyOf(cut).completeOffice("docx"))
        }
    }

    @Test
    fun pdfHeaderAloneOrTruncatedIndexIsNeverEnough() {
        val prefix = "%PDF-1.7\n1 0 obj\n<< /Type /Page >>\nendobj\n"
        val trailer = "xref\n0 1\n0000000000 65535 f\ntrailer\n<< /Size 1 >>\n"
        val fixture = prefix + trailer + "startxref\n${prefix.length}\n%%EOF\n"
        assertTrue(fixture.encodeToByteArray().hasPdfIndex())
        assertFalse(fixture.dropLast(4).encodeToByteArray().hasPdfIndex())
        assertFalse((prefix + trailer + "startxref\n0\n%%EOF").encodeToByteArray().hasPdfIndex())
        assertFalse("%PDF-".encodeToByteArray().hasPdfIndex())
    }
}
