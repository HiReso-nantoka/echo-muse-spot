package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WakeRoutingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun emptyRoutesKeepSinglePhraseBehaviour() {
        val routes = WakeRoutes()
        assertFalse(routes.anyConfigured)
        assertFalse(routes.dualListen(customTrained = true))
        // Selected custom phrase only.
        assertEquals(
            WakeListenPlan(feedStandard = false, feedCustom = true),
            wakeListenPlan(shouldDetect = true, routesConfigured = false, customSelected = true, customTrained = true),
        )
        // Standard selected (custom enrolled but not selected): standard only.
        assertEquals(
            WakeListenPlan(feedStandard = true, feedCustom = false),
            wakeListenPlan(shouldDetect = true, routesConfigured = false, customSelected = false, customTrained = true),
        )
        assertEquals(
            WakeListenPlan(feedStandard = false, feedCustom = false),
            wakeListenPlan(shouldDetect = false, routesConfigured = true, customSelected = true, customTrained = true),
        )
    }

    @Test fun configuredRouteListensForBothPhrasesWhenCustomTrained() {
        val routes = WakeRoutes(custom = WakeRoute(profileSlot = "B"))
        assertTrue(routes.anyConfigured)
        assertTrue(routes.dualListen(customTrained = true))
        assertFalse(routes.dualListen(customTrained = false))
        assertEquals(
            WakeListenPlan(feedStandard = true, feedCustom = true),
            wakeListenPlan(shouldDetect = true, routesConfigured = true, customSelected = false, customTrained = true),
        )
        // Routing set but custom not trained yet: standard only, as before.
        assertEquals(
            WakeListenPlan(feedStandard = true, feedCustom = false),
            wakeListenPlan(shouldDetect = true, routesConfigured = true, customSelected = false, customTrained = false),
        )
    }

    @Test fun routeValidationRejectsBadSlotsAndChatNames() {
        assertEquals(WakeRoute("B", "echo雑談"), WakeRoute.of(" b ", " echo雑談 "))
        assertEquals(WakeRoute(), WakeRoute.of("", "  "))
        assertEquals(WakeRoute(chatName = "Main"), WakeRoute.of(null, "Main"))
        assertNull(WakeRoute.of("C", null))
        assertNull(WakeRoute.of(null, "x".repeat(33)))
        assertNull(WakeRoute.of(null, "a\nb"))
        assertThrows(IllegalArgumentException::class.java) { WakeRoute(profileSlot = "C") }
        assertEquals(WakeSource.STANDARD, WakeSource.parse(" Hey Muse "))
        assertEquals(WakeSource.CUSTOM, WakeSource.parse("custom"))
        assertNull(WakeSource.parse("other"))
    }

    @Test fun routesPersistAndDamagedFileIsRejected() {
        val file = File(temp.newFolder(), WakeRouteStore.FILE)
        assertEquals(WakeRoutes(), WakeRouteStore.load(file))

        val routes = WakeRoutes(
            standard = WakeRoute(profileSlot = "A", chatName = "Main"),
            custom = WakeRoute(profileSlot = "B", chatName = "echo雑談"),
        )
        WakeRouteStore.save(file, routes)
        assertEquals(routes, WakeRouteStore.load(file))

        WakeRouteStore.save(file, WakeRoutes())
        assertEquals(WakeRoutes(), WakeRouteStore.load(file))

        file.writeText("{not json")
        assertNull(WakeRouteStore.load(file))
        file.writeText("""{"custom":{"profile":"C"}}""")
        assertNull(WakeRouteStore.load(file))
        file.writeText("""{"custom":{"profile":3}}""")
        assertNull(WakeRouteStore.load(file))
    }

    @Test fun planResolvesSwitchChatAndUnknownChat() {
        val names = listOf(ChatTargets.MAIN, "echo雑談")
        // Already on the target slot: no switch, chat selected there.
        assertEquals(
            WakeRoutePlan(switchToSlot = null, chatName = "echo雑談", chatKnown = true),
            planWakeRoute(WakeRoute("B", "echo雑談"), currentSlot = "B", targetChatNames = names),
        )
        // Other slot: switch first.
        assertEquals(
            WakeRoutePlan(switchToSlot = "B", chatName = "echo雑談", chatKnown = true),
            planWakeRoute(WakeRoute("B", "echo雑談"), currentSlot = "A", targetChatNames = names),
        )
        // Main aliases normalize; profile-only keeps the selected chat.
        assertEquals(
            WakeRoutePlan(switchToSlot = "A", chatName = ChatTargets.MAIN, chatKnown = true),
            planWakeRoute(WakeRoute("A", "メイン"), currentSlot = "B", targetChatNames = names, extraMainNames = setOf("メイン")),
        )
        assertEquals(
            WakeRoutePlan(switchToSlot = "B", chatName = null, chatKnown = null),
            planWakeRoute(WakeRoute(profileSlot = "B"), currentSlot = "A", targetChatNames = null),
        )
        // Unknown chat / unpaired target must be visible to the caller.
        assertEquals(
            false,
            planWakeRoute(WakeRoute("B", "missing"), currentSlot = "A", targetChatNames = names).chatKnown,
        )
        assertEquals(
            false,
            planWakeRoute(WakeRoute("B", "echo雑談"), currentSlot = "A", targetChatNames = null).chatKnown,
        )
        // Chat-only route applies to whichever profile is active.
        assertEquals(
            WakeRoutePlan(switchToSlot = null, chatName = "echo雑談", chatKnown = true),
            planWakeRoute(WakeRoute(chatName = "echo雑談"), currentSlot = "A", targetChatNames = names),
        )
    }

    @Test fun simultaneousHitsPickTheLargerMarginOverItsOwnThreshold() {
        assertNull(pickWakeSource(false, 0f, 50, false, 0f, 22))
        assertEquals(WakeSource.CUSTOM, pickWakeSource(true, 0.9f, 50, false, 0f, 22))
        assertEquals(WakeSource.STANDARD, pickWakeSource(false, 0f, 50, true, 0.3f, 22))
        // Both hit: custom margin 0.10 beats standard margin 0.03.
        assertEquals(WakeSource.CUSTOM, pickWakeSource(true, 0.60f, 50, true, 0.25f, 22))
        // Standard margin 0.38 beats custom margin 0.01.
        assertEquals(WakeSource.STANDARD, pickWakeSource(true, 0.51f, 50, true, 0.60f, 22))
    }

    @Test fun summaryLabels() {
        assertEquals("なし", WakeRoute().summary("なし", "メイン"))
        assertEquals("B", WakeRoute(profileSlot = "B").summary("なし", "メイン"))
        assertEquals("echo雑談", WakeRoute(chatName = "echo雑談").summary("なし", "メイン"))
        assertEquals("A · メイン", WakeRoute("A", "Main").summary("なし", "メイン"))
    }

    @Test fun setRouteCommandKeepsOmittedFieldsAndClearsEmptyOnes() {
        var routes = WakeRoutes(custom = WakeRoute(profileSlot = "B", chatName = "echo雑談"))
        val ctrl = WakeCommandController(
            engineProvider = { null },
            standardWakeLabel = { "Hey Muse" },
            defaultMemberLabel = { "Member $it" },
            onEnrollmentRequested = {},
            onMemberRemovedRetrain = {},
            routesProvider = { routes },
            onSetRoute = { source, route -> routes.withRoute(source, route).also { routes = it } },
        )

        // Omitted chat keeps its value; profile changes.
        val moved = ctrl.execute(
            "wakeword.set_route",
            JSONObject().put("source", "custom").put("profile", "A"),
        )
        assertEquals("A", moved.getString("profile"))
        assertEquals("echo雑談", moved.getString("chat"))
        assertTrue(moved.getBoolean("routing_configured"))

        // Empty strings clear fields; clearing both removes the route.
        val cleared = ctrl.execute(
            "wakeword.set_route",
            JSONObject().put("source", "custom").put("profile", "").put("chat", ""),
        )
        assertTrue(cleared.isNull("profile"))
        assertTrue(cleared.isNull("chat"))
        assertFalse(cleared.getBoolean("routing_configured"))
        assertEquals(WakeRoutes(), routes)

        // Standard route can be set independently of the custom one.
        ctrl.execute(
            "wakeword.set_route",
            JSONObject().put("source", "standard").put("profile", "A").put("chat", "Main"),
        )
        assertEquals(WakeRoute("A", "Main"), routes.standard)
        assertEquals(WakeRoute(), routes.custom)

        for (params in listOf(
            JSONObject().put("source", "other"),
            JSONObject().put("profile", "A"),
            JSONObject().put("source", "custom").put("profile", "C"),
            JSONObject().put("source", "custom").put("chat", 3),
            JSONObject().put("source", "custom").put("chat", "x".repeat(33)),
        )) {
            val error = runCatching { ctrl.execute("wakeword.set_route", params) }.exceptionOrNull()
            assertTrue(error is CommandFailure)
            assertEquals("invalid_params", (error as CommandFailure).code)
        }
        assertTrue(WakeCommandController.isWakeCommandName("wakeword.set_route"))
        assertTrue(WakeCommandController.deviceGuideSection().contains("wakeword.set_route"))
    }
}
