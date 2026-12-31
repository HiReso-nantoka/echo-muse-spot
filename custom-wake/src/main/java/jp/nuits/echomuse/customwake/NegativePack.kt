package jp.nuits.echomuse.customwake

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class NegativePack(
    val trainClips: List<FloatArray>,
    val valClips: List<FloatArray>,
) {
    companion object {
        fun parse(bytes: ByteArray): NegativePack {
            require(
                bytes.size >= 16 &&
                    bytes[0] == 'O'.code.toByte() &&
                    bytes[1] == 'W'.code.toByte() &&
                    bytes[2] == 'W'.code.toByte() &&
                    bytes[3] == 'N'.code.toByte(),
            ) { "Invalid negative pack header" }
            val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val version = view.getShort(4).toInt() and 0xFFFF
            val channels = view.getShort(6).toInt() and 0xFFFF
            require(version == 1 && channels == WAKE_CHANNELS) { "Incompatible negative pack v$version ch=$channels" }
            val trainCount = view.getInt(8)
            val valCount = view.getInt(12)
            require(trainCount >= 0 && valCount >= 0)
            val total = trainCount + valCount
            var off = 16
            val scale = FloatArray(WAKE_CHANNELS) { c -> view.getFloat(off + c * 4) }
            off += WAKE_CHANNELS * 4
            val offset = FloatArray(WAKE_CHANNELS) { c -> view.getFloat(off + c * 4) }
            off += WAKE_CHANNELS * 4
            val lengths = IntArray(total) { i -> view.getShort(off + i * 2).toInt() and 0xFFFF }
            off += total * 2
            var expectedPayload = 0
            for (len in lengths) expectedPayload += len * WAKE_CHANNELS
            require(off + expectedPayload <= bytes.size) { "Truncated negative pack" }

            val trainClips = ArrayList<FloatArray>(trainCount)
            val valClips = ArrayList<FloatArray>(valCount)
            for (i in 0 until total) {
                val clipSteps = lengths[i]
                val clip = FloatArray(clipSteps * WAKE_CHANNELS)
                for (s in 0 until clipSteps) {
                    val base = s * WAKE_CHANNELS
                    for (c in 0 until WAKE_CHANNELS) {
                        val q = bytes[off++].toInt() and 0xFF
                        clip[base + c] = offset[c] + q * scale[c]
                    }
                }
                if (i < trainCount) trainClips.add(clip) else valClips.add(clip)
            }
            return NegativePack(trainClips, valClips)
        }
    }
}
