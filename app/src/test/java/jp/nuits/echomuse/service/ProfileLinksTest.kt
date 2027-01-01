package jp.nuits.echomuse.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileLinksTest {
    @Test
    fun hiddenProfileMayUpdateOnlyProfileScopedData() {
        for (name in listOf(
            "chat.list", "chat.switch", "chat.register_existing",
            "status.set_work", "status.set_notify", "status.get_notify",
            "display.card", "settings.apply_space", "settings.get_space_state",
            "echomuse.health", "camera.check",
        )) {
            assertTrue(name, ProfileCommandPolicy.mayRun(name, callerIsActiveProfile = false))
        }
    }

    @Test
    fun hiddenProfileMayNotDriveSpeakerDisplayOrWake() {
        for (name in listOf(
            "sound.play", "audio.set_volume", "audio.set_alarm_volume",
            "display.set_brightness", "media.play", "wake.set_route", "name.set",
        )) {
            assertFalse(name, ProfileCommandPolicy.mayRun(name, callerIsActiveProfile = false))
            assertTrue(name, ProfileCommandPolicy.mayRun(name, callerIsActiveProfile = true))
        }
    }
}
