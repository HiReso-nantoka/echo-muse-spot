package jp.nuits.echomuse.wake

import java.io.File
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun sampleModel(number: Int = 1) = JSONObject().put("modelNumber", number)
    .put("version", MODEL_VERSION).put("extractor", EXTRACTOR).put("name", "ねえ、ひまり")
    .put("threshold", 82).put("center", FloatArray(96).packed())
    .put("scale", FloatArray(96) { 1f }.packed())
    .put("pw", FloatArray(96 * 16).apply { this[95 * 16 + 15] = 1f }.packed())
    .put("pb", FloatArray(16).packed())
    .put("w1", FloatArray(256 * 32).apply { this[255 * 32 + 31] = 2f }.packed())
    .put("b1", FloatArray(32).packed())
    .put("w2", FloatArray(32).apply { this[31] = 3f }.packed())
    .put("b2", floatArrayOf(-3f).packed())
    .put("aliases", JSONObject().put("1", "家族A"))

class WakeLibraryTest {
    @Test fun unreadableDataIsProtectedUntilExplicitReset() {
        val dir = createTempDirectory().toFile()
        val file = File(dir, "wake.json")
        val empty = WakeLibrary().json()
        for (data in listOf("{", "{}", empty.put("activeNumber", 99).toString(),
            WakeLibrary().addModel("A").json().put("activeNumber", 1).toString(),
            WakeLibrary().json().put("extractor", "invalid").toString())) {
            file.writeText(data)
            val broken = WakeStore(file)
            assertTrue(broken.loadFailed)
            assertThrows(IllegalStateException::class.java) { broken.update { WakeLibrary() } }
            assertEquals(data, file.readText())
            broken.resetUnreadable()
            assertFalse(broken.loadFailed)
            assertEquals(WakeLibrary(), WakeStore(file).library)
            assertThrows(IllegalStateException::class.java) { broken.resetUnreadable() }
        }
        file.delete()
        dir.delete()
    }

    @Test fun duplicateNamesAreNumberedOnlyForDisplay() {
        val library = WakeLibrary().addModel("Hey Muse").addModel("A").addModel("A").addModel("B")
        assertEquals(listOf("#01 · Hey Muse", "#02 · A", "#03 · A", "B"),
            library.profiles.map { library.modelLabel(it.number, "Hey Muse") })
        assertEquals("#04 · A", library.modelLabel(4, "Hey Muse", "A"))
        assertEquals("A", library.removeModel(2).modelLabel(3, "Hey Muse"))
        val model = WakeProfile(1, "A", speakers = listOf(
            Speaker(1, "家族"), Speaker(2, "家族"), Speaker(3, "メンバー04"), Speaker(4), Speaker(5)))
        assertEquals(listOf("#01 · 家族", "#02 · 家族", "#03 · メンバー04", "#04 · メンバー04", "メンバー05"),
            model.speakers.map { s -> model.memberLabel(s) { "メンバー0$it" } })
        assertEquals("家族", model.speakers.first().alias)
    }

