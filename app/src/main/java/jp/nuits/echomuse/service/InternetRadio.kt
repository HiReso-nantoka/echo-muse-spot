package jp.nuits.echomuse.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.PowerManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class RadioStation(
    val id: String,
    val name: String,
    val detail: String = "",
    val bitrate: Int = 0,
)

/**
 * Internet radio via TuneIn's public OPML directory (opml.radiotime.com):
 * Search.ashx finds stations, Tune.ashx resolves playable stream URLs.
 * No account/API key is used; the partner Platform API (OAuth, signed
 * agreement) is not required for this directory access. Streams are
 * played directly from the station, never proxied or recorded.
 */
object TuneInDirectory {
    private const val BASE = "https://opml.radiotime.com"

    fun search(query: String, limit: Int = 12): List<RadioStation> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val text = httpGet("$BASE/Search.ashx?query=$q&render=json")
            ?: return emptyList()
        return parseSearch(text).take(limit)
    }

    /** Local/featured stations for an empty query (directory home). */
    fun featured(limit: Int = 12): List<RadioStation> {
        val text = httpGet("$BASE/Browse.ashx?c=local&render=json")
            ?: return emptyList()
        return parseSearch(text).take(limit)
    }

    /** Playable stream URLs for a station, best first as returned. */
    fun streamUrls(stationId: String): List<String> {
        val id = URLEncoder.encode(stationId, "UTF-8")
        val text = httpGet("$BASE/Tune.ashx?id=$id&formats=mp3,aac,ogg")
            ?: return emptyList()
        return parseStreamUrls(text)
    }

    internal fun parseSearch(json: String): List<RadioStation> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<RadioStation>()
        fun walk(node: JSONObject) {
            val type = node.optString("type")
            val id = node.optString("guide_id")
                .ifBlank { node.optString("preset_id") }
            val text = node.optString("text").trim()
            // Station entries carry a guide id starting with 's' and a
            // Tune.ashx URL; category/link entries are navigation only.
            val url = node.optString("URL")
            if (text.isNotBlank() && id.isNotBlank() &&
                (type == "audio" || url.contains("Tune.ashx", ignoreCase = true))
            ) {
                if (out.none { it.id == id }) {
                    out += RadioStation(
                        id = id,
                        name = text,
                        detail = node.optString("subtext").trim()
                            .ifBlank { node.optString("genre_name").trim() },
                        bitrate = node.optInt("bitrate", 0),
                    )
                }
            }
            val children = node.optJSONArray("children") ?: return
            for (i in 0 until children.length()) {
                children.optJSONObject(i)?.let(::walk)
            }
        }
        val body = root.optJSONArray("body") ?: return emptyList()
        for (i in 0 until body.length()) {
            body.optJSONObject(i)?.let(::walk)
        }
        return out
    }

    internal fun parseStreamUrls(text: String): List<String> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .distinct()
            .toList()

    private fun httpGet(url: String): String? = runCatching {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", "EchoMuse/0.2 (internet radio)")
        conn.setRequestProperty("Accept", "application/json, text/plain")
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}

enum class RadioState { STOPPED, LOADING, PLAYING, ERROR }

data class RadioStatus(
    val state: RadioState = RadioState.STOPPED,
    val station: RadioStation? = null,
    val message: String = "",
    val routedToChoice: Boolean = true,
)

/**
 * Single-stream radio player. Holds audio focus (ducking is refused so a
 * call/wake interaction wins), keeps a partial wake lock while playing,
 * and re-applies the preferred output when devices change mid-stream.
 */
class InternetRadioPlayer(private val context: Context) {
    var status: RadioStatus = RadioStatus()
        private set
    var onStatus: ((RadioStatus) -> Unit)? = null

    private var player: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var unregisterDevices: (() -> Unit)? = null
    private var streamCandidates: List<String> = emptyList()
    private var streamIndex = 0

    private val audioManager: AudioManager?
        get() = context.getSystemService(AudioManager::class.java)

    private fun emit(next: RadioStatus) {
        status = next
        onStatus?.invoke(next)
    }

    fun play(station: RadioStation, urls: List<String>) {
        stopInternal(keepStatus = true)
        if (urls.isEmpty()) {
            emit(RadioStatus(RadioState.ERROR, station, "no stream"))
            return
        }
        streamCandidates = urls
        streamIndex = 0
        emit(RadioStatus(RadioState.LOADING, station))
        requestFocus()
        unregisterDevices = AudioOutputs.observe(context) {
            // Jack plugged/unplugged or Bluetooth (dis)connected while
            // playing: re-apply the preferred output live.
            player?.let { p ->
                val routed = AudioOutputs.applyTo(context, p)
                if (status.state == RadioState.PLAYING ||
                    status.state == RadioState.LOADING
                ) {
                    emit(status.copy(routedToChoice = routed))
                }
            }
        }
        startCandidate(station)
    }

    private fun startCandidate(station: RadioStation) {
        val url = streamCandidates.getOrNull(streamIndex)
        if (url == null) {
            emit(RadioStatus(RadioState.ERROR, station, "stream failed"))
            stopInternal(keepStatus = true)
            return
        }
        val p = MediaPlayer()
        player = p
        p.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        )
        p.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
        val routed = AudioOutputs.applyTo(context, p)
        p.setOnPreparedListener {
            it.start()
            emit(RadioStatus(RadioState.PLAYING, station, routedToChoice = routed))
        }
        p.setOnErrorListener { _, what, extra ->
            // Try the next mirror/format before giving up.
            streamIndex++
            runCatching { p.release() }
            if (player === p) player = null
            if (streamIndex < streamCandidates.size) {
                emit(RadioStatus(RadioState.LOADING, station, "retry"))
                startCandidate(station)
            } else {
                emit(RadioStatus(RadioState.ERROR, station, "error $what/$extra"))
                stopInternal(keepStatus = true)
            }
            true
        }
        runCatching {
            p.setDataSource(url)
            p.prepareAsync()
        }.onFailure {
            streamIndex++
            runCatching { p.release() }
            if (player === p) player = null
            startCandidate(station)
        }
    }

    fun stop() {
        stopInternal(keepStatus = false)
        emit(RadioStatus())
    }

    /** Re-apply output choice after the user changes it in Settings. */
    fun refreshOutput() {
        player?.let { p ->
            val routed = AudioOutputs.applyTo(context, p)
            emit(status.copy(routedToChoice = routed))
        }
    }

    private fun stopInternal(keepStatus: Boolean) {
        unregisterDevices?.invoke()
        unregisterDevices = null
        player?.let { p ->
            runCatching { p.stop() }
            runCatching { p.release() }
        }
        player = null
        focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        focusRequest = null
        if (!keepStatus) status = RadioStatus()
    }

    private fun requestFocus() {
        val am = audioManager ?: return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener { change ->
                // A call or another app taking focus stops the radio;
                // ducking is not offered for a bedside clock.
                if (change == AudioManager.AUDIOFOCUS_LOSS ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    stop()
                }
            }
            .build()
        focusRequest = request
        am.requestAudioFocus(request)
    }
}
