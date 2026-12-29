package app.hermes.android

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UxPolish1276Test {
    @Test
    fun relayEndpointDisplaySurfacesPathPrefixAndNonDefaultPort() {
        assertEquals("relay.invalid", relayEndpointDisplay("https://relay.invalid/".toHttpUrl()))
        assertEquals("relay.invalid", relayEndpointDisplay("https://relay.invalid:443/".toHttpUrl()))
        assertEquals("relay.invalid/push", relayEndpointDisplay("https://relay.invalid/push".toHttpUrl()))
        assertEquals("relay.invalid/team/push/", relayEndpointDisplay("https://relay.invalid/team/push/".toHttpUrl()))
        assertEquals("relay.invalid:8443", relayEndpointDisplay("https://relay.invalid:8443/".toHttpUrl()))
        assertEquals("relay.invalid:8443/push", relayEndpointDisplay("https://relay.invalid:8443/push".toHttpUrl()))
        assertEquals("[::1]:8443/push", relayEndpointDisplay("https://[::1]:8443/push".toHttpUrl()))
    }

    @Test
    fun revokedDraftReassuranceOnlyShowsWhenBlockedWithoutComposerAndDraftExists() {
        assertFalse(hasPreservedComposerDraft("", hasAttachments = false, hasQueuedPrompts = false, hasRewriteText = false))
        assertTrue(hasPreservedComposerDraft("hello", hasAttachments = false, hasQueuedPrompts = false, hasRewriteText = false))
        assertTrue(hasPreservedComposerDraft("", hasAttachments = true, hasQueuedPrompts = false, hasRewriteText = false))
        assertTrue(hasPreservedComposerDraft("", hasAttachments = false, hasQueuedPrompts = true, hasRewriteText = false))
        assertTrue(hasPreservedComposerDraft("", hasAttachments = false, hasQueuedPrompts = false, hasRewriteText = true))

        assertTrue(
            shouldShowRevokedDraftNotice(
                allowHistory = false,
                allowDraft = false,
                hasPreservedDraft = true,
                draftPersistenceConfirmed = true,
            ),
        )
        assertFalse(
            shouldShowRevokedDraftNotice(
                allowHistory = false,
                allowDraft = false,
                hasPreservedDraft = true,
                draftPersistenceConfirmed = false,
            ),
        )
        assertFalse(
            shouldShowRevokedDraftNotice(
                allowHistory = false,
                allowDraft = false,
                hasPreservedDraft = false,
                draftPersistenceConfirmed = true,
            ),
        )
        assertFalse(
            shouldShowRevokedDraftNotice(
                allowHistory = false,
                allowDraft = true,
                hasPreservedDraft = true,
                draftPersistenceConfirmed = true,
            ),
        )
        assertFalse(
            shouldShowRevokedDraftNotice(
                allowHistory = true,
                allowDraft = false,
                hasPreservedDraft = true,
                draftPersistenceConfirmed = true,
            ),
        )

        assertEquals("草稿已保留在本机", revokedBotDraftReassurance(HermesLocale.ZH_CN))
        assertEquals("Your draft is saved on this device.", revokedBotDraftReassurance(HermesLocale.EN))
        assertEquals("تم الاحتفاظ بمسودتك على هذا الجهاز.", revokedBotDraftReassurance(HermesLocale.AR))
    }

    @Test
    fun confirmedRevokedDraftExcludesQuoteOnlyDetachedFailedAndPendingReturns() {
        val quoteOnly =
            ComposerQueue(
                draftReferences = ReferenceSelection(ReferenceTarget("rose", "proj", "s1"), listOf(SessionReference("r1", "doc"))),
                draftReply = DraftReply("rose", "s1", MessageReply("assistant", "quoted", rowId = 1L, messageId = null)),
            )
        assertFalse(
            hasPreservedComposerDraft(
                text = "",
                hasAttachments = false,
                hasQueuedPrompts = quoteOnly.entries.isNotEmpty() || quoteOnly.steering != null,
                hasRewriteText = false,
            ),
        )
        // Detached session without a bound draft store must never claim persistence.
        val detached = SessionState("detached").apply { input = "unsaved" }
        assertFalse(detached.hasConfirmedPersistedDraft)
        assertFalse(
            shouldShowRevokedDraftNotice(
                allowHistory = false,
                allowDraft = false,
                hasPreservedDraft = true,
                draftPersistenceConfirmed = detached.hasConfirmedPersistedDraft,
            ),
        )
        // Pending returned draft or active DraftStore issue must suppress the notice.
        val pendingReturn = SessionState("pending")
        pendingReturn.showReturnedDraft(NewChatDraft(ComposerQueue(), "returned", emptyList()))
        assertFalse(pendingReturn.hasConfirmedPersistedDraft)
        val failed = SessionState("failed")
        failed.feedback.report(SessionIssue.DraftStore, "save failed", "queue")
        assertFalse(failed.hasConfirmedPersistedDraft)
    }

    @Test
    fun draftPersistenceConfirmationRequiresEveryNonEmptyDraftKind() {
        assertFalse(
            isDraftPersistenceConfirmed(
                hasComposerContent = false,
                composerConfirmed = false,
                hasRewrite = false,
                rewriteConfirmed = false,
            ),
        )
        assertTrue(
            isDraftPersistenceConfirmed(
                hasComposerContent = true,
                composerConfirmed = true,
                hasRewrite = false,
                rewriteConfirmed = false,
            ),
        )
        assertTrue(
            isDraftPersistenceConfirmed(
                hasComposerContent = false,
                composerConfirmed = false,
                hasRewrite = true,
                rewriteConfirmed = true,
            ),
        )
        assertFalse(
            isDraftPersistenceConfirmed(
                hasComposerContent = true,
                composerConfirmed = false,
                hasRewrite = true,
                rewriteConfirmed = true,
            ),
        )
        assertFalse(
            isDraftPersistenceConfirmed(
                hasComposerContent = true,
                composerConfirmed = true,
                hasRewrite = true,
                rewriteConfirmed = false,
            ),
        )
        assertTrue(
            isDraftPersistenceConfirmed(
                hasComposerContent = true,
                composerConfirmed = true,
                hasRewrite = true,
                rewriteConfirmed = true,
            ),
        )
    }

    @Test
    fun legacyRecordsCopyUsesPlainLanguageWithoutHidingScopeOrCaveat() {
        assertEquals(
            "2 项 · 约 12 KB",
            formatLegacyRecordsSizeSummary(itemCount = 2, fileBytes = 12_000L, logicalBytes = 0L) { "12 KB" },
        )
        assertEquals(
            "1 条 · 数据约 42 字节",
            formatLegacyRecordsSizeSummary(itemCount = 1, fileBytes = 0L, logicalBytes = 42L) { "$it B" },
        )
        assertEquals(
            "3 项",
            formatLegacyRecordsSizeSummary(itemCount = 3, fileBytes = 0L, logicalBytes = 0L) { "$it B" },
        )

        val preview =
            formatLegacyRecordsPreviewText(
                groups =
                    listOf(
                        LegacyRecordGroup(LegacyRecordCategory.CompletedMigrationSources, itemCount = 2, fileBytes = 2048L),
                        LegacyRecordGroup(LegacyRecordCategory.OrphanedLastRunKey, itemCount = 1, logicalBytes = 36L),
                    ),
                formatFileSize = { "2 KB" },
            )
        assertTrue(preview.contains("已完成迁移的旧版原件：2 项（约 2 KB）"))
        assertTrue(preview.contains("孤立的旧运行标记：1 条（数据约 36 字节）"))
        assertTrue(preview.contains("不承诺系统等量释放可用空间"))
        assertTrue(preview.contains("不会删除正常聊天、旧版会话、草稿、待发消息"))
        assertTrue(preview.contains("也不会影响服务器记录"))
        assertFalse(preview.contains("逻辑记录大小"))
        assertFalse(preview.contains("旧单槽会话"))
        assertFalse(preview.contains("未知新格式"))
        assertFalse(preview.contains("无法识别的新版数据"))
        assertFalse(preview.contains("尚未迁移的数据"))
        assertFalse(preview.contains("文件记录约"))
    }
}
