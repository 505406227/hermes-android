package app.hermes.android

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneSetupLocaleTest {
    private fun assertNoCjk(
        label: String,
        value: String?,
    ) {
        val text = value.orEmpty()
        assertTrue("$label should not be blank", text.isNotBlank())
        val hasCjk =
            text.any { ch ->
                ch in '\u4e00'..'\u9fff' || ch in '\u3000'..'\u303f' || ch in '\uff00'..'\uffef'
            }
        assertFalse("$label unexpectedly contained CJK: $value", hasCjk)
    }

    @Test
    fun pickerUsesTheSelectedLanguageForItsControlsAndReadStates() {
        val controls =
            listOf(
                R.string.parity_start_model,
                R.string.parity_start_choose_model,
                R.string.parity_start_find_model,
                R.string.parity_start_no_model,
                R.string.parity_start_default_model,
                R.string.parity_start_cancel_list,
                R.string.parity_start_refresh_list,
                R.string.parity_start_fetch_list,
                R.string.parity_start_invalid_model,
            )
        for (locale in HermesLocale.explicitLocales) {
            val ctx = TestXmlResources.contextFor(locale)
            for (resId in controls) {
                val text = TestXmlResources.getString(locale, resId)
                assertTrue("$locale $resId", text.isNotBlank())
                if (locale !in listOf(HermesLocale.EN, HermesLocale.ZH_CN)) {
                    assertFalse("$locale $resId", text == TestXmlResources.getString(HermesLocale.EN, resId))
                }
            }

            fun states(language: HermesLocale): List<String?> {
                val langCtx = TestXmlResources.contextFor(language)
                return listOf(
                    phoneModelPickerHint(langCtx, true, null, true, "m", null, language),
                    phoneModelPickerHint(langCtx, false, ServiceIssue.OFFLINE, true, "m", null, language),
                    phoneModelPickerHint(langCtx, false, ServiceIssue.APP_RESTRICTED, false, "", null, language),
                    catalogProblem(langCtx, null, language),
                ) + ServiceIssue.entries.map { catalogProblem(langCtx, it, language) }
            }
            val selected = states(locale)
            assertTrue(locale.name, selected.all { !it.isNullOrBlank() })
            if (locale != HermesLocale.ZH_CN) {
                val chinese = states(HermesLocale.ZH_CN)
                for (index in selected.indices) assertFalse("$locale $index", selected[index] == chinese[index])
            }
            assertEquals("chosen", phoneModelPickerHint(ctx, false, null, true, "", "chosen", locale))
        }
    }

    @Test
    fun englishAndArabicFirstLaunchStringsContainZeroChineseCharacters() {
        val ollama = "https://ollama.com/v1".toHttpUrl()
        val other = "https://api.example.com/v1".toHttpUrl()
        for (locale in listOf(HermesLocale.EN, HermesLocale.AR)) {
            val ctx = TestXmlResources.contextFor(locale)
            for (phase in PhoneStartupPhase.entries) {
                assertNoCjk("phase.${phase.name}($locale)", phase.label(locale))
                for (resuming in listOf(false, true)) {
                    for (ready in listOf(false, true)) {
                        val note = phoneStartupStatusNote(phase, resuming, ready, locale, ctx)
                        if (phase == PhoneStartupPhase.UNPACK && !resuming && !ready) {
                            assertNoCjk("note.${phase.name}($locale,$resuming,$ready)", note)
                        } else {
                            assertEquals("note.${phase.name}($locale,$resuming,$ready) should stay blank", "", note)
                        }
                    }
                }
            }
            assertNoCjk("addr.null($locale)", phoneAddressProblem(null, "", reuse = false, locale = locale))
            assertNoCjk("addr.badKey($locale)", phoneAddressProblem(other, "bad key", reuse = false, locale = locale))
            assertNoCjk("addr.ollama($locale)", phoneAddressProblem(ollama, "", reuse = false, locale = locale))
            assertNoCjk("req.blank($locale)", phoneStartRequirement(null, "", null, locale))
            assertNoCjk("req.offline($locale)", phoneStartRequirement(null, "", ServiceIssue.OFFLINE, locale))
            assertNoCjk("req.restricted($locale)", phoneStartRequirement(null, "", ServiceIssue.APP_RESTRICTED, locale))
            assertNoCjk("req.badModel($locale)", phoneStartRequirement(null, "bad model", null, locale))
            assertNoCjk("notice.key($locale)", phoneReceiverNotice(ollama, null, "Ollama Cloud", sendsKey = true, locale = locale))
            assertNoCjk("notice.plain($locale)", phoneReceiverNotice(ollama, null, "Ollama Cloud", sendsKey = false, locale = locale))
            assertNoCjk("picker.loading($locale)", phoneModelPickerHint(ctx, true, null, true, "m", null, locale))
            assertNoCjk("picker.offline($locale)", phoneModelPickerHint(ctx, false, ServiceIssue.OFFLINE, true, "m", null, locale))
            assertNoCjk(
                "picker.restricted($locale)",
                phoneModelPickerHint(ctx, false, ServiceIssue.APP_RESTRICTED, false, "", null, locale),
            )
            assertNoCjk("custom($locale)", customServiceName(locale))
            assertNoCjk("entryPort($locale)", phoneEntryAddressProblem("https://example.com:/v1", "fallback", locale, ctx))
            for (issue in ServiceIssue.entries + listOf(null)) {
                assertNoCjk("catalog.${issue?.name ?: "null"}($locale)", catalogProblem(ctx, issue, locale))
            }
            localServiceTemplates.forEach { template ->
                assertNoCjk("template.${template.baseUrl}($locale)", template.displayLabel(ctx, locale))
            }
            val accountLabels = phoneAccountLabels(ctx, locale)
            assertNoCjk("acct.menuTitle($locale)", accountLabels.menuTitle)
            assertNoCjk("acct.choose($locale)", accountLabels.chooseAccount)
            assertNoCjk("acct.signedIn($locale)", accountLabels.signedInBadge)
            assertNoCjk("acct.reauth($locale)", accountLabels.reauthorize)
            assertNoCjk("acct.authorized($locale)", accountLabels.authorizedBadge)
            assertNoCjk("acct.authorize($locale)", accountLabels.authorize)
            assertNoCjk("acct.browserErr($locale)", accountLabels.browserOpenError)
            assertNoCjk("acct.reqCode($locale)", accountLabels.requestingCode)
            assertNoCjk("acct.verify($locale)", accountLabels.verifyCodeHint)
            assertNoCjk("acct.copy($locale)", accountLabels.copyCode)
            assertNoCjk("acct.codeLabel($locale)", accountLabels.codeLabel)
            assertNoCjk("acct.openPage($locale)", accountLabels.openAuthPage)
            assertNoCjk("acct.cancel($locale)", accountLabels.cancel)
            val running = phoneRunningDialogLabels(locale, ctx)
            assertNoCjk("running.title($locale)", running.title)
            assertNoCjk("running.msg($locale)", running.message)
            assertNoCjk("running.manage($locale)", running.manage)
            assertNoCjk("running.cancel($locale)", running.cancel)
            assertNoCjk("running.stop($locale)", running.stop)
            val tabs = loginTabStrings(ctx, locale)
            val zhTabs = loginTabStrings(TestXmlResources.contextFor(HermesLocale.ZH_CN), HermesLocale.ZH_CN)
            assertNoCjk("tabs.invalidUrl($locale)", tabs.invalidUrl)
            assertNoCjk("tabs.alreadyOpen($locale)", tabs.alreadyOpen)
            assertNoCjk("tabs.interrupted($locale)", tabs.interrupted)
            assertNoCjk("tabs.chooseBrowser($locale)", tabs.chooseBrowser)
            assertNoCjk("tabs.noCustomTabs($locale)", tabs.noCustomTabsToast)
            assertNoCjk("tabs.noBrowser($locale)", tabs.noBrowserFound)
            assertNoCjk("tabs.blocked($locale)", tabs.browserBlocked)
            for (zhMsg in listOf(zhTabs.invalidUrl, zhTabs.alreadyOpen, zhTabs.interrupted, zhTabs.noBrowserFound, zhTabs.browserBlocked)) {
                assertNoCjk("tabs.localized($locale)", localizeLoginTabMessage(ctx, zhMsg, locale))
            }
        }
        val zhCtx = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        val enCtx = TestXmlResources.contextFor(HermesLocale.EN)
        val arCtx = TestXmlResources.contextFor(HermesLocale.AR)
        val zhTabs = loginTabStrings(zhCtx, HermesLocale.ZH_CN)
        val enTabs = loginTabStrings(enCtx, HermesLocale.EN)
        val arTabs = loginTabStrings(arCtx, HermesLocale.AR)
        assertTrue(zhTabs.invalidUrl.any { it in '\u4e00'..'\u9fff' })
        assertTrue(phoneAccountLabels(zhCtx, HermesLocale.ZH_CN).menuTitle.any { it in '\u4e00'..'\u9fff' })
        for (otherLocale in listOf(HermesLocale.JA, HermesLocale.FR)) {
            val otherCtx = TestXmlResources.contextFor(otherLocale)
            val otherTabs = loginTabStrings(otherCtx, otherLocale)
            assertEquals(TestXmlResources.getString(otherLocale, R.string.sys_misc_login_tab_invalid_url), otherTabs.invalidUrl)
            assertFalse(otherTabs == enTabs)
            assertEquals(
                TestXmlResources.getString(otherLocale, R.string.sys_misc_phone_account_menu_title),
                phoneAccountLabels(otherCtx, otherLocale).menuTitle,
            )
            assertEquals(otherTabs.invalidUrl, localizeLoginTabMessage(otherCtx, zhTabs.invalidUrl, otherLocale))
        }
        val sysCtx = TestXmlResources.contextFor(HermesLocale.SYSTEM)
        assertEquals(
            loginTabStrings(sysCtx, HermesLocale.SYSTEM).invalidUrl,
            localizeLoginTabMessage(sysCtx, zhTabs.invalidUrl, HermesLocale.SYSTEM),
        )
        assertEquals(enTabs.invalidUrl, localizeLoginTabMessage(enCtx, zhTabs.invalidUrl, HermesLocale.EN))
        assertEquals(arTabs.noBrowserFound, localizeLoginTabMessage(arCtx, zhTabs.noBrowserFound, HermesLocale.AR))
        assertEquals(zhTabs.browserBlocked, localizeLoginTabMessage(zhCtx, enTabs.browserBlocked, HermesLocale.ZH_CN))
        assertEquals(enTabs.interrupted, localizeLoginTabMessage(enCtx, arTabs.interrupted, HermesLocale.EN))
        assertNull(localizeLoginTabMessage(enCtx, null, HermesLocale.EN))
        assertEquals("", localizeLoginTabMessage(enCtx, "", HermesLocale.EN))
        assertEquals("No browser", localizeLoginTabMessage(enCtx, "No browser", HermesLocale.EN))
        assertTrue(
            phoneReceiverNotice(ollama, null, "Ollama Cloud", sendsKey = false, locale = HermesLocale.EN)
                .startsWith("Hermes runs on this phone."),
        )
        assertTrue(
            phoneAddressProblem(ollama, "", reuse = false, locale = HermesLocale.EN)
                .orEmpty()
                .contains("Ollama Cloud"),
        )
    }
}
