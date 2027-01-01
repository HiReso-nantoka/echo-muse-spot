package jp.nuits.echomuse.service

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SpaceSettingsTest {
    private fun sampleSettings() = JSONObject(
        """
        {
          "elements": [
            {"id":"clock","x":70,"y":34,"w":340,"h":78,"size":68,"weight":300,
             "opacity":0.9,"visible":true,"showWhen":"always","font":"light"},
            {"id":"gear","x":378,"y":216,"w":48,"h":48,"visible":false},
            {"id":"mystery","x":1,"y":2}
          ],
          "pages": [
            {"id":"clock","enabled":true},
            {"id":"weather","enabled":true},
            {"id":"schedule","enabled":false},
            {"id":"battery","enabled":true}
          ],
          "alarm": {"time":"06:30","showOnClock":true,"enabled":true,
                    "autoStopSeconds":10,"label":"wake"},
          "weather": {
            "swipeEnabled": true,
            "activeLocationId": "loc-home",
            "locations": [
              {"id":"loc-home","kind":"home","name":"Example City","note":""},
              {"id":"loc-now","kind":"current","name":"現在地","note":""}
            ]
          },
          "layout": {"showSeconds": true, "pageIndicator": true},
          "audio": {"mediaVolume": 40, "alarmVolume": 0.8},
          "display": {"brightness": 70}
        }
        """.trimIndent(),
    )

    @Test fun parsesGenericSettings() {
        val data = SpaceSettings.parse(sampleSettings(), 42L, "2027-01-01T00:00:00Z")
        assertEquals(42L, data.revision)
        assertFalse(data.elementsArePercent)
        assertEquals(68.0, data.elements["clock"]!!.size!!, 0.001)
        assertEquals(300, data.elements["clock"]!!.weight)
        assertEquals(0.9f, data.elements["clock"]!!.opacity!!, 0.001f)
        assertFalse(data.elements["gear"]!!.visible)
        assertEquals(listOf("weather", "battery"), data.swipePages)
        assertEquals("06:30", data.alarmTime)
        assertEquals(true, data.alarmShowOnClock)
        assertEquals(10, data.alarmAutoStopSeconds)
        assertEquals(true, data.weatherSwipeEnabled)
        assertEquals("Example City", data.weatherCityCandidate())
        assertEquals(true, data.showSeconds)
        assertEquals(true, data.pageIndicator)
        assertEquals(40, data.mediaVolumePercent)
        assertEquals(80, data.alarmVolumePercent)
        assertEquals(70, data.brightnessPercent)
    }

    @Test fun genericLocationNamePreservesLocalCity() {
        val settings = sampleSettings()
        settings.getJSONObject("weather")
            .getJSONArray("locations").getJSONObject(0).put("name", "自宅")
        val data = SpaceSettings.parse(settings, 1L, "")
        assertNull(data.weatherCityCandidate())
    }

    @Test fun detectsPercentCoordinates() {
        val settings = JSONObject(
            """{"elements":[{"id":"clock","x":15,"y":7,"w":70,"h":16}]}""",
        )
        assertTrue(SpaceSettings.parse(settings, 1L, "").elementsArePercent)
    }

    @Test fun unwrapAcceptsGetSettingsResultAndStripsDefaults() {
        val payload = JSONObject()
            .put("revision", 1142)
            .put("updatedAt", "2027-01-01T00:00:00Z")
            .put("settings", sampleSettings())
            .put("defaults", JSONObject().put("elements", "ignored"))
        val (settings, revision, updatedAt) = SpaceSettings.unwrap(payload)
        assertEquals(1142L, revision)
        assertEquals("2027-01-01T00:00:00Z", updatedAt)
        assertTrue(settings.has("elements"))
        assertFalse(settings.has("defaults"))
    }

    @Test fun unwrapRequiresRevision() {
        try {
            SpaceSettings.unwrap(JSONObject().put("settings", sampleSettings()))
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("revision"))
        }
    }

    @Test fun percentAndOpacityAndWeightForms() {
        assertEquals(1, SpaceSettings.parsePercent(1))
        assertEquals(100, SpaceSettings.parsePercent(1.0))
        assertEquals(0, SpaceSettings.parsePercent(-5))
        assertEquals(100, SpaceSettings.parsePercent(250))
        assertNull(SpaceSettings.parsePercent("50"))
        assertEquals(0.5f, SpaceSettings.parseOpacity(50)!!, 0.001f)
        assertEquals(0.5f, SpaceSettings.parseOpacity(0.5)!!, 0.001f)
        assertEquals(700, SpaceSettings.parseWeight("bold"))
        assertEquals(300, SpaceSettings.parseWeight("light"))
        assertEquals(600, SpaceSettings.parseWeight(600))
    }

    @Test fun genericCurrentLocationWithQueryOrCoordsSeedsWeather() {
        val settings = sampleSettings()
        val weather = settings.getJSONObject("weather")
        weather.put("activeLocationId", "loc-now")
        val now = weather.getJSONArray("locations").getJSONObject(1)
        now.put("query", "Example Town")
        var place = SpaceSettings.parse(settings, 2L, "").weatherPlaceCandidate()
        assertEquals("Example Town", place?.city)
        now.remove("query")
        now.put("lat", 35.0).put("lon", 140.0)
        place = SpaceSettings.parse(settings, 3L, "").weatherPlaceCandidate()
        assertEquals("", place?.city)
        assertEquals(35.0, place!!.lat!!, 0.001)
        assertEquals(140.0, place.lon!!, 0.001)
    }

    @Test fun homeLocationIsCategoryOnlyUntilMuseResolvesIt() {
        val settings = JSONObject(
            """
            {"weather":{"activeLocationId":"home","locations":[
              {"id":"home","kind":"home","name":"自宅",
               "query":"Stored Address Must Not Be Used","lat":1.0,"lon":2.0}
            ]}}
            """.trimIndent(),
        )
        var data = SpaceSettings.parse(settings, 4L, "")
        assertEquals("home", data.weatherLocations.single().kind)
        assertNull(data.weatherPlaceCandidate())

        val home = settings.getJSONObject("weather")
            .getJSONArray("locations").getJSONObject(0)
        home.put("resolvedQuery", "Resolved City")
        data = SpaceSettings.parse(settings, 5L, "")
        assertEquals("Resolved City", data.weatherPlaceCandidate()?.city)
        assertNull(data.weatherPlaceCandidate()?.lat)
    }

    @Test fun otherLocationUsesAuthoredPlaceAndLegacyKindsNormalize() {
        val settings = JSONObject(
            """
            {"weather":{"activeLocationId":"office","locations":[
              {"id":"office","kind":"custom","name":"職場","query":"Example Town"}
            ]}}
            """.trimIndent(),
        )
        val data = SpaceSettings.parse(settings, 6L, "")
        assertEquals("other", data.weatherLocations.single().kind)
        assertEquals("Example Town", data.weatherPlaceCandidate()?.city)
    }

    @Test fun settingsOrderAndLanguage() {
        val settings = JSONObject(
            """
            {"language":"en-US",
             "settingsOrder":["language","media-volume",
               {"id":"token","enabled":false},{"id":"bogus"},"language"],
             "audio":{"alarmVolume":30}}
            """.trimIndent(),
        )
        val data = SpaceSettings.parse(settings, 7L, "")
        assertEquals("en", data.language)
        assertEquals(listOf("language", "mediaVolume"), data.settingsOrder)
        assertEquals(setOf("token"), data.settingsHiddenRows)
        val order = SpaceSettings.effectiveSettingsOrder(data)
        assertEquals(listOf("language", "mediaVolume"), order.take(2))
        assertFalse("token" in order)
        assertEquals(
            SpaceSettings.DEFAULT_SETTINGS_ORDER.size - 1, order.size,
        )
        assertEquals(30, data.alarmVolumePercent)
    }

    @Test fun profileLanguageKeysAndFallback() {
        assertEquals("language_a", ProfileLanguage.keyFor("A"))
        assertEquals("language_b", ProfileLanguage.keyFor("B"))
        // Unknown/blank slots are profile A, matching active-profile.txt
        // handling in the runtime.
        assertEquals("A", ProfileLanguage.normalizeSlot(null))
        assertEquals("A", ProfileLanguage.normalizeSlot("x"))
        assertEquals("B", ProfileLanguage.normalizeSlot(" b "))
        // Per-profile choice wins over the legacy global fallback.
        assertEquals("en", ProfileLanguage.resolve("en", "ja"))
        assertEquals("ja", ProfileLanguage.resolve("ja", "en"))
        // Unset profile falls back to the legacy global value.
        assertEquals("en", ProfileLanguage.resolve(null, "en"))
        assertEquals("en", ProfileLanguage.resolve("", "en-US"))
        // Nothing stored (or garbage) defaults to Japanese.
        assertEquals("ja", ProfileLanguage.resolve(null, null))
        assertEquals("ja", ProfileLanguage.resolve("fr", "de"))
    }

    @Test fun settingsOrderNestedAndLanguageAliases() {
        val settings = JSONObject(
            """{"ui":{"language":"日本語","settingsOrder":["volume","boot"]}}""",
        )
        val data = SpaceSettings.parse(settings, 8L, "")
        assertEquals("ja", data.language)
        assertEquals(listOf("mediaVolume", "boot"), data.settingsOrder)
        assertNull(SpaceSettings.normalizeLanguage("fr"))
        assertNull(SpaceSettings.normalizeSettingsRowId("nope"))
    }

    @Test fun parsesNightClock() {
        val settings = JSONObject("""{"display":{"nightClock":{
            "enabled":true,"enterLux":5,"exit_lux":15,"delaySeconds":10,
            "brightnessPercent":8,"overrideMinutes":30,
            "scheduleEnabled":true,"scheduleStart":"22:30","scheduleEnd":"06:45"}}}""")
        val c = SpaceSettings.parse(settings, 9L, "").nightClock!!
        assertEquals(5f, c.enterLux); assertEquals(15f, c.exitLux)
        assertEquals(10, c.delaySeconds); assertEquals(8, c.brightnessPercent)
        assertEquals(30, c.overrideMinutes); assertTrue(c.scheduleEnabled)
        assertEquals(22 * 60 + 30, c.scheduleStartMinute)
        assertEquals(6 * 60 + 45, c.scheduleEndMinute)
    }
}
