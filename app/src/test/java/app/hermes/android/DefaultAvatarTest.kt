package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class DefaultAvatarTest {
    @Test
    fun freshInstallUsesJustAnInitialOrAnOrdinarySymbol() {
        assertEquals("A", avatarInitial(" alpha"))
        assertEquals("南", avatarInitial("南方"))
        assertEquals("9", avatarInitial("99"))
        assertNull(avatarInitial("(default)"))
        assertNull(avatarInitial("default"))
        assertNull(avatarInitial(""))
        assertNull(avatarInitial("⚙"))
        assertEquals(listOf(WallKind.Plain, WallKind.Mist, WallKind.Photo), WallKind.entries)
        for (icon in AppIconName.entries) assertNotEquals(0, simpleIcon(icon))
    }

    @Test
    fun labelsComeFromTheVisibleDirectoryAndNeverFromAMatchingLocalNameForAPeer() {
        val first = BotProfileSummary("g1", "Garden", "阳台", false, null, null)
        val second = first.copy(name = "g2", title = "读书")
        val names = mutableMapOf(first.name to first, second.name to second)
        assertEquals("阳", avatarInitial("g1", names))
        assertEquals("读", avatarInitial("g2", names))
        assertEquals("G", avatarInitial("g1", names, remote = true))
        names["g1"] = first.copy(title = "翻译")
        assertEquals("翻", avatarInitial("g1", names))
        names.clear()
        assertEquals("G", avatarInitial("g1", names))
        names["default"] = first.copy(name = "default", title = "", displayName = "旅行")
        assertEquals("旅", avatarInitial("default", names))
        assertNull(avatarInitial("default", names, remote = true))
    }

    @Test
    fun localSettingsPreserveTextSizeWhenAnOptionalThemeIsUnavailable() {
        val defaults = ReadingStyle(size = ReadingSize.Large, dim = 50)
        val old =
            defaults
                .encode(local = true)
                .put("icons", "not-installed")
                .put("wait", "not-installed")
                .put("wall", "not-installed")
        assertEquals(defaults, ReadingStyle.decode(old, local = true))
        assertThrows(IllegalArgumentException::class.java) { ReadingStyle.decode(old) }
    }
}