    @Test fun speechNeedsOneSustainedGroupAndCanIncludeShortPauses() = runBlocking {
        fun record(active: List<Int>, noise: List<Int> = emptyList(), quietSpeech: Boolean = false, rustle: List<Int> = emptyList()): Enrollment {
            val speech = Enrollment(false)
            repeat(ENROLL_STEPS) { i ->
                speech.append(FloatArray(96) { i.toFloat() }, when (i) {
                    in active -> if (quietSpeech) 260f else 5000f
                    in rustle -> 600f
                    in noise -> 9_000_000f
                    else -> 100f
                })
            }
            return speech
        }
        val voice = listOf(9, 10, 11, 14, 15, 16)
        assertEquals(record(voice).result.await(), record(voice, listOf(33, 34)).result.await())
        // Quiet far-field speech (+4 dB over room floor) and minor early rustles (<20% of speech peak) succeed.
        assertEquals(record(voice).result.await(), record(voice, quietSpeech = true).result.await())
        assertEquals(record(listOf(22, 23, 24, 26, 27, 28)).result.await(),
            record(listOf(22, 23, 24, 26, 27, 28), rustle = listOf(2, 3, 4)).result.await())
        assertEquals(19f, record(voice).result.await().floats(18 * 96).last(), 0f)
        val paused = (4..8).toList() + (17..22).toList()
        assertEquals(25f, record(paused, listOf(36)).result.await().floats(18 * 96).last(), 0f)
        assertTrue(record(voice + listOf(30, 31, 32)).result.isCancelled)
        assertTrue(record(listOf(5, 15, 25)).result.isCancelled)
    }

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
        assertFalse(restored.canTrain(profile))
        file.delete()
        dir.delete()
    }

    @Test fun modelAndAliasesStayPendingUntilApplication() {
        val lib = WakeLibrary().addModel("モデル01").update(1) { profile ->
            profile.addSpeaker().changeClips(1) { List(5) { "clip" } }
        }
        assertFalse(lib.canTrain(lib.profile(1)))
        val ready = lib.copy(householdSounds = List(3) { "other" })
        assertTrue(ready.canTrain(ready.profile(1)))
        val candidate = ready.profile(1).candidate(sampleModel())
        assertNull(ready.active)
        assertEquals("モデル01", ready.profile(1).name)
        assertTrue(ready.profile(1).speakers.single().alias.isBlank())
        val updated = ready.applyCandidate(candidate, 72)
        val restored = WakeLibrary.parse(JSONObject(updated.json().toString()))
        assertEquals("家族A", restored.profile(1).speakers.single().alias)
        assertEquals(72, restored.profile(1).threshold)
        assertEquals("ねえ、ひまり", restored.active!!.name)
        val data = restored.profile(1).trainingData(restored.householdSounds)
        assertEquals("ねえ、ひまり", data.getString("name"))
        assertFalse(data.has("model"))
        assertNull(restored.select(null).active)
        assertNotNull(restored.select(null).profile(1).model)
    }

    @Test fun householdSoundsAreRequiredOnceAndSimilarPhrasesAreOptional() {
        val lib = WakeLibrary(householdSounds = listOf("a", "b", "c")).addModel("モデル01")
        assertFalse(lib.canTrain(lib.profile(1)))
        val both = lib.addModel("モデル02")
            .update(1) { it.addSpeaker().changeClips(1) { List(5) { "voice" } } }
            .update(2) { it.addSpeaker().changeClips(1) { List(5) { "voice" } } }
        assertTrue(both.profiles.all(both::canTrain))
        val incomplete = both.update(2) { it.addSpeaker().changeClips(2) { List(4) { "voice" } } }
        assertTrue(incomplete.canTrain(incomplete.profile(1)))
        assertFalse(incomplete.canTrain(incomplete.profile(2)))
        val short = both.copy(householdSounds = listOf("a", "b"))
            .update(1) { it.copy(similarPhrases = List(3) { "similar" }) }
        assertFalse(short.profiles.any(short::canTrain))
    }

    @Test fun editingSharedSoundsAffectsFutureTrainingWithoutChangingTrainedModels() {
        val sounds = listOf("shared-a", "shared-b", "shared-c")
        val lib = WakeLibrary(householdSounds = sounds).addModel("モデル01")
            .update(1) { it.addSpeaker().changeClips(1) { List(5) { "voice" } }.copy(similarPhrases = listOf("phrase")) }
        val trained = lib.applyCandidate(lib.profile(1).candidate(sampleModel()), 72)
        val changed = trained.copy(householdSounds = sounds + "shared-d")
        assertSame(trained.active, changed.active)
        val stored = changed.json()
        assertFalse(stored.getJSONArray("profiles").getJSONObject(0).has("householdSounds"))
        val restored = WakeLibrary.parse(JSONObject(stored.toString()))
        val data = restored.profile(1).trainingData(restored.householdSounds)
        assertEquals("shared-d", data.getJSONArray("householdSounds").getString(3))
        assertEquals("phrase", data.getJSONArray("similarPhrases").getString(0))
        val cleared = restored.copy(householdSounds = emptyList())
        assertFalse(cleared.canTrain(cleared.profile(1)))
        assertSame(restored.active, cleared.active)
        assertNotNull(cleared.active!!.model)
        assertEquals(72, cleared.active!!.threshold)
        val empty = WakeLibrary.parse(JSONObject(restored.removeModel(1).json().toString()))
        assertTrue(empty.profiles.isEmpty())
        assertEquals(changed.householdSounds, empty.householdSounds)
        assertTrue(empty.addModel("モデル02").profile(2).similarPhrases.isEmpty())
    }

    @Test fun trainingSelectionAndDeletionAffectOnlyTheChosenModel() {
        fun enroll(profile: WakeProfile) = profile.addSpeaker()
            .changeClips(1) { List(5) { "voice-" + profile.number } }
            .copy(similarPhrases = listOf("phrase-" + profile.number))
        val one = WakeLibrary(householdSounds = listOf("a", "b", "c")).addModel("モデル01").update(1, ::enroll)
        val first = one.applyCandidate(one.profile(1).candidate(sampleModel()), 67)
        val both = first.addModel("モデル02").update(2, ::enroll)
        assertSame(first.active, both.active)
        assertThrows(IllegalArgumentException::class.java) { both.select(2) }
        val data = both.profile(2).trainingData(both.householdSounds)
        assertEquals(2, data.getInt("modelNumber"))
        assertEquals("モデル02", data.getString("name"))
        assertEquals(1, data.getJSONArray("speakers").getJSONObject(0).getInt("number"))
        assertFalse(data.toString().contains("voice-1"))
        assertFalse(data.toString().contains("phrase-1"))
        assertEquals("phrase-2", data.getJSONArray("similarPhrases").getString(0))
        assertEquals(3, data.getJSONArray("householdSounds").length())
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
        assertEquals(listOf("phrase-1"), restored.profile(1).similarPhrases)
        assertEquals(listOf("phrase-2"), restored.profile(2).similarPhrases)
        assertEquals(one.householdSounds, restored.householdSounds)
        assertEquals("ねえ、ひまり", restored.select(1).active!!.name)
        assertEquals("ミント", restored.removeModel(1).active!!.name)
        assertNull(restored.removeModel(2).active)
        assertEquals(listOf(1), restored.removeModel(2).profiles.map { it.number })
    }

    @Test fun incompatibleModelsAndInvalidNamesAreRejected() {
        val profile = WakeProfile(1, "モデル01").addSpeaker()
        val malformed = listOf(
            "modelNumber" to 2, "modelNumber" to "1",
            "extractor" to "different", "version" to 1, "version" to 3, "threshold" to 0,
            "name" to 1, "threshold" to 61.9, "version" to "2", "threshold" to "55",
            "name" to " ", "name" to "x".repeat(41), "aliases" to JSONObject().put("2", "a"),
            "b2" to "abc", "w1" to "!", "pw" to "!", "scale" to FloatArray(96).packed(),
            "b2" to 123456, "pb" to FloatArray(15).packed(),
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
        // Batch score(features) and incremental FamilyScorer must match identically.
        val window = FloatArray(INPUTS).apply { this[lastIndex] = 1f }
        assertEquals(.952574f, model.score(window), .00001f)
        assertEquals(.047426f, model.score(FloatArray(INPUTS)), .00001f)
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
