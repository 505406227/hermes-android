package app.hermes.android

import app.hermes.android.designsystem.HermesReadingSize
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperKind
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
        assertEquals(listOf(HermesWallpaperKind.Plain, HermesWallpaperKind.Mist, HermesWallpaperKind.Photo), HermesWallpaperKind.entries)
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
    fun localPhotoWallpaperRequiresItsOwnValidImageReference() {
        val defaults = HermesThemePackSpec(readingSize = HermesReadingSize.Large, wallpaperDimPercent = 50)
        val photo = defaults.copy(wallpaperKind = HermesWallpaperKind.Photo, wallpaperSha256 = "e".repeat(64))
        assertEquals(defaults.readingSize, photo.readingSize)
        assertThrows(IllegalArgumentException::class.java) { defaults.copy(wallpaperKind = HermesWallpaperKind.Photo) }
        assertThrows(IllegalArgumentException::class.java) { defaults.copy(wallpaperSha256 = "x") }
    }
}
