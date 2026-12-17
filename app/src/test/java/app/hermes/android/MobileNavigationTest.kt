package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MobileNavigationTest {
    private val scope = object : SaverScope {
        override fun canBeSaved(value: Any) = true
    }

    private fun <T : Any> save(saver: Saver<T, Any>, input: T): Any =
        with(saver) { requireNotNull(scope.save(input)) }

    @Test fun archiveChatAndBackTwiceRestoreSettingsAndOriginalChatSource() {
        val navigation = MobileNavigation(HomePage.Search)
        navigation.chat()
        navigation.fromSettings("bot", selecting = false)
        navigation.chat()
        assertEquals(HomePage.Archived, navigation.backTo)
        val saved = save(MobileNavigation.saver("a"), navigation)
        assertNull(MobileNavigation.saver("b").restore(saved))
        val restored = requireNotNull(MobileNavigation.saver("a").restore(saved))
        restored.backFromChat()
        assertEquals(HomePage.Archived, restored.page)
        assertEquals(HermesWorkspace.Settings("bot"), restored.returnToSettings())
        assertEquals(HomePage.Chat, restored.page)
        assertEquals(HomePage.Search, restored.backTo)
        assertNull(restored.returnToSettings())
    }

    @Test fun selectionCancelRestoresTheConversationSettingsWithoutOpeningAChat() {
        val navigation = MobileNavigation(HomePage.Messages)
        navigation.fromSettings("bot", selecting = true)
        assertEquals(HomePage.Chat, navigation.page)
        assertNull(navigation.backTo)
        val where = navigation.returnToSettings()
        assertEquals(ConsolidatedSettingsSection.SESSION_MAINTENANCE, where?.initialSection)
        assertEquals(HomePage.Messages, navigation.page)
        assertNull(navigation.settingsOrigin)
    }

    @Test fun sourceChatKeepsTheLibraryButAnUnrelatedChatDoesNot() {
        val navigation = MobileNavigation(HomePage.Messages)
        navigation.chat()
        val library = HermesWorkspace.Library("bot", "example")
        navigation.libraryReturn = library
        val restored = MobileNavigation.saver("a").restore(save(MobileNavigation.saver("a"), navigation))!!
        assertEquals(library, restored.libraryReturn)
        restored.backFromChat()
        assertEquals(HomePage.Messages, restored.page)
        assertNull(restored.libraryReturn)
    }

    @Test fun recreationRestoresOnlyTheCurrentOwnersDestination() {
        val saver = workspaceSaver("a")
        val destination = mutableStateOf<HermesWorkspace?>(HermesWorkspace.Settings("bot"))
        for (screen in listOf(destination.value, HermesWorkspace.Schedule(sourceProfile = "bot"), HermesWorkspace.Library())) {
            destination.value = screen
            val data = save(saver, destination)
            assertEquals(screen, saver.restore(data)?.value)
            assertNull(workspaceSaver("b").restore(data))
        }
        destination.value = HermesWorkspace.Schedule(prompt = "do not persist")
        with(saver) { assertNull(scope.save(destination)) }
    }
}
