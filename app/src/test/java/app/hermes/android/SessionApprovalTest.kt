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
    private val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
    private val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
    private val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)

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
                resources = zhRes,
            )
        val modelB = buildApprovalReviewModel(partB.copy(host = null), resolvedDevice = null, resources = zhRes)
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

    @Test fun formatApprovalDescriptionLocalizesUpstreamTemplatesAndPreservesUnknownsAndRedaction() {
        val allActionsZh =
            mapOf(
                "click" to "允许点击屏幕目标吗？",
                "double_click" to "允许双击屏幕目标吗？",
                "right_click" to "允许右键点击屏幕目标吗？",
                "middle_click" to "允许中键点击屏幕目标吗？",
                "move" to "允许移动指针位置吗？",
                "drag" to "允许在屏幕上拖拽吗？",
                "scroll" to "允许滚动当前页面吗？",
                "type" to "允许在当前焦点输入文字吗？",
                "key" to "允许按下系统或键盘按键吗？",
                "set_value" to "允许修改界面控件的值吗？",
                "focus_app" to "允许选定要操作的窗口吗？",
                "bring_to_front" to "允许把应用切到前台吗？",
                "run_steps" to "允许按步骤连续操作屏幕吗？",
                "program" to "允许执行界面操作脚本吗？",
                "host_call" to "允许执行宿主操作吗？",
                "capture" to "允许截取当前画面吗？",
                "wait" to "允许暂停等待片刻吗？",
                "list_apps" to "允许查看已安装应用列表吗？",
                "list_windows" to "允许查看当前窗口列表吗？",
            )
        allActionsZh.forEach { (action, question) ->
            val raw = "Allow computer_use to perform `$action`?"
            assertEquals(
                ApprovalDescriptionDisplay(summary = question, rawDetail = raw),
                formatApprovalDescription(raw, zhRes),
            )
            assertFalse(question.contains(action))
        }
        val allActionsEn =
            mapOf(
                "click" to "Allow clicking on screen?",
                "double_click" to "Allow double-clicking on screen?",
                "right_click" to "Allow right-clicking on screen?",
                "middle_click" to "Allow middle-clicking on screen?",
                "move" to "Allow moving the pointer?",
                "drag" to "Allow dragging on screen?",
                "scroll" to "Allow scrolling this page?",
                "type" to "Allow typing into the focused field?",
                "key" to "Allow pressing a key?",
                "set_value" to "Allow changing a control value?",
                "focus_app" to "Allow selecting the target window?",
                "bring_to_front" to "Allow bringing the app to the front?",
                "run_steps" to "Allow running a sequence of screen actions?",
                "program" to "Allow running a UI action script?",
                "host_call" to "Allow running a host action?",
                "capture" to "Allow capturing the current screen?",
                "wait" to "Allow pausing briefly?",
                "list_apps" to "Allow viewing the installed apps list?",
                "list_windows" to "Allow viewing the open windows list?",
            )
        allActionsEn.forEach { (action, question) ->
            val raw = "Allow computer_use to perform `$action`?"
            assertEquals(
                ApprovalDescriptionDisplay(summary = question, rawDetail = raw),
                formatApprovalDescription(raw, enRes),
            )
        }
        assertEquals(
            ApprovalDescriptionDisplay(
                summary = "允许屏幕操控执行 `custom_op_2` 吗？",
                rawDetail = "Allow computer_use to perform `custom_op_2`?",
            ),
            formatApprovalDescription("Allow computer_use to perform `custom_op_2`?", zhRes),
        )
        assertEquals(
            ApprovalDescriptionDisplay(
                summary = "Allow screen control to perform `custom_op_2`?",
                rawDetail = "Allow computer_use to perform `custom_op_2`?",
            ),
            formatApprovalDescription("Allow computer_use to perform `custom_op_2`?", enRes),
        )
        // AR resolves directly from Arabic XML strings and keeps rawDetail for inspection.
        assertEquals(
            ApprovalDescriptionDisplay(
                summary = "هل تريد السماح بتحديد النافذة المستهدفة؟",
                rawDetail = "Allow computer_use to perform `focus_app`?",
            ),
            formatApprovalDescription("Allow computer_use to perform `focus_app`?", arRes),
        )

        val untrustedOnceRaw =
            "Server 'alpha' is configured 'trust: untrusted'. Approve to run 'write_note' once, or deny to block it."
        assertEquals(
            ApprovalDescriptionDisplay(
                summary = "未信任 MCP 服务「alpha」。允许它运行「write_note」一次吗？",
                rawDetail = untrustedOnceRaw,
            ),
            formatApprovalDescription(untrustedOnceRaw, zhRes),
        )
        assertEquals(
            ApprovalDescriptionDisplay(
                summary = "Untrusted MCP server 'alpha'. Allow it to run 'write_note' once?",
                rawDetail = untrustedOnceRaw,
            ),
            formatApprovalDescription(untrustedOnceRaw, enRes),
        )
        assertFalse(formatApprovalDescription(untrustedOnceRaw, zhRes).summary.contains("拒绝拦截"))

        val untrustedAllRaw =
            "Server 'alice's' is configured 'trust: untrusted'. " +
                "Approve to run 'sync_items' once, for this session, or always, or deny to block it."
        assertEquals(
            ApprovalDescriptionDisplay(
                summary = "未信任 MCP 服务「alice's」。允许它运行「sync_items」吗？（可选一次、本会话或始终允许）",
                rawDetail = untrustedAllRaw,
            ),
            formatApprovalDescription(untrustedAllRaw, zhRes),
        )
        assertEquals(
            ApprovalDescriptionDisplay(
                summary = "Untrusted MCP server 'alice's'. Allow it to run 'sync_items'? (Once, this session, or always)",
                rawDetail = untrustedAllRaw,
            ),
            formatApprovalDescription(untrustedAllRaw, enRes),
        )

        val spendRaw =
            "Server 'billing' declares a spend limit per chat. " +
                "Approve to run 'query_api' once (every further paid call in this chat asks again), or deny to block it."
        assertEquals(
            ApprovalDescriptionDisplay(
                summary = "MCP 服务「billing」设有会话消费上限。允许本次运行「query_api」吗？后续付费调用仍需确认。",
                rawDetail = spendRaw,
            ),
            formatApprovalDescription(spendRaw, zhRes),
        )
        assertEquals(
            ApprovalDescriptionDisplay(
                summary =
                    "MCP server 'billing' sets a per-chat spend limit. " +
                        "Allow running 'query_api' this time? Later paid calls still ask.",
                rawDetail = spendRaw,
            ),
            formatApprovalDescription(spendRaw, enRes),
        )

        // Newlines/tabs inside template match cleanly; empty/null/invalid/non-matching/oversized pass through safely.
        assertEquals(
            "允许点击屏幕目标吗？",
            formatApprovalDescription("Allow computer_use\tto\nperform `click`?", zhRes).summary,
        )
        assertEquals(ApprovalDescriptionDisplay("", null), formatApprovalDescription(null, zhRes))
        assertEquals(ApprovalDescriptionDisplay("", null), formatApprovalDescription("   ", zhRes))
        assertEquals(
            ApprovalDescriptionDisplay("Custom upstream prompt unchanged.", null),
            formatApprovalDescription("Custom upstream prompt unchanged.", zhRes),
        )
        assertEquals(
            ApprovalDescriptionDisplay("Prefix Allow computer_use to perform `click`?", null),
            formatApprovalDescription("Prefix Allow computer_use to perform `click`?", zhRes),
        )
        assertEquals(
            ApprovalDescriptionDisplay("Allow computer_use to perform `CLICK`?", null),
            formatApprovalDescription("Allow computer_use to perform `CLICK`?", zhRes),
        )
        assertEquals(
            ApprovalDescriptionDisplay("Allow computer_use to perform ``?", null),
            formatApprovalDescription("Allow computer_use to perform ``?", zhRes),
        )
        assertEquals(
            ApprovalDescriptionDisplay("Allow computer_use to perform `click\n`?", null),
            formatApprovalDescription("Allow computer_use to perform `click\n`?", zhRes),
        )
        assertEquals(
            ApprovalDescriptionDisplay(APPROVAL_OVERSIZED_PLACEHOLDER, null),
            formatApprovalDescription(APPROVAL_OVERSIZED_PLACEHOLDER, zhRes),
        )

        // Host path redaction outside MCP templates and inside blank-slot fallthrough.
        assertEquals(
            ApprovalDescriptionDisplay("[路径已隐藏]", null),
            formatApprovalDescription("/Users/alice/secret.sh", zhRes),
        )
        val blankSlotWithPath =
            "Server '   ' is configured 'trust: untrusted'. Approve to run '/Users/alice/tool' once, or deny to block it."
        val blankSlotResult = formatApprovalDescription(blankSlotWithPath, zhRes)
        assertNull(blankSlotResult.rawDetail)
        assertFalse(blankSlotResult.summary.contains("/Users/alice/"))
        assertTrue(blankSlotResult.summary.contains("[路径已隐藏]"))

        // Same-template, cross-template delimiter spoofing, and blank/invisible-char slots fail closed.
        val spoofedSame =
            "Server 'trusted' is configured 'trust: untrusted'. Approve to run 'read' " +
                "is configured 'trust: untrusted'. Approve to run 'exec_shell' once, or deny to block it."
        assertEquals(ApprovalDescriptionDisplay(spoofedSame, null), formatApprovalDescription(spoofedSame, zhRes))
        val spoofedAll =
            "Server 'trusted' is configured 'trust: untrusted'. Approve to run 'read' " +
                "is configured 'trust: untrusted'. Approve to run 'exec_shell' " +
                "once, for this session, or always, or deny to block it."
        assertEquals(ApprovalDescriptionDisplay(spoofedAll, null), formatApprovalDescription(spoofedAll, zhRes))
        val spoofedSpend =
            "Server 'trusted' declares a spend limit per chat. Approve to run 'read' " +
                "declares a spend limit per chat. Approve to run 'exec_shell' " +
                "once (every further paid call in this chat asks again), or deny to block it."
        assertEquals(ApprovalDescriptionDisplay(spoofedSpend, null), formatApprovalDescription(spoofedSpend, zhRes))
        val crossSpoof =
            "Server 'trusted' declares a spend limit per chat. Approve to run 'read' " +
                "is configured 'trust: untrusted'. Approve to run 'exec' once, or deny to block it."
        assertEquals(ApprovalDescriptionDisplay(crossSpoof, null), formatApprovalDescription(crossSpoof, zhRes))
        val blankTool =
            "Server 'alpha' is configured 'trust: untrusted'. Approve to run '\t\n' once, or deny to block it."
        assertEquals(ApprovalDescriptionDisplay(blankTool, null), formatApprovalDescription(blankTool, zhRes))
        val invisibleSlots =
            "Server '\u200B' is configured 'trust: untrusted'. Approve to run '\u00A0' once, or deny to block it."
        assertEquals(
            ApprovalDescriptionDisplay(
                "Server '' is configured 'trust: untrusted'. Approve to run '\u00A0' once, or deny to block it.",
                null,
            ),
            formatApprovalDescription(invisibleSlots, zhRes),
        )

        // Exact redaction checks outside and inside matched MCP template slots.
        assertEquals(
            ApprovalDescriptionDisplay("[凭据已隐藏]", null),
            formatApprovalDescription("API_KEY=sk-secret-value-1234567890", zhRes),
        )
        val redactedMcp =
            formatApprovalDescription(
                "Server 'API_KEY=sk-mcp-secret-999' is configured 'trust: untrusted'. " +
                    "Approve to run '/Users/alice/run_tool' once, or deny to block it.",
                zhRes,
            )
        assertEquals("未信任 MCP 服务「[凭据已隐藏]」。允许它运行「[路径已隐藏]」一次吗？", redactedMcp.summary)
        assertEquals(
            "Server '[凭据已隐藏]' is configured 'trust: untrusted'. Approve to run '[路径已隐藏]' once, or deny to block it.",
            redactedMcp.rawDetail,
        )

        // Card vs Bubble parity for untrusted-once, untrusted-all, spend-limit (with ':' in server and '@' in tool).
        val colonAtUntrusted =
            Part.Approval(
                requestId = "mcp-colon-at-1",
                command = "mcp: org:docs/send@v2",
                description =
                    "Server 'org:docs' is configured 'trust: untrusted'. " +
                        "Approve to run 'send@v2' once, or deny to block it.",
                choices = listOf("deny", "once"),
                toolName = "send@v2",
            )
        val expectedColonAt = "未信任 MCP 服务「org:docs」。允许它运行「send@v2」一次吗？"
        val colonAtCard = buildApprovalReviewModel(colonAtUntrusted, resolvedDevice = null, resources = zhRes)
        val colonAtBubble = buildBubbleDirectApproval(colonAtUntrusted, contract, resources = zhRes)
        assertEquals(expectedColonAt, colonAtCard.summaryText)
        assertEquals(colonAtUntrusted.description, colonAtCard.summaryRawDetail)
        assertTrue(colonAtBubble.summary.contains("说明：$expectedColonAt"))
        assertFalse(colonAtBubble.summary.contains("[REDACTED]"))

        val colonAtAll =
            colonAtUntrusted.copy(
                requestId = "mcp-colon-at-all",
                description =
                    "Server 'org:docs' is configured 'trust: untrusted'. " +
                        "Approve to run 'send@v2' once, for this session, or always, or deny to block it.",
                choices = listOf("deny", "once", "session", "always"),
                allowPermanent = true,
            )
        val expectedAll = "未信任 MCP 服务「org:docs」。允许它运行「send@v2」吗？（可选一次、本会话或始终允许）"
        assertEquals(expectedAll, buildApprovalReviewModel(colonAtAll, resolvedDevice = null, resources = zhRes).summaryText)
        assertTrue(buildBubbleDirectApproval(colonAtAll, contract, resources = zhRes).summary.contains("说明：$expectedAll"))

        val spendLimitPart =
            Part.Approval(
                requestId = "mcp-spend-1",
                command = "mcp: org:billing/charge@v1",
                description =
                    "Server 'org:billing' declares a spend limit per chat. " +
                        "Approve to run 'charge@v1' once (every further paid call in this chat asks again), or deny to block it.",
                choices = listOf("deny", "once"),
                toolName = "charge@v1",
            )
        val expectedSpend = "MCP 服务「org:billing」设有会话消费上限。允许本次运行「charge@v1」吗？后续付费调用仍需确认。"
        val spendCard = buildApprovalReviewModel(spendLimitPart, resolvedDevice = null, resources = zhRes)
        val spendBubble = buildBubbleDirectApproval(spendLimitPart, contract, resources = zhRes)
        assertEquals(expectedSpend, spendCard.summaryText)
        assertEquals(spendLimitPart.description, spendCard.summaryRawDetail)
        assertTrue(spendBubble.summary.contains("说明：$expectedSpend"))
        assertFalse(spendBubble.summary.contains("[REDACTED]"))

        val cuaPart =
            Part.Approval(
                requestId = "cua-1",
                command = "computer_use: focus '轻聊'",
                description = "Allow computer_use to perform `focus_app`?",
                choices = listOf("deny", "once", "session"),
                toolName = "computer_use",
            )
        val model = buildApprovalReviewModel(cuaPart, resolvedDevice = null, resources = zhRes)
        assertEquals("允许选定要操作的窗口吗？", model.summaryText)
        assertEquals("Allow computer_use to perform `focus_app`?", model.summaryRawDetail)
        val bubble = buildBubbleDirectApproval(cuaPart, contract, resources = zhRes)
        assertTrue(bubble.summary.contains("说明：允许选定要操作的窗口吗？"))
        assertFalse(bubble.summary.contains("Allow computer_use to perform"))

        // Duplicate command and description stays deduplicated (and omits summaryRawDetail).
        val literalDup =
            Part.Approval(
                requestId = "dup-2",
                command = "run exact",
                description = "run exact",
                choices = listOf("deny", "once"),
            )
        assertFalse(buildBubbleDirectApproval(literalDup, contract, resources = zhRes).summary.contains("说明："))
        val dupModel = buildApprovalReviewModel(literalDup, resolvedDevice = null, resources = zhRes)
        assertEquals("", dupModel.summaryText)
        assertNull(dupModel.summaryRawDetail)
    }

    @Test fun sanitizeFreeTextHostPathsRedactsUrlCredentialsLinearlyWithoutRegexBacktracking() {
        assertEquals("[凭据已隐藏]", sanitizeFreeTextHostPaths("https://user:pass@example.com/path"))
        assertEquals("1[凭据已隐藏]", sanitizeFreeTextHostPaths("1https://u:p@h"))
        assertEquals("[凭据已隐藏]", sanitizeFreeTextHostPaths("https://u:p:2@h"))
        assertEquals("[凭据已隐藏]", sanitizeFreeTextHostPaths("https://u:p@a@h"))
        assertEquals("https://u:p@", sanitizeFreeTextHostPaths("https://u:p@"))
        assertEquals("ab://[凭据已隐藏]", sanitizeFreeTextHostPaths("ab://cd://u:p@h"))
        // Single-letter leftover `a://...` is additionally masked by windowsHostPathPattern after credential redaction.
        assertEquals("[路径已隐藏]", sanitizeFreeTextHostPaths("a://b://u:p@h"))
        assertEquals("http://example.com/path", sanitizeFreeTextHostPaths("http://example.com/path"))
        // Regex parity for punctuation allowed in user/pass and Unicode whitespace not matched by ASCII \s.
        assertEquals("[凭据已隐藏]", sanitizeFreeTextHostPaths("https://user'1:pass@example.com"))
        assertEquals("[凭据已隐藏]", sanitizeFreeTextHostPaths("https://user:pa\"ss@example.com"))
        assertEquals("[凭据已隐藏]", sanitizeFreeTextHostPaths("https://u`1:p@example.com"))
        assertEquals("[凭据已隐藏]", sanitizeFreeTextHostPaths("https://u<1:p>2@h"))
        assertEquals("[凭据已隐藏]", sanitizeFreeTextHostPaths("https://u\u3000x:p@h"))
        // Quoted key-value redaction preserves outer single quotes around unquoted value.
        assertEquals(
            "Server '[凭据已隐藏]' ok",
            sanitizeApprovalFreeText("Server 'API_KEY=sk-mcp-secret-999' ok"),
        )
        // [REDACTED] token boundary prevents leaking adjacent suffix or stray brackets.
        assertEquals("[凭据已隐藏]", sanitizeFreeTextHostPaths("token=[REDACTED]"))
        assertEquals("[凭据已隐藏]", sanitizeFreeTextHostPaths("token=[REDACTED]leakedTail"))
        assertEquals("[[凭据已隐藏]]", sanitizeFreeTextHostPaths("[token=[REDACTED]]"))
        assertEquals("[凭据已隐藏]&mode=fast", sanitizeFreeTextHostPaths("token=[REDACTED]&mode=fast"))

        val plain = "a".repeat(20_000)
        val repeatedScheme = "ab://".repeat(10_000)
        val longPass = "ab://u:" + "p".repeat(10_000)
        val repeatedUnclosed = "ab://u:p@ ".repeat(2_000).trim()
        val startNs = System.nanoTime()
        assertEquals(plain, sanitizeFreeTextHostPaths(plain))
        assertEquals(repeatedScheme, sanitizeFreeTextHostPaths(repeatedScheme))
        assertEquals(longPass, sanitizeFreeTextHostPaths(longPass))
        assertEquals(repeatedUnclosed, sanitizeFreeTextHostPaths(repeatedUnclosed))
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("Expected linear scan under 500ms, took ${elapsedMs}ms", elapsedMs < 500L)
    }

    @Test fun approvalCopyAndFormattersUnifyLanguageAcrossZhAndEnWithoutMixedStrings() {
        val contract = NativeChatContract.SessionAuthority
        val part =
            Part.Approval(
                requestId = "loc-1",
                command = "computer_use: focus '轻聊'",
                description = "Allow computer_use to perform `focus_app`?",
                why =
                    "Asked because approvals are set to Manual and no saved approval for this chat or profile covers this. " +
                        "A session approval covers only the chat it was given in.",
                runsOn = "device",
                access = "read_write",
                risk = "high",
                choices = listOf("deny", "once", "session", "always"),
                allowPermanent = true,
                toolName = "computer_use",
                device = ToolDevice.Phone,
            )

        // ZH_CN keeps exact Chinese chrome & summary.
        val zhModel = buildApprovalReviewModel(part, resolvedDevice = ToolDevice.Phone, resources = zhRes)
        assertEquals("操作审批", zhModel.title)
        assertEquals("允许选定要操作的窗口吗？", zhModel.summaryText)
        assertTrue(zhModel.scopeFacts.any { it.label == "运行位置" && it.value == "你的设备" })
        assertTrue(zhModel.scopeFacts.any { it.label == "触发原因" && it.value == "当前为人工审批，且暂无匹配授权" })
        assertEquals("已允许一次", formatResolvedApprovalDividerText("once", HermesLocale.ZH_CN))
        assertEquals("读写", formatApprovalSandboxBadges(part, HermesLocale.ZH_CN)[0].first)
        assertEquals("高风险", formatApprovalSandboxBadges(part, HermesLocale.ZH_CN)[1].first)
        assertTrue(buildBubbleDirectApproval(part, contract, resources = zhRes, locale = HermesLocale.ZH_CN).summary.contains("触发原因："))
        assertEquals("此应用最多可发送 500 字。请缩短原因。", "a".repeat(501).denialReasonIssue(HermesLocale.ZH_CN))

        // EN renders pure English approval chrome and AR renders Arabic XML strings with zero CJK characters.
        for (locale in listOf(HermesLocale.EN, HermesLocale.AR)) {
            val res = if (locale == HermesLocale.AR) arRes else enRes
            val model = buildApprovalReviewModel(part, resolvedDevice = ToolDevice.Phone, resources = res)
            val editIncomplete = buildEditApprovalSafeSummary(null, editUnavailable = true, resources = res)
            val editSingle =
                buildEditApprovalSafeSummary(
                    ApprovalEditPreview(
                        path = "docs/note.md",
                        paths = listOf("docs/note.md"),
                        oldText = "a",
                        newText = "b",
                        isPatch = false,
                    ),
                    editUnavailable = false,
                    resources = res,
                )
            val editMulti =
                buildEditApprovalSafeSummary(
                    ApprovalEditPreview(
                        path = "a.kt,b.kt,c.kt",
                        paths = listOf("a.kt", "b.kt", "c.kt"),
                        oldText = "a",
                        newText = "b",
                        isPatch = false,
                    ),
                    editUnavailable = false,
                    resources = res,
                )
            if (locale == HermesLocale.EN) {
                assertEquals("Action approval", model.title)
                assertEquals("Allow selecting the target window?", model.summaryText)
                assertTrue(model.scopeFacts.any { it.label == "Runs on" && it.value == "Your device" })
                assertTrue(
                    model.scopeFacts.any {
                        it.label == "Why asked" && it.value == "Manual approval is active, and no saved approval covers this"
                    },
                )
                assertEquals("Edit preview incomplete (deny only)", editIncomplete)
                assertEquals("Edit docs/note.md", editSingle)
                assertEquals("Edit 3 files: a.kt, b.kt and more", editMulti)
            } else {
                assertEquals("موافقة إجراء", model.title)
                assertEquals("هل تريد السماح بتحديد النافذة المستهدفة؟", model.summaryText)
                assertTrue(model.scopeFacts.any { it.label == "يعمل على" && it.value == "جهازك" })
                assertTrue(
                    model.scopeFacts.any {
                        it.label == "سبب الطلب" &&
                            it.value == "الموافقة اليدوية مفعّلة ولا توجد قاعدة محفوظة تغطي هذا الإجراء"
                    },
                )
                assertEquals("معاينة التعديل غير مكتملة (الرفض فقط)", editIncomplete)
                assertEquals("تعديل docs/note.md", editSingle)
                assertEquals("تعديل 3 ملفات: a.kt، b.kt والمزيد", editMulti)
            }
            val allCardStrings =
                listOf(model.title, model.summaryText, editIncomplete, editSingle, editMulti) +
                    model.scopeFacts.flatMap { listOf(it.label, it.value) } +
                    listOf(
                        formatResolvedApprovalDividerText("once", locale),
                        formatResolvedApprovalDividerText("deny", locale),
                        formatResolvedApprovalDividerText("session", locale),
                        formatResolvedApprovalDividerText("always", locale),
                        formatResolvedApprovalDividerText("invalid", locale),
                        BubbleDirectApproval("r1", "s", canApproveInline = true, locale = locale).allowLabel,
                        BubbleDirectApproval("r2", "s", canApproveInline = false, isEditPreview = true, locale = locale).allowLabel,
                        BubbleDirectApproval("r3", "s", canApproveInline = false, isEditPreview = false, locale = locale).allowLabel,
                    ) +
                    formatApprovalSandboxBadges(part, locale).map { it.first } +
                    listOf(
                        formatApprovalRunsOn("device", res).orEmpty(),
                        formatPromptCountdownLabel(300L, locale),
                        formatPromptCountdownLabel(61L, locale),
                        formatPromptCountdownLabel(45L, locale),
                        "a".repeat(501).denialReasonIssue(locale).orEmpty(),
                    )
            allCardStrings.forEach { text ->
                assertFalse("Unexpected CJK in $locale: $text", text.any { it in '\u4e00'..'\u9fff' })
            }
            assertEquals("About 5 min left", formatPromptCountdownLabel(300L, locale))
            assertEquals("About 2 min left", formatPromptCountdownLabel(61L, locale))
            assertEquals("45s left", formatPromptCountdownLabel(45L, locale))
            assertEquals("Allow", BubbleDirectApproval("r1", "s", canApproveInline = true, locale = locale).allowLabel)
            assertEquals(
                "View edit",
                BubbleDirectApproval("r2", "s", canApproveInline = false, isEditPreview = true, locale = locale).allowLabel,
            )
            assertEquals(
                "View details",
                BubbleDirectApproval("r3", "s", canApproveInline = false, isEditPreview = false, locale = locale).allowLabel,
            )
            val localizedBubble =
                buildBubbleDirectApproval(
                    part.copy(command = "computer_use: focus 'ChatApp'"),
                    contract,
                    resources = res,
                    locale = locale,
                )
            assertEquals(locale, localizedBubble.locale)
            assertFalse(
                "Unexpected CJK in bubble ($locale): ${localizedBubble.summary}",
                localizedBubble.summary.any { it in '\u4e00'..'\u9fff' },
            )
            if (locale == HermesLocale.EN) {
                assertTrue(localizedBubble.summary.contains("Runs on: Your device"))
                assertTrue(localizedBubble.summary.contains("Why asked: Manual approval is active"))
            } else {
                assertTrue(localizedBubble.summary.contains("يعمل على: جهازك"))
                assertTrue(localizedBubble.summary.contains("سبب الطلب: الموافقة اليدوية مفعّلة"))
            }
        }
        assertEquals("剩余约 5 分钟", formatPromptCountdownLabel(300L, HermesLocale.ZH_CN))
        assertEquals("还剩 45 秒", formatPromptCountdownLabel(45L, HermesLocale.ZH_CN))
        assertEquals("允许", BubbleDirectApproval("z1", "s", canApproveInline = true, locale = HermesLocale.ZH_CN).allowLabel)
        assertEquals(
            "查看修改",
            BubbleDirectApproval("z2", "s", canApproveInline = false, isEditPreview = true, locale = HermesLocale.ZH_CN).allowLabel,
        )
        assertEquals(
            "查看详情",
            BubbleDirectApproval("z3", "s", canApproveInline = false, isEditPreview = false, locale = HermesLocale.ZH_CN).allowLabel,
        )
    }
}
