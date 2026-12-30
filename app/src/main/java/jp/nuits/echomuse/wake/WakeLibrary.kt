package jp.nuits.echomuse.wake

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal const val MIN_SPEAKER_CLIPS = 5
internal const val MIN_HOUSEHOLD_SOUNDS = 3

private fun JSONArray.strings() = List(length()) { getString(it) }

internal data class Speaker(val number: Int, val alias: String = "", val clips: List<String> = emptyList())

internal data class Candidate(
    val modelNumber: Int,
    val name: String,
    val model: FamilyModel,
    val aliases: Map<Int, String>,
)

/** One wake word and its examples. Household sounds are shared by the entire library. */
internal data class WakeProfile(
    val number: Int,
    val name: String,
    val nextMember: Int = 1,
    val speakers: List<Speaker> = emptyList(),
    val similarPhrases: List<String> = emptyList(),
    val model: FamilyModel? = null,
    val threshold: Int = 85,
) {
    fun addSpeaker() = copy(nextMember = nextMember + 1, speakers = speakers + Speaker(nextMember))

    fun changeClips(member: Int, update: (List<String>) -> List<String>) =
        copy(speakers = speakers.map { if (it.number == member) it.copy(clips = update(it.clips)) else it })

    private fun examples() = JSONObject()
        .put("modelNumber", number)
        .put("name", name)
        .put("speakers", JSONArray(speakers.map {
            JSONObject().put("number", it.number).put("alias", it.alias).put("clips", JSONArray(it.clips))
        }))
        .put("similarPhrases", JSONArray(similarPhrases))

    fun trainingData(householdSounds: List<String>) = examples()
        .put("extractor", EXTRACTOR).put("householdSounds", JSONArray(householdSounds))

    fun candidate(json: JSONObject): Candidate {
        require(json.opt("modelNumber") == number)
        val newName = json.opt("name")
        require(newName is String && newName.isNotBlank())
        val aliases = json.getJSONObject("aliases")
        require(aliases.length() == speakers.size)
        return Candidate(number, newName.checkedLabel(), FamilyModel.parse(json), speakers.associate {
            val alias = aliases.opt(it.number.toString())
            require(alias is String)
            it.number to alias.checkedLabel()
        })
    }

    fun json(): JSONObject = examples().put("nextMember", nextMember)
        .put("model", model?.json()).put("threshold", threshold)

    companion object {
        fun parse(json: JSONObject): WakeProfile {
            val rows = json.getJSONArray("speakers")
            return WakeProfile(
                json.getInt("modelNumber"), json.getString("name"), json.getInt("nextMember"),
                List(rows.length()) { i ->
                    val row = rows.getJSONObject(i)
                    Speaker(row.getInt("number"), row.getString("alias"), row.getJSONArray("clips").strings())
                },
                json.getJSONArray("similarPhrases").strings(),
                json.optJSONObject("model")?.let(FamilyModel::parse),
                json.getInt("threshold"),
            )
        }
    }
}

internal data class WakeLibrary(
    val nextModel: Int = 1,
    val profiles: List<WakeProfile> = emptyList(),
    val activeNumber: Int? = null, // null selects the built-in Hey Muse detector.
    val householdSounds: List<String> = emptyList(),
) {
    fun profile(number: Int) = profiles.first { it.number == number }
    val active get() = activeNumber?.let(::profile)

    fun canTrain(profile: WakeProfile) = householdSounds.size >= MIN_HOUSEHOLD_SOUNDS &&
        profile.speakers.isNotEmpty() && profile.speakers.all { it.clips.size >= MIN_SPEAKER_CLIPS }

    fun addModel(name: String) = copy(
        nextModel = nextModel + 1,
        profiles = profiles + WakeProfile(nextModel, name),
    )

    fun removeModel(number: Int) = copy(
        profiles = profiles.filterNot { it.number == number },
        activeNumber = activeNumber?.takeUnless { it == number },
    )

    fun select(number: Int?): WakeLibrary {
        require(number == null || profile(number).model != null)
        return copy(activeNumber = number)
    }

    fun update(number: Int, change: (WakeProfile) -> WakeProfile) = copy(
        profiles = profiles.map { if (it.number == number) change(it) else it },
    )

    fun applyCandidate(candidate: Candidate, cutoff: Int) = update(candidate.modelNumber) { profile ->
        profile.copy(
            name = candidate.name,
            speakers = profile.speakers.map { it.copy(alias = candidate.aliases.getValue(it.number)) },
            model = candidate.model,
            threshold = cutoff,
        )
    }.select(candidate.modelNumber)

    fun json(): JSONObject = JSONObject().put("nextModel", nextModel).put("activeNumber", activeNumber)
        .put("extractor", EXTRACTOR).put("householdSounds", JSONArray(householdSounds))
        .put("profiles", JSONArray(profiles.map { it.json() }))

    companion object {
        fun parse(json: JSONObject): WakeLibrary {
            require(json.getString("extractor") == EXTRACTOR)
            val rows = json.getJSONArray("profiles")
            return WakeLibrary(
                json.getInt("nextModel"),
                List(rows.length()) { WakeProfile.parse(rows.getJSONObject(it)) },
                json.opt("activeNumber") as Int?,
                json.getJSONArray("householdSounds").strings(),
            )
        }
    }
}

// Outside the gadget state directory. A transfer has no effect until Apply replaces this file.
internal class WakeStore(private val file: File) {
    @Volatile var library = if (file.isFile) WakeLibrary.parse(JSONObject(file.readText())) else WakeLibrary()
        private set

    @Synchronized
    fun update(change: (WakeLibrary) -> WakeLibrary) {
        val next = change(library)
        val temp = File(file.parentFile, file.name + ".new")
        try {
            temp.writeText(next.json().toString())
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            library = next
        } finally {
            temp.delete()
        }
    }
}
