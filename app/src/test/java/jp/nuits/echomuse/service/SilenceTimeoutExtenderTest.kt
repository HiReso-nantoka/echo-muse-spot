package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.CallSilenceTimer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceTimeoutExtenderTest {

    private fun newExtender(): Pair<CallSilenceTimer, SilenceTimeoutExtender> {
        val timer = CallSilenceTimer {}
        return timer to SilenceTimeoutExtender(timer)
    }

    @Test fun initialTimeoutIsDoubled() {
        val (_, extender) = newExtender()
        assertEquals(7_000L, extender.currentTimeoutMs())
        extender.adjust()
        assertEquals(14_000L, extender.currentTimeoutMs())
        // Polling again must not scale it further.
        extender.adjust()
        assertEquals(14_000L, extender.currentTimeoutMs())
    }

    @Test fun speechTimeoutIsDoubled() {
        val (timer, extender) = newExtender()
        extender.adjust()
        timer.speech()
        assertEquals(15_000L, extender.currentTimeoutMs())
        extender.adjust()
        assertEquals(30_000L, extender.currentTimeoutMs())
        extender.adjust()
        assertEquals(30_000L, extender.currentTimeoutMs())
    }

    @Test fun normalReplyTimeoutIsDoubled() {
        val (_, extender) = newExtender()
        extender.adjust()
        extender.reply("了解しました。")
        assertEquals(30_000L, extender.currentTimeoutMs())
        extender.adjust()
        assertEquals(30_000L, extender.currentTimeoutMs())
    }

    @Test fun questionReplyTimeoutIsDoubled() {
        val (_, extender) = newExtender()
        extender.adjust()
        // Even right after a doubled speech timeout (30s), a question reply
        // must land on 60s, not stay at 30s.
        extender.reply("どうしますか？")
        assertEquals(60_000L, extender.currentTimeoutMs())
        extender.adjust()
        assertEquals(60_000L, extender.currentTimeoutMs())
    }

    @Test fun expiryUsesExtendedTimeout() {
        val (timer, extender) = newExtender()
        extender.adjust()
        extender.reply("了解しました。")
        val start = 1_000_000L
        assertFalse(timer.expired(false, start))
        // The SDK default would have expired at 15s; the extended one must not.
        assertFalse(timer.expired(false, start + 15_000L))
        assertFalse(timer.expired(false, start + 29_999L))
        assertTrue(timer.expired(false, start + 30_000L))
    }

    @Test fun countdownStillFiresInLastSeconds() {
        val seen = mutableListOf<Int>()
        val timer = CallSilenceTimer { seen += it }
        val extender = SilenceTimeoutExtender(timer)
        extender.adjust()
        extender.reply("了解しました。")
        val start = 2_000_000L
        timer.expired(false, start)
        timer.expired(false, start + 26_000L)
        assertTrue(seen.contains(4))
    }
}
