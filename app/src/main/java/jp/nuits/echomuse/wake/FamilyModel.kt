package jp.nuits.echomuse.wake

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.exp

internal const val CHANNELS = 96
internal const val STEPS = 16
internal const val INPUTS = STEPS * CHANNELS
internal const val EXTRACTOR = "oww-0.5.1-24k-v1"
internal const val MODEL_VERSION = 2
internal const val PROJ_DIM = 16
internal const val PROJ_INPUTS = STEPS * PROJ_DIM
internal const val HIDDEN = 32

// Little-endian float32. The browser sends only parameters for this fixed network,
// never a graph or executable code. Dense kernels are in TF.js [input, output] order.
internal fun FloatArray.packed(): String {
    val bytes = ByteBuffer.allocate(size * 4).order(ByteOrder.LITTLE_ENDIAN)
    bytes.asFloatBuffer().put(this)
    return Base64.getEncoder().encodeToString(bytes.array())
}

internal fun String.floats(count: Int): FloatArray {
    val bytes = Base64.getDecoder().decode(this)
    require(bytes.size == count * 4)
    val result = FloatArray(count)
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(result)
    require(result.all { it.isFinite() && it in -10000f..10000f })
    return result
}

internal fun String.checkedLabel(): String = trim().also { label ->
    require(label.length <= 40 && label.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' })
}

internal class FamilyModel private constructor(
    val threshold: Int,
    private val center: FloatArray,
    private val scale: FloatArray,
    private val pw: FloatArray,
    private val pb: FloatArray,
    private val w1: FloatArray,
    private val b1: FloatArray,
    private val w2: FloatArray,
    private val b2: Float,
) {
    /** Projects one 96-dim feature frame into PROJ_DIM channels with ReLU. */
    fun projectFrame(frame: FloatArray, frameOffset: Int, dest: FloatArray, destOffset: Int) {
        for (k in 0 until PROJ_DIM) dest[destOffset + k] = pb[k]
        for (c in 0 until CHANNELS) {
            val x = (frame[frameOffset + c] - center[c]) * scale[c]
            val base = c * PROJ_DIM
            for (k in 0 until PROJ_DIM) dest[destOffset + k] += x * pw[base + k]
        }
        for (k in 0 until PROJ_DIM) {
            if (dest[destOffset + k] < 0f) dest[destOffset + k] = 0f
        }
    }

    /** Scores a contiguous STEPS * PROJ_DIM projected window. */
    fun scoreProjected(projected: FloatArray): Float {
        val hidden = b1.copyOf()
        for (i in 0 until PROJ_INPUTS) {
            val x = projected[i]
            if (x == 0f) continue
            val base = i * HIDDEN
            for (j in 0 until HIDDEN) hidden[j] += x * w1[base + j]
        }
        var output = b2
        for (j in 0 until HIDDEN) output += hidden[j].coerceAtLeast(0f) * w2[j]
        return 1f / (1f + exp(-output))
    }

    fun score(features: FloatArray): Float {
        val projected = FloatArray(PROJ_INPUTS)
        for (s in 0 until STEPS) {
            projectFrame(features, s * CHANNELS, projected, s * PROJ_DIM)
        }
        return scoreProjected(projected)
    }

    fun json(): JSONObject = JSONObject()
        .put("version", MODEL_VERSION).put("extractor", EXTRACTOR).put("threshold", threshold)
        .put("center", center.packed()).put("scale", scale.packed())
        .put("pw", pw.packed()).put("pb", pb.packed())
        .put("w1", w1.packed()).put("b1", b1.packed()).put("w2", w2.packed())
        .put("b2", floatArrayOf(b2).packed())

    companion object {
        fun parse(json: JSONObject): FamilyModel {
            require(json.opt("version") == MODEL_VERSION && json.opt("extractor") == EXTRACTOR)
            val threshold = json.opt("threshold")
            require(threshold is Int && threshold in 5..99)
            fun weights(key: String, length: Int): FloatArray {
                val encoded = json.opt(key)
                require(encoded is String)
                return encoded.floats(length)
            }
            return FamilyModel(
                threshold,
                weights("center", CHANNELS),
                weights("scale", CHANNELS).also { require(it.all { x -> x > 0 }) },
                weights("pw", CHANNELS * PROJ_DIM),
                weights("pb", PROJ_DIM),
                weights("w1", PROJ_INPUTS * HIDDEN),
                weights("b1", HIDDEN),
                weights("w2", HIDDEN),
                weights("b2", 1).single(),
            )
        }
    }
}
