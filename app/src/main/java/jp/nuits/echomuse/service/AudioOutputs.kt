package jp.nuits.echomuse.service

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper

/** Preferred media output. AUTO keeps Android's normal routing (which
 *  normally prefers a connected 3.5mm jack, then Bluetooth A2DP, then the
 *  built-in speaker). The explicit choices only steer this app's radio
 *  MediaPlayer via setPreferredDevice; call audio stays with the SDK. */
enum class AudioOutputChoice(val id: String) {
    AUTO("auto"), SPEAKER("speaker"), WIRED("wired"), BLUETOOTH("bluetooth");

    companion object {
        fun fromId(id: String?): AudioOutputChoice =
            entries.firstOrNull { it.id == id } ?: AUTO
    }
}

data class AudioOutputSnapshot(
    val choice: AudioOutputChoice,
    val speakerAvailable: Boolean,
    val wiredAvailable: Boolean,
    val bluetoothAvailable: Boolean,
    val wiredName: String?,
    val bluetoothName: String?,
    val bluetoothInputAvailable: Boolean,
) {
    /** Whether the chosen explicit output currently exists. */
    val choiceAvailable: Boolean
        get() = when (choice) {
            AudioOutputChoice.AUTO, AudioOutputChoice.SPEAKER -> true
            AudioOutputChoice.WIRED -> wiredAvailable
            AudioOutputChoice.BLUETOOTH -> bluetoothAvailable
        }
}

object AudioOutputs {
    private const val PREFS = "audio_outputs"
    private const val KEY_CHOICE = "choice"

    // The Spot's 3.5mm jack is a stereo line/headphone output. Depending on
    // the HAL it can surface as any of these types; accept all of them.
    private val WIRED_TYPES = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_AUX_LINE,
    )

    fun choice(context: Context): AudioOutputChoice =
        AudioOutputChoice.fromId(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_CHOICE, null),
        )

    fun setChoice(context: Context, choice: AudioOutputChoice) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_CHOICE, choice.id).apply()
    }

    private fun outputs(context: Context): List<AudioDeviceInfo> =
        context.getSystemService(AudioManager::class.java)
            ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.toList().orEmpty()

    private fun inputs(context: Context): List<AudioDeviceInfo> =
        context.getSystemService(AudioManager::class.java)
            ?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.toList().orEmpty()

    fun snapshot(context: Context): AudioOutputSnapshot {
        val outs = outputs(context)
        val wired = outs.firstOrNull { it.type in WIRED_TYPES }
        val bluetooth = outs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
        // A2DP sink (phone -> Spot) shows up as an input-side device on
        // Android when the Bluetooth stack exposes it; SCO is the headset
        // profile. Either means Bluetooth audio can come *in*.
        val btInput = inputs(context).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
        return AudioOutputSnapshot(
            choice = choice(context),
            speakerAvailable = outs.any {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            },
            wiredAvailable = wired != null,
            bluetoothAvailable = bluetooth != null,
            wiredName = wired?.productName?.toString()?.takeIf { it.isNotBlank() },
            bluetoothName = bluetooth?.productName?.toString()
                ?.takeIf { it.isNotBlank() },
            bluetoothInputAvailable = btInput,
        )
    }

    /** Device to prefer for [choice], or null for Android default routing
     *  (AUTO, or the chosen device is not connected right now). */
    fun preferredDevice(
        context: Context,
        choice: AudioOutputChoice = choice(context),
    ): AudioDeviceInfo? {
        val outs = outputs(context)
        return when (choice) {
            AudioOutputChoice.AUTO -> null
            AudioOutputChoice.SPEAKER -> outs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            AudioOutputChoice.WIRED -> outs.firstOrNull { it.type in WIRED_TYPES }
            AudioOutputChoice.BLUETOOTH -> outs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }
        }
    }

    /** Apply the stored choice to a player. Returns false when an explicit
     *  choice is unavailable and default routing will be used instead. */
    fun applyTo(context: Context, player: MediaPlayer): Boolean {
        val choice = choice(context)
        val device = preferredDevice(context, choice)
        player.setPreferredDevice(device)
        return choice == AudioOutputChoice.AUTO || device != null
    }

    /** Observe jack/Bluetooth connect+disconnect. Returns an unregister
     *  lambda. Callbacks arrive on the main thread. */
    fun observe(context: Context, onChange: () -> Unit): () -> Unit {
        val audio = context.getSystemService(AudioManager::class.java)
            ?: return {}
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) =
                onChange()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) =
                onChange()
        }
        audio.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        return { audio.unregisterAudioDeviceCallback(callback) }
    }
}
