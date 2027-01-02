package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.Resources
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class MobileConfirmationConsistencyBatch1033Test {
    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://example.test",
            accountIdentity = "acct-1033",
            deviceId = "dev_1033",
            botProfile = "rose",
        )
    private val binding = MobileBinding("dev_1033", "m".repeat(43))
    private val testScope = AccountStorageScope.beforeProviders("https://example.test/".toHttpUrl(), "acct-1033")

    private class InMemoryPrefs : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = (data[key] as? String) ?: defValue

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = null

        override fun getInt(
            key: String?,
            defValue: Int,
        ) = (data[key] as? Int) ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ) = (data[key] as? Long) ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ) = (data[key] as? Float) ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ) = (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?) = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val updates = LinkedHashMap<String, Any?>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply { if (key != null) updates[key] = value }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = this

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply { if (key != null) updates[key] = value }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply { if (key != null) updates[key] = value }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply { if (key != null) updates[key] = value }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply { if (key != null) updates[key] = value }

                override fun remove(key: String?) = apply { if (key != null) updates[key] = null }

                override fun clear() = apply { cleared = true }

                override fun commit(): Boolean {
                    apply()
                    return true
                }

                override fun apply() {
                    if (cleared) data.clear()
                    updates.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private fun fakeContext(): Context =
        object : ContextWrapper(null) {
            private val prefs = InMemoryPrefs()
            private val xmlContext = TestXmlResources.multiLocaleContext()

            override fun getApplicationContext(): Context = this

            override fun getResources(): Resources = xmlContext.resources

            override fun createConfigurationContext(overrideConfiguration: Configuration): Context =
                xmlContext.createConfigurationContext(overrideConfiguration)

            override fun getSharedPreferences(
                name: String?,
                mode: Int,
            ): SharedPreferences = prefs
        }

    private fun stubContacts() =
        object : ContactsProviderBackend {
            override fun hasReadPermission() = true

            override fun searchContacts(
                query: String,
                limit: Int,
                fields: Set<String>,
            ): List<ContactRecord> = emptyList()
        }

    private fun stubHealth() =
        object : HealthConnectBackend {
            override fun availability() = HealthConnectAvailability.Available

            override suspend fun grantedPermissions() = emptySet<String>()

            override suspend fun readSummedIntervals(
                metric: String,
                start: Instant,
                end: Instant,
            ) = emptyList<HealthIntervalSample>()

            override suspend fun readMeasuredPoints(
                metric: String,
                start: Instant,
                end: Instant,
            ) = emptyList<HealthPointSample>()

            override suspend fun readBloodPressure(
                start: Instant,
                end: Instant,
            ) = emptyList<HealthBloodPressureSample>()

            override suspend fun readSleepNights(
                start: Instant,
                end: Instant,
            ) = emptyList<HealthSleepNightRecord>()

            override suspend fun readMindfulnessIntervals(
                start: Instant,
                end: Instant,
            ) = emptyList<HealthIntervalSample>()

            override suspend fun readWorkouts(
                start: Instant,
                end: Instant,
            ) = emptyList<HealthWorkoutRecord>()

            override suspend fun writeEntries(entries: List<HealthLogEntry>) = emptyList<HealthLoggedRecord>()
        }

    private fun stubLocation(wallMs: () -> Long) =
        object : MobileLocationSource {
            override fun permission() = PhoneLocationPrecision.PRECISE

            override suspend fun sample(precision: PhoneLocationPrecision): MobilePlace? = null
        }

    private fun calReq(
        id: String,
        nowMs: Long,
        calendarId: String? = null,
    ) = MobileClaimedRequest(
        id = id,
        profile = "rose",
        deviceId = binding.id,
        operation = "calendar.create",
        arguments =
            JSONObject()
                .put("title", "项目评审")
                .put("start", "2026-12-30T10:00:00Z")
                .put("end", "2026-12-30T11:00:00Z")
                .apply { if (calendarId != null) put("calendar_id", calendarId) },
        status = "running",
        createdAt = nowMs / 1000.0,
        expiresAt = nowMs / 1000.0 + 35.0,
        lease = "c".repeat(32),
        claimedAt = nowMs / 1000.0,
    )

    private fun mutableCalendarBackend(
        initialCalendars: List<MobileCalendarInfo>,
        writesTo: MutableList<String>,
    ): Pair<CalendarProviderBackend, (List<MobileCalendarInfo>) -> Unit> {
        var current = initialCalendars
        val backend =
            object : CalendarProviderBackend {
                override fun hasReadPermission() = true

                override fun hasWritePermission() = true

                override fun listCalendars(includeReadOnly: Boolean) = current

                override fun queryEvents(
                    calendarIds: Set<String>,
                    start: Instant,
                    end: Instant,
                    zone: ZoneId,
                ) = emptyList<MobileCalendarEventRecord>()

                override fun getEventById(eventId: String): MobileCalendarEventRecord? = null

                override fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord {
                    val calId = input.calendarId ?: "missing"
                    writesTo.add(calId)
                    return MobileCalendarEventRecord("evt-${writesTo.size}", calId, input.title, input.start, input.end)
                }

                override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord = error("unused")

                override fun deleteEvent(eventId: String): Boolean = error("unused")
            }
        return backend to { next -> current = next }
    }

    @Test
    fun duplicateNameCalendarsAndSyncConsequencesAndAmbiguousSelection() =
        runBlocking {
            withTimeout(5_000L) {
                val now = Instant.parse("2026-12-29T10:00:00Z").toEpochMilli()
                val localWork = MobileCalendarInfo("1", 1L, "工作", "", "LOCAL", writable = true, primary = false)
                val syncedWork =
                    MobileCalendarInfo("2", 2L, "工作", "alice@example.com", "com.google", writable = true, primary = false)
                val writesTo = mutableListOf<String>()
                val (calBackend, _) = mutableCalendarBackend(listOf(localWork, syncedWork), writesTo)
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "cal-ask",
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allCalendars = true),
                        confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = false,
                        allowScreenLocked = false,
                        createdAtWallMs = now,
                    ),
                )
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(calBackend),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContacts()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                        locationSource = stubLocation { now },
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { calBackend.listCalendars(false).mapTo(linkedSetOf()) { it.id } },
                        clockWallMs = { now },
                    )
                val req = calReq("cal-dup-1", now)
                val outcome = dispatcher.executeWithDecision(req, screenUnlocked = true, inForeground = true)
                assertTrue(outcome is MobileDispatchOutcome.NeedsConfirmation)
                val needs = outcome as MobileDispatchOutcome.NeedsConfirmation
                val enriched =
                    dispatcher.enrichConfirmationReview(
                        req,
                        needs.decision,
                        confirmedPlan = needs.confirmedPlan,
                        resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                    )
                val review = requireNotNull(enriched.review)
                assertEquals(2, review.calendarTargets.size)
                assertNull(review.preselectedCalendarId)
                assertTrue(review.calendarTargets[0].displayLabel.contains("#1"))
                assertTrue(review.calendarTargets[0].displayLabel.contains("本机日历"))
                assertTrue(review.calendarTargets[0].syncConsequence.contains("仅保存在本机日历"))
                assertTrue(review.calendarTargets[1].displayLabel.contains("#2"))
                assertTrue(review.calendarTargets[1].displayLabel.contains("alice@example.com"))
                assertTrue(review.calendarTargets[1].syncConsequence.contains("同步日历"))

                // Confirming single-resolved target writes exactly to chosen calendar "2"
                val reqSingle = calReq("cal-single-2", now, calendarId = "2")
                val singleOut = dispatcher.executeWithDecision(reqSingle, screenUnlocked = true, inForeground = true)
                val singleNeeds = singleOut as MobileDispatchOutcome.NeedsConfirmation
                val singleEnriched =
                    dispatcher.enrichConfirmationReview(
                        reqSingle,
                        singleNeeds.decision,
                        confirmedPlan = singleNeeds.confirmedPlan,
                        resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                    )
                assertTrue(requireNotNull(singleEnriched.review).details.contains("工作（alice@example.com · #2）"))
                assertTrue(requireNotNull(singleEnriched.review).details.contains("同步日历"))
                val executed =
                    dispatcher.executeConfirmedForegroundOutcome(
                        request = reqSingle,
                        accessRequest = singleNeeds.accessRequest,
                        grant = singleNeeds.decision.grant,
                        confirmedPlan = singleNeeds.confirmedPlan,
                    )
                assertTrue(executed is MobileDispatchOutcome.Executed)
                assertEquals(listOf("2"), writesTo)
            }
        }

    @Test
    fun ambiguousApprovalWithoutChoiceRefusesWithZeroWritesAndStockAutoIsZeroDialogs() =
        runBlocking {
            withTimeout(5_000L) {
                withDashboardTestApi { server, api ->
                    val client = api.mobileConnector("rose")
                    val now = Instant.parse("2026-12-29T10:00:00Z").toEpochMilli()
                    val calA = MobileCalendarInfo("1", 1L, "工作", "", "LOCAL", writable = true, primary = false)
                    val calB = MobileCalendarInfo("2", 2L, "工作", "b@example.com", "com.google", writable = true, primary = false)
                    val writesTo = mutableListOf<String>()
                    val (calBackend, _) = mutableCalendarBackend(listOf(calA, calB), writesTo)
                    val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                    val coord = MobileExecutionCoordinator(store) { now }
                    store.upsert(
                        MobileCapabilityGrant(
                            grantId = "cal-ask",
                            subject = subject,
                            capability = MobileCapability.CALENDAR,
                            allowedOperations = setOf(MobileOperationType.CREATE),
                            dataScope = MobileDataScope(allCalendars = true),
                            confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                            allowBackground = false,
                            allowScreenLocked = false,
                            createdAtWallMs = now,
                        ),
                    )
                    val dispatcher =
                        MobileBackgroundRequestDispatcher(
                            subject = subject,
                            store = store,
                            coordinator = coord,
                            calendarExecutor = MobileCalendarExecutor(calBackend),
                            remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                            contactsExecutor = MobileContactsExecutor(stubContacts()),
                            healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                            locationSource = stubLocation { now },
                            calendarReadPermitted = { true },
                            calendarWritePermitted = { true },
                            contactsReadPermitted = { true },
                            availableCalendarIds = { calBackend.listCalendars(false).mapTo(linkedSetOf()) { it.id } },
                            clockWallMs = { now },
                        )
                    val receipts = MobileReceiptLog(InMemoryPrefs(), "rose")
                    val effects = MobileEffectLedger(fakeContext(), testScope, "rose")
                    val access = PhoneProfileAccess()
                    val posts = AtomicInteger(0)
                    val postStatuses = mutableListOf<String>()
                    val reqNoPick = calReq("cal-nopick", now)
                    val reqAuto = calReq("cal-stock-auto", now, calendarId = "2")
                    val reqById = mapOf(reqNoPick.id to reqNoPick, reqAuto.id to reqAuto)
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse {
                                val reqId =
                                    request.requestUrl
                                        ?.encodedPath
                                        .orEmpty()
                                        .substringAfterLast("/")
                                val orig = reqById[reqId] ?: return MockResponse().setResponseCode(404)
                                val body = JSONObject(request.body.readUtf8())
                                val res = body.getJSONObject("result")
                                posts.incrementAndGet()
                                postStatuses.add(res.getString("status"))
                                val rec =
                                    JSONObject()
                                        .put("id", orig.id)
                                        .put("profile", orig.profile)
                                        .put("device_id", orig.deviceId)
                                        .put("operation", orig.operation)
                                        .put("arguments", orig.arguments)
                                        .put("status", res.getString("status"))
                                        .put("created_at", orig.createdAt)
                                        .put("expires_at", orig.expiresAt)
                                        .put("result", res)
                                return MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody(rec.toString())
                            }
                        }

                    // 1. Approving ambiguous request without selecting a calendar refuses with 0 writes.
                    var choiceCallbacks1 = 0
                    val stepNoPick =
                        executeUnifiedForegroundV2Request(
                            context = fakeContext(),
                            claimed = reqNoPick,
                            task = reqNoPick.toMobileTask(),
                            client = client,
                            binding = binding,
                            receipts = receipts,
                            effects = effects,
                            dispatcher = dispatcher,
                            profile = "rose",
                            access = access,
                            hasActions = true,
                            hasCalendar = false,
                            hasLocation = false,
                            hasActiveSessionCap = false,
                            explicitForegroundCalendarId = null,
                            screenUnlocked = true,
                            liveBindingActive = { true },
                            retainAuthority = {},
                            readAuthority = { null },
                            checkAccess = {},
                            checkProfile = {},
                            verifyRemote = {},
                            deliveryForPayload = { null },
                            beforeDeliverFor = { {} },
                            confirmForegroundAction = null,
                            confirmForegroundActionChoice = { _, enriched ->
                                choiceCallbacks1++
                                val r = requireNotNull(enriched.review)
                                assertEquals(2, r.calendarTargets.size)
                                assertNull(r.preselectedCalendarId)
                                MobileForegroundActionDecision(approved = true, selectedCalendarId = null)
                            },
                            actionStatus = {},
                            rawStatus = {},
                            remainingBatchIds = linkedSetOf(reqNoPick.id),
                            clockWallMs = { now },
                        )
                    assertEquals(ForegroundV2DispatchStep.CONTINUE, stepNoPick)
                    assertEquals(1, choiceCallbacks1)
                    assertTrue(writesTo.isEmpty())
                    assertEquals(listOf("unavailable"), postStatuses)

                    // 2. Grant BOTH writable calendars; explicit calendar_id="2" with AllowAutonomous -> 0 dialogs, writes ONLY "2"!
                    store.revokeSubject(subject, now)
                    store.upsert(
                        MobileCapabilityGrant(
                            grantId = "cal-auto",
                            subject = subject,
                            capability = MobileCapability.CALENDAR,
                            allowedOperations = setOf(MobileOperationType.CREATE),
                            dataScope = MobileDataScope(allCalendars = false, calendarIds = setOf("1", "2")),
                            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                            allowBackground = false,
                            allowScreenLocked = false,
                            createdAtWallMs = now,
                        ),
                    )
                    var dialogShown = 0
                    val stepAuto =
                        executeUnifiedForegroundV2Request(
                            context = fakeContext(),
                            claimed = reqAuto,
                            task = reqAuto.toMobileTask(),
                            client = client,
                            binding = binding,
                            receipts = receipts,
                            effects = effects,
                            dispatcher = dispatcher,
                            profile = "rose",
                            access = access,
                            hasActions = false,
                            hasCalendar = false,
                            hasLocation = false,
                            hasActiveSessionCap = false,
                            explicitForegroundCalendarId = null,
                            screenUnlocked = true,
                            liveBindingActive = { true },
                            retainAuthority = {},
                            readAuthority = { null },
                            checkAccess = {},
                            checkProfile = {},
                            verifyRemote = {},
                            deliveryForPayload = { null },
                            beforeDeliverFor = { {} },
                            confirmForegroundAction = null,
                            confirmForegroundActionChoice = { _, _ ->
                                dialogShown++
                                MobileForegroundActionDecision(approved = false)
                            },
                            actionStatus = {},
                            rawStatus = {},
                            remainingBatchIds = linkedSetOf(reqAuto.id),
                            clockWallMs = { now },
                        )
                    assertEquals(ForegroundV2DispatchStep.CONTINUE, stepAuto)
                    assertEquals(0, dialogShown)
                    assertEquals(listOf("2"), writesTo)
                    assertEquals(listOf("unavailable", "succeeded"), postStatuses)
                }
            }
        }

    @Test
    fun targetDisappearanceFingerprintChangeAndPrimaryFlipNeverFallbackToAnotherCalendar() =
        runBlocking {
            withTimeout(5_000L) {
                val now = Instant.parse("2026-12-29T10:00:00Z").toEpochMilli()
                val calA = MobileCalendarInfo("1", 1L, "主日历A", "same@example.com", "com.google", writable = true, primary = true)
                val calB = MobileCalendarInfo("2", 2L, "日历B", "same@example.com", "com.google", writable = true, primary = false)
                val writesTo = mutableListOf<String>()
                val (calBackend, setCalendars) = mutableCalendarBackend(listOf(calA, calB), writesTo)
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "cal-ask",
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allCalendars = true),
                        confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = false,
                        allowScreenLocked = false,
                        createdAtWallMs = now,
                    ),
                )
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(calBackend),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContacts()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                        locationSource = stubLocation { now },
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { calBackend.listCalendars(false).mapTo(linkedSetOf()) { it.id } },
                        clockWallMs = { now },
                    )

                // A: Pre-selected primary A disappears before commit; only B remains -> refused, 0 writes to B!
                val reqA = calReq("cal-lost-1", now)
                val needsA =
                    dispatcher.executeWithDecision(reqA, screenUnlocked = true, inForeground = true)
                        as MobileDispatchOutcome.NeedsConfirmation
                assertEquals("1", needsA.confirmedPlan?.confirmedCalendarId)
                setCalendars(listOf(calB.copy(primary = true)))
                val outLost =
                    dispatcher.executeConfirmedForegroundOutcome(
                        request = reqA,
                        accessRequest = needsA.accessRequest,
                        grant = needsA.decision.grant,
                        confirmedPlan = needsA.confirmedPlan,
                    )
                assertEquals("unavailable", (outLost as MobileDispatchOutcome.Executed).payload.status)
                assertTrue(writesTo.isEmpty())

                // B: Calendar A's account/sync identity changes (fingerprint mismatch) -> refused, 0 writes!
                setCalendars(listOf(calA, calB))
                val reqFp = calReq("cal-fp-2", now)
                val needsFp =
                    dispatcher.executeWithDecision(reqFp, screenUnlocked = true, inForeground = true)
                        as MobileDispatchOutcome.NeedsConfirmation
                setCalendars(listOf(calA.copy(accountName = "other@example.com"), calB))
                val outFp =
                    dispatcher.executeConfirmedForegroundOutcome(
                        request = reqFp,
                        accessRequest = needsFp.accessRequest,
                        grant = needsFp.decision.grant,
                        confirmedPlan = needsFp.confirmedPlan,
                    )
                assertEquals("unavailable", (outFp as MobileDispatchOutcome.Executed).payload.status)
                assertTrue(writesTo.isEmpty())

                // C: Primary flips from A to B while dialog is open -> approving A STILL writes to A (never switches to B)!
                setCalendars(listOf(calA, calB))
                val reqFlip = calReq("cal-flip-3", now)
                val needsFlip =
                    dispatcher.executeWithDecision(reqFlip, screenUnlocked = true, inForeground = true)
                        as MobileDispatchOutcome.NeedsConfirmation
                setCalendars(listOf(calA.copy(primary = false), calB.copy(primary = true)))
                val outFlip =
                    dispatcher.executeConfirmedForegroundOutcome(
                        request = reqFlip,
                        accessRequest = needsFlip.accessRequest,
                        grant = needsFlip.decision.grant,
                        confirmedPlan = needsFlip.confirmedPlan,
                    )
                assertEquals("succeeded", (outFlip as MobileDispatchOutcome.Executed).payload.status)
                assertEquals(listOf("1"), writesTo)
            }
        }

    private fun alarmDispatcher(
        store: MobileGrantStore,
        coord: MobileExecutionCoordinator,
        wallMs: () -> Long,
        zone: () -> ZoneId = ZoneId::systemDefault,
        rows: () -> JSONObject = { JSONObject().put("alarms", JSONArray()) },
        create: (MobileAction.Alarm) -> JSONObject,
    ) = MobileBackgroundRequestDispatcher(
        subject = subject,
        store = store,
        coordinator = coord,
        calendarExecutor = MobileCalendarExecutor(mutableCalendarBackend(emptyList(), mutableListOf()).first),
        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
        contactsExecutor = MobileContactsExecutor(stubContacts()),
        healthExecutor = MobileHealthConnectExecutor(stubHealth()),
        locationSource = stubLocation(wallMs),
        calendarReadPermitted = { true },
        calendarWritePermitted = { true },
        contactsReadPermitted = { true },
        clockWallMs = wallMs,
        zoneProvider = zone,
        alarmHandler =
            object : MobileAlarmRequestHandler {
                override fun permitted() = true

                override fun listAlarms() = rows()

                override fun createAlarm(action: MobileAction.Alarm): JSONObject = create(action)

                override fun startTimer(action: MobileAction.Timer) = JSONObject()

                override fun cancelAlarm(id: String) = JSONObject().put("cancelled", false)
            },
    )

    @Test
    fun anUnavailableAlarmListCannotBecomeAnEmptyOrIdOnlyConfirmation() {
        val now = 1_800_000_000_000L
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val coord = MobileExecutionCoordinator(store) { now }
        val dispatcher =
            alarmDispatcher(
                store,
                coord,
                { now },
                rows = { throw PreWriteRefusalException(REMINDER_CHECK_UNAVAILABLE) },
                create = { error("unavailable") },
            )
        val decision = MobileGrantDecision.RequireConfirmation(ConfirmationReason.USER_ALWAYS_ASK, null, "核对")
        for (op in listOf("alarms.list", "alarms.cancel")) {
            val args = if (op == "alarms.list") JSONObject() else JSONObject().put("id", UUID.randomUUID().toString())
            val request = calReq(op, now).copy(operation = op, arguments = args)
            assertNull(
                dispatcher
                    .enrichConfirmationReview(
                        request,
                        decision,
                        resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                    ).review,
            )
        }
    }

    @Test
    fun alarmConfirmationKeepsTheOriginalZoneAndExplainsClockChangesOnceAcrossBothEntryPoints() =
        runBlocking {
            withTimeout(5_000L) {
                for (temporary in listOf(true, false)) {
                    for ((clock, local, display) in listOf(
                        Triple("2026-11-01T05:40:00Z", "01:30", "2026-11-01 01:30:00 -05:00"),
                        Triple("2026-03-08T06:00:00Z", "02:30", "2026-03-08 03:00:00 -04:00"),
                        Triple("2026-11-01T05:40:00Z", "2026-11-01T01:30:00-05:00", "2026-11-01 01:30:00 -05:00"),
                    )) {
                        val now = Instant.parse(clock).toEpochMilli()
                        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                        val coord = MobileExecutionCoordinator(store) { now }
                        store.upsert(
                            MobileCapabilityGrant(
                                grantId = "alarm-ask",
                                subject = subject,
                                capability = MobileCapability.REMINDERS,
                                allowedOperations = setOf(MobileOperationType.CREATE),
                                dataScope = MobileDataScope(allReminders = true),
                                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                                allowBackground = false,
                                allowScreenLocked = false,
                                createdAtWallMs = now,
                            ),
                        )
                        if (temporary) {
                            coord.activateSessionScopeCap(
                                subject,
                                MobileSessionScopeCap(
                                    allowedOperations = setOf("alarms.create"),
                                    allowedCapabilities = setOf(MobileCapability.REMINDERS),
                                    requirePerActionConfirmation = true,
                                    allowBackground = false,
                                ),
                                now,
                            )
                        }
                        val explicit = 'T' in local
                        val req =
                            MobileClaimedRequest(
                                id = "alarm-review",
                                profile = "rose",
                                deviceId = binding.id,
                                operation = "alarms.create",
                                arguments = JSONObject().put(if (explicit) "at" else "time", local),
                                status = "running",
                                createdAt = now / 1000.0,
                                expiresAt = now / 1000.0 + 35.0,
                                lease = "d".repeat(32),
                                claimedAt = now / 1000.0,
                            )
                        var zone = ZoneId.of("America/New_York")
                        val writes = mutableListOf<Instant>()
                        val dispatcher =
                            alarmDispatcher(store, coord, { now }, { zone }) { alarm ->
                                writes += alarm.whenDue
                                JSONObject().put("id", "once").put("label", alarm.label)
                            }
                        val needs =
                            dispatcher.executeWithDecision(req, screenUnlocked = true, inForeground = true)
                                as MobileDispatchOutcome.NeedsConfirmation
                        val plan = requireNotNull(needs.confirmedPlan)
                        if (!explicit) zone = ZoneId.of("Asia/Shanghai")
                        val enriched =
                            dispatcher.enrichConfirmationReview(
                                req,
                                needs.decision,
                                confirmedPlan = plan,
                                resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                            )
                        val details = requireNotNull(enriched.review).details
                        assertTrue(details, display in details)
                        assertTrue(details, "单次提醒" in details)
                        if (temporary) {
                            assertEquals(ConfirmationReason.USER_ALWAYS_ASK, enriched.reason)
                            assertTrue(details, "当前会话要求逐次确认" in details)
                        }
                        if (explicit) {
                            assertFalse(details, "夏令时" in details)
                        } else {
                            val why = requireNotNull(needs.accessRequest.substantiveAmbiguity)
                            assertTrue(details, why in details)
                            assertEquals(details.indexOf(why), details.lastIndexOf(why))
                            assertTrue(details, "时区 · America/New_York" in details)
                            if (!temporary) assertEquals(ConfirmationReason.SUBSTANTIVE_AMBIGUITY, enriched.reason)
                        }
                        assertTrue(writes.isEmpty())
                        val result =
                            dispatcher.executeConfirmedForegroundOutcome(
                                request = req,
                                accessRequest = needs.accessRequest,
                                grant = needs.decision.grant,
                                confirmedPlan = plan,
                                expectedSubjectGeneration = needs.expectedSubjectGeneration,
                                expectedCapabilityGeneration = needs.expectedCapabilityGeneration,
                            )
                        assertEquals("succeeded", (result as MobileDispatchOutcome.Executed).payload.status)
                        val expected = if (local == "02:30") "2026-03-08T07:00:00Z" else "2026-11-01T06:30:00Z"
                        assertEquals(listOf(Instant.parse(expected)), writes)
                    }
                }
            }
        }

    @Test
    fun weeklyAlarmUsesChineseWeekdaysAndFixedPlanAcrossClockBoundary() =
        runBlocking {
            withTimeout(5_000L) {
                val zone = ZoneId.systemDefault()
                val monBefore =
                    java.time.LocalDate
                        .of(2026, 12, 28)
                        .atTime(6, 59, 59)
                        .atZone(zone)
                var now = monBefore.toInstant().toEpochMilli() // Monday 06:59:59 local
                assertFalse(MobileActionScope().label.contains("单次"))

                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "rem-ask",
                        subject = subject,
                        capability = MobileCapability.REMINDERS,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allReminders = true),
                        confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = false,
                        allowScreenLocked = false,
                        createdAtWallMs = now,
                    ),
                )
                var created = 0
                val dispatcher =
                    alarmDispatcher(store, coord, { now }) { action ->
                        created++
                        JSONObject().put("id", "wk-$created").put("label", action.label)
                    }
                val req =
                    MobileClaimedRequest(
                        id = "wk-alarm-1",
                        profile = "rose",
                        deviceId = binding.id,
                        operation = "alarms.create",
                        arguments =
                            JSONObject()
                                .put("label", "晨跑")
                                .put("time", "07:00")
                                .put("weekdays", JSONArray(listOf("friday", "monday", "wednesday"))),
                        status = "running",
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 35.0,
                        lease = "d".repeat(32),
                        claimedAt = now / 1000.0,
                    )
                val needs =
                    dispatcher.executeWithDecision(req, screenUnlocked = true, inForeground = true)
                        as MobileDispatchOutcome.NeedsConfirmation
                // Advance past 07:00 before enriching review; MUST still display pinned Monday 2026-12-28 07:00!
                now = monBefore.toInstant().plusSeconds(2).toEpochMilli()
                val enriched =
                    dispatcher.enrichConfirmationReview(
                        req,
                        needs.decision,
                        zone = zone,
                        confirmedPlan = needs.confirmedPlan,
                        resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                    )
                val review = requireNotNull(enriched.review)
                assertEquals("设置重复定时提醒？", review.title)
                assertTrue(review.details.contains("每周一、周三、周五"))
                assertFalse(review.details.lowercase().contains("monday"))
                assertFalse(review.details.lowercase().contains("wednesday"))
                assertFalse(review.details.lowercase().contains("friday"))
                assertTrue(review.details.contains("本应用通知"))
                assertTrue(review.details.contains("2026-12-28 07:00:00"))

                // Executing the pinned plan after 07:00:01 refuses past-due without silently shifting to Wednesday!
                val execOut =
                    dispatcher.executeConfirmedForegroundOutcome(
                        request = req,
                        accessRequest = needs.accessRequest,
                        grant = needs.decision.grant,
                        confirmedPlan = needs.confirmedPlan,
                    )
                assertEquals("unavailable", (execOut as MobileDispatchOutcome.Executed).payload.status)
                assertEquals(0, created)
            }
        }

    @Test
    fun recurringCancelPresentationWarnsWholeGroupAndHidesTitleWhenUnverified() {
        val secretLabel = "私密复查提醒标题XYZ"
        val id = UUID.randomUUID().toString()
        val now = Instant.parse("2026-12-28T06:00:00Z").toEpochMilli()
        val recurring =
            MobileReminder(
                owner = "a".repeat(64),
                id = id,
                label = secretLabel,
                alarm = true,
                due = now + 3_600_000L,
                boot = 1,
                profile = "rose",
                weekdays = setOf("friday", "monday", "wednesday"),
                localTime = "07:00",
                zoneId = "UTC",
            )
        val revealed = recurring.cancelPresentation(revealed = true, zone = ZoneId.of("UTC"), now = now, elapsed = 0L)
        assertEquals("取消整组重复提醒", revealed.buttonLabel)
        assertEquals("取消整组重复提醒？", revealed.dialogTitle)
        assertTrue(revealed.rowText.contains(secretLabel))
        assertTrue(revealed.dialogImpact.contains("每周一、周三、周五"))
        assertTrue(revealed.dialogImpact.contains("整组取消"))
        assertTrue(revealed.dialogImpact.contains("无法仅跳过其中一次"))

        val hidden = recurring.cancelPresentation(revealed = false, zone = ZoneId.of("UTC"), now = now, elapsed = 0L)
        assertEquals("取消整组重复提醒", hidden.buttonLabel)
        assertEquals("取消整组重复提醒？", hidden.dialogTitle)
        assertFalse(hidden.rowText.contains(secretLabel))
        assertFalse(hidden.dialogImpact.contains(secretLabel))
        assertFalse(hidden.dialogTitle.contains(secretLabel))
        assertTrue(hidden.dialogImpact.contains("整组重复提醒"))
        assertTrue(hidden.dialogImpact.contains("无法仅跳过其中一次"))

        val single =
            MobileReminder(
                owner = "a".repeat(64),
                id = UUID.randomUUID().toString(),
                label = secretLabel,
                alarm = true,
                due = now + 3_600_000L,
                boot = 1,
                profile = "rose",
            )
        val singleHidden = single.cancelPresentation(revealed = false, zone = ZoneId.of("UTC"), now = now, elapsed = 0L)
        assertEquals("取消这条提醒", singleHidden.buttonLabel)
        assertEquals("取消这条提醒？", singleHidden.dialogTitle)
        assertFalse(singleHidden.rowText.contains(secretLabel))
        assertFalse(singleHidden.dialogImpact.contains(secretLabel))

        val cancelReview =
            MobileScopedAction.AlarmCancel(id).review(
                zone = ZoneId.of("UTC"),
                deadline = now + 30_000L,
                reason = ConfirmationReason.USER_ALWAYS_ASK,
                reasonDetail = "需确认",
                existing = "晨跑 · 2026-12-28 07:00 Z · 每周一、周三、周五（取消将停用整组重复提醒）",
                existingWeekdays = listOf("monday", "wednesday", "friday"),
                resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
            )
        assertEquals("取消整组重复提醒？", cancelReview.title)
        assertNotNull(cancelReview.details)
    }

    @Test
    fun conflictPathUnavailableTargetFailsClosedWithoutDialog() =
        runBlocking {
            withTimeout(5_000L) {
                val now = Instant.parse("2026-12-29T10:00:00Z").toEpochMilli()
                val calA = MobileCalendarInfo("cal-A", 1L, "工作", "a@example.com", "com.google", writable = true, primary = true)
                val calB = MobileCalendarInfo("cal-B", 2L, "个人", "b@example.com", "com.google", writable = true, primary = false)
                val writesTo = mutableListOf<String>()
                val (calBackend, setCalendars) = mutableCalendarBackend(listOf(calA, calB), writesTo)
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(calBackend),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContacts()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                        locationSource = stubLocation { now },
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { calBackend.listCalendars(false).mapTo(linkedSetOf()) { it.id } },
                        clockWallMs = { now },
                    )

                // (a) Non-allCalendars auto-grant scoped to cal-A + explicit foreground cal-B -> Denied (scope mismatch, 0 writes)
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "cal-a-auto",
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allCalendars = false, calendarIds = setOf("cal-A")),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = false,
                        allowScreenLocked = false,
                        createdAtWallMs = now,
                    ),
                )
                val reqMismatch = calReq("conflict-unavail-a", now)
                val outMismatch =
                    dispatcher.executeWithDecision(
                        request = reqMismatch,
                        screenUnlocked = true,
                        inForeground = true,
                        explicitForegroundCalendarId = "cal-B",
                    )
                assertTrue(outMismatch is MobileDispatchOutcome.Denied)
                val mismatchError = (outMismatch as MobileDispatchOutcome.Denied).payload.error.orEmpty()
                assertTrue(mismatchError.contains("不在自动授权范围"))
                assertTrue(writesTo.isEmpty())

                // (b) allCalendars auto-grant + deleted/unavailable explicit foreground calendar -> Denied (0 writes)
                store.revokeSubject(subject, now)
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "cal-all-auto",
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allCalendars = true),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = false,
                        allowScreenLocked = false,
                        createdAtWallMs = now,
                    ),
                )
                setCalendars(listOf(calA))
                val reqDeleted = calReq("conflict-unavail-b", now)
                val outDeleted =
                    dispatcher.executeWithDecision(
                        request = reqDeleted,
                        screenUnlocked = true,
                        inForeground = true,
                        explicitForegroundCalendarId = "cal-deleted",
                    )
                assertTrue(outDeleted is MobileDispatchOutcome.Denied)
                assertTrue(writesTo.isEmpty())
            }
        }

    @Test
    fun rejectDoesNotLeakLocalAccountOrCalendarTitleToServer() =
        runBlocking {
            withTimeout(5_000L) {
                withDashboardTestApi { server, api ->
                    val client = api.mobileConnector("rose")
                    val now = Instant.parse("2026-12-29T10:00:00Z").toEpochMilli()
                    val synced =
                        MobileCalendarInfo("cal-pii", 10L, "私密工作表", "alice.secret@example.com", "com.google", writable = true)
                    val writesTo = mutableListOf<String>()
                    val (calBackend, _) = mutableCalendarBackend(listOf(synced), writesTo)
                    val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                    val coord = MobileExecutionCoordinator(store) { now }
                    store.upsert(
                        MobileCapabilityGrant(
                            grantId = "cal-ask-pii",
                            subject = subject,
                            capability = MobileCapability.CALENDAR,
                            allowedOperations = setOf(MobileOperationType.CREATE),
                            dataScope = MobileDataScope(allCalendars = true),
                            confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                            allowBackground = false,
                            allowScreenLocked = false,
                            createdAtWallMs = now,
                        ),
                    )
                    val req = calReq("cal-reject-pii", now)
                    var postedError: String? = null
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse {
                                val body = JSONObject(request.body.readUtf8())
                                val res = body.getJSONObject("result")
                                postedError = res.optString("error")
                                val rec =
                                    JSONObject()
                                        .put("id", req.id)
                                        .put("profile", req.profile)
                                        .put("device_id", req.deviceId)
                                        .put("operation", req.operation)
                                        .put("arguments", req.arguments)
                                        .put("status", res.getString("status"))
                                        .put("created_at", req.createdAt)
                                        .put("expires_at", req.expiresAt)
                                        .put("result", res)
                                return MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody(rec.toString())
                            }
                        }
                    val dispatcher =
                        MobileBackgroundRequestDispatcher(
                            subject = subject,
                            store = store,
                            coordinator = coord,
                            calendarExecutor = MobileCalendarExecutor(calBackend),
                            remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                            contactsExecutor = MobileContactsExecutor(stubContacts()),
                            healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                            locationSource = stubLocation { now },
                            calendarReadPermitted = { true },
                            calendarWritePermitted = { true },
                            contactsReadPermitted = { true },
                            availableCalendarIds = { calBackend.listCalendars(false).mapTo(linkedSetOf()) { it.id } },
                            clockWallMs = { now },
                        )
                    val step =
                        executeUnifiedForegroundV2Request(
                            context = fakeContext(),
                            claimed = req,
                            task = req.toMobileTask(),
                            client = client,
                            binding = binding,
                            receipts = MobileReceiptLog(InMemoryPrefs(), "rose"),
                            effects = MobileEffectLedger(fakeContext(), testScope, "rose"),
                            dispatcher = dispatcher,
                            profile = "rose",
                            access = PhoneProfileAccess(),
                            hasActions = true,
                            hasCalendar = false,
                            hasLocation = false,
                            hasActiveSessionCap = false,
                            explicitForegroundCalendarId = null,
                            screenUnlocked = true,
                            liveBindingActive = { true },
                            retainAuthority = {},
                            readAuthority = { null },
                            checkAccess = {},
                            checkProfile = {},
                            verifyRemote = {},
                            deliveryForPayload = { null },
                            beforeDeliverFor = { {} },
                            confirmForegroundAction = null,
                            confirmForegroundActionChoice = { _, enriched ->
                                assertTrue(requireNotNull(enriched.review).details.contains("alice.secret@example.com"))
                                MobileForegroundActionDecision(approved = false)
                            },
                            actionStatus = {},
                            rawStatus = {},
                            remainingBatchIds = linkedSetOf(req.id),
                            clockWallMs = { now },
                        )
                    assertEquals(ForegroundV2DispatchStep.CONTINUE, step)
                    assertTrue(writesTo.isEmpty())
                    val err = requireNotNull(postedError)
                    assertFalse(err.contains("alice.secret@example.com"))
                    assertFalse(err.contains("私密工作表"))
                    assertFalse(err.contains("同步日历"))
                }
            }
        }

    @Test
    fun autoGrantPinsFirstValidTargetRejectsCrossAccountPrimaryAndHandlesEmptyWritable() =
        runBlocking {
            withTimeout(5_000L) {
                val now = Instant.parse("2026-12-29T10:00:00Z").toEpochMilli()
                val calA = MobileCalendarInfo("A", 1L, "A", "a@example.com", "com.google", writable = true, primary = true)
                val calB = MobileCalendarInfo("B", 2L, "B", "b@example.com", "com.google", writable = true, primary = true)
                val writesTo = mutableListOf<String>()
                var currentCalendars = listOf(calA)
                val backend =
                    object : CalendarProviderBackend {
                        override fun hasReadPermission() = true

                        override fun hasWritePermission() = true

                        override fun listCalendars(includeReadOnly: Boolean) = currentCalendars

                        override fun queryEvents(
                            calendarIds: Set<String>,
                            start: Instant,
                            end: Instant,
                            zone: ZoneId,
                        ) = emptyList<MobileCalendarEventRecord>()

                        override fun getEventById(eventId: String): MobileCalendarEventRecord? = null

                        override fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord {
                            val id = input.calendarId ?: "missing"
                            writesTo.add(id)
                            return MobileCalendarEventRecord("evt-${writesTo.size}", id, input.title, input.start, input.end)
                        }

                        override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord = error("unused")

                        override fun deleteEvent(eventId: String): Boolean = error("unused")
                    }
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "cal-all-auto",
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allCalendars = true),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = false,
                        allowScreenLocked = false,
                        createdAtWallMs = now,
                    ),
                )
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(backend),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContacts()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                        locationSource = stubLocation { now },
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { currentCalendars.mapTo(linkedSetOf()) { it.id } },
                        clockWallMs = { now },
                    )

                // 1. Cross-account primary MUST return Ambiguous(defaultTarget = null) -> NeedsConfirmation in foreground!
                currentCalendars = listOf(calA.copy(primary = true), calB.copy(primary = false))
                val preCross =
                    MobileCalendarExecutor(backend).preflightCreateTarget(
                        JSONObject(),
                        writableCalendarIds = setOf("A", "B"),
                    )
                assertTrue(preCross is MobileCalendarTargetPreflight.Ambiguous)
                assertNull((preCross as MobileCalendarTargetPreflight.Ambiguous).defaultTarget)
                val crossOutcome = dispatcher.executeWithDecision(calReq("cross-1", now), screenUnlocked = true, inForeground = true)
                assertTrue(crossOutcome is MobileDispatchOutcome.NeedsConfirmation)
                assertNull((crossOutcome as MobileDispatchOutcome.NeedsConfirmation).confirmedPlan?.confirmedCalendarId)

                // 2. Auto-grant preflight pins A; B becoming unique primary before commit MUST still write A (0 dialogs)!
                var available = setOf("A")
                val raceDispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor =
                            MobileCalendarExecutor(
                                object : CalendarProviderBackend by backend {
                                    override fun createEvent(
                                        input: MobileCalendarCreateInput,
                                        beforeCommit: () -> Unit,
                                        onCommitted: () -> Unit,
                                    ): MobileCalendarEventRecord {
                                        currentCalendars = listOf(calA.copy(primary = false), calB.copy(primary = true))
                                        available = setOf("A", "B")
                                        beforeCommit()
                                        val created = createEvent(input)
                                        onCommitted()
                                        return created
                                    }
                                },
                            ),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContacts()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                        locationSource = stubLocation { now },
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { available },
                        clockWallMs = { now },
                    )
                currentCalendars = listOf(calA)
                available = setOf("A")
                val autoOut = raceDispatcher.executeWithDecision(calReq("pin-a-1", now), screenUnlocked = true, inForeground = true)
                assertTrue(autoOut is MobileDispatchOutcome.Executed)
                assertEquals("succeeded", (autoOut as MobileDispatchOutcome.Executed).payload.status)
                assertEquals(listOf("A"), writesTo)

                // 3. Empty writable calendars returns unavailable (Denied), NOT failed!
                currentCalendars = emptyList()
                val emptyOut = dispatcher.executeWithDecision(calReq("empty-cal", now), screenUnlocked = true, inForeground = true)
                assertTrue(emptyOut is MobileDispatchOutcome.Denied)
                assertEquals("unavailable", (emptyOut as MobileDispatchOutcome.Denied).payload.status)
            }
        }

    @Test
    fun unifiedCalendarCreateParserAcceptsLongTitleMicrosecondsScalarReminderAndRejectsInvalidBeforePrompt() =
        runBlocking {
            withTimeout(5_000L) {
                val now = Instant.parse("2026-12-29T10:00:00Z").toEpochMilli()
                val calA = MobileCalendarInfo("A", 1L, "工作", "a@example.com", "com.google", writable = true)
                val writesTo = mutableListOf<String>()
                val (calBackend, _) = mutableCalendarBackend(listOf(calA), writesTo)
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "cal-ask-u",
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allCalendars = true),
                        confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = false,
                        allowScreenLocked = false,
                        createdAtWallMs = now,
                    ),
                )
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(calBackend),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContacts()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                        locationSource = stubLocation { now },
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { setOf("A") },
                        clockWallMs = { now },
                    )
                val longTitle = "项".repeat(501)
                val reqValid =
                    MobileClaimedRequest(
                        id = "cal-501-micro",
                        profile = "rose",
                        deviceId = binding.id,
                        operation = "calendar.create",
                        arguments =
                            JSONObject()
                                .put("title", longTitle)
                                .put("start", "2026-12-30T10:00:00.123456Z")
                                .put("end", "2026-12-30T11:00:00.123456Z"),
                        status = "running",
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 35.0,
                        lease = "e".repeat(32),
                        claimedAt = now / 1000.0,
                    )
                val needs =
                    dispatcher.executeWithDecision(reqValid, screenUnlocked = true, inForeground = true)
                        as MobileDispatchOutcome.NeedsConfirmation
                val enriched =
                    dispatcher.enrichConfirmationReview(
                        reqValid,
                        needs.decision,
                        confirmedPlan = needs.confirmedPlan,
                        resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                    )
                val details = requireNotNull(enriched.review).details
                assertTrue(details.contains(longTitle))
                val okOut =
                    dispatcher.executeConfirmedForegroundOutcome(
                        request = reqValid,
                        accessRequest = needs.accessRequest,
                        grant = needs.decision.grant,
                        confirmedPlan = needs.confirmedPlan,
                    )
                assertEquals("succeeded", (okOut as MobileDispatchOutcome.Executed).payload.status)
                assertEquals(listOf("A"), writesTo)

                // Invalid reminder_minutes = true -> refused BEFORE confirmation prompt (0 writes)!
                val reqBad =
                    reqValid.copy(
                        id = "cal-bad-rem",
                        arguments =
                            JSONObject(reqValid.arguments.toString()).put("reminder_minutes", true),
                    )
                val badOut = dispatcher.executeWithDecision(reqBad, screenUnlocked = true, inForeground = true)
                assertTrue(badOut is MobileDispatchOutcome.Executed)
                assertEquals("failed", (badOut as MobileDispatchOutcome.Executed).payload.status)
                assertEquals(1, writesTo.size)
            }
        }

    @Test
    fun activeSessionCapBOverridesAutoAWithOneConfirmAndNoFallback() =
        runBlocking {
            withTimeout(5_000L) {
                val now = Instant.parse("2026-12-29T10:00:00Z").toEpochMilli()
                val calA = MobileCalendarInfo("cal-A", 1L, "A", "a@example.com", "local", writable = true, primary = true)
                val calB = MobileCalendarInfo("cal-B", 2L, "B", "b@example.com", "local", writable = true, primary = false)
                val writesTo = mutableListOf<String>()
                val (calBackend, setCalendars) = mutableCalendarBackend(listOf(calA, calB), writesTo)
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "cal-auto-a",
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allCalendars = false, calendarIds = setOf("cal-A")),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = false,
                        allowScreenLocked = false,
                        createdAtWallMs = now,
                    ),
                )
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(calBackend),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContacts()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                        locationSource = stubLocation { now },
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { calBackend.listCalendars(false).mapTo(linkedSetOf()) { it.id } },
                        clockWallMs = { now },
                    )
                val capB =
                    coord.activateSessionScopeCap(
                        subject,
                        MobileSessionScopeCap(
                            allowedOperations = setOf("calendar.create"),
                            allowedCapabilities = setOf(MobileCapability.CALENDAR),
                            allowedCalendarIds = setOf("cal-B"),
                            calendarAlias = "alias-b",
                            calendarLabel = "B",
                            requirePerActionConfirmation = true,
                            allowBackground = false,
                        ),
                        now,
                    )

                // Omitted calendar_id & alias-b each confirm ONCE and write ONLY cal-B
                val reqOmitted = calReq("cap-b-omit", now)
                val ask1 =
                    dispatcher.executeWithDecision(reqOmitted, screenUnlocked = true, inForeground = true)
                        as MobileDispatchOutcome.NeedsConfirmation
                val exec1 =
                    dispatcher.executeConfirmedForegroundOutcome(
                        reqOmitted,
                        ask1.accessRequest,
                        ask1.decision.grant,
                        confirmedPlan = ask1.confirmedPlan,
                    )
                assertEquals("succeeded", (exec1 as MobileDispatchOutcome.Executed).payload.status)

                val reqAlias = calReq("cap-b-alias", now, calendarId = "alias-b")
                val ask2 =
                    dispatcher.executeWithDecision(reqAlias, screenUnlocked = true, inForeground = true)
                        as MobileDispatchOutcome.NeedsConfirmation
                val exec2 =
                    dispatcher.executeConfirmedForegroundOutcome(
                        reqAlias,
                        ask2.accessRequest,
                        ask2.decision.grant,
                        confirmedPlan = ask2.confirmedPlan,
                    )
                assertEquals("succeeded", (exec2 as MobileDispatchOutcome.Executed).payload.status)
                assertEquals(listOf("cal-B", "cal-B"), writesTo)

                // If cal-B disappears, NEVER falls back to cal-A!
                setCalendars(listOf(calA))
                val lostOut = dispatcher.executeWithDecision(calReq("cap-b-lost", now), screenUnlocked = true, inForeground = true)
                assertTrue(lostOut is MobileDispatchOutcome.Denied)
                assertEquals(listOf("cal-B", "cal-B"), writesTo)

                // Without B session cap, cal-A runs autonomously with 0 dialogs!
                coord.clearSessionScopeCap(subject, capB.generation, now)
                val autoA = dispatcher.executeWithDecision(calReq("no-cap-a", now), screenUnlocked = true, inForeground = true)
                assertTrue(autoA is MobileDispatchOutcome.Executed)
                assertEquals(listOf("cal-B", "cal-B", "cal-A"), writesTo)
            }
        }
}
