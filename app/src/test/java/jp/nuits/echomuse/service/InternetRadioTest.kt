package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InternetRadioTest {
    @Test
    fun parseSearchKeepsAudioStationsOnly() {
        val json = """
            {"body":[
              {"text":"Local","type":"link","URL":"https://opml.radiotime.com/Browse.ashx"},
              {"text":"Stations","children":[
                {"text":"NHK Radio 1","type":"audio","guide_id":"s123",
                 "URL":"https://opml.radiotime.com/Tune.ashx?id=s123",
                 "subtext":"Tokyo","bitrate":48},
                {"text":"Jazz FM","type":"audio","guide_id":"s456",
                 "URL":"https://opml.radiotime.com/Tune.ashx?id=s456"},
                {"text":"NHK Radio 1","type":"audio","guide_id":"s123",
                 "URL":"https://opml.radiotime.com/Tune.ashx?id=s123"}
              ]}
            ]}
        """.trimIndent()
        val stations = TuneInDirectory.parseSearch(json)
        assertEquals(listOf("s123", "s456"), stations.map { it.id })
        assertEquals("Tokyo", stations[0].detail)
        assertEquals(48, stations[0].bitrate)
    }

    @Test
    fun parseStreamUrlsFiltersAndDedupes() {
        val urls = TuneInDirectory.parseStreamUrls(
            "https://example.com/a.mp3\n\nnot a url\nhttp://example.com/b.aac\nhttps://example.com/a.mp3\n",
        )
        assertEquals(
            listOf("https://example.com/a.mp3", "http://example.com/b.aac"),
            urls,
        )
    }

    @Test
    fun outputChoiceRoundTrip() {
        assertEquals(AudioOutputChoice.WIRED, AudioOutputChoice.fromId("wired"))
        assertEquals(AudioOutputChoice.AUTO, AudioOutputChoice.fromId("bogus"))
        assertTrue(
            AudioOutputSnapshot(
                AudioOutputChoice.WIRED, true, false, false, null, null, false,
            ).choiceAvailable.not(),
        )
    }
}
