package jp.nuits.echomuse.wake

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class Speaker(val number: Int, val alias: String = "", val clips: List<String> = emptyList())

internal data class Candidate(val model: FamilyModel, val aliases: Map<Int, String>)

internal data class WakeLibrary(
    val next: Int = 1,
    val speakers: List<Speaker> = emptyList(),
    val negatives: List<String> = emptyList(),
    val model: FamilyModel? = null,
    val selected: Boolean = false,
    val threshold: Int = 85,
) {
    val active get() = model.takeIf { selected }
    val ready get() = speakers.isNotEmpty() && speakers.all { it.clips.size >= 5 } && negatives.size >= 3

    fun addSpeaker() = copy(next = next + 1, speakers = speakers + Speaker(next))

    fun changeClips(number: Int?, update: (List<String>) -> List<String>): WakeLibrary =
        if (number == null) copy(negatives = update(negatives))
        else copy(speakers = speakers.map { if (it.number == number) it.copy(clips = update(it.clips)) else it })

    fun trainingData() = JSONObject()
        .put("extractor", EXTRACTOR)
        .put("name", model?.name.orEmpty())
        .put("speakers", JSONArray(speakers.map {
            JSONObject().put("number", it.number).put("alias", it.alias).put("clips", JSONArray(it.clips))
        }))
        .put("negatives", JSONArray(negatives))

    fun candidate(json: JSONObject): Candidate {
        val aliases = json.getJSONObject("aliases")
        require(aliases.length() == speakers.size)
        return Candidate(FamilyModel.parse(json), speakers.associate {
            val alias = aliases.opt(it.number.toString())
            require(alias is String)
            it.number to alias.checkedLabel()
        })
    }

    fun applyCandidate(candidate: Candidate, cutoff: Int) = copy(
        speakers = speakers.map { it.copy(alias = candidate.aliases.getValue(it.number)) },
        model = candidate.model,
        selected = true,
        threshold = cutoff,
    )

    fun json(): JSONObject = trainingData().put("next", next).put("model", model?.json())
        .put("selected", selected).put("threshold", threshold)

    companion object {
        private fun JSONArray.strings() = List(length()) { getString(it) }

        fun parse(json: JSONObject): WakeLibrary {
            require(json.getString("extractor") == EXTRACTOR)
            val rows = json.getJSONArray("speakers")
            return WakeLibrary(
                json.getInt("next"),
                List(rows.length()) { i ->
                    val row = rows.getJSONObject(i)
                    Speaker(row.getInt("number"), row.getString("alias"), row.getJSONArray("clips").strings())
                },
                json.getJSONArray("negatives").strings(),
                json.optJSONObject("model")?.let(FamilyModel::parse),
                json.getBoolean("selected"), json.getInt("threshold"),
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
