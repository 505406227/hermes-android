package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.MutableState
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.UUID

class PhoneReminderLoginTest {
    @get:Rule val files = TemporaryFolder()
    private val home = "a".repeat(32)
    private val identity = requireNotNull(phoneReminderIdentity(home))
    private val bot = "rose"
    private val owner = mobileReminderOwner(identity, bot)
    private val due = Instant.parse("2026-12-21T09:00:00Z").toEpochMilli()

    private fun Context.phonePrefs() = getSharedPreferences("phone_entry", Context.MODE_PRIVATE)

    private fun login(device: Context): PhoneReminderLogin {
        val login = PhoneReminderLogin(home, identity)
        login.issue(device)
        val prefs = device.phonePrefs()
        check(
            prefs
                .edit()
                .putString("active", home)
                .putString(PHONE_REMINDER_LOGIN, login.epoch)
                .commit(),
        )
        check(MobileReminderRoster(device, identity).record(listOf(bot), complete = true))
        return login
    }

    private fun alarm(login: String?) =
        MobileReminder(
            owner,
            UUID.randomUUID().toString(),
            "weekly",
            true,
            due,
            2,
            bot,
            weekdays = setOf("monday"),
            localTime = "09:00",
            zoneId = "UTC",
            phoneLogin = login,
        )

    private fun testContext(device: DeliveryPersistenceTest.Device): Context =
        object : ContextWrapper(device) {
            override fun getApplicationContext(): Context = this

            override fun getFilesDir(): File = device.filesDir

            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ): SharedPreferences = device.getSharedPreferences(name, mode)

            override fun getSystemService(name: String): Any? = null

