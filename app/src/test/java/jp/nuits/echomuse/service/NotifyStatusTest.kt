package jp.nuits.echomuse.service

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class NotifyStatusTest {
    @Test
    fun cardLevelWithDefaultTtl() {
        val s = NotifyStatusPolicy.fromParams(
            JSONObject().put("level", "card").put("text", "承認カード待ち"), 1_000L,
        )!!
        assertEquals(NotifyLevel.CARD, s.level)
        assertEquals("承認カード待ち", s.text)
        assertEquals(1_000L + NotifyStatusPolicy.DEFAULT_TTL_SECONDS * 1000L, s.expiresAtWallMs)
    }

    @Test
    fun clearLevelsReturnNull() {
        for (level in listOf("clear", "none", "off", " CLEAR ")) {
            assertNull(NotifyStatusPolicy.fromParams(JSONObject().put("level", level), 0L))
        }
    }

    @Test
    fun badParamsThrow() {
        assertThrows(IllegalArgumentException::class.java) {
            NotifyStatusPolicy.fromParams(JSONObject(), 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NotifyStatusPolicy.fromParams(JSONObject().put("level", "urgent"), 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NotifyStatusPolicy.fromParams(
                JSONObject().put("level", "info").put("ttl_seconds", 0), 0L,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            NotifyStatusPolicy.fromParams(
                JSONObject().put("level", "info").put("text", 3), 0L,
            )
        }
    }

    @Test
    fun cardWithActionsParses() {
        val s = NotifyStatusPolicy.fromParams(
            JSONObject().put("level", "card").put("card_id", "approval-1")
                .put("title", "承認カード").put("body", "PCで押してください")
                .put("actions", "[{\"id\":\"ack\",\"label\":\"確認した\"}]"),
            0L,
        )!!
        assertEquals("approval-1", s.cardId)
        assertEquals("承認カード", s.title)
        assertEquals(1, s.actions.size)
        assertEquals("ack", s.actions[0].id)
        assertEquals(true, s.hasCard)
    }

    @Test
    fun badCardParamsThrow() {
        assertThrows(IllegalArgumentException::class.java) {
            NotifyStatusPolicy.fromParams(
                JSONObject().put("level", "card").put("card_id", "bad id!"), 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NotifyStatusPolicy.fromParams(
                JSONObject().put("level", "card").put("actions", "not json"), 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NotifyStatusPolicy.fromParams(
                JSONObject().put("level", "card").put("actions",
                    "[{\"id\":\"a\",\"label\":\"A\"},{\"id\":\"a\",\"label\":\"B\"}]"), 0L)
        }
    }

    @Test
    fun patternPriorityMuteWinsThenCard() {
        val card = NotifyStatus(NotifyLevel.CARD, "", 10_000L)
        assertEquals(LedPattern.MUTE_STEADY, LedPatternPolicy.patternFor(true, card, 0L))
        assertEquals(LedPattern.CARD_DOUBLE_BLINK, LedPatternPolicy.patternFor(false, card, 0L))
        // Expired notification renders nothing.
        assertEquals(LedPattern.OFF, LedPatternPolicy.patternFor(false, card, 10_000L))
        assertEquals(LedPattern.OFF, LedPatternPolicy.patternFor(false, null, 0L))
        assertEquals(
            LedPattern.IMPORTANT_SLOW_BLINK,
            LedPatternPolicy.patternFor(false, NotifyStatus(NotifyLevel.IMPORTANT, "", 10_000L), 0L),
        )
        assertEquals(
            LedPattern.INFO_PULSE,
            LedPatternPolicy.patternFor(false, NotifyStatus(NotifyLevel.INFO, "", 10_000L), 0L),
        )
    }

    @Test
    fun physicalWindowDefaultsCapsAndDisables() {
        val d = NotifyStatusPolicy.fromParams(JSONObject().put("level", "card"), 1_000L)!!
        assertEquals(1_000L + 120_000L, d.physicalLedExpiresAtWallMs)
        // Bounded by a shorter notification TTL.
        val short = NotifyStatusPolicy.fromParams(
            JSONObject().put("level", "card").put("ttl_seconds", 30)
                .put("physical_led_seconds", 300), 0L)!!
        assertEquals(30_000L, short.physicalLedExpiresAtWallMs)
        val off = NotifyStatusPolicy.fromParams(
            JSONObject().put("level", "card").put("physical_led_seconds", 0), 0L)!!
        assertEquals(0L, off.physicalLedExpiresAtWallMs)
        assertThrows(IllegalArgumentException::class.java) {
            NotifyStatusPolicy.fromParams(
                JSONObject().put("level", "card").put("physical_led_seconds", 301), 0L)
        }
    }

    @Test
    fun physicalLedSuppressedInCallAndWakeListeningScreenContinues() {
        val card = NotifyStatus(
            NotifyLevel.CARD, "", 1_800_000L, physicalLedExpiresAtWallMs = 120_000L)
        val idle = PhysicalLedPolicy.decide(false, card, 0L, inCall = false, wakeListeningActive = false)
        assertEquals(LedPattern.CARD_DOUBLE_BLINK, idle.physicalPattern)
        assertEquals(true, idle.micMayBeGated)
        val call = PhysicalLedPolicy.decide(false, card, 0L, inCall = true, wakeListeningActive = false)
        assertEquals(LedPattern.OFF, call.physicalPattern)
        assertEquals(PhysicalLedPause.CALL, call.physicalPause)
        assertEquals(false, call.micMayBeGated)
        // Screen ring keeps blinking while the physical LED is paused.
        assertEquals(LedPattern.CARD_DOUBLE_BLINK, call.screenPattern)
        val wake = PhysicalLedPolicy.decide(false, card, 0L, inCall = false, wakeListeningActive = true)
        assertEquals(PhysicalLedPause.WAKE_LISTENING, wake.physicalPause)
        assertEquals(LedPattern.CARD_DOUBLE_BLINK, wake.screenPattern)
        // Window closed: mic auto-restored, screen ring continues to TTL.
        val late = PhysicalLedPolicy.decide(false, card, 120_000L, inCall = false, wakeListeningActive = false)
        assertEquals(PhysicalLedPause.WINDOW_CLOSED, late.physicalPause)
        assertEquals(LedPattern.CARD_DOUBLE_BLINK, late.screenPattern)
        // Info never drives the physical LED.
        val info = NotifyStatus(
            NotifyLevel.INFO, "", 1_800_000L, physicalLedExpiresAtWallMs = 120_000L)
        assertEquals(
            PhysicalLedPause.LEVEL_NOT_PHYSICAL,
            PhysicalLedPolicy.decide(false, info, 0L, inCall = false, wakeListeningActive = false)
                .physicalPause,
        )
    }

    @Test
    fun snoozeHidesRestoresAndFreesMic() {
        val card = NotifyStatus(
            NotifyLevel.CARD, "承認カード待ち", 1_800_000L,
            physicalLedExpiresAtWallMs = 120_000L)
        val snoozed = card.snoozed(0L)
        assertEquals(600_000L, snoozed.snoozedUntilWallMs) // default 10 min
        assertEquals(0L, snoozed.physicalLedExpiresAtWallMs) // mic restored for good
        // During snooze: nothing shows, physical off with SNOOZED reason.
        val during = PhysicalLedPolicy.decide(false, snoozed, 60_000L, inCall = false, wakeListeningActive = false)
        assertEquals(LedPattern.OFF, during.screenPattern)
        assertEquals(PhysicalLedPause.SNOOZED, during.physicalPause)
        assertEquals(false, during.micMayBeGated)
        assertEquals(false, snoozed.isShowing(60_000L))
        // After snooze the message/ring return (TTL remains), physical stays off.
        val after = PhysicalLedPolicy.decide(false, snoozed, 600_000L, inCall = false, wakeListeningActive = false)
        assertEquals(LedPattern.CARD_DOUBLE_BLINK, after.screenPattern)
        assertEquals(PhysicalLedPause.WINDOW_CLOSED, after.physicalPause)
        assertEquals(true, snoozed.isShowing(600_000L))
    }

    @Test
    fun blinkWindowThenDimStaticWithBriefReblink() {
        // 30-min card TTL must not blink for 30 minutes.
        val card = NotifyStatusPolicy.fromParams(
            JSONObject().put("level", "card").put("ttl_seconds", 1800), 1_000_000L)!!
        assertEquals(1_000_000L, card.startedAtWallMs)
        fun at(ageMs: Long) = LedPatternPolicy.patternFor(false, card, 1_000_000L + ageMs)
        assertEquals(LedPattern.CARD_DOUBLE_BLINK, at(0L))
        assertEquals(LedPattern.CARD_DOUBLE_BLINK, at(119_000L))
        // After 2 min: dim static badge, except 10 s reblink each 5 min.
        assertEquals(LedPattern.CARD_DIM_STATIC, at(125_000L))
        assertEquals(LedPattern.CARD_DIM_STATIC, at(180_000L))
        // 10:00 exactly is a reblink start; 30 s later it is dim again.
        assertEquals(LedPattern.CARD_DOUBLE_BLINK, at(10 * 60_000L + 5_000L))
        assertEquals(LedPattern.CARD_DIM_STATIC, at(10 * 60_000L + 30_000L))
        assertEquals(LedPattern.CARD_DOUBLE_BLINK, at(300_000L + 5_000L))
        assertEquals(LedPattern.CARD_DIM_STATIC, at(29 * 60_000L))
        // Snooze still hides everything; after snooze it returns dim, not blinking.
        val snoozed = card.snoozed(1_000_000L + 180_000L)
        assertEquals(
            LedPattern.OFF,
            LedPatternPolicy.patternFor(false, snoozed, 1_000_000L + 240_000L))
        assertEquals(
            LedPattern.CARD_DIM_STATIC,
            LedPatternPolicy.patternFor(false, snoozed, 1_000_000L + 180_000L + 600_000L))
    }
}
