package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionApprovalTest {
    private val contract = NativeChatContract.SessionAuthority

    private fun request(vararg choices: String) =
        JSONObject()
            .put("prompt_id", "request-1")
            .put("command", "computer_use: tap")
            .put("description", "Allow session")
            .put("choices", JSONArray(choices.toList()))

    @Test fun onlyExactServerChoicesCanBeSubmitted() {
        val prompt = nativeApproval(request("once", "deny", "always", "SESSION"))!!.toPart()
        assertTrue(prompt.canRespond("once", contract))
        assertTrue(prompt.canRespond("deny", contract))
        assertFalse(prompt.canRespond("session", contract))
        assertFalse(prompt.canRespond("always", contract))
        assertFalse(prompt.canRespond("SESSION", contract))
    }

    @Test fun sessionRequiresAnOpenNativeRequestAndNeverExtendsToGroupsOrDesktop() {
        val info = nativeApproval(request("once", "deny", "session", "always"))!!
        val prompt = info.toPart()
        assertTrue(prompt.canRespond("session", contract))
        assertFalse(prompt.canRespond("session", null))
        assertFalse(prompt.canRespond("session", NativeChatContract.PlainDesktop))
        assertFalse(sanitizeGroupApproval(info).part.canRespond("session", contract))
        assertFalse(info.toPart("invalid").canRespond("session", contract))
        assertFalse(info.toPart("once").canRespond("once", contract))
    }

    @Test fun editsRemainSingleUseAndMalformedEditsAllowOnlyDenial() {
        val payload = request("once", "deny", "session")
        val edit = ApprovalEditPreview("notes", emptyList(), "before", "after", false)
        val prompt = nativeApproval(payload)!!.toPart().copy(edit = edit)
        assertFalse(prompt.canRespond("session", contract))
        assertTrue(prompt.canRespond("once", contract))
        val blocked = nativeApproval(payload.put("edit", JSONObject.NULL))!!.toPart()
        assertEquals(listOf("deny"), blocked.choices)
        assertTrue(blocked.canRespond("deny", contract))
        assertFalse(blocked.canRespond("session", contract))
        assertFalse(blocked.canRespond("once", contract))
    }

    @Test fun booleanTypeConfusionAndConflictingScopeFlagsNeverExpandAuthorization() {
        val stringTrue =
            request("once", "deny", "session", "always")
                .put("allow_permanent", "true")
        val parsedStringTrue = nativeApproval(stringTrue)!!.toPart()
        assertFalse(parsedStringTrue.allowPermanent)
        assertFalse(parsedStringTrue.canRespond("always", contract))
        assertFalse(parsedStringTrue.canRespond("session", contract))
        assertTrue(parsedStringTrue.canRespond("once", contract))
        assertTrue(parsedStringTrue.canRespond("deny", contract))

        val intOne =
            request("once", "deny", "session", "always")
                .put("allow_permanent", 1)
        val parsedIntOne = nativeApproval(intOne)!!.toPart()
        assertFalse(parsedIntOne.allowPermanent)
        assertFalse(parsedIntOne.canRespond("always", contract))
        assertFalse(parsedIntOne.canRespond("session", contract))

        val badAllowSession =
            request("once", "deny", "session", "always")
                .put("allow_permanent", true)
                .put("allow_session", "true")
        val parsedBadSession = nativeApproval(badAllowSession)!!.toPart()
        assertFalse(parsedBadSession.canRespond("session", contract))
        assertFalse(parsedBadSession.canRespond("always", contract))

        val smartDenied =
            request("once", "deny", "session", "always")
                .put("allow_permanent", true)
                .put("smart_denied", true)
        val parsedSmartDenied = nativeApproval(smartDenied)!!.toPart()
        assertFalse(parsedSmartDenied.canRespond("session", contract))
        assertFalse(parsedSmartDenied.canRespond("always", contract))
        assertTrue(parsedSmartDenied.canRespond("once", contract))
        assertTrue(parsedSmartDenied.canRespond("deny", contract))

        val smartDeniedString =
            request("once", "deny", "session", "always")
                .put("allow_permanent", true)
                .put("smart_denied", "false")
        val parsedSmartDeniedStr = nativeApproval(smartDeniedString)!!.toPart()
        assertFalse(parsedSmartDeniedStr.canRespond("session", contract))
        assertFalse(parsedSmartDeniedStr.canRespond("always", contract))

        val sandboxBoolConflict =
            request("once", "deny", "session", "always")
                .put("allow_permanent", true)
                .put("sandbox", JSONObject().put("allow_permanent", false))
        val parsedBoolConflict = nativeApproval(sandboxBoolConflict)!!.toPart()
        assertFalse(parsedBoolConflict.canRespond("session", contract))
        assertFalse(parsedBoolConflict.canRespond("always", contract))

        val validPermanent =
            request("once", "deny", "session", "always")
                .put("allow_permanent", true)
        val parsedValid = nativeApproval(validPermanent)!!.toPart()
        assertTrue(parsedValid.allowPermanent)
        assertTrue(parsedValid.canRespond("always", contract))
        assertTrue(parsedValid.canRespond("always", NativeChatContract.PlainDesktop))
        assertFalse(parsedValid.canRespond("always", null))
        assertTrue(parsedValid.canRespond("session", contract))
    }

    @Test fun fieldConflictsBetweenPayloadAndSandboxClearUnverifiedTargetsAndBlockExpansion() {
        val pathConflict =
            request("once", "deny", "session", "always")
                .put("allow_permanent", true)
                .put("path", "docs/safe.txt")
                .put("sandbox", JSONObject().put("path", "docs/other.txt"))
        val parsedPath = nativeApproval(pathConflict)!!.toPart()
        assertNull(parsedPath.path)
        assertFalse(parsedPath.canRespond("session", contract))
        assertFalse(parsedPath.canRespond("always", contract))
        assertTrue(parsedPath.canRespond("deny", contract))

        val toolConflict =
            request("once", "deny", "session", "always")
                .put("allow_permanent", true)
                .put("tool_name", "terminal")
                .put("args", JSONObject().put("device", "user"))
                .put("sandbox", JSONObject().put("tool_name", "read_file"))
        val parsedTool = nativeApproval(toolConflict)!!.toPart()
        assertNull(parsedTool.toolName)
        assertNull(parsedTool.device)
        assertFalse(parsedTool.canRespond("session", contract))
        assertFalse(parsedTool.canRespond("always", contract))

        val deviceArgConflict =
            request("once", "deny", "session", "always")
                .put("allow_permanent", true)
                .put("tool_name", "terminal")
                .put("args", JSONObject().put("device", "user"))
                .put("arguments", JSONObject().put("device", "server"))
        val parsedDeviceConflict = nativeApproval(deviceArgConflict)!!.toPart()
        assertNull(parsedDeviceConflict.device)
        assertFalse(parsedDeviceConflict.canRespond("session", contract))
        assertFalse(parsedDeviceConflict.canRespond("always", contract))

        val kindConflict =
            request("once", "deny", "session", "always")
                .put("allow_permanent", true)
                .put("kind", "access")
                .put("path", "docs/a.md")
                .put("sandbox", JSONObject().put("kind", "network").put("host", "api.example.com"))
        val parsedKind = nativeApproval(kindConflict)!!.toPart()
        assertNull(parsedKind.kind)
        assertFalse(parsedKind.canRespond("session", contract))
        assertFalse(parsedKind.canRespond("always", contract))

        val idConflict = request("once", "deny").put("request_id", "other-request")
        assertNull(nativeApproval(idConflict))
    }

    @Test fun envelopeApprovalKindDoesNotConflictWithSandboxAccessOrLeakRawBadge() {
        val authorityAccess =
            JSONObject()
                .put("prompt_id", "req-access")
                .put("kind", "approval")
                .put("command", "")
                .put("description", "读取项目文档")
                .put("choices", JSONArray(listOf("once", "session", "deny")))
                .put("sandbox", JSONObject().put("kind", "access").put("path", "docs/plan.md").put("access", "read"))
        val parsed = nativeApproval(authorityAccess)!!.toPart()
        assertEquals("access", parsed.kind)
        assertEquals("docs/plan.md", parsed.path)
        assertEquals("read", parsed.access)
        assertTrue(parsed.canRespond("session", contract))

        val plainEnvelope =
            request("once", "deny", "session").put("kind", "approval")
        val plainPart = nativeApproval(plainEnvelope)!!.toPart()
        assertNull(plainPart.kind)
        assertTrue(formatApprovalSandboxBadges(plainPart).none { it.first == "approval" })
        assertTrue(formatApprovalSandboxBadges(plainPart.copy(kind = "approval")).none { it.first == "approval" })
    }

    @Test fun missingOrBlankActionNeverExpandsAuthorization() {
        val blankPayload =
            JSONObject()
                .put("prompt_id", "blank-1")
                .put("command", "   \n\t  ")
                .put("description", "待确认")
                .put("allow_permanent", true)
                .put("choices", JSONArray(listOf("once", "session", "always", "deny")))
        val parsed = nativeApproval(blankPayload)!!.toPart()
        assertFalse(parsed.canRespond("session", contract))
        assertFalse(parsed.canRespond("always", contract))
        assertTrue(parsed.canRespond("deny", contract))
        assertTrue(parsed.canRespond("once", contract))

        val directBlank = Part.Approval("direct", "  ", "", listOf("once", "session", "always", "deny"), allowPermanent = true)
        assertFalse(directBlank.canRespond("session", contract))
        assertFalse(directBlank.canRespond("always", contract))

        val accessWithoutPath =
            Part.Approval("acc", "访问文件", "", listOf("once", "session", "always", "deny"), allowPermanent = true, kind = "access")
        assertFalse(accessWithoutPath.canRespond("session", contract))
        assertFalse(accessWithoutPath.canRespond("always", contract))
        assertTrue(accessWithoutPath.canRespond("deny", NativeChatContract.PlainDesktop))
    }

    @Test fun desktopApprovalDefaultsSafeChoicesAndRejectsMalformedChoicesOrIdConflict() {
        val omittedChoices =
            JSONObject()
                .put("request_id", "desk-1")
                .put("command", "git status")
                .put("allow_permanent", true)
        val defaulted = desktopApproval(omittedChoices)!!
        assertEquals(listOf("once", "deny"), defaulted.choices)
        assertFalse(defaulted.toPart().canRespond("always", NativeChatContract.PlainDesktop))

        val malformedChoices =
            JSONObject()
                .put("request_id", "desk-2")
                .put("command", "git status")
                .put("choices", "always")
        assertNull(desktopApproval(malformedChoices))

        val desktopSessionStripped =
            JSONObject()
                .put("request_id", "desk-3")
                .put("command", "git status")
                .put("allow_permanent", true)
                .put("choices", JSONArray(listOf("once", "session", "always", "deny")))
        val parsed = desktopApproval(desktopSessionStripped)!!
        assertEquals(listOf("once", "always", "deny"), parsed.choices)
        assertTrue(parsed.toPart().canRespond("always", NativeChatContract.PlainDesktop))
        assertFalse(parsed.toPart().canRespond("session", NativeChatContract.PlainDesktop))

        val stringAllowPermanent =
            JSONObject()
                .put("request_id", "desk-4")
                .put("command", "git status")
                .put("allow_permanent", "true")
                .put("choices", JSONArray(listOf("once", "always", "deny")))
        val blocked = desktopApproval(stringAllowPermanent)!!
        assertEquals(listOf("once", "deny"), blocked.choices)
        assertFalse(blocked.allowPermanent)

        val idConflict =
            JSONObject()
                .put("request_id", "desk-5")
                .put("prompt_id", "other-5")
                .put("command", "git status")
        assertNull(desktopApproval(idConflict))
    }

    @Test fun credentialsAreRedactedWhilePreservingSafeParametersLongCommandTailAndVerifiedTargets() {
        val prefix =
            "curl -sS -X POST https://alice:hunter2@api.example.com/v1/deploy?token=tok_secret_99&mode=fast " +
                "-H 'Authorization: Bearer secret_bearer_token_12345' --max-tokens 4096 --env=prod " +
                "API_KEY=sk-live-1234567890abcdef123456 PASS=\$SAFE_ENV_VAR "
        val tailA = "--target-cluster=staging-dry-run-01"
        val tailB = "--target-cluster=prod-delete-all-99"

        val payloadA =
            JSONObject()
                .put("prompt_id", "cred-a")
                .put("command", prefix + tailA)
                .put("description", "部署脚本检查")
                .put("choices", JSONArray(listOf("once", "deny")))
                .put("host", "alice:hunter2@api.example.com")
        val partA = nativeApproval(payloadA)!!.toPart()
        val partB = nativeApproval(JSONObject(payloadA.toString()).put("prompt_id", "cred-b").put("command", prefix + tailB))!!.toPart()

        for (secret in listOf("alice", "hunter2", "tok_secret_99", "secret_bearer_token_12345", "sk-live-1234567890abcdef123456")) {
            assertFalse("Leaked secret $secret in ${partA.command}", secret in partA.command)
        }
        assertFalse("Leaked host secret in ${partA.host}", "hunter2" in partA.host.orEmpty())
        assertFalse("Leaked host username", "alice" in partA.host.orEmpty())
        assertFalse("Leaked credential URL path", "/v1/deploy" in partA.command)
        assertTrue("Safe query param lost", "mode=fast" in partA.command)
        assertTrue("Safe CLI flag lost", "--max-tokens 4096" in partA.command)
        assertTrue("Safe env flag lost", "--env=prod" in partA.command)
        assertTrue("Shell variable ref lost", "\$SAFE_ENV_VAR" in partA.command)
        assertTrue("Tail A lost", partA.command.endsWith(tailA))
        assertTrue("Tail B lost", partB.command.endsWith(tailB))
        assertNotEquals(partA.command, partB.command)

        val modelA =
            buildApprovalReviewModel(
                partA.copy(host = null),
                resolvedDevice = null,
                context = ApprovalReviewContext(botName = null, botProfile = null, sessionLabel = null, sessionId = null),
            )
        val modelB = buildApprovalReviewModel(partB.copy(host = null), resolvedDevice = null)
        assertNotEquals(modelA.commandText, modelB.commandText)
        assertTrue(modelA.commandText.endsWith(tailA))
        assertTrue(modelB.commandText.endsWith(tailB))
        assertTrue(modelA.contextFacts.all { it.value == APPROVAL_UNSPECIFIED })
        assertTrue(modelA.scopeFacts.none { it.label == "目标" && it.value == APPROVAL_UNSPECIFIED })
        assertNull(partA.device)
    }

    @Test fun approvalExpansionVisibilityCoversStandardProgressiveAndFailClosedStates() {
        val bools = listOf(false, true)
        for (enabled in bools) {
            for (hasSession in bools) {
                for (hasAlways in bools) {
                    for (progressive in bools) {
                        for (expanded in bools) {
                            val result =
                                resolveApprovalExpansionVisibility(
                                    enabled = enabled,
                                    hasSession = hasSession,
                                    hasAlways = hasAlways,
                                    progressive = progressive,
                                    expanded = expanded,
                                )
                            val label =
                                "enabled=$enabled hasSession=$hasSession hasAlways=$hasAlways " +
                                    "progressive=$progressive expanded=$expanded"
                            val expected =
                                when {
                                    !enabled || (!hasSession && !hasAlways) ->
                                        ApprovalExpansionVisibility(
                                            showMoreToggle = false,
                                            showSession = false,
                                            showAlways = false,
                                        )
                                    progressive && !expanded ->
                                        ApprovalExpansionVisibility(
                                            showMoreToggle = true,
                                            showSession = false,
                                            showAlways = false,
                                        )
                                    else ->
                                        ApprovalExpansionVisibility(
                                            showMoreToggle = false,
                                            showSession = hasSession,
                                            showAlways = hasAlways,
                                        )
                                }
                            assertEquals(label, expected, result)
                        }
                    }
                }
            }
        }
    }

    @Test fun progressiveDisclosureHandlesAlwaysOnlyAndOnceDenyRequestsWithoutFabricatingOptions() {
        assertEquals(
            ApprovalExpansionVisibility(showMoreToggle = true, showSession = false, showAlways = false),
            resolveApprovalExpansionVisibility(
                enabled = true,
                hasSession = false,
                hasAlways = true,
                progressive = true,
                expanded = false,
            ),
        )
        assertEquals(
            ApprovalExpansionVisibility(showMoreToggle = false, showSession = false, showAlways = true),
            resolveApprovalExpansionVisibility(
                enabled = true,
                hasSession = false,
                hasAlways = true,
                progressive = true,
                expanded = true,
            ),
        )
        assertEquals(
            ApprovalExpansionVisibility(showMoreToggle = false, showSession = false, showAlways = false),
            resolveApprovalExpansionVisibility(
                enabled = true,
                hasSession = false,
                hasAlways = false,
                progressive = true,
                expanded = false,
            ),
        )
        assertEquals(
            ApprovalExpansionVisibility(showMoreToggle = false, showSession = false, showAlways = false),
            resolveApprovalExpansionVisibility(
                enabled = false,
                hasSession = true,
                hasAlways = true,
                progressive = true,
                expanded = true,
            ),
        )
    }
}