            override fun getSystemServiceName(serviceClass: Class<*>): String? = null
        }

    private fun emptyApi(origin: String): Api {
        val url = origin.toHttpUrl()
        val client = OkHttpClient()
        val creds =
            object : NativeCredentialStore {
                override fun read(): NativeCredentials? = null

                override fun write(credentials: NativeCredentials?) = Unit
            }
        return Api(url, client, HermesNativeAuth(url, client, creds))
    }

    private fun setDashboardField(
        dashboard: DashboardSessions,
        name: String,
        value: Any?,
    ) {
        val field = DashboardSessions::class.java.getDeclaredField(name).apply { isAccessible = true }
        field.set(dashboard, value)
    }

    private fun setDashboardState(
        dashboard: DashboardSessions,
        name: String,
        value: Any?,
    ) {
        val delegateField =
            DashboardSessions::class.java
                .getDeclaredField("$name\$delegate")
                .apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val state = delegateField.get(dashboard) as MutableState<Any?>
        state.value = value
    }

    @Test fun twoProcessDeathsKeepTheVerifiedWeeklyLoginWithoutPublishingAnAccount() {
        var device = DeliveryPersistenceTest.Device(files.newFolder())
        val login = login(device)
        val first = alarm(login.epoch)
        val key = first.id
        device
            .getSharedPreferences("alarms", 0)
            .edit()
            .putString(key, first.encode())
            .apply()
        repeat(2) { week ->
            device = device.reboot()
            val alarms = device.getSharedPreferences("alarms", 0)
            val phone = device.phonePrefs()
            val restored = requireNotNull(phone.savedPhoneEntry().login)
            val item = requireNotNull(MobileReminder.decode(key, requireNotNull(alarms.getString(key, null))))
            val current = { restored.recipient(device, phone, item) }
            val access = MobileReminderAccess(item, current, { true }, { true })
            var sent = 0
            var scheduled = 0L
            synchronized(alarms) {
                alarms.consumeDueMobileReminder(
                    item,
                    item.due,
                    123L,
                    2,
                    access::unavailable,
                    schedule = { scheduled = it },
                    cancel = { error("unexpected cancellation") },
                    submit = { access.deliver({ sent++ }, { error("unexpected retraction") }) },
                )
            }
            assertEquals(1, sent)
            assertEquals(due + (week + 1) * 604800000L, scheduled)
            assertEquals(login.epoch, item.phoneLogin)
            assertFalse(item.result(item.due, 123).toString().contains(login.epoch))
        }
    }

    @Test fun staleXmlAndSameHomeReentryCannotAuthorizeOldAlarms() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val previous = login(device)
        val old = alarm(previous.epoch)
        previous.end(device, device.phonePrefs())
        val cold = device.reboot()
        val prefs = cold.phonePrefs()
        val stale = requireNotNull(prefs.savedPhoneEntry().login)
        assertNull(stale.recipient(cold, prefs, old))
        val next = login(cold)
        assertNull(next.recipient(cold, prefs, old))
        assertNull(next.recipient(cold, prefs, alarm(null)))
        assertTrue(next.confirmed(cold, prefs))
    }

    @Test fun invalidPhoneEntryDoesNotResumeOrModifyTheSelection() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        login(device)
        val prefs = device.phonePrefs()
        prefs.edit().putInt("setup_local", 1).apply()
        assertNull(prefs.savedPhoneEntry().home)
        assertEquals(1, prefs.all["setup_local"])
        prefs
            .edit()
            .remove("setup_local")
            .putBoolean("active", true)
            .apply()
        assertNull(prefs.savedPhoneEntry().login)
        assertEquals(true, prefs.all["active"])
        prefs.edit().putString("active", "not-a-home").apply()
        assertNull(prefs.savedPhoneEntry().home)
        assertEquals("not-a-home", prefs.all["active"])
    }

    @Test fun aWithdrawnTokenOrBotRetractsTheNotificationAndPreventsRenewal() {
        for (withdrawToken in listOf(false, true)) {
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val login = login(device)
            val entry = alarm(login.epoch)
            var token = true
            val current = { login.recipient(device, device.phonePrefs(), entry) }
            val access = MobileReminderAccess(entry, current, { true }, { token })
            var retracted = false
            val outcome =
                access.deliver(
                    post = {
                        if (withdrawToken) token = false else check(MobileReminderRoster(device, identity).record(emptyList(), false))
                    },
                    retract = { retracted = true },
                )
            assertEquals(if (withdrawToken) MobileReminderOutcome.Interrupted else MobileReminderOutcome.Revoked, outcome)
            assertTrue(retracted)
            assertEquals(outcome, access.unavailable())
        }
    }

    @Test fun coldReminderRecoveryEligibilityRequiresMatchingSavedLocalSession() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val savedLogin = login(device)
        val coldDevice = device.reboot()
        val ctx = testContext(coldDevice)
        val dashboard = DashboardSessions(ctx, createApi = { _, url -> emptyApi(url.toString()) })
        assertNull(dashboard.account)
        assertTrue(dashboard.phoneSheet)
        assertEquals(home, dashboard.resumeHome)
        assertEquals(savedLogin.epoch, dashboard.coldReminderRecoveryLogin()?.epoch)

        // lostPhone blocks cold recovery until restored.
        setDashboardField(dashboard, "lostPhone", true)
        assertNull(dashboard.coldReminderRecoveryLogin())
        setDashboardField(dashboard, "lostPhone", false)
        assertEquals(savedLogin.epoch, dashboard.coldReminderRecoveryLogin()?.epoch)

        // Mid-switch blocks cold recovery.
        val remoteServer = DashboardServer("https://remote.example/".toHttpUrl())
        setDashboardState(dashboard, "switching", remoteServer)
        assertNull(dashboard.coldReminderRecoveryLogin())
        setDashboardState(dashboard, "switching", null)
        assertEquals(savedLogin.epoch, dashboard.coldReminderRecoveryLogin()?.epoch)

        // Pending reminder cancellation exit review blocks cold recovery for that identity.
        val exit = ReminderExitReview(identity).apply { unconfirmed = true }
        setDashboardState(dashboard, "reminderExits", ReminderExitReviews().record(exit, signedOut = true))
        assertNull(dashboard.coldReminderRecoveryLogin())
        setDashboardState(dashboard, "reminderExits", ReminderExitReviews())
        assertEquals(savedLogin.epoch, dashboard.coldReminderRecoveryLogin()?.epoch)

        // Explicit setup_local write invalidates cold recovery without touching the saved mode flag.
        coldDevice
            .phonePrefs()
            .edit()
            .putBoolean("setup_local", true)
            .commit()
        assertNull(dashboard.coldReminderRecoveryLogin())
        val setupDashboard =
            DashboardSessions(
                testContext(coldDevice.reboot()),
                createApi = { _, url -> emptyApi(url.toString()) },
            )
        assertNull(setupDashboard.coldReminderRecoveryLogin())

        // Revoked DeliveryEvidence (end()) rejects even if phone_entry XML still lists active + epoch.
        val revokedDevice = DeliveryPersistenceTest.Device(files.newFolder())
        val toRevoke = login(revokedDevice)
        val liveCold =
            DashboardSessions(
                testContext(revokedDevice.reboot()),
                createApi = { _, url -> emptyApi(url.toString()) },
            )
        assertNotNull(liveCold.coldReminderRecoveryLogin())
        toRevoke.end(revokedDevice, revokedDevice.phonePrefs())
        assertNull(liveCold.coldReminderRecoveryLogin())
        val afterRevoke =
            DashboardSessions(
                testContext(revokedDevice.reboot()),
                createApi = { _, url -> emptyApi(url.toString()) },
            )
        assertNull(afterRevoke.coldReminderRecoveryLogin())

        // cancelPhoneResume() clears saved local session and blocks cold recovery.
        val signOutDevice = DeliveryPersistenceTest.Device(files.newFolder())
        login(signOutDevice)
        val signOutDashboard =
            DashboardSessions(
                testContext(signOutDevice.reboot()),
                createApi = { _, url -> emptyApi(url.toString()) },
            )
        assertNotNull(signOutDashboard.coldReminderRecoveryLogin())
        signOutDashboard.cancelPhoneResume()
        assertNull(signOutDashboard.coldReminderRecoveryLogin())

        // Remote server selected clears saved phone login on cold init and returns null.
        val remoteDevice = DeliveryPersistenceTest.Device(files.newFolder())
        login(remoteDevice)
        val serverStore = DashboardServerStore(remoteDevice)
        serverStore.add(remoteServer)
        serverStore.select(remoteServer)
        val remoteDashboard =
            DashboardSessions(
                testContext(remoteDevice.reboot()),
                createApi = { _, url -> emptyApi(url.toString()) },
            )
        assertEquals(remoteServer, remoteDashboard.selected)
        assertNull(remoteDashboard.coldReminderRecoveryLogin())

        // Invalid phone_entry XML never becomes eligible and is left untouched.
        val badXmlDevice = DeliveryPersistenceTest.Device(files.newFolder())
        badXmlDevice
            .phonePrefs()
            .edit()
            .putString("active", "not-a-home")
            .commit()
        val badXmlDashboard =
            DashboardSessions(
                testContext(badXmlDevice.reboot()),
                createApi = { _, url -> emptyApi(url.toString()) },
            )
        assertNull(badXmlDashboard.coldReminderRecoveryLogin())
        assertEquals("not-a-home", badXmlDevice.phonePrefs().all["active"])
    }

    @Test fun reviewRejectsMismatchedOrMissingPhoneLoginEpochOnLocalPhone() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val firstLogin = login(device)
        val pinnedRecord =
            MobileReminderRecord(
                alarm(firstLogin.epoch),
                MobileReminderOutcome.Submitted,
                due,
                due + 1_000L,
            )
        val nullRecord = MobileReminderRecord(alarm(null), MobileReminderOutcome.Submitted, due, due + 1_000L)
        val roster: (String, String) -> Boolean? = { _, _ -> true }

        // Local warm + cold epoch checks.
        assertTrue(
            mobileReminderLoginEpochAllowed(
                firstLogin.epoch,
                isLocalPhone = true,
                publishedEpoch = firstLogin.epoch,
            ),
        )
        assertTrue(
            mobileReminderLoginEpochAllowed(
                firstLogin.epoch,
                isLocalPhone = true,
                publishedEpoch = firstLogin.epoch,
                expectedColdEpoch = firstLogin.epoch,
            ),
        )
        // Same-home re-login produces a new epoch and must reject old rows and race mismatches.
        val secondLogin = login(device)
        assertFalse(
            mobileReminderLoginEpochAllowed(
                firstLogin.epoch,
                isLocalPhone = true,
                publishedEpoch = secondLogin.epoch,
            ),
        )
        assertFalse(
            mobileReminderLoginEpochAllowed(
                firstLogin.epoch,
                isLocalPhone = true,
                publishedEpoch = secondLogin.epoch,
                expectedColdEpoch = firstLogin.epoch,
            ),
        )
        assertFalse(
            mobileReminderLoginEpochAllowed(
                secondLogin.epoch,
                isLocalPhone = true,
                publishedEpoch = secondLogin.epoch,
                expectedColdEpoch = firstLogin.epoch,
            ),
        )
        // Missing phoneLogin is rejected on local phones (both warm and cold).
        assertFalse(mobileReminderLoginEpochAllowed(null, isLocalPhone = true, publishedEpoch = secondLogin.epoch))
        assertFalse(
            mobileReminderLoginEpochAllowed(
                null,
                isLocalPhone = true,
                publishedEpoch = secondLogin.epoch,
                expectedColdEpoch = secondLogin.epoch,
            ),
        )
        // Remote accounts keep phoneLogin == null working, while rejecting local-pinned rows and cold epochs.
        assertTrue(mobileReminderLoginEpochAllowed(null, isLocalPhone = false, publishedEpoch = null))
        assertFalse(mobileReminderLoginEpochAllowed(firstLogin.epoch, isLocalPhone = false, publishedEpoch = null))
        assertFalse(
            mobileReminderLoginEpochAllowed(
                null,
                isLocalPhone = false,
                publishedEpoch = null,
                expectedColdEpoch = firstLogin.epoch,
            ),
        )

        // Pre-check requires matching owner and phoneLogin epoch (rejects null and stale epochs).
        assertTrue(mobileReminderMatchesLocalPreCheck(pinnedRecord, firstLogin, due + 2_000L, roster))
        assertFalse(mobileReminderMatchesLocalPreCheck(pinnedRecord, secondLogin, due + 2_000L, roster))
        assertFalse(mobileReminderMatchesLocalPreCheck(nullRecord, firstLogin, due + 2_000L, roster))
        assertFalse(mobileReminderMatchesLocalPreCheck(null, firstLogin, due + 2_000L, roster))
        val wrongOwner =
            MobileReminderRecord(
                MobileReminder(
                    mobileReminderOwner(identity, "other-bot"),
                    UUID.randomUUID().toString(),
                    "wrong-owner",
                    true,
                    due,
                    2,
                    bot,
                    phoneLogin = firstLogin.epoch,
                ),
                MobileReminderOutcome.Submitted,
                due,
                due + 1_000L,
            )
        assertFalse(mobileReminderMatchesLocalPreCheck(wrongOwner, firstLogin, due + 2_000L, roster))
        val noProfile =
            MobileReminderRecord(
                MobileReminder(
                    owner,
                    UUID.randomUUID().toString(),
                    "no-profile",
                    true,
                    due,
                    2,
                    null,
                    phoneLogin = firstLogin.epoch,
                ),
                MobileReminderOutcome.Submitted,
                due,
                due + 1_000L,
            )
        assertFalse(mobileReminderMatchesLocalPreCheck(noProfile, firstLogin, due + 2_000L, roster))
    }

    @Test fun coldWeeklyReviewDoesNotAlterNextWeekAlarmOrDuplicateSchedule() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val savedLogin = login(device)
        val first = alarm(savedLogin.epoch)
        val key = first.id
        val alarms = device.getSharedPreferences("alarms", 0)
        assertTrue(alarms.edit().putString(key, first.encode()).commit())

        val phone = device.phonePrefs()
        val restored = requireNotNull(phone.savedPhoneEntry().login)
        val item = requireNotNull(MobileReminder.decode(key, requireNotNull(alarms.getString(key, null))))
        val current = { restored.recipient(device, phone, item) }
        val access = MobileReminderAccess(item, current, { true }, { true })
        var sent = 0
        var scheduleCalls = 0
        var scheduledDue = 0L
        synchronized(alarms) {
            alarms.consumeDueMobileReminder(
                item,
                item.due,
                123L,
                2,
                access::unavailable,
                schedule = {
                    scheduleCalls++
                    scheduledDue = it
                },
                cancel = { error("unexpected cancellation") },
                submit = { access.deliver({ sent++ }, { error("unexpected retraction") }) },
            )
        }
        val expectedNextDue = due + 604_800_000L
        assertEquals(1, sent)
        assertEquals(1, scheduleCalls)
        assertEquals(expectedNextDue, scheduledDue)

        // Review reads recent:<id> without mutating the active weekly alarm or re-scheduling.
        val rawRecent = requireNotNull(alarms.getString(MobileReminderRecord.key(key), null))
        val reviewed = requireNotNull(MobileReminderRecord.decode(MobileReminderRecord.key(key), rawRecent))
        assertEquals(MobileReminderOutcome.Submitted, reviewed.outcome)
        assertEquals(savedLogin.epoch, reviewed.item.phoneLogin)
        assertTrue(
            mobileReminderMatchesLocalPreCheck(
                reviewed,
                savedLogin,
                item.due + 1_000L,
                permitsRoster = { o, id -> MobileReminderRoster(device, identity).permits(o, id) },
            ),
        )
        val rawActive = requireNotNull(alarms.getString(key, null))
        assertFalse(rawActive.contains("renewal_pending"))
        val activeNext = requireNotNull(MobileReminder.decode(key, rawActive))
        assertEquals(expectedNextDue, activeNext.due)
        assertEquals(savedLogin.epoch, activeNext.phoneLogin)
        assertFalse(activeNext.renewalPending)
        assertEquals(1, scheduleCalls)
    }

    @Test fun coldReviewRefusesExpiredAndRevokedRosterBeforeRecovery() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val savedLogin = login(device)
        val entry = alarm(savedLogin.epoch)
        val closedAt = due + 1_000L
        val record = MobileReminderRecord(entry, MobileReminderOutcome.Submitted, due, closedAt)
        val roster = MobileReminderRoster(device, identity)

        // Expired (>= 24h) or future-closed records are refused before recovery.
        assertFalse(
            mobileReminderMatchesLocalPreCheck(
                record,
                savedLogin,
                closedAt + MOBILE_REMINDER_RETENTION,
                permitsRoster = { o, id -> roster.permits(o, id) },
            ),
        )
        assertFalse(
            mobileReminderMatchesLocalPreCheck(
                record,
                savedLogin,
                closedAt - 1L,
                permitsRoster = { o, id -> roster.permits(o, id) },
            ),
        )
        assertTrue(
            mobileReminderMatchesLocalPreCheck(
                record,
                savedLogin,
                closedAt + MOBILE_REMINDER_RETENTION - 1L,
                permitsRoster = { o, id -> roster.permits(o, id) },
            ),
        )

        // Unconfirmed cancellation recorded by retire() fails roster.permits and pre-check.
        val scheduled = device.getSharedPreferences("alarms", 0)
        assertTrue(scheduled.edit().putString(entry.id, entry.encode()).commit())
        // commitRevocation retries once (repeat(2)); fail both scheduled commits so retire() persists a denial and throws.
        device.failures = 2
        assertTrue(
            runCatching {
                roster.retire(MobileProfileExit(phoneOrigin.toString(), identity) { it == bot }, scheduled) {}
            }.isFailure,
        )
        assertEquals(false, roster.permits(owner, entry.id))
        assertFalse(
            mobileReminderMatchesLocalPreCheck(
                record,
                savedLogin,
                closedAt + 1_000L,
                permitsRoster = { o, id -> roster.permits(o, id) },
            ),
        )

        // Removed Bot owner in roster also fails pre-check even when epoch matches.
        val ownerRemovedDevice = DeliveryPersistenceTest.Device(files.newFolder())
        val ownerRemovedLogin = PhoneReminderLogin(home, identity, savedLogin.epoch)
        ownerRemovedLogin.issue(ownerRemovedDevice)
        val ownerRemovedRoster = MobileReminderRoster(ownerRemovedDevice, identity)
        assertTrue(ownerRemovedRoster.record(listOf(bot), complete = true))
        assertTrue(ownerRemovedRoster.record(emptyList(), complete = true))
        assertEquals(false, ownerRemovedRoster.permits(owner, entry.id))
        assertFalse(
            mobileReminderMatchesLocalPreCheck(
                record,
                ownerRemovedLogin,
                closedAt + 1_000L,
                permitsRoster = { o, id -> ownerRemovedRoster.permits(o, id) },
            ),
        )

        // Unconfirmed (null) offline roster without cancellation warning still proceeds to live verifyReminderBot.
        val freshDevice = DeliveryPersistenceTest.Device(files.newFolder())
        val freshLogin = PhoneReminderLogin(home, identity, savedLogin.epoch).also { it.issue(freshDevice) }
        val freshRoster = MobileReminderRoster(freshDevice, identity)
        assertNull(freshRoster.permits(owner, entry.id))
        assertFalse(freshRoster.needsCancellationReview())
        assertTrue(
            mobileReminderMatchesLocalPreCheck(
                record,
                freshLogin,
                closedAt + 1_000L,
                permitsRoster = { o, id -> freshRoster.permits(o, id) },
                needsCancellationReview = freshRoster.needsCancellationReview(),
            ),
        )

        // When both scheduled commit and saveCancellations fail, needsCancellationReview() blocks pre-check even if permits != false.
        val warnDevice = DeliveryPersistenceTest.Device(files.newFolder())
        val warnLogin = PhoneReminderLogin(home, identity, savedLogin.epoch).also { it.issue(warnDevice) }
        val warnRoster = MobileReminderRoster(warnDevice, identity)
        val warnScheduled = warnDevice.getSharedPreferences("warn-alarms", 0)
        assertTrue(warnScheduled.edit().putString(entry.id, entry.encode()).commit())
        // Both scheduled.commitRevocation and saveCancellations' commitRevocation retry once (2 + 2 = 4 failures).
        // The 5th commit in markUnconfirmed() persists warningKey = true (needsCancellationReview() == true).
        warnDevice.failures = 4
        assertTrue(
            runCatching {
                warnRoster.retire(MobileProfileExit(phoneOrigin.toString(), identity) { it == bot }, warnScheduled) {}
            }.isFailure,
        )
        assertTrue(warnRoster.needsCancellationReview())
        assertFalse(
            mobileReminderMatchesLocalPreCheck(
                record,
                warnLogin,
                closedAt + 1_000L,
                permitsRoster = { _, _ -> true },
                needsCancellationReview = warnRoster.needsCancellationReview(),
            ),
        )
        assertFalse(
            mobileReminderMatchesLocalPreCheck(
                record,
                warnLogin,
                closedAt + 1_000L,
                permitsRoster = { o, id -> warnRoster.permits(o, id) },
                needsCancellationReview = warnRoster.needsCancellationReview(),
            ),
        )
    }

    @Test fun enterPhoneRejectsStaleAccountGenerationAndRevokedAuthorization() =
        runBlocking {
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val ctx = testContext(device)
            val dashboard = DashboardSessions(ctx, createApi = { _, url -> emptyApi(url.toString()) })
            val currentApi = emptyApi("https://current.example")
            val currentStorage = AccountStorageScope.forAccount(currentApi.origin, NativeAccountIdentity("user-current", "nous"))
            val currentAccount = DashboardAccount(currentApi, currentStorage, "user-current")
            setDashboardField(dashboard, "api", currentApi)
            setDashboardState(dashboard, "account", currentAccount)
            val capturedGen = dashboard.currentAccountGeneration()
            val fakeBinding =
                object : PhoneGatewayBinding {
                    override val isStandaloneRuntime: Boolean = true
                    override val alive: Boolean = true
                    override var onLost: (() -> Unit)? = null

                    override fun grant(socket: Boolean): String = "a".repeat(64)

                    override fun sampleRelay(
                        generation: String,
                        subject: String,
                        after: Long?,
                    ): org.json.JSONObject = org.json.JSONObject()

                    override suspend fun cancelStartup() = Unit

                    override fun close() = Unit
                }
            val access = PhoneAccess(home, 45678, fakeBinding)

            // 1. Stale account generation is rejected before touching current account.
            val staleGenError =
                runCatching {
                    dashboard.enterPhone(
                        access = access,
                        source = currentAccount,
                        expectedAccountGeneration = capturedGen - 1L,
                    )
                }.exceptionOrNull()
            assertTrue(staleGenError is GatewayIssue && staleGenError.reason == "changed")
            assertTrue(dashboard.account === currentAccount)

            // 2. Revoked authorization is rejected before touching current account.
            val revokedError =
                runCatching {
                    dashboard.enterPhone(
                        access = access,
                        source = currentAccount,
                        expectedAccountGeneration = capturedGen,
                        stillAuthorized = { false },
                    )
                }.exceptionOrNull()
            assertTrue(revokedError is GatewayIssue && revokedError.reason == "changed")
            assertTrue(dashboard.account === currentAccount)
        }
}
