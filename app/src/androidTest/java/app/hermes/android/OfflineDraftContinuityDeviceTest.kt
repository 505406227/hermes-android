package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class OfflineDraftContinuityDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var mounted by mutableStateOf<Workspace?>(null)
    private val name = "offline-drafts-" + UUID.randomUUID()
    private val imported = mutableListOf<ComposerAttachment>()
    private val actions =
        ComposerQueueActions(
            enqueue = { error("Unexpected enqueue") },
            steerInput = { _, _ -> error("Unexpected steering") },
            resume = { error("Unexpected resume") },
            move = { _, _ -> },
            edit = { _, _ -> },
            remove = {},
            toComposer = {},
            steerCard = { _, _ -> error("Unexpected steering") },
            dragging = {},
        )

    private inner class Workspace(
        private val prefs: SharedPreferences,
    ) : AutoCloseable {
        val state = ChatState(ComposerDraftStore(prefs, accountKey = name)).apply { logged = true }
        val files = ComposerAttachmentStore(context)
        val intake =
            AttachmentIntake(state, files) { target, items ->
                imported.addAll(items)
                target.addDraftAttachments(items)
            }
        val persistence =
            WorkspacePersistenceCoordinator(
                prefs = prefs,
                accountKey = name,
                isLogged = { state.logged },
                isRestored = { state.restored },
                currentSession = { state.current },
                composerSession = { state.composer },
                sessionOrder = { state.order },
                sessions = { state.sessions },
                saveReadingPosition = {},
                returningCheckpoints = state.returnedDrafts::returningCheckpoints,
                commitReturnedDraftsIfWaiting = { writeIndex ->
                    if (state.returnedDrafts.waiting) state.returnedDrafts.commit(prefs, state.drafts, writeIndex) else null
                },
            )

        override fun close() {
            // Even a failed UI assertion can leave an editor mounted or an import in flight.
            instrumentation.runOnMainSync {
                mounted = null
                state.sessions.values.forEach { it.detachDraft() }
                state.composer.detachDraft()
                state.dispose()
            }
            runBlocking {
                state.appScope.coroutineContext.job
                    .join()
            }
            // Finish prior apply() writes before moving or deleting this test's XML.
            check(prefs.edit().commit())
        }

        fun select(sid: String) {
            ui.runOnIdle {
                state.currentKey =
                    state.sessions.values
                        .single { it.sessionId == sid }
                        .key
                assertTrue(persistence.persist())
            }
        }

        fun checkDraft(
            sid: String,
            file: ComposerAttachment,
        ) {
            ui.onNodeWithTag("draft-attachments").assertExists()
            val editor = ui.onNodeWithTag("composer-text").fetchSemanticsNode()
            assertEquals("核对 $sid 的附件", editor.config[SemanticsProperties.EditableText].text)
            val restored =
                ui.runOnIdle {
                    val s = state.current
                    assertEquals(sid, s.sessionId)
                    assertEquals("default", s.botProfile)
                    assertNull(s.live)
                    assertFalse(s.hasPendingTaskState)
                    assertTrue(s.queue.entries.isEmpty())
                    assertNull(s.queue.steering)
                    assertTrue(intake.canPreview(s))
                    s.draftAttachments.single()
                }
            assertEquals(file, restored)
            assertArrayEquals(body(sid).encodeToByteArray(), files.read(restored))
        }

        fun composeDraft(sid: String): ComposerAttachment {
            val s =
                ui.runOnIdle {
                    assertEquals(sid, state.current.sessionId)
                    assertTrue(state.current.input.isEmpty() && state.current.draftAttachments.isEmpty())
                    state.current
                }
            ui.onNodeWithTag("draft-attachments").assertDoesNotExist()
            ui.onNodeWithTag("composer-text").performTextReplacement("核对 $sid")
            ui.runOnIdle {
                assertEquals("核对 $sid", s.input)
                assertTrue(intake.paste(s) { SmartPastePolicy.classifyClipboardEntries(emptyList(), body(sid)) })
            }
            ui.waitUntil(8_000L) { s.draftAttachments.size == 1 && !intake.isImporting(s) }
            val file = ui.runOnIdle { s.draftAttachments.single() }
            assertTrue(file.isClipboardText)
            ui.onNodeWithTag("composer-text").performTextReplacement("核对 $sid 的附件")
            checkDraft(sid, file)
            return file
        }
    }

    private fun body(sid: String) = (1..25).joinToString("\n") { "$sid 段落 $it" }

    /** Synthetic local sessions without a transport. The disk reload stays in this process. */
    @Test
    fun twoUnsentDraftsKeepTheirFilesAcrossSwitchesAndDiskReload() {
        val raw = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val disk = context.createDeviceProtectedStorageContext()
        try {
            val a: ComposerAttachment
            val b: ComposerAttachment
            Workspace(raw).use { first ->
                mounted = first
                with(first.state) {
                    currentKey = trackSession("A", "default", fromNativeCreate = true).key
                    trackSession("B", "default", fromNativeCreate = true)
                    restored = true
                }
                ui.setContent {
                    mounted?.let { workspace ->
                        val session = workspace.state.current
                        key(session.key) {
                            HermesTheme {
                                ChatComposer(
                                    p = LocalPalette.current,
                                    session = session,
                                    queue = session.queue,
                                    actions = actions,
                                    runningInput = RunningInput.Queue,
                                    onSend = { error("Unsent draft submitted") },
                                    onStop = { error("Unexpected active turn") },
                                    attachmentIntake = workspace.intake,
                                )
                            }
                        }
                    }
                }
                a = first.composeDraft("A")
                first.select("B")
                b = first.composeDraft("B")
                assertNotEquals(a.id, b.id)
                first.select("A")
                first.checkDraft("A", a)
                ui.runOnIdle { mounted = null }
                ui.waitForIdle()
                assertTrue(first.persistence.persist(sync = true))
            }

            // Move only this test's XML so Android cannot return the old SharedPreferences map.
            assertFalse(context.isDeviceProtectedStorage)
            assertTrue(disk.moveSharedPreferencesFrom(context, name))
            val fresh = disk.getSharedPreferences(name, Context.MODE_PRIVATE)
            assertNotSame(raw, fresh)
            Workspace(fresh).use { active ->
                ui.runOnIdle {
                    val rows = readSavedSessionIndex(fresh).entries
                    assertEquals(2, rows.size)
                    assertTrue(rows.none { it.hasPendingTaskState })
                    assertTrue(active.persistence.loadDrafts().isEmpty())
                    val targets = rows.sortedByDescending { it.sid }.map { it to active.state.restoreSavedSession(it) }
                    val bySlot = targets.associate { it.first.localSlot to it.second }
                    val current = resolveRestoredCurrentSession(targets, bySlot, fresh.getString(KEY_CURRENT, null))
                    active.state.currentKey = current.key
                    active.state.restored = true
                    mounted = active
                }
                active.checkDraft("A", a)
                active.select("B")
                active.checkDraft("B", b)
            }
        } finally {
            imported.forEach(ComposerAttachmentStore(context)::discard)
            context.deleteSharedPreferences(name)
            disk.deleteSharedPreferences(name)
        }
    }
}
