package jp.nuits.echomuse.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkyPolicyTest {
    private val sunrise = 1_000_000L
    private val sunset = sunrise + 12 * 3_600_000L

    @Test fun elevationFollowsSunriseSunset() {
        assertEquals(0.0, SkyPolicy.sunElevation(sunrise, sunrise, sunset, 0), 0.001)
        assertEquals(1.0, SkyPolicy.sunElevation((sunrise + sunset) / 2, sunrise, sunset, 0), 0.001)
        assertEquals(0.0, SkyPolicy.sunElevation(sunset, sunrise, sunset, 0), 0.001)
        // Two hours after sunset: deep night.
        assertEquals(-1.0, SkyPolicy.sunElevation(sunset + 7_200_000L, sunrise, sunset, 0), 0.001)
        // One hour before sunrise: halfway through dawn brightening.
        assertEquals(-0.5, SkyPolicy.sunElevation(sunrise - 3_600_000L, sunrise, sunset, 0), 0.001)
    }

    @Test fun elevationFallsBackToClock() {
        assertEquals(1.0, SkyPolicy.sunElevation(0L, null, null, 12 * 60), 0.001)
        assertTrue(SkyPolicy.sunElevation(0L, null, null, 0) < -0.9)
        assertEquals(0.5, SkyPolicy.sunProgress(0L, null, null, 12 * 60)!!, 0.001)
        assertNull(SkyPolicy.sunProgress(0L, null, null, 23 * 60))
    }

    @Test fun weatherKindMapping() {
        assertEquals(SkyWeather.CLEAR, SkyPolicy.weatherKind(0))
        assertEquals(SkyWeather.CLEAR, SkyPolicy.weatherKind(null))
        assertEquals(SkyWeather.CLOUD, SkyPolicy.weatherKind(3))
        assertEquals(SkyWeather.FOG, SkyPolicy.weatherKind(45))
        assertEquals(SkyWeather.RAIN, SkyPolicy.weatherKind(63))
        assertEquals(SkyWeather.SNOW, SkyPolicy.weatherKind(73))
        assertEquals(SkyWeather.THUNDER, SkyPolicy.weatherKind(95))
    }

    @Test fun windDriftDirectionAndStrength() {
        // East wind blows toward the west: particles drift left.
        assertTrue(SkyPolicy.windDriftPxPerSec(20.0, 90.0) < 0)
        // West wind drifts right, stronger wind drifts faster.
        assertTrue(SkyPolicy.windDriftPxPerSec(20.0, 270.0) > 0)
        assertTrue(
            SkyPolicy.windDriftPxPerSec(40.0, 270.0) >
                SkyPolicy.windDriftPxPerSec(10.0, 270.0))
        assertEquals(0.0, SkyPolicy.windDriftPxPerSec(null, null), 0.001)
        // Rain falls faster in wind; snow stays gentle.
        assertTrue(SkyPolicy.fallPxPerSec(SkyWeather.RAIN, 40.0) >
            SkyPolicy.fallPxPerSec(SkyWeather.RAIN, 0.0))
        assertTrue(SkyPolicy.fallPxPerSec(SkyWeather.SNOW, 40.0) <
            SkyPolicy.fallPxPerSec(SkyWeather.RAIN, 0.0))
    }

    @Test fun gradientNightDarkerThanDayAndDuskWarm() {
        fun brightness(c: Int) = ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)
        val night = SkyPolicy.gradient(-1.0, SkyWeather.CLEAR)
        val day = SkyPolicy.gradient(1.0, SkyWeather.CLEAR)
        assertTrue(brightness(night.second) < brightness(day.second))
        val dusk = SkyPolicy.gradient(0.0, SkyWeather.CLEAR)
        // Horizon bottom is warm: red channel dominates blue.
        assertTrue(((dusk.second shr 16) and 0xFF) > (dusk.second and 0xFF))
        // Overcast day is grayer (channels closer) than clear day.
        val overcast = SkyPolicy.gradient(1.0, SkyWeather.CLOUD)
        fun spread(c: Int): Int {
            val ch = listOf((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
            return ch.max() - ch.min()
        }
        assertTrue(spread(overcast.second) < spread(day.second))
    }
}
