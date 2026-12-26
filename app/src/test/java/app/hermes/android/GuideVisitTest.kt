package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class GuideVisitTest {
    @Test
    fun onlyTheExactChildAndItsMatchingReturnShareTheOpening() {
        val parent = NavigationOverlay.Page(ParityRoute.OnboardingReplay)
        val child = NavigationOverlay.Page(ParityRoute.ThemeGallery)
        val visit = GuideVisit(child, parent)
        assertSame(parent, parent.guideOpening(null))
        assertSame(parent, child.guideOpening(visit))
        assertNull(NavigationOverlay.Page(ParityRoute.ThemeGallery).guideOpening(visit))
        assertNull(NavigationOverlay.Page(ParityRoute.Providers).guideOpening(visit))
        val back = NavigationOverlay.Page(ParityRoute.OnboardingReplay)
        val restored = GuideVisit(back, parent)
        assertSame(parent, back.guideOpening(restored))
        val newGuide = NavigationOverlay.Page(ParityRoute.OnboardingReplay)
        assertSame(newGuide, newGuide.guideOpening(restored))
    }

    private val owner = TaskOwner("https://guide.invalid", "test", 3, 1L, "writer", 8L, 0L to 0L)

    @Test
    fun managementReturnsToTheOriginalVisitAndThenToItsSettingsSection() {
        val navigation = MobileNavigation(HomePage.Chat)
        val settings = HermesWorkspace.Settings("writer")
        val guide = NavigationOverlay.Page(ParityRoute.OnboardingReplay)
        navigation.workspace = settings
        navigation.managementPage.value = "settings-detail"
        navigation.overlay = guide
        assertEquals(CHANGED_ROUTE_OWNER, navigation.showGuideSettings(guide, null))
        assertSame(settings, navigation.workspace)
        assertSame(guide, navigation.overlay)
        val child = NavigationOverlay.Page(ParityRoute.ThemeGallery)
        navigation.navigateGuide(guide) { navigation.overlay = child }
        assertSame(guide, navigation.guideAnchor)
        val returned = NavigationOverlay.Page(ParityRoute.OnboardingReplay)
        navigation.navigateGuide(child) { navigation.overlay = returned }
        assertSame(guide, navigation.guideOpening)
        assertEquals(CHANGED_ROUTE_OWNER, navigation.showGuideSettings(guide, owner))
        assertNull(navigation.showGuideSettings(returned, owner))
        val manager = navigation.workspace as HermesWorkspace.Settings
        assertSame(owner, manager.requestedOwner)
        assertEquals("bot", navigation.managementPage.value)
        assertNull(navigation.overlay)
        assertSame(guide, navigation.guideAnchor)
        navigation.overlay = NavigationOverlay.Page(ParityRoute.Providers)
        navigation.closeWorkspace()
        assertSame(manager, navigation.workspace)
        assertSame(guide, navigation.guideAnchor)
        navigation.overlay = null
        navigation.closeWorkspace()
        assertSame(settings, navigation.workspace)
        assertEquals("settings-detail", navigation.managementPage.value)
        val back = navigation.overlay as NavigationOverlay.Page
        assertEquals(ParityRoute.OnboardingReplay, back.route)
        assertEquals(false, guide === back)
        assertSame(guide, navigation.guideOpening)
        navigation.navigateGuide(back) { navigation.overlay = null }
        assertNull(navigation.guideAnchor)
        assertSame(settings, navigation.workspace)
    }

    @Test
    fun closingAnIndependentGuideOverManagementCannotRebindTheOldReturn() {
        val navigation = MobileNavigation(HomePage.Chat)
        val first = NavigationOverlay.Page(ParityRoute.OnboardingReplay)
        navigation.overlay = first
        assertNull(navigation.showGuideSettings(first, owner))
        val manager = navigation.workspace
        val second = NavigationOverlay.Page(ParityRoute.OnboardingReplay)
        navigation.overlay = second
        assertSame(second, navigation.guideAnchor)
        navigation.navigateGuide(first) { error("Stale page") }
        navigation.navigateGuide(second) { navigation.overlay = null }
        assertSame(manager, navigation.workspace)
        assertNull(navigation.guideAnchor)
        navigation.closeWorkspace()
        assertNull(navigation.overlay)
        assertNull(navigation.guideOpening)
        assertNull(navigation.workspace)
    }

    @Test
    fun leavingViaCloseAllOrAnotherTabDropsBothChildAndManagementReturns() {
        for (manager in listOf(true, false)) {
            for (closeAll in listOf(true, false)) {
                val navigation = MobileNavigation(HomePage.Chat)
                val guide = NavigationOverlay.Page(ParityRoute.OnboardingReplay)
                navigation.overlay = guide
                if (manager) {
                    assertNull(navigation.showGuideSettings(guide, owner))
                } else {
                    navigation.navigateGuide(guide) { navigation.overlay = NavigationOverlay.Page(ParityRoute.Providers) }
                }
                assertSame(guide, navigation.guideAnchor)
                if (closeAll) navigation.closeOverlays() else navigation.selectTab(HomeTab.Activity, null)
                assertNull(navigation.guideAnchor)
                navigation.closeWorkspace()
                assertNull(navigation.overlay)
                assertNull(navigation.workspace)
            }
        }
    }

    @Test
    fun identifiersAreShownWhenNamesAreAmbiguous() {
        val choices = listOf("alpha" to "小助理", "beta" to " 小助理 ", "gamma" to "插画师")
        assertEquals("小助理（alpha）", guideAssistantName("alpha", "小助理", choices))
        assertEquals("小助理（beta）", guideAssistantName("beta", "小助理", choices))
        assertEquals("插画师", guideAssistantName("gamma", "插画师", choices))
    }
}
