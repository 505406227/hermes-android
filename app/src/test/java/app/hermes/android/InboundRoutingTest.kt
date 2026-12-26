package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class InboundRoutingTest {
    @Test
    fun invalidExplicitTargetsNeverFallBackToTheCurrentAccountConversationOrBot() {
        listOf(
            "launch?profile=rose&profile=dawn",
            "launch?profile=rose&%70rofile=rose",
            "launch?profile=current",
            "launch?profile=%20rose",
            "launch?profile=all",
            "launch?profile=",
            "launch?session=mo-bot%2Frose%2Fs1",
            "launch?mode=new_chat&session=s1",
            "launch?mode=unknown",
            "launch?prompt=%00hi",
            "launch?prompt=" + "x".repeat(2001),
            "plugin/install/notes?name=other",
            "plugin/install/notes?source=unverified",
            "plugin/install/notes?repo=../wrong",
            "skill/install/translate?profile=all",
            "skill/install/translate?source=other",
            "skill/install/translate?repo=other/repo",
            "plugin/install/notes?source=skills-sh",
            "skill/install/notes?source=skills-sh",
            "skill/install/notes?source=skills.sh",
            "skill/install/notes?source=clawhub",
            "skill/install/translate?prompt=extra",
            "blueprint/sample?name=other",
            "connections/done?profile=dawn",
            "connections/done/wrong",
            "launch:8080?profile=rose",
            "launch#name",
        ).forEach { path ->
            assertTrue(path, parseHermesDeepLink("hermes://$path") is HermesDeepLink.Unsupported)
        }
    }

    @Test
    fun noAliasMayCrossABotOrBypassPhysicalHistoryDenial() {
        val original = DirectorySession(profileSessionKey("rose", "s1"), emptySet(), "历史", 0, false)
        assertTrue(original.allowsWorkspaceTarget("rose") { false })
        assertFalse(original.allowsWorkspaceTarget("dawn") { false })
        val moved = original.copy(storedSessionId = profileSessionKey("rose", "s2"))
        assertFalse(moved.allowsWorkspaceTarget("rose") { it == "s2" })
        val mixed = original.copy(aliases = setOf(profileSessionKey("dawn", "s1")))
        assertFalse(mixed.allowsWorkspaceTarget("rose") { false })
        val nested = original.copy(aliases = setOf(profileSessionKey("rose", original.sessionId)))
        assertFalse(nested.allowsWorkspaceTarget("rose") { false })
    }

    @Test
    fun aRestoredWorkspaceDoesNotReuseAProfileNameWithoutTheOriginalAuthority() {
        val owner = TaskOwner("https://hermes.invalid", "test", 1, 2, "rose", 1, 1L to 1L)
        val guarded =
            listOf(
                HermesWorkspace.Library("rose", "item", requestedOwner = owner),
                HermesWorkspace.Schedule(sourceProfile = "rose", taskId = "reused", requestedOwner = owner),
                HermesWorkspace.Settings("rose", requestedOwner = owner),
            )
        guarded.forEach { assertNull(restoreWorkspace("test", workspaceFields("test", it))) }
        val groups = HermesWorkspace.Directory(HomeTab.Activity)
        assertEquals(groups, restoreWorkspace("test", workspaceFields("test", groups)))
    }

    @Test
    fun launchKeepsExplicitBotAndRowAndDoesNotLogTheDraft() {
        val link = parseHermesDeepLink("hermes://launch?profile=rose&session=s1&prompt=private-text") as HermesDeepLink.Launch
        val action = ParityInboundAction.DeepLink(link)
        assertEquals("rose", action.explicitProfile())
        assertEquals("s1", link.sessionId)
        assertEquals("private-text", link.prompt)
        assertFalse(action.toString().contains("private-text"))
        assertEquals(HermesLaunchTargetMode.CHAT, action.launchMode())
        listOf(
            "plugin/install/notes?profile=rose&source=git&repo=example/notes",
            "skill/install/lookup?profile=rose",
            "blueprint/saturday?profile=rose",
        ).forEach {
            val install = ParityInboundAction.DeepLink(checkNotNull(parseHermesDeepLink("hermes://$it")))
            assertEquals("rose", install.explicitProfile())
            assertTrue(requiresParityConfirmation(install))
            assertNull(install.launchMode())
        }
    }

    @Test
    fun linkedSkillChecksTheReturnedOriginAndKeepsEveryMatchingIdentifierForReview() {
        fun request(origin: String) = parseHermesDeepLink("hermes://skill/install/notes?source=$origin") as HermesDeepLink.SkillInstall
        val official = SkillHubEntry("notes", "", "official", "official/notes", "builtin")
        val git = official.copy(source = "github", identifier = "example/notes")
        val other = git.copy(identifier = "other/notes")
        val catalog = listOf(official, git, other, git.copy(name = "notes2"), git.copy(identifier = ""))
        assertEquals(listOf(official), catalog.filter(request("catalog")::matchesSkill))
        assertEquals(listOf(git, other), catalog.filter(request("git")::matchesSkill))
        assertEquals(listOf(official, git, other), catalog.filter(request("hub")::matchesSkill))
        assertEquals("all", request("hub").hubSource())
        assertEquals("official", request("catalog").hubSource())
        assertEquals("github", request("git").hubSource())
        assertEquals("lobehub", request("lobehub").hubSource())
        assertTrue(request("official").matchesSkill(official))
        assertFalse(request("github").matchesSkill(official))
    }

    @Test
    fun exactBlueprintKeyWinsRegardlessOfTitleAndDuplicateKeysAreRejected() {
        val first = CronBlueprintItem("a", "例会")
        val second = CronBlueprintItem("b", "例会")
        assertSame(second, listOf(first, second).exactBlueprint("b"))
        assertNull(listOf(first, second).exactBlueprint("例会"))
        assertNull(listOf(first, first.copy(title = "另一个任务")).exactBlueprint("a"))
        assertNull(listOf(first).exactBlueprint(""))
    }

    @Test
    fun replacementKeepsFormattingAndRejectsOverlongEditsAndBrokenPairsWithoutConsumingTheText() {
        val original = " \t第一行\r\n  第二行🙂 \n"
        val request = ExternalHandoffRequest(ExternalHandoffSource.PROCESS_TEXT, original, readOnly = false)
        val source = HandoffField(original)
        assertEquals(original, source.replacementFor(request))
        assertEquals("第一行\n  第二行🙂", buildHandoffPrompt(ProcessTextPreset.ASK_DIRECTLY, original))
        val boundary = "x".repeat(MAX_PROCESS_TEXT_CHARS - 1)
        listOf(boundary + "xy", boundary + "🙂", boundary + '\uD83D', "x\uDE00", "x\uD83Dz").forEach {
            source.edit(it)
            assertEquals(original, source.text)
            assertTrue(source.error.isNotBlank())
            assertNull(source.replacementFor(request))
            assertNull(source.accepted())
        }
        val complete = boundary.dropLast(1) + "🙂"
        source.edit(complete)
        assertTrue(source.error.isEmpty())
        assertEquals(complete, source.replacementFor(request))
        assertTrue(buildHandoffPrompt(ProcessTextPreset.EXPLAIN, complete).length > MAX_PROCESS_TEXT_CHARS)
        assertNull(source.replacementFor(request.copy(truncated = true)))
        assertNull(source.replacementFor(request.copy(readOnly = true)))
        assertNull(source.replacementFor(request.copy(source = ExternalHandoffSource.ASSIST)))
    }

    @Test
    fun textHandoffRequiresOriginalAccountAndNeverSilentlyTruncatesTheRequest() {
        fun parse(
            id: String,
            target: String,
            body: String,
        ) = parseExternalHandoffParams(
            HERMES_ACTION_EXTERNAL_HANDOFF,
            "process_text",
            target,
            body,
            id,
            "account",
        )
        assertNull(parse("new", "rose", "private-text"))
        assertNull(parse("account", "all", "private-text"))
        assertNull(parse("account", "rose", "a".repeat(MAX_PROCESS_TEXT_CHARS + 1)))
        assertNull(parse("account", "rose", "a\uD83D"))
        assertNull(parse("account", "rose", "\uDE00b"))
        val request = checkNotNull(parse("account", "rose", "private-text"))
        val action = ParityInboundAction.ExternalHandoff(request)
        assertFalse(action.toString().contains("private-text"))
        assertEquals(HermesLaunchTargetMode.NEW_CHAT, action.launchMode())
        assertEquals("rose", action.explicitProfile())
        assertEquals("private-text", request.prompt)
    }

    @Test
    fun lastConversationIsDistinctFromNewAndBotShortcutsPreserveTheirRecipient() {
        fun mode(tile: QuickTileActionMode) = ParityInboundAction.QuickTile(tile).launchMode()
        assertEquals(HermesLaunchTargetMode.CHAT, mode(QuickTileActionMode.LAST_CHAT))
        assertEquals(HermesLaunchTargetMode.NEW_CHAT, mode(QuickTileActionMode.NEW_CHAT))
        assertEquals(HermesLaunchTargetMode.VOICE, mode(QuickTileActionMode.LIVE_VOICE))
        assertEquals(HermesLaunchTargetMode.COMMAND_CENTER, mode(QuickTileActionMode.COMMAND_CENTER))
        val shortcut = ParityInboundAction.LauncherShortcut(ParsedLauncherShortcut(LauncherShortcutKind.OPEN_BOT, "rose", "owner"))
        assertEquals("rose", shortcut.explicitProfile())
        assertEquals(HermesLaunchTargetMode.NEW_CHAT, shortcut.launchMode())
    }

    @Test
    fun enterShortcutCannotSendWhileAResultOrOtherFieldHasFocus() {
        val chord = KeyChord(LogicalKey.ENTER, primaryModifier = true)
        assertNull(ExternalKeyboardShortcutRegistry.resolve(chord))
        assertNull(ExternalKeyboardShortcutRegistry.resolve(chord, composerFocused = false, enterToSend = true))
        assertEquals(ExternalShortcutAction.SendMessage, ExternalKeyboardShortcutRegistry.resolve(chord, composerFocused = true))
        assertNull(ExternalKeyboardShortcutRegistry.resolve(chord.copy(alt = true), composerFocused = true))
    }
}
