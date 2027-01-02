package app.hermes.android

import org.junit.Assert.assertNull
import org.junit.Test

class StandaloneRuntimeDisabledTest {
    @Test
    fun launcherIsNullWhenStandaloneRuntimeIsDisabled() {
        assertNull(StandaloneRuntimeLaunchers.current())
    }
}
