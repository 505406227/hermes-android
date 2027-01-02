package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Batch1076ShareIntentIsolationTest {
    @Test
    fun repeatedRecreatesUnderAccountBPreserveAccountAAndNeverFabricateNewShare() {
        var seq = 0
        val nextId = { "share-${++seq}" }

        // 1. Account A receives a fresh ACTION_SEND share intent.
        val initial =
            resolveSharedIntentDelivery(
                isSendAction = true,
                launchedFromHistory = false,
                restoring = false,
                restoredId = null,
                restoredRecipient = null,
                currentRecipient = "acct-A",
                newDeliveryId = nextId,
            )
        assertEquals(SharedIntentDeliveryState("share-1", "acct-A"), initial.nextState)
        assertEquals("share-1", initial.ingestDeliveryId)

        // 2. Switch to account B and recreate Activity 3 times in a row.
        var saved = initial.nextState
        repeat(3) {
            val recreated =
                resolveSharedIntentDelivery(
                    isSendAction = true,
                    launchedFromHistory = false,
                    restoring = true,
                    restoredId = saved.deliveryId,
                    restoredRecipient = saved.recipient,
                    currentRecipient = "acct-B",
                    newDeliveryId = nextId,
                )
            assertEquals(SharedIntentDeliveryState("share-1", "acct-A"), recreated.nextState)
            assertNull(recreated.ingestDeliveryId)
            saved = recreated.nextState
        }
        assertEquals(1, seq)

        // 3. Restoring back to account A accepts the original id without minting a second one.
        val backToA =
            resolveSharedIntentDelivery(
                isSendAction = true,
                launchedFromHistory = false,
                restoring = true,
                restoredId = saved.deliveryId,
                restoredRecipient = saved.recipient,
                currentRecipient = "acct-A",
                newDeliveryId = nextId,
            )
        assertEquals("share-1", backToA.ingestDeliveryId)
        assertEquals(1, seq)
    }

    @Test
    fun restoreWithMissingIdRejectsAndFreshOnNewIntentDeliversToCurrentAccount() {
        var seq = 0
        val nextId = { "share-${++seq}" }

        val missingIdRestore =
            resolveSharedIntentDelivery(
                isSendAction = true,
                launchedFromHistory = false,
                restoring = true,
                restoredId = null,
                restoredRecipient = "acct-A",
                currentRecipient = "acct-B",
                newDeliveryId = nextId,
            )
        assertNull(missingIdRestore.ingestDeliveryId)
        assertEquals(0, seq)

        val historyLaunch =
            resolveSharedIntentDelivery(
                isSendAction = true,
                launchedFromHistory = true,
                restoring = false,
                restoredId = null,
                restoredRecipient = null,
                currentRecipient = "acct-B",
                newDeliveryId = nextId,
            )
        assertNull(historyLaunch.ingestDeliveryId)
        assertEquals(0, seq)

        val newIntent =
            resolveSharedIntentDelivery(
                isSendAction = true,
                launchedFromHistory = false,
                restoring = false,
                restoredId = null,
                restoredRecipient = null,
                currentRecipient = "acct-B",
                newDeliveryId = nextId,
            )
        assertEquals(SharedIntentDeliveryState("share-1", "acct-B"), newIntent.nextState)
        assertEquals("share-1", newIntent.ingestDeliveryId)
    }

    @Test
    fun nonSendActionClearsDeliveryState() {
        val cleared =
            resolveSharedIntentDelivery(
                isSendAction = false,
                launchedFromHistory = false,
                restoring = true,
                restoredId = "share-1",
                restoredRecipient = "acct-A",
                currentRecipient = "acct-A",
            )
        assertEquals(SharedIntentDeliveryState(null, null), cleared.nextState)
        assertNull(cleared.ingestDeliveryId)
    }

    @Test
    fun formatShareChoiceSubtitleHidesRawIdsUnlessDisambiguating() {
        val longId = "local-9bef82ee0111a476776a0a133f0076ceda7930a598862b821adab3d95de01af7"
        assertEquals(
            "default",
            formatShareChoiceSubtitle("default", longId, disambiguate = false),
        )
        assertEquals(
            "default · …e01af7",
            formatShareChoiceSubtitle("default", longId, disambiguate = true),
        )
        assertEquals(
            "default · chat-42",
            formatShareChoiceSubtitle("default", "chat-42", disambiguate = true),
        )
        assertEquals("default", formatShareChoiceSubtitle("default", "   ", disambiguate = true))
        assertEquals("default", formatShareChoiceSubtitle("default", null, disambiguate = true))
    }

    @Test
    fun settingsSearchMatchesEnglishAndChineseApprovalTerms() {
        for (query in listOf("approval", "approvals", "默认审批", "人工审批", "智能审批")) {
            val hits = filterLocalSettingsEntries(query, TestXmlResources.multiLocaleContext(HermesLocale.ZH_CN), HermesLocale.ZH_CN)
            assertEquals("query=$query should match bot page", true, hits.any { it.localPage == "bot" })
            assertEquals("query=$query should match bots page", true, hits.any { it.localPage == "bots" })
        }
    }

    @Test
    fun formatApprovalWhyReasonLocalizesUpstreamTemplatesAndPreservesRawDetails() {
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val enManual =
            "Asked because approvals are set to Manual and no saved approval for this chat or profile covers this. " +
                "A session approval covers only the chat it was given in."
        val zhManual =
            "之所以询问，是因为审批设为手动，且此聊天或配置文件没有已保存的审批涵盖此项。" +
                "会话审批只适用于给出它的那个聊天。"
        val enSmart =
            "Asked because smart review could not clear this on its own " +
                "and no saved approval for this chat or profile covers it. " +
                "A session approval covers only the chat it was given in."
        val zhSmart =
            "之所以询问，是因为智能审查无法自行放行，且此聊天或配置文件没有已保存的审批涵盖它。" +
                "会话审批只适用于给出它的那个聊天。"
        val enDenied = "Asked because smart review judged this risky, so only a one-time answer is offered."
        val zhDenied = "之所以询问，是因为智能审查判定其有风险，因此只提供一次性回答。"
        val enOneRun = "Asked because this kind of command is approved one run at a time, so saved approvals never cover it."
        val zhOneRun = "之所以询问，是因为此类命令每次运行都需单独审批，已保存的审批永远不会涵盖它。"

        val cases =
            listOf(
                enManual to "当前为人工审批，且暂无匹配授权",
                zhManual to "当前为人工审批，且暂无匹配授权",
                enSmart to "智能审批未能自动放行，且暂无匹配授权",
                zhSmart to "智能审批未能自动放行，且暂无匹配授权",
                enDenied to "智能审批判定有风险，仅支持单次确认",
                zhDenied to "智能审批判定有风险，仅支持单次确认",
                enOneRun to "此类操作每次均需单独确认",
                zhOneRun to "此类操作每次均需单独确认",
            )
        for ((raw, expectedShort) in cases) {
            val formatted = requireNotNull(formatApprovalWhyReason(raw, zhRes))
            assertEquals(expectedShort, formatted.shortSummary)
            assertEquals(raw, formatted.rawDetail)
        }

        // Combined partial (with dots in pending command) + trailing chained rule clause.
        val combinedEn =
            "$enManual A saved approval already covers read notes.md (session approval, this chat only), " +
                "but not curl https://example.com/a.json && rm -rf tmp. " +
                "This profile's saved rule `git status` cannot match it: " +
                "saved command rules never apply to commands joined with shell operators."
        val combinedEnFormatted = requireNotNull(formatApprovalWhyReason(combinedEn, zhRes))
        assertEquals(
            "当前为人工审批，且暂无匹配授权；" +
                "尚未涵盖：curl https://example.com/a.json && rm -rf tmp；" +
                "已保存规则 `git status` 不适用于串联命令",
            combinedEnFormatted.shortSummary,
        )
        assertEquals(combinedEn, combinedEnFormatted.rawDetail)

        val combinedZh =
            "$zhSmart 已保存的审批已涵盖 读取笔记 (会话审批，仅限此聊天)，但不涵盖 执行 deploy.sh。" +
                " 此配置文件已保存的规则 `git push` 与此命令不完全匹配。"
        val combinedZhFormatted = requireNotNull(formatApprovalWhyReason(combinedZh, zhRes))
        assertEquals(
            "智能审批未能自动放行，且暂无匹配授权；尚未涵盖：执行 deploy.sh；已保存规则 `git push` 未完全匹配",
            combinedZhFormatted.shortSummary,
        )
        assertEquals(combinedZh, combinedZhFormatted.rawDetail)

        // Pending clause containing ", but not " must not be truncated by greedy matching.
        val trickyPartialEn =
            "$enManual A saved approval already covers read notes.md (session approval, this chat only), " +
                "but not shell command (not safe, but not blocked)."
        val trickyFormattedEn = requireNotNull(formatApprovalWhyReason(trickyPartialEn, zhRes))
        assertEquals(
            "当前为人工审批，且暂无匹配授权；尚未涵盖：shell command (not safe, but not blocked)",
            trickyFormattedEn.shortSummary,
        )
        assertEquals(trickyPartialEn, trickyFormattedEn.rawDetail)

        // Upstream provenance.py emits ASCII parentheses in ZH too; neither covered nor pending may mis-split.
        val trickyPartialZh =
            "$zhManual 已保存的审批已涵盖 读取 (草稿，但不涵盖 发送) (会话审批，仅限此聊天)，" +
                "但不涵盖 危险命令 (未放行，但不涵盖撤销)。"
        val trickyFormattedZh = requireNotNull(formatApprovalWhyReason(trickyPartialZh, zhRes))
        assertEquals(
            "当前为人工审批，且暂无匹配授权；尚未涵盖：危险命令 (未放行，但不涵盖撤销)",
            trickyFormattedZh.shortSummary,
        )
        assertEquals(trickyPartialZh, trickyFormattedZh.rawDetail)

        // Full-width parens in ZH remain supported defensively as well.
        val trickyPartialZhFullWidth =
            "$zhManual 已保存的审批已涵盖 读取笔记（会话审批，仅限此聊天），" +
                "但不涵盖 危险命令（未放行，但不涵盖撤销）。"
        val trickyFormattedZhFw = requireNotNull(formatApprovalWhyReason(trickyPartialZhFullWidth, zhRes))
        assertEquals(
            "当前为人工审批，且暂无匹配授权；尚未涵盖：危险命令（未放行，但不涵盖撤销）",
            trickyFormattedZhFw.shortSummary,
        )
        assertEquals(trickyPartialZhFullWidth, trickyFormattedZhFw.rawDetail)

        // Unknown custom string and oversized placeholder pass through unmodified with no redundant raw toggle.
        val custom = "Custom server policy requires human review"
        assertEquals(ApprovalWhyDisplay(custom, null), formatApprovalWhyReason(custom, zhRes))
        assertEquals(
            ApprovalWhyDisplay(APPROVAL_OVERSIZED_PLACEHOLDER, null),
            formatApprovalWhyReason(APPROVAL_OVERSIZED_PLACEHOLDER, zhRes),
        )

        // Blank or zero-width strings return null.
        assertNull(formatApprovalWhyReason(null, zhRes))
        assertNull(formatApprovalWhyReason("   ", zhRes))
        assertNull(formatApprovalWhyReason("\u200B", zhRes))

        // Secrets inside why are redacted in both shortSummary and rawDetail.
        val secret = "sk-live-1234567890abcdef123456"
        val secretWhy = "$enManual API_KEY=$secret"
        val secretFormatted = requireNotNull(formatApprovalWhyReason(secretWhy, zhRes))
        assertFalse(secretFormatted.shortSummary.contains(secret))
        assertFalse(secretFormatted.rawDetail.orEmpty().contains(secret))
        assertTrue(secretFormatted.rawDetail.orEmpty().contains("[凭据已隐藏]"))

        // Floating bubble summary shows concise localized reason without repeating raw text inline.
        val bubble =
            buildBubbleDirectApproval(
                Part.Approval(
                    requestId = "bubble-why-1",
                    command = "computer_use: focus '轻聊'",
                    description = "聚焦应用",
                    choices = listOf("deny", "once"),
                    why = enManual,
                ),
                NativeChatContract.SessionAuthority,
                resources = zhRes,
            )
        assertTrue(bubble.summary.contains("触发原因：当前为人工审批，且暂无匹配授权"))
        assertFalse(bubble.summary.contains("（原文："))
    }
}
