package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaletteResultAccessTest {
    private val snapshot =
        CommandPaletteDataSourceSnapshot(
            scope = CommandPaletteScope("https://hermes.invalid", "owner", "alpha", "chat", SessionModelOwner()),
            activeSessionId = "chat",
            activeProfileId = "alpha",
            models =
                listOf(
                    CommandPaletteModelEntry(
                        modelId = "provider/one",
                        displayName = "Model One",
                        providerSlug = "provider",
                        providerName = "Provider",
                    ),
                ),
        )

    private val controller =
        CommandPaletteController(
            usageTracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
            context = TestXmlResources.multiLocaleContext(),
            onDispatchTarget = { _, _ -> error("No command should execute") },
        ).apply {
            updateSnapshot(snapshot)
            open("xjdh")
        }

    @Test
    fun nullCategoryDoesNotAuthorizeAnOldHitAfterSwitchingToQuestionsAndBack() {
        val start = controller.retainResultAccess()
        val revision = controller.revision
        assertTrue(start())
        controller.selectQuestionFilter(TopSearchQuestionFilter.QuestionsOnly)
        assertEquals(null, controller.selectedCategory)
        assertEquals(revision, controller.revision)
        assertFalse(start())
        val questions = controller.retainResultAccess()
        assertTrue(questions())
        controller.selectQuestionFilter(TopSearchQuestionFilter.Bookmarked)
        assertFalse(questions())
        controller.selectQuestionFilter(TopSearchQuestionFilter.All)
        assertFalse(start())
        assertTrue(controller.retainResultAccess()())
    }

    @Test
    fun oldCallbacksDoNotReturnAfterReopeningOrRestoringIdenticalSearchInputs() {
        val changes =
            listOf<() -> Unit>(
                {
                    controller.onQueryChange("other")
                    controller.onQueryChange("xjdh")
                },
                {
                    controller.selectCategory(CommandPaletteCategory.SETTING)
                    controller.selectCategory(null)
                },
                {
                    controller.close()
                    controller.open("xjdh")
                },
                {
                    controller.close()
                    controller.resumeResults()
                },
                {
                    controller.updateSnapshot(snapshot.copy(connected = false))
                    controller.updateSnapshot(snapshot)
                },
            )
        for (change in changes) {
            val guard = controller.retainResultAccess()
            assertTrue(guard())
            change()
            assertTrue(controller.visible)
            assertEquals("xjdh", controller.query)
            assertFalse(guard())
        }
    }

    @Test
    fun sameFilterAndIdenticalDataLeaveTheVisibleRowUsable() {
        val guard = controller.retainResultAccess()
        controller.selectCategory(null)
        controller.selectQuestionFilter(TopSearchQuestionFilter.All)
        controller.onQueryChange("xjdh")
        controller.updateSnapshot(snapshot.copy())
        assertTrue(guard())
        val hit = controller.currentHits().first { it.item.isAvailable }
        assertEquals("action:new_chat", hit.item.id)
        controller.close()
        assertFalse(guard())
    }

    @Test
    fun earlierImeSubmissionCannotUseANewCommandOrAReopenedHost() {
        var commits = 0
        controller.selectQuestionFilter(TopSearchQuestionFilter.QuestionsOnly)
        val old = controller.retainFirstSubmission()
        controller.selectQuestionFilter(TopSearchQuestionFilter.All)
        old()
        val custom = controller.retainFirstSubmission { commits++ }
        controller.close()
        controller.open("xjdh")
        custom()
        assertTrue(controller.visible)
        assertEquals(0, commits)
        controller.retainFirstSubmission { commits++ }.invoke()
        assertEquals(1, commits)
    }

    @Test
    fun cancellingAConfirmationCannotReviveTheCallbackThatOpenedIt() {
        controller.onQueryChange("Model One")
        val guard = controller.retainResultAccess()
        val model = controller.currentHits().first { it.item.target is CommandPaletteTarget.SelectModel }
        assertTrue(controller.submit(model.item) is CommandPaletteDispatchResult.NeedsConfirmation)
        assertFalse(guard())
        val covered = controller.retainResultAccess()
        controller.dismissPendingConfirmation()
        assertFalse(guard())
        assertFalse(covered())
        assertTrue(controller.retainResultAccess()())
    }
}
