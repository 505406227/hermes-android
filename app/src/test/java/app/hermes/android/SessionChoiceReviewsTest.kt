package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionChoiceReviewsTest {
    private val context = OfflineComposerFixture()
    private val ledger get() = SessionChoiceReviews(context, "account-a")
    private val high = DeferredChoice("one", "alpha", "high")
    private val medium = high.copy(effort = "medium")
    private val reported =
        SessionParameterState(
            visible = true,
            provider = "ONE",
            model = "alpha",
            reasoningEffort = "medium",
            canSwitchModel = true,
        )

    @Test fun restartAfterChoosingHighThenMediumOnlyComparesTheMostRecentAcceptedTarget() {
        val older = ledger.start("work", "chat", high)
        assertTrue(older.record())
        val newer = ledger.start("work", "chat", medium)
        assertTrue(newer.record())
        assertTrue(newer.finish(SessionMutationOutcome.Applied(true)))
        assertFalse(older.finish(SessionMutationOutcome.Rejected("迟到的失败")))
        val selected = requireNotNull(ledger.current("work", "chat"))
        assertEquals(ChoiceReview.Waiting, selected.review)
        assertEquals("medium", selected.effort)
        assertEquals(selected, ledger.compare("work", "chat", selected, reported, running = true))
        val stillLow =
            ledger.compare(
                "work",
                "chat",
                selected,
                reported.copy(reasoningEffort = "low"),
                running = false,
            )
        assertEquals(ChoiceReview.Different, stillLow?.review)
        assertNull(ledger.compare("work", "chat", requireNotNull(stillLow), reported, false))
        assertNull(ledger.current("work", "chat"))
    }

    @Test fun anOldReadCannotRemoveTheLatestChoiceEvenWhenItsTextIsIdentical() {
        val first = ledger.start("work", "chat", medium)
        assertTrue(first.record())
        val latest = ledger.start("work", "chat", medium)
        assertTrue(latest.record())
        assertNotEquals(first.target.selectionId, latest.target.selectionId)
        assertEquals(latest.target, ledger.compare("work", "chat", first.target, reported, false))
        assertEquals(latest.target, ledger.current("work", "chat"))
        assertFalse(first.record())
    }

    @Test fun anExplicitRefusalRestoresThePreviousWaitWhileAnUncertainReplyStaysForReview() {
        val first = ledger.start("work", "chat", high)
        assertTrue(first.record())
        assertTrue(first.finish(SessionMutationOutcome.Applied(true)))
        val before = ledger.current("work", "chat")
        val denied = ledger.start("work", "chat", medium)
        assertTrue(denied.record())
        assertTrue(denied.finish(SessionMutationOutcome.Rejected("拒绝")))
        assertEquals(before, ledger.current("work", "chat"))
        val unknown = ledger.start("work", "chat", medium)
        assertTrue(unknown.record())
        assertTrue(unknown.finish(SessionMutationOutcome.UnknownOutcome("断线")))
        assertEquals(ChoiceReview.Unverified, ledger.current("work", "chat")?.review)
        assertEquals(unknown.target, ledger.current("work", "chat"))
    }

    @Test fun confirmationDoesNotAuthorizeAChangeAndOnlyTheRightVerifiedModelClearsTheReview() {
        val model = DeferredChoice("one", "alpha")
        val request = ledger.start("work", "chat", model)
        assertTrue(request.record())
        assertTrue(
            request.finish(
                SessionMutationOutcome.ConfirmationRequired(
                    "alpha",
                    "one",
                    "确认",
                    emptyList(),
                    "local",
                ),
            ),
        )
        assertNull(ledger.current("work", "chat"))
        val confirmed = ledger.start("work", "chat", model)
        assertTrue(confirmed.record())
        assertTrue(
            confirmed.finish(
                SessionMutationOutcome.Applied(SessionModelApplied("alpha", "one", 3L)),
            ),
        )
        val unknown = reported.awaitingModelReadback()
        assertTrue(unknown.canSwitchModel)
        assertTrue(unknown.model.isBlank())
        assertNull(unknown.reasoningEffort)
        assertEquals(
            confirmed.target,
            ledger.compare("work", "chat", confirmed.target, unknown, false),
        )
        assertNull(ledger.compare("work", "chat", confirmed.target, reported, false))
    }

    @Test fun noCrossAccountOrCrossBotRecoveryAndExplicitDeletionRetiresTheOldReceipt() {
        val saved = ledger.start("work", "chat", high)
        val other = ledger.start("other", "chat", medium)
        assertTrue(saved.record())
        assertTrue(other.record())
        assertNull(SessionChoiceReviews(context, "account-b").current("work", "chat"))
        assertNull(ledger.current("work", "other"))
        assertEquals(other.target, ledger.current("other", "chat"))
        ledger.remove("work", setOf("chat"))
        assertFalse(saved.finish(SessionMutationOutcome.Applied(true)))
        assertNull(ledger.current("work", "chat"))
        assertEquals(other.target, ledger.current("other", "chat"))
    }

    @Test fun sameModelIdOnAnotherProviderStaysDifferentUntilExactProviderMatches() {
        val targetModel = DeferredChoice("b", "shared")
        val attempt = ledger.start("work", "chat", targetModel)
        assertTrue(attempt.record())
        assertTrue(attempt.finish(SessionMutationOutcome.Applied(SessionModelApplied("shared", "b", 1L))))
        val wrongProvider = reported.copy(provider = "a", model = "shared")
        val diff = ledger.compare("work", "chat", attempt.target, wrongProvider, running = false)
        assertEquals(ChoiceReview.Different, diff?.review)
        assertEquals(diff, ledger.current("work", "chat"))
        val rightProvider = reported.copy(provider = "B", model = "shared")
        assertNull(ledger.compare("work", "chat", requireNotNull(diff), rightProvider, running = false))
        assertNull(ledger.current("work", "chat"))

        val targetEffort = DeferredChoice("b", "shared", "medium")
        val effortAttempt = ledger.start("work", "chat", targetEffort)
        assertTrue(effortAttempt.record())
        assertTrue(effortAttempt.finish(SessionMutationOutcome.Applied(true)))
        val waiting = requireNotNull(ledger.current("work", "chat"))
        assertEquals(ChoiceReview.Waiting, waiting.review)
        val sameModelEffortWrongProvider =
            ledger.compare("work", "chat", waiting, wrongProvider.copy(reasoningEffort = "medium"), running = false)
        assertEquals(ChoiceReview.Different, sameModelEffortWrongProvider?.review)
        assertNull(
            ledger.compare(
                "work",
                "chat",
                requireNotNull(sameModelEffortWrongProvider),
                rightProvider.copy(reasoningEffort = "medium"),
                running = false,
            ),
        )
    }

    @Test fun modelButtonPresentationDisambiguatesSharedModelsAndCollidingProviderNames() {
        val catalog =
            ModelCatalogSnapshot(
                listOf(
                    DesensitizedModelProvider("a", "服务甲", listOf("new", "shared")),
                    DesensitizedModelProvider("b", "服务乙", listOf("shared", "unique-b")),
                ),
            )
        val sharedB =
            resolveModelButtonPresentation(
                SessionParameterState(visible = true, provider = "b", model = "shared", canSwitchModel = true),
                catalog,
            )
        assertEquals("shared", sharedB.label)
        assertEquals("服务乙", sharedB.providerHint)
        assertEquals("选择模型，当前 服务乙，shared", sharedB.description)

        val fastA =
            resolveModelButtonPresentation(
                SessionParameterState(
                    visible = true,
                    provider = "a",
                    model = "shared",
                    serviceTier = "fast",
                    canSwitchModel = true,
                ),
                catalog,
            )
        assertEquals("shared · 极速", fastA.label)
        assertEquals("服务甲", fastA.providerHint)
        assertEquals("选择模型，当前 服务甲，shared，极速", fastA.description)

        val unique =
            resolveModelButtonPresentation(
                SessionParameterState(visible = true, provider = "b", model = "unique-b", canSwitchModel = true),
                catalog,
            )
        assertNull(unique.providerHint)
        assertEquals("选择模型，当前 unique-b", unique.description)

        val sameDisplayName =
            ModelCatalogSnapshot(
                listOf(
                    DesensitizedModelProvider("a", "同名", listOf("shared")),
                    DesensitizedModelProvider("b", "同名", listOf("shared")),
                ),
            )
        val disambiguated =
            resolveModelButtonPresentation(
                SessionParameterState(visible = true, provider = "b", model = "shared", canSwitchModel = true),
                sameDisplayName,
            )
        assertEquals("同名 · b", disambiguated.providerHint)
        assertEquals("选择模型，当前 同名 · b，shared", disambiguated.description)

        val collidingSlugs =
            ModelCatalogSnapshot(
                listOf(
                    DesensitizedModelProvider("dup", "甲", listOf("shared")),
                    DesensitizedModelProvider("dup", "乙", listOf("shared")),
                ),
            )
        val unsafeCollision =
            resolveModelButtonPresentation(
                SessionParameterState(visible = true, provider = "dup", model = "shared", canSwitchModel = true),
                collidingSlugs,
            )
        assertNull(unsafeCollision.providerHint)
    }

    @Test fun effortAndModelExecutionStatusDistinguishIdleFromExecutionAndPendingStates() {
        val baseState =
            SessionParameterState(
                visible = true,
                provider = "b",
                model = "shared",
                reasoningEffort = "medium",
                supportedReasoningEfforts = listOf("low", "medium", "high"),
                canSwitchModel = true,
                canSwitchReasoning = true,
            )

        fun controls(
            state: SessionParameterState = baseState,
            busy: Boolean = false,
            compacting: Boolean = false,
            pending: DeferredChoice? = null,
        ) = SessionChoiceControls(
            state = state,
            menu = null,
            catalog = null,
            summary = null,
            busy = busy,
            compacting = compacting,
            pending = pending,
            open = {},
            dismiss = {},
            selectModel = { _, _ -> },
            selectEffort = {},
        )

        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val effortLabel: (String?) -> String = { reasoningEffortLabel(it, zhRes, HermesLocale.ZH_CN) }
        val nonNullEffortLabel: (String) -> String = { reasoningEffortLabel(it, zhRes, HermesLocale.ZH_CN) }
        assertNull(resolveEffortStatus(controls(), effortLabel))
        assertNull(resolveModelStatus(controls()))

        // Busy state stays calm without duplicating "执行中" sub-labels on both pills.
        assertNull(resolveEffortStatus(controls(busy = true), effortLabel))
        assertNull(resolveModelStatus(controls(busy = true)))

        val applyingStatus =
            requireNotNull(resolveEffortStatus(controls(state = baseState.copy(applying = true)), effortLabel))
        assertEquals("切换中", applyingStatus.label)
        assertEquals(ChoiceStatusTone.Active, applyingStatus.tone)

        val compactingStatus = requireNotNull(resolveEffortStatus(controls(compacting = true), effortLabel))
        assertEquals("整理中", compactingStatus.label)

        val waiting = DeferredChoice("b", "shared", "high", ChoiceReview.Waiting)
        val waitingStatus = requireNotNull(resolveEffortStatus(controls(busy = true, pending = waiting), effortLabel))
        assertEquals("待切 · 高", waitingStatus.label)
        assertEquals(waiting.hint(nonNullEffortLabel), waitingStatus.description)
        assertNull(resolveModelStatus(controls(busy = true, pending = waiting)))

        val unverified = waiting.copy(review = ChoiceReview.Unverified)
        val unverifiedStatus = requireNotNull(resolveEffortStatus(controls(pending = unverified), effortLabel))
        assertEquals("未确认", unverifiedStatus.label)
        assertEquals(ChoiceStatusTone.Warning, unverifiedStatus.tone)

        val different = waiting.copy(review = ChoiceReview.Different)
        val differentStatus = requireNotNull(resolveEffortStatus(controls(pending = different), effortLabel))
        assertEquals("未生效", differentStatus.label)
        assertEquals(ChoiceStatusTone.Error, differentStatus.tone)
    }
}
