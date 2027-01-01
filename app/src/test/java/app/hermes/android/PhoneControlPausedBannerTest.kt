package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneControlPausedBannerTest {
    private val expectedReasons =
        mapOf(
            GuidePauseReason.Manual to Triple("已手动暂停", "Paused manually", "تم الإيقاف يدويًا"),
            GuidePauseReason.UserTouch to Triple("检测到你的触碰", "Touch detected", "تم اكتشاف لمسك"),
            GuidePauseReason.UserInteraction to Triple("检测到页面操作", "Interaction detected", "تم رصد تفاعل على الشاشة"),
            GuidePauseReason.GestureCancelled to Triple("手势已被打断", "Gesture interrupted", "تمت مقاطعة الإيماءة"),
        )

    private val expectedResume =
        mapOf(
            HermesLocale.ZH_CN to "继续操作",
            HermesLocale.EN to "Resume",
            HermesLocale.AR to "متابعة",
        )

    private val expectedStop =
        mapOf(
            HermesLocale.ZH_CN to "停止",
            HermesLocale.EN to "Stop",
            HermesLocale.AR to "إيقاف",
        )

    private val bannerKeys =
        listOf(
            R.string.parity_phone_control_paused_title to "PHONE_CONTROL_PAUSED_TITLE",
            R.string.parity_phone_control_paused_banner to "PHONE_CONTROL_PAUSED_BANNER",
            R.string.parity_phone_control_resume to "PHONE_CONTROL_RESUME",
            R.string.parity_phone_control_stop to "PHONE_CONTROL_STOP",
            R.string.parity_phone_control_pause_reason_manual to "PHONE_CONTROL_PAUSE_REASON_MANUAL",
            R.string.parity_phone_control_pause_reason_user_touch to "PHONE_CONTROL_PAUSE_REASON_USER_TOUCH",
            R.string.parity_phone_control_pause_reason_user_interaction to "PHONE_CONTROL_PAUSE_REASON_USER_INTERACTION",
            R.string.parity_phone_control_pause_reason_gesture_cancelled to "PHONE_CONTROL_PAUSE_REASON_GESTURE_CANCELLED",
        )

    @Test
    fun staleGuideTokenIsRejectedByIdentity() {
        val taskA = Any()
        val taskB = Any()
        assertTrue(matchesGuideToken(currentToken = taskA, expectedToken = taskA))
        assertFalse(matchesGuideToken(currentToken = taskB, expectedToken = taskA))
        assertFalse(matchesGuideToken(currentToken = null, expectedToken = taskA))
        assertTrue(matchesGuideToken(currentToken = taskA, expectedToken = null))
        assertTrue(matchesGuideToken(currentToken = null, expectedToken = null))

        // Referential identity only: distinct String instances with equal contents must not match.
        val tokenA = String(charArrayOf('s', '1'))
        val tokenB = String(charArrayOf('s', '1'))
        assertFalse(matchesGuideToken(currentToken = tokenB, expectedToken = tokenA))
        assertTrue(matchesGuideToken(currentToken = tokenA, expectedToken = tokenA))
    }

    @Test
    fun pauseEpochTicketRejectsStaleEpochsReplacedTokensAndUnpausedState() {
        val taskA = Any()
        val taskB = Any()

        // Pause #1 (epoch 1) accepts only matching session token and epoch 1.
        assertTrue(
            matchesGuidePauseTicket(
                currentToken = taskA,
                currentPaused = true,
                currentPauseEpoch = 1L,
                expectedToken = taskA,
                expectedPauseEpoch = 1L,
            ),
        )
        assertFalse(
            matchesGuidePauseTicket(
                currentToken = taskA,
                currentPaused = true,
                currentPauseEpoch = 1L,
                expectedToken = taskA,
                expectedPauseEpoch = 0L,
            ),
        )

        // Resumed (unpaused, epoch reset to 0) rejects stale pause-#1 ticket and epoch 0.
        assertFalse(
            matchesGuidePauseTicket(
                currentToken = taskA,
                currentPaused = false,
                currentPauseEpoch = 0L,
                expectedToken = taskA,
                expectedPauseEpoch = 1L,
            ),
        )
        assertFalse(
            matchesGuidePauseTicket(
                currentToken = taskA,
                currentPaused = false,
                currentPauseEpoch = 0L,
                expectedToken = taskA,
                expectedPauseEpoch = 0L,
            ),
        )

        // Pause #2 (same session token taskA, epoch 2) rejects stale pause-#1 ticket.
        assertFalse(
            matchesGuidePauseTicket(
                currentToken = taskA,
                currentPaused = true,
                currentPauseEpoch = 2L,
                expectedToken = taskA,
                expectedPauseEpoch = 1L,
            ),
        )
        assertTrue(
            matchesGuidePauseTicket(
                currentToken = taskA,
                currentPaused = true,
                currentPauseEpoch = 2L,
                expectedToken = taskA,
                expectedPauseEpoch = 2L,
            ),
        )

        // Replaced session token taskB rejects stale taskA ticket even with identical pause epoch.
        assertFalse(
            matchesGuidePauseTicket(
                currentToken = taskB,
                currentPaused = true,
                currentPauseEpoch = 2L,
                expectedToken = taskA,
                expectedPauseEpoch = 2L,
            ),
        )
        assertFalse(
            matchesGuidePauseTicket(
                currentToken = taskB,
                currentPaused = true,
                currentPauseEpoch = 2L,
                expectedToken = taskA,
                expectedPauseEpoch = null,
            ),
        )
        assertTrue(
            matchesGuidePauseTicket(
                currentToken = taskB,
                currentPaused = true,
                currentPauseEpoch = 2L,
                expectedToken = null,
                expectedPauseEpoch = 2L,
            ),
        )

        // Referential identity only for session tokens.
        val tokenA = String(charArrayOf('s', '1'))
        val tokenB = String(charArrayOf('s', '1'))
        assertFalse(
            matchesGuidePauseTicket(
                currentToken = tokenB,
                currentPaused = true,
                currentPauseEpoch = 3L,
                expectedToken = tokenA,
                expectedPauseEpoch = 3L,
            ),
        )

        // Global 0-arg fallback (null, null) stays permissive at the ticket layer.
        assertTrue(
            matchesGuidePauseTicket(
                currentToken = taskB,
                currentPaused = false,
                currentPauseEpoch = 0L,
                expectedToken = null,
                expectedPauseEpoch = null,
            ),
        )
        assertTrue(
            matchesGuidePauseTicket(
                currentToken = null,
                currentPaused = false,
                currentPauseEpoch = 0L,
                expectedToken = null,
                expectedPauseEpoch = null,
            ),
        )
    }

    @Test
    fun pausedBarScopeLabelShowsControlledBotOnlyWhenScopeDiffers() {
        assertNull(
            resolvePausedBarScopeLabel(
                guideProfile = "default",
                guideDisplayName = "Main",
                currentChatProfile = "default",
            ),
        )
        assertNull(
            resolvePausedBarScopeLabel(
                guideProfile = " ops ",
                guideDisplayName = "Ops Bot",
                currentChatProfile = "ops",
            ),
        )
        assertNull(
            resolvePausedBarScopeLabel(
                guideProfile = "default",
                guideDisplayName = "Main",
                currentChatProfile = "default",
                guideAccountIdentity = "acct-a",
                currentAccountIdentity = "acct-a",
                guideOriginLabel = "server-a.example.com",
            ),
        )
        assertEquals(
            "Ops Bot",
            resolvePausedBarScopeLabel(
                guideProfile = "ops",
                guideDisplayName = " Ops Bot ",
                currentChatProfile = "default",
                guideAccountIdentity = "acct-a",
                currentAccountIdentity = "acct-a",
                guideOriginLabel = "server-a.example.com",
            ),
        )
        assertEquals(
            "Ops Bot",
            resolvePausedBarScopeLabel(
                guideProfile = "ops",
                guideDisplayName = "Ops Bot",
                currentChatProfile = null,
            ),
        )
        assertNull(
            resolvePausedBarScopeLabel(
                guideProfile = "ops",
                guideDisplayName = "   ",
                currentChatProfile = "default",
            ),
        )
        assertNull(
            resolvePausedBarScopeLabel(
                guideProfile = "",
                guideDisplayName = "Ops Bot",
                currentChatProfile = "default",
            ),
        )
    }

    @Test
    fun pausedBarScopeLabelDisambiguatesSameBotAcrossDifferentServers() {
        assertEquals(
            "default · server-b.example.com",
            resolvePausedBarScopeLabel(
                guideProfile = "default",
                guideDisplayName = "default",
                currentChatProfile = "default",
                guideAccountIdentity = "acct-b",
                currentAccountIdentity = "acct-a",
                guideOriginLabel = "server-b.example.com",
            ),
        )
        assertEquals(
            "Main · This phone",
            resolvePausedBarScopeLabel(
                guideProfile = "default",
                guideDisplayName = "Main",
                currentChatProfile = "default",
                guideAccountIdentity = "acct-local",
                currentAccountIdentity = "acct-remote",
                guideOriginLabel = "This phone",
            ),
        )
        assertEquals(
            "Main · 本机",
            resolvePausedBarScopeLabel(
                guideProfile = "default",
                guideDisplayName = "Main",
                currentChatProfile = "default",
                guideAccountIdentity = "acct-local",
                currentAccountIdentity = "acct-remote",
                guideOriginLabel = "本机",
            ),
        )
        assertEquals(
            "Main",
            resolvePausedBarScopeLabel(
                guideProfile = "default",
                guideDisplayName = "Main",
                currentChatProfile = "default",
                guideAccountIdentity = "acct-b",
                currentAccountIdentity = "acct-a",
                guideOriginLabel = null,
            ),
        )
        assertEquals(
            "Main · server-b.example.com",
            resolvePausedBarScopeLabel(
                guideProfile = "default",
                guideDisplayName = "Main",
                currentChatProfile = "default",
                guideAccountIdentity = "acct-b",
                currentAccountIdentity = null,
                guideOriginLabel = " server-b.example.com ",
            ),
        )
    }

    @Test
    fun sanitizeGuideOriginLabelStripsCredentialsPathsAndRejectsMalformed() {
        assertEquals(
            "hermes.example.com:8443",
            sanitizeGuideOriginLabel("https://user:secret@Hermes.Example.COM:8443/api/v1?token=abc#frag"),
        )
        assertEquals(
            "hermes.example.com",
            sanitizeGuideOriginLabel("https://token@hermes.example.com:443/api?key=xyz"),
        )
        assertEquals(
            "hermes.example.com",
            sanitizeGuideOriginLabel("http://hermes.example.com:80/api"),
        )
        assertEquals(
            "hermes.example.com",
            sanitizeGuideOriginLabel("wss://user:pass@hermes.example.com:443/ws?token=1"),
        )
        assertEquals(
            "hermes.example.com:9443",
            sanitizeGuideOriginLabel("ws://hermes.example.com:9443/ws"),
        )
        assertEquals(
            "127.0.0.1:8642",
            sanitizeGuideOriginLabel("http://127.0.0.1:8642/api?secret=1"),
        )
        assertEquals(
            "[::1]:8443",
            sanitizeGuideOriginLabel("https://[::1]:8443/api"),
        )
        assertEquals(
            "[::1]",
            sanitizeGuideOriginLabel("https://[::1]/api"),
        )
        assertEquals(
            "hermes.example.com:8443",
            sanitizeGuideOriginLabel("hermes.example.com:8443/path?x=1"),
        )
        assertEquals(
            "hermes.example.com",
            sanitizeGuideOriginLabel("//user:pass@hermes.example.com/path"),
        )
        assertNull(sanitizeGuideOriginLabel(null))
        assertNull(sanitizeGuideOriginLabel("   "))
        assertNull(sanitizeGuideOriginLabel("not a valid origin"))
        assertNull(sanitizeGuideOriginLabel("ftp://hermes.example.com"))
        assertNull(sanitizeGuideOriginLabel("file:///etc/passwd"))
        assertNull(sanitizeGuideOriginLabel("https:///only-path"))
        assertNull(sanitizeGuideOriginLabel("https://bad\\host.example.com"))
        assertNull(sanitizeGuideOriginLabel("https://example.com\n/evil"))
        assertNull(sanitizeGuideOriginLabel("https://user:pass@evil@example.com"))
        assertNull(sanitizeGuideOriginLabel("https://:8080/path"))
    }

    @Test
    fun allPauseReasonsResolveExactLocalizedLabelsAcrossZhEnAr() {
        assertEquals(expectedReasons.keys, GuidePauseReason.entries.toSet())
        val zhCtx = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        val enCtx = TestXmlResources.contextFor(HermesLocale.EN)
        val arCtx = TestXmlResources.contextFor(HermesLocale.AR)
        for (reason in GuidePauseReason.entries) {
            val (zh, en, ar) = expectedReasons.getValue(reason)
            assertEquals(zh, reason.localizedLabel(zhCtx, HermesLocale.ZH_CN))
            assertEquals(en, reason.localizedLabel(enCtx, HermesLocale.EN))
            assertEquals(ar, reason.localizedLabel(arCtx, HermesLocale.AR))
        }
    }

    @Test
    fun pausedBannerResumeAndStopResolveCleanlyAcrossZhEnAr() {
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            val ctx = TestXmlResources.contextFor(locale)
            val title = TestXmlResources.getString(locale, R.string.parity_phone_control_paused_title)
            val expectedTitle =
                when (locale) {
                    HermesLocale.ZH_CN -> "手机操作已暂停"
                    HermesLocale.EN -> "Phone control paused"
                    HermesLocale.AR -> "تم إيقاف التحكم بالهاتف مؤقتًا"
                    else -> error("Unexpected locale: $locale")
                }
            assertEquals(expectedTitle, title)
            assertNoHanIfNonZh(locale, "PHONE_CONTROL_PAUSED_TITLE", title)
            assertStrongArabicRtlIfAr(locale, "PHONE_CONTROL_PAUSED_TITLE", title)

            val scopedBanner = TestXmlResources.getString(locale, R.string.parity_phone_control_paused_banner, "Ops Bot")
            assertEquals("$expectedTitle · Ops Bot", scopedBanner)
            assertFalse(scopedBanner.contains('%'))
            assertNoHanIfNonZh(locale, "PHONE_CONTROL_PAUSED_BANNER scoped", scopedBanner)
            assertStrongArabicRtlIfAr(locale, "PHONE_CONTROL_PAUSED_BANNER scoped", scopedBanner)

            val resume = TestXmlResources.getString(locale, R.string.parity_phone_control_resume)
            val stop = TestXmlResources.getString(locale, R.string.parity_phone_control_stop)
            val thisPhone = TestXmlResources.getString(locale, R.string.parity_top_this_phone)
            assertEquals(expectedResume.getValue(locale), resume)
            assertEquals(expectedStop.getValue(locale), stop)
            assertNoHanIfNonZh(locale, "PHONE_CONTROL_RESUME", resume)
            assertNoHanIfNonZh(locale, "PHONE_CONTROL_STOP", stop)
            assertNoHanIfNonZh(locale, "TOP_THIS_PHONE", thisPhone)
            assertStrongArabicRtlIfAr(locale, "PHONE_CONTROL_RESUME", resume)
            assertStrongArabicRtlIfAr(locale, "PHONE_CONTROL_STOP", stop)
            assertStrongArabicRtlIfAr(locale, "TOP_THIS_PHONE", thisPhone)

            for (reason in GuidePauseReason.entries) {
                val reasonLabel = reason.localizedLabel(ctx, locale)
                val banner = TestXmlResources.getString(locale, R.string.parity_phone_control_paused_banner, reasonLabel)
                val expectedBanner =
                    when (locale) {
                        HermesLocale.ZH_CN -> "手机操作已暂停 · $reasonLabel"
                        HermesLocale.EN -> "Phone control paused · $reasonLabel"
                        HermesLocale.AR -> "تم إيقاف التحكم بالهاتف مؤقتًا · $reasonLabel"
                        else -> error("Unexpected locale: $locale")
                    }
                assertEquals(expectedBanner, banner)
                assertTrue(reasonLabel.isNotBlank())
                assertTrue(reasonLabel in banner)
                assertFalse(banner.contains('%'))
                assertNoHanIfNonZh(locale, "$reason label", reasonLabel)
                assertNoHanIfNonZh(locale, "$reason banner", banner)
                assertStrongArabicRtlIfAr(locale, "$reason label", reasonLabel)
                assertStrongArabicRtlIfAr(locale, "$reason banner", banner)
            }

            for ((resId, label) in bannerKeys) {
                val raw = TestXmlResources.getString(locale, resId)
                assertTrue(raw.isNotBlank())
                assertNoHanIfNonZh(locale, label, raw)
                assertStrongArabicRtlIfAr(locale, label, raw)
            }
        }
    }

    private fun assertNoHanIfNonZh(
        locale: HermesLocale,
        label: String,
        value: String,
    ) {
        if (locale == HermesLocale.ZH_CN) return
        val hanChars = value.filter { ch -> ch in '一'..'龥' }
        assertTrue("$locale $label contains Han ($hanChars): $value", hanChars.isEmpty())
    }

    private fun assertStrongArabicRtlIfAr(
        locale: HermesLocale,
        label: String,
        value: String,
    ) {
        if (locale != HermesLocale.AR) return
        assertTrue("$label is empty", value.isNotEmpty())
        val first = value.first()
        assertEquals(
            "Expected strong RTL Arabic start char for $label, got '$first' (U+${first.code.toString(16)}) in: $value",
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC.toInt(),
            Character.getDirectionality(first).toInt(),
        )
    }
}
