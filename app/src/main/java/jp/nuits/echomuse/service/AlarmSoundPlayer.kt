package jp.nuits.echomuse.service

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong
import jp.nuits.muse.audio.SoundPlayer
import jp.nuits.muse.protocol.CommandFailure
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * sound.play playback on the alarm stream (USAGE_ALARM / STREAM_ALARM),
 * separate from media volume. The SDK's AndroidSoundPlayer uses a plain
 * MediaPlayer with no AudioAttributes, which defaults to STREAM_MUSIC,
 * so an alarm test that raised the volume left media volume raised.
 */
internal class AlarmSoundPlayer : SoundPlayer, Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val stops = AtomicLong()
    @Volatile private var closed = false
    @Volatile private var active: MediaPlayer? = null

    override val interruptions: Long get() = stops.get()
    override val state: SoundPlayer.State
        get() = when {
            closed -> SoundPlayer.State.CLOSED
            active != null -> SoundPlayer.State.BUSY
            else -> SoundPlayer.State.IDLE
        }

    override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int =
        suspendCancellableCoroutine { cont ->
            main.post {
                if (closed) {
                    cont.resumeWithException(CommandFailure("closed", "Sound player is closed"))
                    return@post
                }
                if (active != null) {
                    cont.resumeWithException(CommandFailure("busy", "Sound is already playing"))
                    return@post
                }
                val player = MediaPlayer()
                active = player
                var finished = false
                var durationMs = 0
                fun finish(error: Throwable?) {
                    if (finished) return
                    finished = true
                    main.removeCallbacksAndMessages(player)
                    if (active === player) active = null
                    try { player.release() } catch (_: Exception) {}
                    if (cont.isActive) {
                        if (error == null) cont.resume(durationMs) else cont.resumeWithException(error)
                    }
                }
                player.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                player.setDataSource(object : MediaDataSource() {
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                        if (position >= mp3.size) return -1
                        val n = minOf(size.toLong(), mp3.size - position).toInt()
                        System.arraycopy(mp3, position.toInt(), buffer, offset, n)
                        return n
                    }
                    override fun getSize(): Long = mp3.size.toLong()
                    override fun close() {}
                })
                player.setOnCompletionListener { finish(null) }
                player.setOnErrorListener { _, _, _ ->
                    finish(CommandFailure("failed", "Sound playback failed")); true
                }
                player.setOnPreparedListener {
                    try {
                        beforeStart()
                        durationMs = it.duration
                        it.start()
                        val timeout = minOf(limitMs.toLong(), it.duration.toLong() + 500L)
                            .coerceAtLeast(500L)
                        main.postDelayed({ finish(null) }, player, timeout)
                    } catch (e: Exception) {
                        finish(e)
                    }
                }
                cont.invokeOnCancellation {
                    stops.incrementAndGet()
                    main.post { finish(CommandFailure("interrupted", "Sound was stopped")) }
                }
                try {
                    player.prepareAsync()
                } catch (e: Exception) {
                    finish(e)
                }
            }
        }

    override fun close() {
        closed = true
        stops.incrementAndGet()
        main.post {
            val player = active
            active = null
            if (player != null) {
                main.removeCallbacksAndMessages(player)
                try { player.release() } catch (_: Exception) {}
            }
        }
    }
}
