package app.hermes.android

import android.Manifest
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Api34BaselineTest {
    private class MemoryPrefs : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = data[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = data[key] as? Int ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = data[key] as? Long ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = data[key] as? Float ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = data[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = key in data

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val pending = linkedMapOf<String, Any?>()
                private val removed = linkedSetOf<String>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply { if (key != null) pending[key] = value }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = apply { if (key != null) pending[key] = values?.toSet() }

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply { if (key != null) pending[key] = value }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply { if (key != null) pending[key] = value }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply { if (key != null) pending[key] = value }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply { if (key != null) pending[key] = value }

                override fun remove(key: String?) = apply { if (key != null) removed += key }

                override fun clear() = apply { cleared = true }

                override fun commit(): Boolean {
                    if (cleared) data.clear()
                    removed.forEach(data::remove)
                    pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                    return true
                }

                override fun apply() {
                    commit()
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    @Test
    fun composerPhotoPermissionsAlwaysUseApi34VisualAccess() {
        assertEquals(
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED),
            composerPhotoPermissions().toList(),
        )
    }

    @Test
    fun dynamicColorPersistsAndSummarizesWithoutPreAndroid12Fallback() {
        val prefs = MemoryPrefs()
        val theme = HermesThemePreferences(prefs)
        assertTrue(theme.useAppearance(HermesThemePackSpec(themePack = HermesThemePack.Dynamic, themeMode = HermesThemeMode.Dark)))

        val reloaded = HermesThemePreferences(prefs)
        assertEquals(HermesThemePack.Dynamic, reloaded.config.themePack)
        assertEquals("跟随壁纸 · 深色", reloaded.summary())
        assertTrue(reloaded.saveFavorite())
        assertEquals(HermesThemePack.Dynamic, HermesThemePreferences(prefs).favorite?.themePack)
    }

    @Test
    fun resolveColorSchemeAndWindowAppearanceHandleDynamicSourceCleanly() {
        val spec = HermesThemePackSpec(themePack = HermesThemePack.Dynamic, themeMode = HermesThemeMode.Dark)
        val light = spec.resolveColorScheme(isDark = false)
        val dark = spec.resolveColorScheme(isDark = true)
        assertEquals(app.hermes.android.designsystem.DynamicLightFallbackColorScheme, light)
        assertEquals(app.hermes.android.designsystem.DynamicDarkFallbackColorScheme, dark)

        val window =
            resolveWindowAppearance(
                context = null,
                config = spec,
                systemDark = false,
            )
        assertTrue(window.isDark)
        assertFalse(window.lightStatusBars)
        assertFalse(window.lightNavigationBars)
    }

    @Test
    fun headphoneRoutePinsFirstValidHeadphoneSinkAndRejectsLossOrSwitch() {
        val wired = PlaybackPort(id = 7, type = AudioDeviceInfo.TYPE_WIRED_HEADSET)
        val usb = PlaybackPort(id = 8, type = AudioDeviceInfo.TYPE_USB_HEADSET)
        val speaker = PlaybackPort(id = 9, type = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)

        assertTrue(wired.headphones)
        assertTrue(usb.headphones)
        assertFalse(speaker.headphones)

        val route = HeadphoneRoute()
        assertTrue(route.confirm(listOf(wired)))
        assertTrue(route.confirm(listOf(wired)))
        assertFalse(route.confirm(listOf(usb)))
        assertFalse(route.confirm(listOf(wired)))
    }
}
