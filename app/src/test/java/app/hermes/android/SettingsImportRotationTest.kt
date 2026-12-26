package app.hermes.android

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsImportRotationTest {
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private val document =
        JSONObject()
            .put("format", "hermes-mobile-preferences")
            .put("version", 1)
            .put("templates", encodePromptItems(listOf(SavedPrompt("A", listOf(PromptBlock(body = "test"))))))
            .toString()

    private fun store() =
        PersonalSettingsStore(
            BotProfilePreferences(prefs, "fixture"),
            TranscriptDisplaySettings(prefs),
            HermesThemePreferences(prefs),
        )

    @Test
    fun cancellationAfterCommitPublishesExactlyOnceAndLeavesNothingToRestore() =
        runBlocking {
            val retained = SettingsImportSession().apply { source = document }
            val original = store().preview(document)
            val recreated = store()
            val plan = recreated.preview(requireNotNull(retained.source))
            assertEquals(original.after, plan.after)
            val caller = Thread.currentThread()
            var publications = 0
            val operation =
                launch {
                    val page = currentCoroutineContext().job
                    retained.submit(
                        commit = { checkActive ->
                            assertNull(retained.source)
                            assertEquals(SettingsImportStatus.Applying, retained.status)
                            val publish =
                                checkNotNull(
                                    recreated.applyDeferred(plan) {
                                        checkActive()
                                        true
                                    },
                                )
                            page.cancel()
                            publish
                        },
                        onPublished = {
                            assertEquals(caller, Thread.currentThread())
                            publications++
                        },
                    )
                }
            operation.join()
            assertTrue(operation.isCancelled)
            assertNull(retained.source)
            assertEquals(SettingsImportStatus.Applied, retained.status)
            retained.submit({ throw AssertionError("重复提交") }, { throw AssertionError("重复发布") })
            assertEquals(1, publications)
            assertEquals(listOf("A"), store().snapshot().templates.map { it.name })
        }

    @Test
    fun revokedGrantAndUnknownResultDoNotRestoreAnApprovedDocument() =
        runBlocking {
            val retained = SettingsImportSession().apply { source = document }
            val owner = store()
            val plan = owner.preview(document)
            retained.submit(
                commit = { checkActive ->
                    owner.applyDeferred(plan) {
                        checkActive()
                        false
                    }
                },
                onPublished = { throw AssertionError("禁止发布未保存配置") },
            )
            assertEquals(SettingsImportStatus.Failed, retained.status)
            assertEquals(plan.before, owner.snapshot())
            assertNull(retained.source)
            retained.source = document
            retained.submit({ error("模拟未知结果") }, {})
            assertEquals(SettingsImportStatus.Unconfirmed, retained.status)
            assertNull(retained.source)
            retained.source = document
            retained.submit({ owner.applyDeferred(plan) }, { error("模拟刷新失败") })
            assertEquals(SettingsImportStatus.RefreshFailed, retained.status)
            assertNull(retained.source)
            assertEquals(plan.after, owner.snapshot())
        }
}
