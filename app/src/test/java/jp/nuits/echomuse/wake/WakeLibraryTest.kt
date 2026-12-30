package jp.nuits.echomuse.wake

import java.io.File
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun sampleModel(number: Int = 1) = JSONObject().put("modelNumber", number)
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
        store.update { it.addModel("モデル01").update(1) { profile ->
            profile.addSpeaker().addSpeaker().changeClips(2) { listOf("clip") }
        } }
        store.update { it.update(1) { p -> p.copy(speakers = p.speakers.drop(1)).addSpeaker() } }
        store.update { it.addModel("モデル02").removeModel(2) }
        val restored = WakeStore(file).library
        assertEquals(3, restored.nextModel)
        assertEquals(listOf(1, 3), restored.addModel("モデル03").profiles.map { it.number })
        assertNull(restored.active)
        val profile = restored.profile(1)
        assertEquals(listOf(2, 3), profile.speakers.map { it.number })
        assertEquals(listOf("clip"), profile.speakers.first().clips)
        assertFalse(profile.ready)
        file.delete()
        dir.delete()
    }

    @Test fun modelAndAliasesStayPendingUntilApplication() {
        val lib = WakeLibrary().addModel("モデル01").update(1) { profile ->
            profile.addSpeaker().changeClips(1) { List(5) { "clip" } }
        }
        assertFalse(lib.profile(1).ready)
        val ready = lib.update(1) { it.copy(negatives = List(3) { "other" }) }
        assertTrue(ready.profile(1).ready)
        val candidate = ready.profile(1).candidate(sampleModel())
        assertNull(ready.active)
        assertEquals("モデル01", ready.profile(1).name)
        assertTrue(ready.profile(1).speakers.single().alias.isBlank())
        val updated = ready.applyCandidate(candidate, 72)
        val restored = WakeLibrary.parse(JSONObject(updated.json().toString()))
        assertEquals("家族A", restored.profile(1).speakers.single().alias)
        assertEquals(72, restored.profile(1).threshold)
        assertEquals("ねえ、ひまり", restored.active!!.name)
        assertEquals("ねえ、ひまり", restored.profile(1).trainingData().getString("name"))
        assertFalse(restored.profile(1).trainingData().has("model"))
        assertNull(restored.select(null).active)
        assertNotNull(restored.select(null).profile(1).model)
    }

    @Test fun trainingSelectionAndDeletionAffectOnlyTheChosenModel() {
        fun enroll(profile: WakeProfile) = profile.addSpeaker()
            .changeClips(1) { List(5) { "voice-" + profile.number } }
            .changeClips(null) { List(3) { "noise-" + profile.number } }
        val one = WakeLibrary().addModel("モデル01").update(1, ::enroll)
        val first = one.applyCandidate(one.profile(1).candidate(sampleModel()), 67)
        val both = first.addModel("モデル02").update(2, ::enroll)
        assertSame(first.active, both.active)
        assertThrows(IllegalArgumentException::class.java) { both.select(2) }
        val data = both.profile(2).trainingData()
        assertEquals(2, data.getInt("modelNumber"))
        assertEquals("モデル02", data.getString("name"))
        assertEquals(1, data.getJSONArray("speakers").getJSONObject(0).getInt("number"))
        assertFalse(data.toString().contains("voice-1"))
        assertFalse(data.toString().contains("noise-1"))
        assertFalse(data.toString().contains("家族A"))
        val transfer = sampleModel(2).put("name", "モデル02").put("aliases", JSONObject().put("1", "家族B"))
        val trained = both.applyCandidate(both.profile(2).candidate(transfer), 83)
        assertSame(first.active, trained.profile(1))
        assertEquals("モデル02", trained.active!!.name)
        val renamed = trained.applyCandidate(trained.profile(2).candidate(transfer.put("name", "ミント")), 79)
        val restored = WakeLibrary.parse(JSONObject(renamed.json().toString()))
        assertEquals("ミント", restored.active!!.name)
        assertEquals("家族B", restored.profile(2).speakers.single().alias)
        assertEquals(79, restored.active!!.threshold)
        assertEquals(67, restored.select(1).active!!.threshold)
        assertEquals("家族A", restored.profile(1).speakers.single().alias)
        assertEquals("ねえ、ひまり", restored.select(1).active!!.name)
        assertEquals("ミント", restored.removeModel(1).active!!.name)
        assertNull(restored.removeModel(2).active)
        assertEquals(listOf(1), restored.removeModel(2).profiles.map { it.number })
    }

    @Test fun incompatibleModelsAndInvalidNamesAreRejected() {
        val profile = WakeProfile(1, "モデル01").addSpeaker()
        val malformed = listOf(
            "modelNumber" to 2, "modelNumber" to "1",
            "extractor" to "different", "version" to 2, "threshold" to 0,
            "name" to 1, "threshold" to 61.9, "version" to "1", "threshold" to "55",
            "name" to " ", "name" to "x".repeat(41), "aliases" to JSONObject().put("2", "a"),
            "b2" to "abc", "w1" to "!", "scale" to FloatArray(96).packed(),
            "b2" to 123456, "reference" to FloatArray(384).packed(),
            "b2" to floatArrayOf(Float.NaN).packed(),
        )
        for ((key, value) in malformed) {
            assertThrows(IllegalArgumentException::class.java) {
                profile.candidate(sampleModel().put(key, value))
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
