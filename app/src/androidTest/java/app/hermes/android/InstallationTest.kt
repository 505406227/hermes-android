package app.hermes.android

import android.content.ComponentName
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstallationTest {
    @Test
    fun localBuildKeepsItsOwnLauncherAndFileProvider() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.packageManager
        val id = context.packageName
        assertEquals("app.hermes.android.debug", id)
        assertEquals(ComponentName(context, MainActivity::class.java), manager.getLaunchIntentForPackage(id)?.component)
        val provider = requireNotNull(manager.resolveContentProvider("$id.composer", 0))
        assertEquals(id, provider.packageName)
        assertFalse(provider.exported)
        assertEquals("https://github.com/505406227/hermes-android", context.getString(R.string.client_repository))
    }
}
