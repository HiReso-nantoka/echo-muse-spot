package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PresenceDetectionTest {
    private fun features(rms: Float, transients: Int = 0, modulation: Float = 0.1f) =
        PresenceAudioFeatures(rms, rms + 12f, 12f, 0.08f, transients, 0.3f, modulation)

    @Test fun disabledByDefault() {
        val d = PresenceDetector()
        assertEquals(PresenceState.DISABLED, d.onAudio(features(-30f, 4), 1_000).state)
        assertFalse(PresenceLedPolicy.physicalLedAllowed())
    }

    @Test fun repeatedPatternedSoundRaisesConfidenceWithHysteresis() {
        val d = PresenceDetector(PresenceConfig(enabled = true))
        d.onAudio(features(-62f), 0)
        var s = d.onAudio(features(-42f, transients = 3), 1_000)
        assertEquals(PresenceState.POSSIBLE, s.state)
        s = d.onAudio(features(-40f, transients = 3), 2_000)
        assertEquals(PresenceState.LIKELY_PRESENT, s.state)
        // Brief quiet does not immediately flip back.
        s = d.onAudio(features(-62f), 12_000)
        assertEquals(PresenceState.LIKELY_PRESENT, s.state)
    }

    @Test fun steadyLoudSoundWithoutPatternIsNotEnough() {
        val d = PresenceDetector(PresenceConfig(enabled = true))
        d.onAudio(features(-62f), 0)
        val steady = PresenceAudioFeatures(-38f, -35f, 3f, 0.02f, 0, 0.9f, 0.05f)
        assertTrue(d.onAudio(steady, 1_000).confidence < 0.34f)
    }

    @Test fun luxStepAndSoundCorrelateButGradualLuxDoesNot() {
        val d = PresenceDetector(PresenceConfig(enabled = true))
        d.onAudio(features(-62f), 0)
        d.onLux(4f, 0)
        assertTrue(d.onLux(4.5f, 1_000).confidence < 0.1f)
        d.onLux(30f, 2_000)
        val s = d.onAudio(features(-42f, transients = 3), 3_000)
        assertEquals("sound+lux", s.evidence)
        assertEquals(PresenceState.LIKELY_PRESENT, s.state)
    }

    @Test fun extractorReturnsOnlyAggregates() {
        val pcm = ByteArray(48_000)
        for (i in pcm.indices step 2) {
            val v = if ((i / 2) % 1000 < 100) 12_000 else 10
            pcm[i] = (v and 0xFF).toByte(); pcm[i + 1] = (v shr 8).toByte()
        }
        val f = PresenceFeatureExtractor.extract(pcm)!!
        assertTrue(f.peakDbfs > f.rmsDbfs)
        assertTrue(f.transientCount > 0)
    }
}
