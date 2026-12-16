package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneSkillStoreTest {
    @get:Rule val directory = TemporaryFolder()

    private fun parse(name: String, extra: String = "") =
        readPhoneSkill("---\r\nname: $name\r\ndescription: >-\r\n  会议纪要\r\n  仅用原文\r\n$extra---\r\n正文".byteInputStream())

    @Test
    fun installAndRemoveMarkdownOnly() {
        val store = PhoneSkillStore(directory.root)
        val sample = parse("minutes")
        assertEquals("会议纪要 仅用原文", sample.description)
        store.add(sample)
        assertEquals(listOf(sample), store.list())
        assertTrue(runCatching { store.add(sample.copy(description = "duplicate")) }.isFailure)
        assertTrue(runCatching { store.remove(sample.copy(instructions = "changed")) }.isFailure)
        assertFalse(store.list().isEmpty())
        store.remove(sample)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun rejectsTraversalHooksAndOversize() {
        assertTrue(runCatching { parse("../../private") }.isFailure)
        assertTrue(runCatching { parse("minutes", "hooks: {}\n") }.isFailure)
        assertTrue(runCatching { readPhoneSkill(ByteArray(135000).inputStream()) }.isFailure)
    }
}
