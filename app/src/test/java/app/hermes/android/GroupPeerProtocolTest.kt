package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupPeerProtocolTest {
    private val issuer = "install:peer"
    private val home = "install:home"
    private val profile = "default"
    private val digest = "e".repeat(64)
    private val address = "https://room.example"
    private val server = (parseDashboardServer("https://dashboard.example") as DashboardServerInput.Valid).server
    private val token = "synthetic-grant"

    private fun catalog() =
        JSONObject()
            .put("installation_id", issuer)
            .put("catalog_digest", digest)
            .put("protocol_versions", JSONArray().put(2))
            .put("link_modes", JSONArray().put("direct"))
            .put("persistent_process", true)
            .put("text", true)
            .put("attachments", false)
            .put(
                "execution_policy",
                JSONObject()
                    .put("version", 1)
                    .put("approval_mode", "manual")
                    .put("target_profile", profile)
                    .put("enabled_toolsets", JSONArray().put("bot_room"))
                    .put("max_iterations", 20)
                    .put("policy_digest", "d".repeat(64)),
            ).put("endpoint", JSONObject().put("available", true).put("url", address).put("transport_security", "tls"))

    private fun capabilities() =
        JSONObject()
            .put("authority_gateway_id", issuer)
            .put("methods", JSONArray().put("groups.peer.invite").put("groups.peer.revoke"))
            .put("room_link", JSONObject().put("enabled", true).put("profile", profile).put("catalog", catalog()))

    private val choice = GroupPeerChoice(GroupPeerAccount(server, "peer-account", 4), profile, peerCapabilities(capabilities(), profile))
    private val room =
        groupDraft(profile, listOf(profile), null, peers = listOf(choice))
            .copy(authorityGateway = home, authorityEpoch = 3L, created = true)
    private val member = room.members.last()
    private val calls = mutableListOf<String>()
    private val access = NativeWorkspaceAccess.Groups
    private val vault = PeerGrantVault()

    @Test
    fun savedSeatAndWirePreserveThePinNotTheGrantAndDistinguishIdenticallyNamedProfiles() {
        val parameters = room.createParams()
        assertTrue(access.allows("groups.create", parameters))
        assertEquals(profile, member.profile)
        assertNotEquals(room.members.first().id, member.id)
        assertNotEquals(room.members.first().handle, member.handle)
        assertEquals(room, readGroupRoom(room.profile, room.saved()))
        assertFalse(room.saved().toString().contains("grant"))
        val options = GroupPeerLinkStatus(peerRoutes = listOf(profile to "ready", member.id to "expired"))
        assertNull(resolveMemberPeerRouteStatus(room.members.first(), options))
        assertEquals("expired", resolveMemberPeerRouteStatus(member, options))
        assertNull(resolveMemberPeerRouteStatus(member, options.copy(peerRoutes = listOf(profile to "ready"))))
        val caps =
            GroupCapabilitiesSnapshot(
                true,
                setOf("groups.create", "groups.send", "groups.state", "groups.peer.register"),
                listOf(profile),
                authorityGateway = home,
            )
        assertEquals(profile, groupDraftOwner(listOf(profile), mapOf(profile to caps), listOf(choice)))
        assertNull(groupDraftOwner(listOf(profile), mapOf(profile to caps.copy(authorityGateway = issuer)), listOf(choice)))
        parameters
            .getJSONArray("members")
            .getJSONObject(1)
            .getJSONObject("target")
            .remove("peer_id")
        assertFalse(access.allows("groups.create", parameters))
        assertTrue(runCatching { groupPeerMembers(emptyList(), listOf(choice, choice)) }.isFailure)
    }

    @Test
    fun deniesPolicyDowngradeProfileChangeAndUntrustedRoutes() {
        for (field in listOf("persistent_process", "text", "attachments")) {
            assertNull(groupPeerCatalog(catalog().put(field, field == "attachments"), profile))
        }
        assertNull(groupPeerCatalog(catalog(), "other"))
        assertNull(groupPeerCatalog(catalog().apply { getJSONObject("execution_policy").put("approval_mode", "off") }, profile))
        for (url in listOf("http://room.example", "https://room.example?key=value", "https://user@room.example")) {
            assertNull(groupPeerCatalog(catalog().apply { getJSONObject("endpoint").put("url", url) }, profile))
        }
        assertFalse(access.allows("groups.peer.revoke", JSONObject().put("room_id", room.id).put("member_id", member.id)))
        assertFalse(access.allows("groups.peer.invite", JSONObject().put("room_id", room.id).put("target_profile", profile)))
        assertFalse(
            access.allows("groups.peer.register", JSONObject().put("room_id", room.id).put("target_url", address).put("grant", token)),
        )
    }

    private val hostCall: GroupRpc = { method, params ->
        calls += "home $method"
        assertTrue(access.allows(method, params))
        assertEquals(room.id, params.getString("room_id"))
        when (method) {
            "groups.state" ->
                JSONObject().put("room", room.saved()).put(
                    "driver_status",
                    JSONObject().put("peer_routes", JSONArray().put(JSONObject().put("member_id", member.id).put("status", "ready"))),
                )
            "groups.peer.register" -> {
                assertEquals(address, params.getString("target_url"))
                assertEquals(member.id, params.getString("member_id"))
                assertEquals(profile, params.getString("target_profile"))
                assertEquals(token, params.getString("grant"))
                JSONObject()
                    .put("registered", true)
                    .put("target_install_id", issuer)
                    .put("target_profile", profile)
                    .put("mode", "direct")
                    .put("transport_security", "tls")
            }
            else -> error("Unexpected host operation")
        }
    }
    private val peerCall: GroupRpc = { method, params ->
        calls += "peer $method"
        assertTrue(access.allows(method, params))
        when (method) {
            "groups.capabilities" -> capabilities()
            "groups.peer.invite" -> {
                assertEquals(home, params.getString("authority_gateway_id"))
                assertEquals(home, params.getString("home_install_id"))
                assertEquals(3L, params.getLong("authority_epoch"))
                assertEquals(member.id, params.getString("member_id"))
                assertEquals(room.id, params.getString("room_id"))
                assertEquals(86400, params.getInt("ttl_seconds"))
                JSONObject()
                    .put("grant", token)
                    .put("target_profile", profile)
                    .put("catalog", catalog())
                    .put("endpoint", catalog().getJSONObject("endpoint"))
            }
            "groups.peer.revoke" -> {
                assertEquals(1, params.length())
                assertEquals(token, params.getString("grant"))
                JSONObject().put("revoked", true)
            }
            else -> error("Unexpected issuer operation")
        }
    }

    @Test
    fun admissionRequiresOriginalSeatAndReadyStateAndOnlyIssuerCanRevoke() =
        runBlocking {
            updateGroupPeer(room, member, choice, hostCall, peerCall, vault, PeerGrantAction.Authorize) {}
            assertEquals(
                listOf(
                    "home groups.state",
                    "peer groups.capabilities",
                    "peer groups.peer.invite",
                    "home groups.peer.register",
                    "home groups.state",
                ),
                calls,
            )
            assertNotNull(vault.expiresFor(room, member, choice))
            assertNull(vault.expiresFor(room.copy(authorityEpoch = 4), member, choice))
            assertNull(vault.expiresFor(room, member, choice.copy(account = choice.account.copy(account = "other"))))
            assertFalse(room.saved().toString().contains(token))
            assertFalse(vault.toString().contains(token))
            val noReceipt: GroupRpc = { method, params ->
                if (method == "groups.peer.revoke") JSONObject().put("revoked", false) else peerCall(method, params)
            }
            assertTrue(
                runCatching { updateGroupPeer(room, member, choice, hostCall, noReceipt, vault, PeerGrantAction.Revoke) {} }.isFailure,
            )
            assertNotNull(vault.expiresFor(room, member, choice))
            calls.clear()
            updateGroupPeer(room, member, choice, hostCall, peerCall, vault, PeerGrantAction.Revoke) {}
            assertEquals(listOf("home groups.state", "peer groups.capabilities", "peer groups.peer.revoke"), calls)
            assertNull(vault.expiresFor(room, member, choice))
            calls.clear()
            assertTrue(
                runCatching {
                    updateGroupPeer(
                        room,
                        member,
                        choice,
                        hostCall,
                        peerCall,
                        PeerGrantVault(),
                        PeerGrantAction.Revoke,
                    ) {}
                }.isFailure,
            )
            assertEquals(listOf("home groups.state", "peer groups.capabilities"), calls)
        }

    @Test
    fun lostHostReceiptKeepsOriginalIssuerGrantForExplicitReconnectAndNoDuplicateInvitation() =
        runBlocking {
            val lost: GroupRpc = { method, params ->
                if (method == "groups.peer.register") throw java.net.SocketTimeoutException()
                hostCall(method, params)
            }
            assertTrue(
                runCatching {
                    updateGroupPeer(room, member, choice, lost, peerCall, vault, PeerGrantAction.Authorize) {}
                }.isFailure,
            )
            assertFalse(requireNotNull(vault.expiresFor(room, member, choice)).reported)
            assertTrue(
                runCatching {
                    updateGroupPeer(room, member, choice, hostCall, peerCall, vault, PeerGrantAction.Authorize) {}
                }.isFailure,
            )
            updateGroupPeer(room, member, choice, hostCall, peerCall, vault, PeerGrantAction.Reconnect) {}
            assertEquals(1, calls.count { it == "peer groups.peer.invite" })
            assertEquals(1, calls.count { it == "home groups.peer.register" })
            assertNull(vault.expiresFor(room, member, choice.copy(account = choice.account.copy(revision = 9))))
            vault.retainLogin(9)
            assertNull(vault.expiresFor(room, member, choice))
            assertTrue(
                runCatching {
                    updateGroupPeer(room, member, choice, hostCall, peerCall, vault, PeerGrantAction.Reconnect) {}
                }.isFailure,
            )
            assertEquals(1, calls.count { it == "peer groups.peer.invite" })
            assertEquals(1, calls.count { it == "home groups.peer.register" })
        }

    @Test
    fun acceptsShorterIssuerDeadlineAndCannotExtendItByRollingBackPhoneClock() =
        runBlocking {
            var now = 1_000_000L
            var ticks = 0L
            val timedVault = PeerGrantVault(clock = { now }, elapsed = { ticks })
            val timed: GroupRpc = { method, params ->
                peerCall(method, params).apply {
                    if (method == "groups.peer.invite") put("expires_at", 1060.0).put("status_expires_at", 1080.0)
                }
            }
            updateGroupPeer(room, member, choice, hostCall, timed, timedVault, PeerGrantAction.Authorize) {}
            val deadline = requireNotNull(timedVault.expiresFor(room, member, choice))
            assertEquals(1_060_000L, deadline.until)
            assertTrue(deadline.reported)
            now -= 100_000L
            ticks += 60_001L
            assertNull(timedVault.expiresFor(room, member, choice))
            assertTrue(
                runCatching {
                    updateGroupPeer(room, member, choice, hostCall, timed, timedVault, PeerGrantAction.Revoke) {}
                }.isFailure,
            )
            assertFalse("peer groups.peer.revoke" in calls)
            assertEquals(1, calls.count { it == "peer groups.peer.invite" })
        }

    @Test
    fun cannotRegisterExpiredOrContradictoryGrantAndCannotClaimUnconfirmedRevocation() =
        runBlocking {
            for (invalid in listOf<Any>(0, 1, "unknown")) {
                val expired: GroupRpc = { method, params ->
                    peerCall(method, params).apply { if (method == "groups.peer.invite") put("expires_at", invalid) }
                }
                assertTrue(
                    runCatching {
                        updateGroupPeer(room, member, choice, hostCall, expired, vault, PeerGrantAction.Authorize) {}
                    }.isFailure,
                )
            }
            assertFalse("home groups.peer.register" in calls)
            val insecure: GroupRpc = { method, params ->
                hostCall(method, params).apply { if (method == "groups.peer.register") put("transport_security", "http") }
            }
            assertTrue(
                runCatching {
                    updateGroupPeer(room, member, choice, insecure, peerCall, vault, PeerGrantAction.Authorize) {}
                }.isFailure,
            )
            val refused: GroupRpc = { method, params ->
                peerCall(method, params).apply { if (method == "groups.peer.revoke") put("success", false) }
            }
            assertTrue(
                runCatching {
                    updateGroupPeer(room, member, choice, hostCall, refused, vault, PeerGrantAction.Revoke) {}
                }.isFailure,
            )
            assertNotNull(vault.expiresFor(room, member, choice))
            vault.forget(room.profile, room.id)
            assertNull(vault.expiresFor(room, member, choice))
            assertTrue(groupPeerNotice(ApiException("sensitive", 401), "群主").contains("群主"))
            assertTrue(groupPeerNotice(ApiException("sensitive", 429), "对端").contains("对端"))
            assertFalse(groupPeerNotice(java.net.UnknownHostException("sensitive")).contains("sensitive"))
        }

    @Test
    fun mixedRoomCanChangeLocalSeatOnlyAndCannotRemoveItsLeadOrTrustAPinSwap() {
        val local = room.members.first()
        val active = room.copy(contextLoaded = true, context = HostedGroupRoomContext(routing = "lead", leadMemberId = local.id))
        val state =
            HostedGroupMemberEditState(
                currentMembers = active.members,
                seatableProfiles = listOf(profile, "reviewer"),
                leadMemberId = local.id,
                hasPeerOrUnknownMembers = true,
                roomRevision = 3L,
            )
        assertTrue(active.members.canKeepOriginalSeats(true))
        assertFalse(active.members.canKeepOriginalSeats(false))
        assertTrue(validateGroupMemberEdit(state, listOf("reviewer")).leadRemovalBlocked)
        assertTrue(runCatching { buildUpdatedGroupMembers(active, listOf("reviewer"), state.seatableProfiles) }.isFailure)
        val selection = listOf(profile, "reviewer")
        assertTrue(validateGroupMemberEdit(state, selection).canSubmit)
        val expected = buildUpdatedGroupMembers(active, selection, state.seatableProfiles)
        assertEquals(member, expected.single { it.isRemote })
        assertTrue(groupMembersMatchSubmittedSeats(active.copy(members = expected.reversed()), expected))
        for (changed in listOf(
            member.copy(pin = null),
            member.copy(pin = choice.pin.copy(digest = "a".repeat(64))),
            member.copy(pin = choice.pin.copy(installation = "different")),
            member.copy(pin = choice.pin.copy(peer = "different")),
            member.copy(handle = "other-name"),
            member.copy(id = local.id),
        )) {
            val substituted = active.copy(members = expected.map { if (it == member) changed else it })
            assertFalse(groupMembersMatchSubmittedSeats(substituted, expected))
        }
    }

    @Test
    fun groupAttachmentMustStillMatchTheUniqueFullEventAndFileReceipt() {
        val file = HostedGroupFile("file", "notes.txt", "text/plain", 15L, "file")
        val message = HostedGroupEvent(7L, "event", "me", "你", "附件", true, "", listOf(file))
        val history = HostedGroupHistory(events = listOf(message))
        assertTrue(history.containsOriginalFile(message, file))
        assertFalse(history.containsOriginalFile(message, file.copy(name = "new.txt")))
        assertFalse(history.containsOriginalFile(message.copy(seq = 8L), file))
        for (other in listOf(message.copy(id = "changed"), message.copy(seq = 8), message.copy(text = "different"))) {
            assertFalse(history.copy(events = listOf(message, other)).containsOriginalFile(message, file))
        }
        for (unavailable in listOf(
            message.copy(excerptOnly = true),
            message.copy(files = listOf(file, file)),
            message.copy(id = ""),
        )) {
            assertFalse(history.copy(events = listOf(unavailable)).containsOriginalFile(unavailable, file))
        }
    }

    @Test
    fun overlappingEditsRequireReviewButIndependentUpdatesMergeWithoutLosingTheDraft() {
        val before = HostedGroupRoomContext("old", "notes", "lead", profile)
        val local =
            editHostedGroupContextDraft(initialHostedGroupContextDraftState(before, true)) {
                it.copy(purpose = "local", routing = "auto", leadMemberId = member.id)
            }
        val nonOverlapping = before.copy(notes = "from another device")
        val merged = syncHostedGroupContextDraftOnExternalUpdate(local, nonOverlapping, true)
        assertEquals("local", merged.draft.purpose)
        assertEquals(nonOverlapping.notes, merged.draft.notes)
        assertTrue(merged.changedElsewhere(before, nonOverlapping).isEmpty())
        val overlap = nonOverlapping.copy(purpose = "from desktop", routing = "all", leadMemberId = "other")
        assertEquals(setOf(SharedField.Purpose, SharedField.Routing, SharedField.Lead), merged.changedElsewhere(before, overlap))
        assertTrue(merged.changedElsewhere(before, before.copy(purpose = "local")).isEmpty())
    }

    @Test
    fun removingBotDoesNotDiscardTemplateAndRestoringTheNameDoesNotRestoreItsSeat() {
        val prefs = SectionGhFakeSharedPreferences()
        val templates = GroupPresets(prefs, "account")
        val saved = GroupPreset("成员", listOf("writer", "reviewer"))
        assertTrue(templates.replace(null, saved))
        templates.retainProfiles(setOf("writer"))
        val reopened = GroupPresets(prefs, "account")
        reopened.retainProfiles(setOf("writer", "reviewer"))
        val detached = reopened.templates.single()
        assertEquals(saved.members, detached.members)
        assertEquals(setOf("reviewer"), detached.detached)
        assertTrue(GroupPresets(prefs, "other-account").templates.isEmpty())
        assertTrue(reopened.replace(detached, saved))
        assertTrue(
            GroupPresets(prefs, "account")
                .templates
                .single()
                .detached
                .isEmpty(),
        )
        assertTrue(reopened.replace(saved, null))
        assertTrue(GroupPresets(prefs, "account").templates.isEmpty())
    }

    @Test
    fun movedRoomUnauthorisedAccountAndChangedTargetsCannotRegister() =
        runBlocking {
            val moved: GroupRpc = { _, _ -> JSONObject().put("room", room.copy(authorityEpoch = 4).saved()) }
            assertTrue(
                runCatching { updateGroupPeer(room, member, choice, moved, peerCall, vault, PeerGrantAction.Authorize) {} }.isFailure,
            )
            assertTrue(calls.isEmpty())
            val wrong: GroupRpc = { method, params ->
                peerCall(method, params).also {
                    if (method == "groups.peer.invite") it.getJSONObject("endpoint").put("url", "https://other.example")
                }
            }
            assertTrue(
                runCatching { updateGroupPeer(room, member, choice, hostCall, wrong, vault, PeerGrantAction.Authorize) {} }.isFailure,
            )
            var retained = true
            val cancelled: GroupRpc = { method, params ->
                peerCall(method, params).also { if (method == "groups.peer.invite") retained = false }
            }
            val result =
                runCatching {
                    updateGroupPeer(room, member, choice, hostCall, cancelled, vault, PeerGrantAction.Authorize) {
                        if (!retained) throw CancellationException()
                    }
                }
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertFalse(calls.contains("home groups.peer.register"))
            assertNull(vault.expiresFor(room, member, choice))
            assertTrue(groupPeerNotice(ApiException("sensitive", 401)).contains("对端"))
            assertFalse(groupPeerNotice(ApiException("sensitive", 401)).contains("sensitive"))
        }
}
