package jp.nuits.echomuse.wake

import java.io.File
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun sampleModel() = JSONObject()
    .put("version", 1).put("extractor", EXTRACTOR).put("name", "ねえ、ひまり")
    .put("threshold", 82).put("center", FloatArray(96).packed())
    .put("scale", FloatArray(96) { 1f }.packed())
    .put("reference", FloatArray(384) { if (it % 96 == 95) 0.5f else 0f }.packed())
    .put("w1", FloatArray(1536 * 32).apply { this[1535 * 32 + 31] = 2f }.packed())
    .put("b1", FloatArray(32).packed())
    .put("w2", FloatArray(32).apply { this[31] = 3f }.packed())
    .put("b2", floatArrayOf(-3f).packed())
    .put("aliases", JSONObject().put("1", "家族A"))

class WakeLibraryTest {
    @Test fun deletionDoesNotReuseNumbersAndPartialRegistrationSurvivesRestart() {
        val dir = createTempDirectory().toFile()
        val file = File(dir, "wake.json")
        val store = WakeStore(file)
        store.update { it.addSpeaker().addSpeaker().changeClips(2) { listOf("clip") } }
        store.update { it.copy(speakers = it.speakers.drop(1)).addSpeaker() }
        val restored = WakeStore(file).library
        assertEquals(listOf(2, 3), restored.speakers.map { it.number })
        assertEquals(listOf("clip"), restored.speakers.first().clips)
        assertFalse(restored.ready)
        file.delete()
        dir.delete()
    }

    @Test fun modelAndAliasesStayPendingUntilApplication() {
        val lib = WakeLibrary().addSpeaker().changeClips(1) { List(5) { "clip" } }
        assertFalse(lib.ready)
        val ready = lib.copy(negatives = List(3) { "other" })
        assertTrue(ready.ready)
        val candidate = ready.candidate(sampleModel())
        assertNull(ready.active)
        assertTrue(ready.speakers.single().alias.isBlank())
        val updated = ready.applyCandidate(candidate, 72)
        val restored = WakeLibrary.parse(JSONObject(updated.json().toString()))
        assertEquals("家族A", restored.speakers.single().alias)
        assertEquals(72, restored.threshold)
        assertEquals("ねえ、ひまり", restored.active!!.name)
        assertFalse(restored.trainingData().has("model"))
        assertNull(restored.copy(selected = false).active)
        assertNotNull(restored.copy(selected = false).model)
    }

    @Test fun incompatibleModelsAndInvalidNamesAreRejected() {
        val lib = WakeLibrary().addSpeaker()
        val malformed = listOf(
            "extractor" to "different", "version" to 2, "threshold" to 0,
            "name" to 1, "threshold" to 61.9, "version" to "1", "threshold" to "55",
            "name" to " ", "name" to "x".repeat(41), "aliases" to JSONObject().put("2", "a"),
            "b2" to "abc", "w1" to "!", "scale" to FloatArray(96).packed(),
            "b2" to 123456, "reference" to FloatArray(384).packed(),
            "b2" to floatArrayOf(Float.NaN).packed(),
        )
        for ((key, value) in malformed) {
            assertThrows(IllegalArgumentException::class.java) {
                lib.candidate(sampleModel().put(key, value))
            }
        }
    }

    @Test fun fixedDenseLayoutAndTwoAdjacentScores() {
        val model = FamilyModel.parse(sampleModel())
        val frame = FloatArray(96).apply { this[95] = 1f }
        val scorer = FamilyScorer(model)
        repeat(STEPS) { assertEquals(0f, scorer.append(frame), 0f) }
        assertEquals(.952574f, scorer.append(frame), .00001f)
        assertEquals(.047426f, scorer.append(FloatArray(96)), .00001f)
        assertEquals(.047426f, scorer.append(frame), .00001f)
        assertEquals(.952574f, scorer.peak, .00001f)
        val unrelated = FloatArray(INPUTS).apply { this[lastIndex] = 1f }
        assertEquals(.0625f, model.score(unrelated), .00001f)
    }

    @Test fun onlyFeatureFramesAreSavedAndSilenceIsRejectedForSpeech() = runBlocking {
        val silence = Enrollment(false)
        val fan = Enrollment(false)
        val speech = Enrollment(false)
        val other = Enrollment(true)
        repeat(50) { i ->
            silence.append(FloatArray(96), 0f)
            fan.append(FloatArray(96), 1100f + (i % 3) * 100f)
            speech.append(FloatArray(96) { i.toFloat() }, if (i in 10..20) 12000f else 1100f)
            other.append(FloatArray(96), 0f)
        }
        assertTrue(silence.result.isCancelled)
        assertTrue(fan.result.isCancelled)
        val clip = speech.result.await().floats(18 * 96)
        assertEquals(6f, clip.first(), 0f)
        assertEquals(23f, clip.last(), 0f)
        assertEquals(50 * 96 * 4, Base64.getDecoder().decode(other.result.await()).size)
    }
}
