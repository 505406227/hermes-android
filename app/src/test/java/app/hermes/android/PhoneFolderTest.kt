package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneFolderTest {
    @Test fun interruptedScratchCleanupRequiresOriginalInodeVersionAndExactCommittedPrefix() {
        val planned = ByteArray(100_000) { (it % 251).toByte() }
        val written = 32_768
        val original = StageVersion(3, 19, written.toLong(), 123, 101, 123, 99)
        val partial = planned.copyOf(written)
        assertTrue(original.ownsPrefix(original, written, planned, partial))
        assertFalse(original.ownsPrefix(null, written, planned, partial))
        assertFalse(original.ownsPrefix(original.copy(inode = 20), written, planned, partial))
        assertFalse(original.ownsPrefix(original.copy(device = 4), written, planned, partial))
        assertFalse(original.ownsPrefix(original.copy(nanos = 102), written, planned, partial))
        assertFalse(original.ownsPrefix(original.copy(modifiedNanos = 100), written, planned, partial))
        assertFalse(original.ownsPrefix(original, written, planned, partial.copyOf(written - 1)))
        assertFalse(original.ownsPrefix(original, written, planned, partial.copyOf(written + 1)))
        partial[100]++
        assertFalse(original.ownsPrefix(original, written, planned, partial))
    }

    @Test fun temporaryAndRecoveryFilesAreNeverShared() {
        val command = checkNotNull(PhoneFileRequest.parse("terminal", "ls", "ls", true))
        val suffix = "838f95ea-50a6-4672-92be-e15428440ca9"
        for (path in listOf("folder/Hermes-original-$suffix-private", "Hermes-$suffix.tmp")) {
            assertFalse(command.visible(path, false))
            assertFalse(command.canSave(path))
            assertNull(PhoneFileRequest.parse("read_file", "Read $path", path, false))
        }
        assertTrue(command.visible("Hermes-original-notes.txt", false))
    }

    @Test fun pathsStayWithinTheirSelectedTree() {
        for (path in listOf("../escape", "a/../b", ".", "/root", "a//b", "a\\b", "a\u0000b", "a\u202efile", "./test", "test/")) {
            assertFalse(phonePath(path))
        }
        for (path in listOf(".test", "文稿/周一报告.md", "two words.txt", "A folder/1.csv")) assertTrue(phonePath(path))
        assertNotEquals(PhoneFolders.key("a", "b"), PhoneFolders.key("b", "a"))
        assertNotEquals(PhoneFolders.key("a", "b"), PhoneFolders.key("a", "B"))
    }

    @Test fun fileConsentCoversExactlyThatLeafAndItsAncestors() {
        val read = checkNotNull(PhoneFileRequest.parse("read_file", "Read a", "/home/phone/文稿/a.txt", true))
        assertEquals("文稿/a.txt", read.detail)
        assertTrue(read.visible("文稿", true))
        assertTrue(read.visible("文稿/a.txt", false))
        assertFalse(read.visible("文稿", false))
        assertFalse(read.visible("文稿/a.txt", true))
        assertFalse(read.visible("文稿/a.txt.bak", false))
        assertFalse(read.visible("文稿/b.txt", false))
        assertFalse(read.canSave("文稿/a.txt"))
        val write = checkNotNull(PhoneFileRequest.parse("write_file", "Write 文稿/a.txt", "contents", true))
        assertTrue(write.canSave("文稿/a.txt"))
        assertFalse(write.canSave("文稿/b.txt"))
        assertNull(PhoneFileRequest.parse("write_file", "Write a", "contents", false))
        assertNull(PhoneFileRequest.parse("read_file", "Read a", "/data/private", false))
        assertNull(PhoneFileRequest.parse("read_file", "Read a", "../a", false))
        assertNull(PhoneFileRequest.parse("read_file", "Read a", "a\nb", false))
    }

    @Test fun folderWideApprovalsDoNotSilentlyGetWriteAccess() {
        val search = checkNotNull(PhoneFileRequest.parse("search_files", "search", """{"pattern":"时间","path":"."}""", true))
        assertEquals("时间", search.detail)
        assertNull(search.path)
        assertFalse(search.canSave("a"))
        val command = checkNotNull(PhoneFileRequest.parse("terminal", "Run a command", "pwd", false))
        assertEquals("pwd", command.detail)
        assertTrue(command.visible("notes", true))
        assertFalse(command.canSave("a"))
        assertNull(PhoneFileRequest.parse("unknown", "unknown", "", true))
    }

    @Test fun truncationIsInBytesAndKeepsTheTail() {
        val output = deviceOutput("你好".repeat(200000) + "OK", 0, false)
        assertTrue(output.getBoolean("truncated"))
        assertTrue(output.getString("output").encodeToByteArray().size <= 1024 * 1024)
        assertFalse(output.getString("output").contains('\uFFFD'))
        assertTrue(output.getString("output").endsWith("OK"))
    }

    @Test fun phoneFolderMatchesOwnerProfileIsolatesOwnerProfileAndLegacyRecords() {
        val ownerA = "https://site-a.invalid|nous|user-a"
        val ownerB = "https://site-a.invalid|nous|user-b"
        val ghostKey = PhoneFolders.key(ownerA, "ghost")
        val keeperKey = PhoneFolders.key(ownerA, "keeper")
        val otherOwnerKey = PhoneFolders.key(ownerB, "ghost")

        fun record(
            owner: String,
            profile: String?,
        ): JSONObject =
            JSONObject()
                .put("tree", "content://docs/tree/shared")
                .put("label", "Shared")
                .put("edit", true)
                .put("revision", "rev-1")
                .put("owner", phoneTextDigest(owner))
                .put("site", phoneTextDigest("https://site-a.invalid"))
                .put("id", "dev-1")
                .apply { if (profile != null) put("profile", profile) }

        val ghostRecord = record(ownerA, "ghost")
        val keeperRecord = record(ownerA, "keeper")
        val otherOwnerRecord = record(ownerB, "ghost")
        val legacyWithoutProfile = record(ownerA, null)

        assertTrue(phoneFolderMatchesOwnerProfile(ghostKey, ghostRecord, ownerA) { it == "ghost" })
        assertFalse(phoneFolderMatchesOwnerProfile(ghostKey, ghostRecord, ownerA) { it == "keeper" })
        assertFalse(phoneFolderMatchesOwnerProfile(keeperKey, keeperRecord, ownerA) { it == "ghost" })
        assertFalse(phoneFolderMatchesOwnerProfile(otherOwnerKey, otherOwnerRecord, ownerA) { it == "ghost" })
        assertFalse(phoneFolderMatchesOwnerProfile(keeperKey, ghostRecord, ownerA) { it == "ghost" })
        assertFalse(phoneFolderMatchesOwnerProfile(ghostKey, legacyWithoutProfile, ownerA) { true })
    }
}
