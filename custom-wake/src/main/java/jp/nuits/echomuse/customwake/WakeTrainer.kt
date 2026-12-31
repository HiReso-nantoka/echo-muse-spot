package jp.nuits.echomuse.customwake

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin on-device trainer for custom wake words.
 * Runs 4-fold cross-validation (excluding paired waveform variants per held-out take) to calibrate
 * the threshold and quality metrics, followed by a 3-seed full-data ensemble on [Dispatchers.Default].
 */
internal object WakeTrainer {
    private const val INPUT_DROPOUT = 0.22f
    private const val PROJ_DROPOUT = 0.15f
    private const val HIDDEN_DROPOUT = 0.25f
    private const val WEIGHT_DECAY = 0.003f
    private const val BATCH_SIZE = 64
    private const val ENSEMBLE_SEEDS = 3

    internal class MulberryRng(seed: Int) {
        private var a = seed

        fun nextFloat(): Float {
            a += 0x6D2B79F5
            var t = a xor (a ushr 15)
            t = t * (1 or a)
            var u = t xor (t ushr 7)
            u = u * (61 or t)
            t = (t + u) xor t
            val res = t xor (t ushr 14)
            return ((res.toLong() and 0xFFFFFFFFL).toDouble() / 4294967296.0).toFloat()
        }

        fun nextInt(bound: Int): Int = (nextFloat() * bound).toInt().coerceIn(0, bound - 1)

        fun nextGaussian(): Float {
            val u1 = nextFloat().coerceAtLeast(1e-7f)
            val u2 = nextFloat()
            return (sqrt(-2.0 * ln(u1.toDouble())) * cos(2.0 * PI * u2.toDouble())).toFloat()
        }
    }

    private class NormStats(val mean: FloatArray, val scale: FloatArray)

    private fun computeNorm(clips: List<FloatArray>): NormStats {
        val mean = DoubleArray(WAKE_CHANNELS)
        val variance = DoubleArray(WAKE_CHANNELS)
        var frames = 0L
        for (clip in clips) {
            val n = clip.size / WAKE_CHANNELS
            for (s in 0 until n) {
                val off = s * WAKE_CHANNELS
                for (c in 0 until WAKE_CHANNELS) mean[c] += clip[off + c].toDouble()
                frames++
            }
        }
        val denom = frames.coerceAtLeast(1L).toDouble()
        for (c in 0 until WAKE_CHANNELS) mean[c] /= denom
        for (clip in clips) {
            val n = clip.size / WAKE_CHANNELS
            for (s in 0 until n) {
                val off = s * WAKE_CHANNELS
                for (c in 0 until WAKE_CHANNELS) {
                    val d = clip[off + c].toDouble() - mean[c]
                    variance[c] += d * d
                }
            }
        }
        val meanF = FloatArray(WAKE_CHANNELS) { mean[it].toFloat() }
        val scaleF = FloatArray(WAKE_CHANNELS) { (1.0 / sqrt(variance[it] / denom + 0.01)).toFloat() }
        return NormStats(meanF, scaleF)
    }

    private fun normalizeClip(clip: FloatArray, mean: FloatArray, scale: FloatArray): FloatArray {
        val out = FloatArray(clip.size)
        val steps = clip.size / WAKE_CHANNELS
        for (s in 0 until steps) {
            val base = s * WAKE_CHANNELS
            for (c in 0 until WAKE_CHANNELS) {
                out[base + c] = (clip[base + c] - mean[c]) * scale[c]
            }
        }
        return out
    }

    private fun extractWindows(normClip: FloatArray, stride: Int = 1): List<FloatArray> {
        val totalSteps = normClip.size / WAKE_CHANNELS
        if (totalSteps < WAKE_STEPS) return emptyList()
        val out = ArrayList<FloatArray>((totalSteps - WAKE_STEPS) / stride + 1)
        var s = 0
        while (s + WAKE_STEPS <= totalSteps) {
            val start = s * WAKE_CHANNELS
            out.add(normClip.copyOfRange(start, start + WAKE_INPUTS))
            s += stride
        }
        return out
    }

    private fun bestRelativeShift(
        normA: FloatArray,
        normB: FloatArray,
        stepsA: Int,
        stepsB: Int,
        maxShift: Int = 5,
    ): Pair<Int, Float> {
        var bestShift = 0
        var bestCos = -2f
        for (sh in -maxShift..maxShift) {
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            var overlap = 0
            for (s in 0 until stepsA) {
                val sb = s + sh
                if (sb < 0 || sb >= stepsB) continue
                val oa = s * WAKE_CHANNELS
                val ob = sb * WAKE_CHANNELS
                for (c in 0 until WAKE_CHANNELS) {
                    val va = normA[oa + c].toDouble()
                    val vb = normB[ob + c].toDouble()
                    dot += va * vb
                    na += va * va
                    nb += vb * vb
                }
                overlap++
            }
            if (overlap < 8) continue
            val cosSim = (dot / sqrt(na * nb).coerceAtLeast(1e-6)).toFloat()
            if (cosSim > bestCos) {
                bestCos = cosSim
                bestShift = sh
            }
        }
        return bestShift to bestCos
    }

    private class AlignedData(
        val bySpeaker: List<List<FloatArray>>,
        val core: List<FloatArray>,
        val alignedSpeechEnd: Int,
    )

    private fun alignSpeakers(
        speakerNormClips: List<List<FloatArray>>,
        bgFrame: FloatArray,
    ): AlignedData {
        data class Item(val speakerIdx: Int, val norm: FloatArray, val steps: Int)

        val flat = ArrayList<Item>()
        for (si in speakerNormClips.indices) {
            for (norm in speakerNormClips[si]) {
                flat.add(Item(si, norm, norm.size / WAKE_CHANNELS))
            }
        }
        var medoid = 0
        var bestSum = Float.NEGATIVE_INFINITY
        for (i in flat.indices) {
            var sum = 0f
            for (j in flat.indices) {
                if (i != j) {
                    sum += bestRelativeShift(flat[i].norm, flat[j].norm, flat[i].steps, flat[j].steps).second
                }
            }
            if (sum > bestSum) {
                bestSum = sum
                medoid = i
            }
        }
        val shifts = IntArray(flat.size) { idx ->
            if (idx == medoid) 0
            else bestRelativeShift(flat[medoid].norm, flat[idx].norm, flat[medoid].steps, flat[idx].steps).first
        }
        val timelineLen = max(WAKE_STEPS + 2, flat[medoid].steps)
        val stepEnergy = FloatArray(timelineLen)
        for (idx in flat.indices) {
            val item = flat[idx]
            val sh = shifts[idx]
            for (s in 0 until timelineLen) {
                val src = s + sh
                if (src < 0 || src >= item.steps) continue
                var e = 0.0
                val off = src * WAKE_CHANNELS
                for (c in 0 until WAKE_CHANNELS) {
                    val d = (item.norm[off + c] - bgFrame[c]).toDouble()
                    e += d * d
                }
                stepEnergy[s] += sqrt(e).toFloat()
            }
        }
        val minE = stepEnergy.minOrNull() ?: 0f
        val maxE = stepEnergy.maxOrNull() ?: 0f
        var weighted = 0.0
        var total = 0.0
        var lastActive = timelineLen - 3
        val activeCutoff = minE + (maxE - minE) * 0.18f
        for (s in 0 until timelineLen) {
            val w = (stepEnergy[s] - minE).coerceAtLeast(0f).toDouble()
            weighted += s * w
            total += w
            if (stepEnergy[s] >= activeCutoff) lastActive = s
        }
        val centroid = if (total > 0.0) weighted / total else timelineLen * 0.5
        val globalOffset = (centroid - 9.0).roundToInt()
        val alignedSpeechEnd = (lastActive - globalOffset).coerceIn(10, 14)

        val bySpeaker = List(speakerNormClips.size) { ArrayList<FloatArray>() }
        val core = ArrayList<FloatArray>(flat.size)
        val jitters = intArrayOf(-1, 0, 1)
        for (idx in flat.indices) {
            val item = flat[idx]
            val sh = shifts[idx]
            for (jitter in jitters) {
                val win = FloatArray(WAKE_INPUTS)
                for (s in 0 until WAKE_STEPS) {
                    val src = s + sh + globalOffset + jitter
                    val dstOff = s * WAKE_CHANNELS
                    if (src in 0 until item.steps) {
                        item.norm.copyInto(win, dstOff, src * WAKE_CHANNELS, (src + 1) * WAKE_CHANNELS)
                    } else {
                        bgFrame.copyInto(win, dstOff)
                    }
                }
                bySpeaker[item.speakerIdx].add(win)
                if (jitter == 0) core.add(win)
            }
        }
        return AlignedData(bySpeaker, core, alignedSpeechEnd)
    }

    private fun timeStretch(win: FloatArray, rate: Float, bgFrame: FloatArray): FloatArray {
        val out = FloatArray(WAKE_INPUTS)
        val center = (WAKE_STEPS - 1) * 0.5f
        for (s in 0 until WAKE_STEPS) {
            val src = center + (s - center) * rate
            val dstOff = s * WAKE_CHANNELS
            if (src < 0f || src > WAKE_STEPS - 1) {
                bgFrame.copyInto(out, dstOff)
            } else {
                val lo = floor(src).toInt()
                val hi = min(WAKE_STEPS - 1, lo + 1)
                val alpha = src - lo
                val oLo = lo * WAKE_CHANNELS
                val oHi = hi * WAKE_CHANNELS
                for (c in 0 until WAKE_CHANNELS) {
                    out[dstOff + c] = win[oLo + c] * (1f - alpha) + win[oHi + c] * alpha
                }
            }
        }
        return out
    }

    // Reversed, 4-block permuted, and half-spliced utterances prevent speaker-timbre shortcuts.
    private fun buildSyntheticNegatives(
        corePos: List<FloatArray>,
        negPool: List<FloatArray>,
        rng: MulberryRng,
    ): List<FloatArray> {
        val hard = ArrayList<FloatArray>(corePos.size * 17)
        val orders = arrayOf(
            intArrayOf(2, 3, 0, 1),
            intArrayOf(1, 0, 3, 2),
            intArrayOf(3, 1, 2, 0),
            intArrayOf(0, 2, 1, 3),
        )
        for (p in corePos) {
            val rev = FloatArray(WAKE_INPUTS)
            for (s in 0 until WAKE_STEPS) {
                p.copyInto(rev, s * WAKE_CHANNELS, (WAKE_STEPS - 1 - s) * WAKE_CHANNELS, (WAKE_STEPS - s) * WAKE_CHANNELS)
            }
            hard.add(rev)
            for (ord in orders) {
                val shuf = FloatArray(WAKE_INPUTS)
                for (b in 0 until 4) {
                    val srcStart = ord[b] * 4 * WAKE_CHANNELS
                    p.copyInto(shuf, b * 4 * WAKE_CHANNELS, srcStart, srcStart + 4 * WAKE_CHANNELS)
                }
                hard.add(shuf)
            }
            if (negPool.isNotEmpty()) {
                repeat(6) {
                    val neg = negPool[rng.nextInt(negPool.size)]
                    val cut = 5 + rng.nextInt(4) // 5..8 frames (half wake word only)
                    val cutIdx = cut * WAKE_CHANNELS
                    val pref = FloatArray(WAKE_INPUTS)
                    p.copyInto(pref, 0, 0, cutIdx)
                    neg.copyInto(pref, cutIdx, cutIdx, WAKE_INPUTS)
                    hard.add(pref)

                    val suffIdx = (WAKE_STEPS - cut) * WAKE_CHANNELS
                    val suff = FloatArray(WAKE_INPUTS)
                    neg.copyInto(suff, 0, 0, suffIdx)
                    p.copyInto(suff, suffIdx, suffIdx, WAKE_INPUTS)
                    hard.add(suff)
                }
            }
        }
        return hard
    }

    private fun augmentPositives(
        bySpeaker: List<List<FloatArray>>,
        alignedSpeechEnd: Int,
        hhNorms: List<FloatArray>,
        genNorms: List<FloatArray>,
        speechTailPool: List<FloatArray>,
        bgFrame: FloatArray,
        totalCount: Int,
        rng: MulberryRng,
    ): List<FloatArray> {
        val out = ArrayList<FloatArray>(totalCount + bySpeaker.size * 16)
        val perSpeaker = max(140, (totalCount + bySpeaker.size - 1) / bySpeaker.size)
        val bgPool = hhNorms.ifEmpty { genNorms }
        for (wins in bySpeaker) {
            if (wins.isEmpty()) continue
            val target = out.size + perSpeaker
            for (w in wins) out.add(w)
            while (out.size < target) {
                var a = wins[rng.nextInt(wins.size)]
                if (rng.nextFloat() < 0.55f) {
                    a = timeStretch(a, 0.86f + rng.nextFloat() * 0.28f, bgFrame)
                }
                val b = wins[rng.nextInt(wins.size)]
                val mixPos = if (rng.nextFloat() < 0.5f) 0f else rng.nextFloat() * 0.32f
                val bg = if (bgPool.isNotEmpty() && (genNorms.isEmpty() || rng.nextFloat() < 0.5f)) {
                    bgPool[rng.nextInt(bgPool.size)]
                } else if (genNorms.isNotEmpty()) {
                    genNorms[rng.nextInt(genNorms.size)]
                } else {
                    null
                }
                val mixBg = if (bg != null) rng.nextFloat() * 0.22f else 0f
                val gain = 0.86f + rng.nextFloat() * 0.28f
                val noiseStd = 0.05f + rng.nextFloat() * 0.13f

                val row = FloatArray(WAKE_INPUTS)
                for (i in 0 until WAKE_INPUTS) {
                    var v = a[i] * (1f - mixPos) + b[i] * mixPos
                    if (bg != null) v = v * (1f - mixBg) + bg[i] * mixBg
                    row[i] = v * gain + rng.nextGaussian() * noiseStd
                }

                // 50% trailing speech concatenation: shift wake word slightly earlier (leaving full
                // utterance intact in frames 0..tailStart-1) and append contiguous speech frames so
                // one-breath commands like "へいくろすけ、天気は？" trigger reliably without pausing.
                if (speechTailPool.isNotEmpty() && rng.nextFloat() < 0.50f) {
                    val shiftLeft = if (alignedSpeechEnd >= 14) 2 else 1
                    val tailStart = (alignedSpeechEnd - shiftLeft + 1).coerceIn(12, 14)
                    val shifted = FloatArray(WAKE_INPUTS)
                    row.copyInto(
                        shifted,
                        0,
                        shiftLeft * WAKE_CHANNELS,
                        (shiftLeft + tailStart) * WAKE_CHANNELS,
                    )
                    val cont = speechTailPool[rng.nextInt(speechTailPool.size)]
                    val contScale = 0.72f + rng.nextFloat() * 0.42f
                    val tailSteps = WAKE_STEPS - tailStart
                    val srcStepOffset = rng.nextInt((WAKE_STEPS - tailSteps).coerceAtLeast(1))
                    for (s in 0 until tailSteps) {
                        val srcBase = (srcStepOffset + s) * WAKE_CHANNELS
                        val dstBase = (tailStart + s) * WAKE_CHANNELS
                        for (c in 0 until WAKE_CHANNELS) {
                            shifted[dstBase + c] = cont[srcBase + c] * contScale + rng.nextGaussian() * 0.05f
                        }
                    }
                    out.add(shifted)
                } else {
                    out.add(row)
                }
            }
        }
        return out
    }

    private class HeadTrainer(seed: Int) {
        private val rng = MulberryRng(seed)
        val pw = glorot(WAKE_CHANNELS * PROJ_DIM, WAKE_CHANNELS, PROJ_DIM)
        val pb = FloatArray(PROJ_DIM)
        val w1 = glorot(PROJ_INPUTS * HIDDEN_DIM, PROJ_INPUTS, HIDDEN_DIM)
        val b1 = FloatArray(HIDDEN_DIM)
        val w2 = glorot(HIDDEN_DIM, HIDDEN_DIM, 1)
        var b2 = -1.5f

        private val mPw = FloatArray(pw.size)
        private val vPw = FloatArray(pw.size)
        private val mPb = FloatArray(pb.size)
        private val vPb = FloatArray(pb.size)
        private val mW1 = FloatArray(w1.size)
        private val vW1 = FloatArray(w1.size)
        private val mB1 = FloatArray(b1.size)
        private val vB1 = FloatArray(b1.size)
        private val mW2 = FloatArray(w2.size)
        private val vW2 = FloatArray(w2.size)
        private var mB2 = 0f
        private var vB2 = 0f
        private var stepCount = 0

        private fun glorot(size: Int, fanIn: Int, fanOut: Int): FloatArray {
            val limit = sqrt(6.0 / (fanIn + fanOut)).toFloat()
            return FloatArray(size) { (rng.nextFloat() * 2f - 1f) * limit }
        }

        fun toHead(): BottleneckHead = BottleneckHead(
            pw = pw.copyOf(),
            pb = pb.copyOf(),
            w1 = w1.copyOf(),
            b1 = b1.copyOf(),
            w2 = w2.copyOf(),
            b2 = b2,
        )

        fun predictAll(rows: List<FloatArray>): FloatArray {
            val head = toHead()
            val projected = FloatArray(PROJ_INPUTS)
            return FloatArray(rows.size) { idx ->
                val row = rows[idx]
                for (s in 0 until WAKE_STEPS) {
                    head.projectNormalizedFrame(row, s * WAKE_CHANNELS, projected, s * PROJ_DIM)
                }
                head.scoreProjected(projected)
            }
        }

        suspend fun fitStage(
            posList: List<FloatArray>,
            negList: List<FloatArray>,
            lr: Float,
            epochs: Int,
            onEpochDone: () -> Unit = {},
        ) {
            val total = posList.size + negList.size
            if (total == 0) return
            val order = IntArray(total) { it }

            val xDrop = FloatArray(WAKE_INPUTS)
            val proj = FloatArray(PROJ_INPUTS)
            val projMask = FloatArray(PROJ_INPUTS)
            val hid = FloatArray(HIDDEN_DIM)
            val hidMask = FloatArray(HIDDEN_DIM)
            val dPreHid = FloatArray(HIDDEN_DIM)
            val dProj = FloatArray(PROJ_INPUTS)
            val dPreProj = FloatArray(PROJ_DIM)

            val gPw = FloatArray(pw.size)
            val gPb = FloatArray(pb.size)
            val gW1 = FloatArray(w1.size)
            val gB1 = FloatArray(b1.size)
            val gW2 = FloatArray(w2.size)

            val invKeepIn = 1f / (1f - INPUT_DROPOUT)
            val invKeepProj = 1f / (1f - PROJ_DROPOUT)
            val invKeepHid = 1f / (1f - HIDDEN_DROPOUT)

            repeat(epochs) {
                coroutineContext.ensureActive()
                for (i in total - 1 downTo 1) {
                    val j = rng.nextInt(i + 1)
                    val tmp = order[i]
                    order[i] = order[j]
                    order[j] = tmp
                }

                var batchStart = 0
                while (batchStart < total) {
                    val batchEnd = min(total, batchStart + BATCH_SIZE)
                    val invBatch = 1f / (batchEnd - batchStart)
                    gPw.fill(0f)
                    gPb.fill(0f)
                    gW1.fill(0f)
                    gB1.fill(0f)
                    gW2.fill(0f)
                    var gB2 = 0f

                    for (bi in batchStart until batchEnd) {
                        val idx = order[bi]
                        val x: FloatArray
                        val target: Float
                        if (idx < posList.size) {
                            x = posList[idx]
                            target = 1f
                        } else {
                            x = negList[idx - posList.size]
                            target = 0f
                        }

                        // 1. Input dropout
                        for (i in 0 until WAKE_INPUTS) {
                            xDrop[i] = if (rng.nextFloat() < INPUT_DROPOUT) 0f else x[i] * invKeepIn
                        }

                        // 2. Shared-frame projection + ReLU + dropout
                        for (s in 0 until WAKE_STEPS) {
                            val xOff = s * WAKE_CHANNELS
                            val pOff = s * PROJ_DIM
                            for (k in 0 until PROJ_DIM) proj[pOff + k] = pb[k]
                            for (c in 0 until WAKE_CHANNELS) {
                                val xv = xDrop[xOff + c]
                                if (xv == 0f) continue
                                val base = c * PROJ_DIM
                                for (k in 0 until PROJ_DIM) proj[pOff + k] += xv * pw[base + k]
                            }
                            for (k in 0 until PROJ_DIM) {
                                val v = proj[pOff + k]
                                if (v <= 0f || rng.nextFloat() < PROJ_DROPOUT) {
                                    proj[pOff + k] = 0f
                                    projMask[pOff + k] = 0f
                                } else {
                                    proj[pOff + k] = v * invKeepProj
                                    projMask[pOff + k] = invKeepProj
                                }
                            }
                        }

                        // 3. Temporal dense + ReLU + dropout
                        b1.copyInto(hid)
                        for (i in 0 until PROJ_INPUTS) {
                            val pv = proj[i]
                            if (pv == 0f) continue
                            val base = i * HIDDEN_DIM
                            for (j in 0 until HIDDEN_DIM) hid[j] += pv * w1[base + j]
                        }
                        for (j in 0 until HIDDEN_DIM) {
                            val v = hid[j]
                            if (v <= 0f || rng.nextFloat() < HIDDEN_DROPOUT) {
                                hid[j] = 0f
                                hidMask[j] = 0f
                            } else {
                                hid[j] = v * invKeepHid
                                hidMask[j] = invKeepHid
                            }
                        }

                        // 4. Output logit + BCE gradient
                        var logit = b2
                        for (j in 0 until HIDDEN_DIM) logit += hid[j] * w2[j]
                        val pred = 1f / (1f + exp(-logit.coerceIn(-30f, 30f)))
                        val dLogit = (pred - target) * invBatch

                        // 5. Backward output -> hidden
                        gB2 += dLogit
                        var anyHidActive = false
                        for (j in 0 until HIDDEN_DIM) {
                            gW2[j] += hid[j] * dLogit
                            val m = hidMask[j]
                            if (m != 0f) {
                                val dh = w2[j] * dLogit * m
                                dPreHid[j] = dh
                                gB1[j] += dh
                                anyHidActive = true
                            } else {
                                dPreHid[j] = 0f
                            }
                        }
                        if (!anyHidActive) continue

                        // 6. Backward hidden -> projected
                        dProj.fill(0f)
                        for (i in 0 until PROJ_INPUTS) {
                            val pv = proj[i]
                            val pm = projMask[i]
                            val base = i * HIDDEN_DIM
                            if (pv != 0f) {
                                var dp = 0f
                                for (j in 0 until HIDDEN_DIM) {
                                    val dh = dPreHid[j]
                                    if (dh == 0f) continue
                                    gW1[base + j] += pv * dh
                                    dp += w1[base + j] * dh
                                }
                                dProj[i] = dp * pm
                            } else if (pm != 0f) {
                                var dp = 0f
                                for (j in 0 until HIDDEN_DIM) {
                                    val dh = dPreHid[j]
                                    if (dh != 0f) dp += w1[base + j] * dh
                                }
                                dProj[i] = dp * pm
                            }
                        }

                        // 7. Backward projected -> shared-frame projection
                        for (s in 0 until WAKE_STEPS) {
                            val pOff = s * PROJ_DIM
                            var anyProj = false
                            for (k in 0 until PROJ_DIM) {
                                val dp = dProj[pOff + k]
                                dPreProj[k] = dp
                                if (dp != 0f) {
                                    gPb[k] += dp
                                    anyProj = true
                                }
                            }
                            if (!anyProj) continue
                            val xOff = s * WAKE_CHANNELS
                            for (c in 0 until WAKE_CHANNELS) {
                                val xv = xDrop[xOff + c]
                                if (xv == 0f) continue
                                val base = c * PROJ_DIM
                                for (k in 0 until PROJ_DIM) {
                                    val dp = dPreProj[k]
                                    if (dp != 0f) gPw[base + k] += xv * dp
                                }
                            }
                        }
                    }

                    stepAdamW(lr, gPw, gPb, gW1, gB1, gW2, gB2)
                    batchStart = batchEnd
                }
                onEpochDone()
            }
        }

        private fun stepAdamW(
            lr: Float,
            gPw: FloatArray,
            gPb: FloatArray,
            gW1: FloatArray,
            gB1: FloatArray,
            gW2: FloatArray,
            gB2: Float,
        ) {
            stepCount++
            val beta1 = 0.9f
            val beta2 = 0.999f
            val bc1 = 1f - beta1.pow(stepCount)
            val bc2 = 1f - beta2.pow(stepCount)

            fun updateArray(p: FloatArray, g: FloatArray, m: FloatArray, v: FloatArray, decay: Float) {
                for (i in p.indices) {
                    val gi = g[i]
                    val mi = beta1 * m[i] + (1f - beta1) * gi
                    val vi = beta2 * v[i] + (1f - beta2) * gi * gi
                    m[i] = mi
                    v[i] = vi
                    val mHat = mi / bc1
                    val vHat = vi / bc2
                    p[i] -= lr * (mHat / (sqrt(vHat) + 1e-8f) + decay * p[i])
                }
            }

            updateArray(pw, gPw, mPw, vPw, WEIGHT_DECAY)
            updateArray(pb, gPb, mPb, vPb, 0f)
            updateArray(w1, gW1, mW1, vW1, WEIGHT_DECAY)
            updateArray(b1, gB1, mB1, vB1, 0f)
            updateArray(w2, gW2, mW2, vW2, WEIGHT_DECAY)

            mB2 = beta1 * mB2 + (1f - beta1) * gB2
            vB2 = beta2 * vB2 + (1f - beta2) * gB2 * gB2
            val mHatB2 = mB2 / bc1
            val vHatB2 = vB2 / bc2
            b2 -= lr * (mHatB2 / (sqrt(vHatB2) + 1e-8f))
        }
    }

    private suspend fun trainSingleHead(
        seed: Int,
        speakerTrainClips: List<List<FloatArray>>,
        householdClips: List<FloatArray>,
        talkClips: List<FloatArray>,
        similarClips: List<FloatArray>,
        negTrainClips: List<FloatArray>,
        norm: NormStats,
        onEpochDone: () -> Unit,
    ): BottleneckHead {
        val rng = MulberryRng(seed)
        val mean = norm.mean
        val scale = norm.scale

        val normHousehold = householdClips.map { normalizeClip(it, mean, scale) }
        val bgFrame = FloatArray(WAKE_CHANNELS)
        var bgCount = 0
        for (h in normHousehold) {
            val steps = h.size / WAKE_CHANNELS
            for (s in 0 until steps) {
                val base = s * WAKE_CHANNELS
                for (c in 0 until WAKE_CHANNELS) bgFrame[c] += h[base + c]
                bgCount++
            }
        }
        if (bgCount > 0) {
            for (c in 0 until WAKE_CHANNELS) bgFrame[c] /= bgCount
        }

        val speakerNorms = speakerTrainClips.map { list -> list.map { normalizeClip(it, mean, scale) } }
        val aligned = alignSpeakers(speakerNorms, bgFrame)

        val hhNorms = normHousehold.flatMap { extractWindows(it, stride = 1) }
        val talkNorms = talkClips.flatMap { extractWindows(normalizeClip(it, mean, scale), stride = 1) }
        val simNorms = similarClips.flatMap { extractWindows(normalizeClip(it, mean, scale), stride = 1) }
        val genNorms = negTrainClips.flatMap { extractWindows(normalizeClip(it, mean, scale), stride = 2) }
        // First ~80 trainClips in negatives.bin are Japanese FLEURS speech clips.
        val speechClipCount = min(80, negTrainClips.size)
        val speechTailPool = negTrainClips.subList(0, speechClipCount)
            .flatMap { extractWindows(normalizeClip(it, mean, scale), stride = 3) }
            .ifEmpty { genNorms }

        val synthHard = buildSyntheticNegatives(aligned.core, genNorms.ifEmpty { hhNorms }, rng)
        val allNegPool = ArrayList<FloatArray>(genNorms.size + hhNorms.size + talkNorms.size + simNorms.size + synthHard.size)
        allNegPool.addAll(genNorms)
        allNegPool.addAll(hhNorms)
        allNegPool.addAll(talkNorms)
        allNegPool.addAll(simNorms)
        allNegPool.addAll(synthHard)

        val trainer = HeadTrainer(seed xor 0x5A5A5A)
        val posTarget = max(520, speakerTrainClips.size * 260)

        // Stage 1: Broad negative coverage + speaker talkClips + synthetic temporal negatives
        val s1Neg = ArrayList<FloatArray>(1600)
        if (genNorms.isNotEmpty()) {
            val sampleCount = min(900, genNorms.size)
            repeat(sampleCount) { s1Neg.add(genNorms[rng.nextInt(genNorms.size)]) }
        }
        s1Neg.addAll(hhNorms)
        for (t in talkNorms) {
            s1Neg.add(t)
            s1Neg.add(t)
        }
        for (s in simNorms) {
            s1Neg.add(s)
            s1Neg.add(s)
        }
        s1Neg.addAll(synthHard)

        trainer.fitStage(
            posList = augmentPositives(
                bySpeaker = aligned.bySpeaker,
                alignedSpeechEnd = aligned.alignedSpeechEnd,
                hhNorms = hhNorms,
                genNorms = genNorms.ifEmpty { hhNorms },
                speechTailPool = speechTailPool,
                bgFrame = bgFrame,
                totalCount = posTarget,
                rng = rng,
            ),
            negList = s1Neg,
            lr = 0.0022f,
            epochs = 18,
            onEpochDone = onEpochDone,
        )

        // Stage 2 & Stage 3: Hard-negative mining across the entire pool
        val stages = arrayOf(0.0009f to 15, 0.0004f to 12)
        for ((lr, epochs) in stages) {
            coroutineContext.ensureActive()
            val scores = trainer.predictAll(allNegPool)
            val ranked = Array(allNegPool.size) { it }
            ranked.sortWith { a, b -> scores[b].compareTo(scores[a]) }
            val hardCount = min(560, ranked.size)
            val randCount = min(520, allNegPool.size)
            val negBatch = ArrayList<FloatArray>(hardCount + randCount + hhNorms.size + talkNorms.size * 2 + simNorms.size * 2)
            for (i in 0 until hardCount) negBatch.add(allNegPool[ranked[i]])
            if (allNegPool.isNotEmpty()) {
                repeat(randCount) { negBatch.add(allNegPool[rng.nextInt(allNegPool.size)]) }
            }
            negBatch.addAll(hhNorms)
            for (t in talkNorms) {
                negBatch.add(t)
                negBatch.add(t)
            }
            for (s in simNorms) {
                negBatch.add(s)
                negBatch.add(s)
            }
            val posBatch = augmentPositives(
                bySpeaker = aligned.bySpeaker,
                alignedSpeechEnd = aligned.alignedSpeechEnd,
                hhNorms = hhNorms,
                genNorms = genNorms.ifEmpty { hhNorms },
                speechTailPool = speechTailPool,
                bgFrame = bgFrame,
                totalCount = posTarget + 60,
                rng = rng,
            )
            trainer.fitStage(posBatch, negBatch, lr, epochs, onEpochDone)
        }
        return trainer.toHead()
    }

    private fun padPositiveClip(clip: FloatArray, padClip: FloatArray, padSteps: Int = 5): FloatArray {
        val clipSteps = clip.size / WAKE_CHANNELS
        val padLen = (padClip.size / WAKE_CHANNELS).coerceAtLeast(1)
        val out = FloatArray((clipSteps + padSteps * 2) * WAKE_CHANNELS)
        for (s in 0 until padSteps) {
            val a = (s % padLen) * WAKE_CHANNELS
            val b = ((s + 10) % padLen) * WAKE_CHANNELS
            padClip.copyInto(out, s * WAKE_CHANNELS, a, a + WAKE_CHANNELS)
            padClip.copyInto(out, (padSteps + clipSteps + s) * WAKE_CHANNELS, b, b + WAKE_CHANNELS)
        }
        clip.copyInto(out, padSteps * WAKE_CHANNELS)
        return out
    }

    private fun scoreClipPairwise(clip: FloatArray, mean: FloatArray, scale: FloatArray, heads: List<BottleneckHead>): Float {
        val norm = normalizeClip(clip, mean, scale)
        val windows = extractWindows(norm, stride = 1)
        if (windows.size < 2) {
            if (windows.isEmpty()) return 0f
            var sum = 0f
            for (h in heads) sum += h.scoreNormalizedWindow(windows[0])
            return sum / heads.size
        }
        var prev = 0f
        var best = 0f
        for (i in windows.indices) {
            var sum = 0f
            val w = windows[i]
            for (h in heads) sum += h.scoreNormalizedWindow(w)
            val raw = sum / heads.size
            if (i > 0) best = max(best, min(prev, raw))
            prev = raw
        }
        return best
    }

    suspend fun trainProfile(
        profile: WakeProfile,
        householdSounds: List<String>,
        negativePackBytes: ByteArray,
        newName: String = profile.name,
        newAliases: Map<Int, String> = emptyMap(),
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        onProgress: (Int) -> Unit = {},
    ): TrainedCandidate = coroutineScope {
        require(householdSounds.size >= MIN_HOUSEHOLD_SOUNDS) { "At least $MIN_HOUSEHOLD_SOUNDS household sounds required" }
        require(profile.speakers.isNotEmpty() && profile.speakers.all { it.clips.size >= MIN_SPEAKER_CLIPS }) {
            "Each speaker needs at least $MIN_SPEAKER_CLIPS clips"
        }

        onProgress(2)
        val negPack = NegativePack.parse(negativePackBytes)
        val decodedHousehold = householdSounds.map { it.unpackClipFrames() }
        val decodedSimilar = profile.similarPhrases.map { it.unpackClipFrames() }

        data class DecodedSpeaker(
            val number: Int,
            val primaries: List<FloatArray>,
            val variants: List<List<FloatArray>>,
            val talks: List<FloatArray>,
        )

        val decodedSpeakers = profile.speakers.map { sp ->
            val primaries = sp.clips.map { it.unpackClipFrames() }
            val variants = List(sp.clips.size) { idx -> sp.variantsFor(idx).map { it.unpackClipFrames() } }
            val talks = sp.talkClips.map { it.unpackClipFrames() }
            DecodedSpeaker(sp.number, primaries, variants, talks)
        }

        val foldCount = 4
        val epochsPerHead = 18 + 15 + 12 // 45 epochs
        val totalEpochs = (foldCount + ENSEMBLE_SEEDS) * epochsPerHead
        val completedEpochs = AtomicInteger(0)
        var lastReported = 2
        val reportLock = Any()
        fun tickEpoch() {
            val done = completedEpochs.incrementAndGet()
            val pct = (4 + (done * 91) / totalEpochs).coerceIn(4, 95)
            synchronized(reportLock) {
                if (pct > lastReported) {
                    lastReported = pct
                    onProgress(pct)
                }
            }
        }

        onProgress(4)

        // Phase 1: 4-Fold Cross-Validation (excluding paired waveform variants for held-out clips)
        data class FoldEval(
            val speakerScores: Map<Int, List<Float>>,
            val householdScore: Float?,
            val talkScores: List<Float>,
            val head: BottleneckHead,
            val norm: NormStats,
        )

        val foldResults = (0 until foldCount).map { fold ->
            async(dispatcher) {
                val trainSpeakerClips = ArrayList<List<FloatArray>>(decodedSpeakers.size)
                val valSpeakerClips = LinkedHashMap<Int, List<FloatArray>>()
                val trainTalks = ArrayList<FloatArray>()
                val valTalks = ArrayList<FloatArray>()

                for (sp in decodedSpeakers) {
                    val tr = ArrayList<FloatArray>()
                    val vl = ArrayList<FloatArray>()
                    for (idx in sp.primaries.indices) {
                        if (idx % foldCount == fold) {
                            // Hold out this take AND exclude all waveform variants derived from it!
                            vl.add(sp.primaries[idx])
                        } else {
                            tr.add(sp.primaries[idx])
                            tr.addAll(sp.variants[idx])
                        }
                    }
                    trainSpeakerClips.add(tr)
                    valSpeakerClips[sp.number] = vl

                    if (sp.talks.size >= 2) {
                        for (tIdx in sp.talks.indices) {
                            if (tIdx % foldCount == fold) valTalks.add(sp.talks[tIdx])
                            else trainTalks.add(sp.talks[tIdx])
                        }
                    } else {
                        trainTalks.addAll(sp.talks)
                    }
                }

                val heldHouseholdIdx = if (fold < decodedHousehold.size) fold else -1
                val trainHousehold = decodedHousehold.filterIndexed { idx, _ -> idx != heldHouseholdIdx }
                val valHousehold = decodedHousehold.getOrNull(heldHouseholdIdx)

                val normInputs = ArrayList<FloatArray>(
                    negPack.trainClips.size + trainHousehold.size + decodedSimilar.size + 64,
                )
                normInputs.addAll(negPack.trainClips)
                normInputs.addAll(trainHousehold)
                normInputs.addAll(trainTalks)
                normInputs.addAll(decodedSimilar)
                for (tr in trainSpeakerClips) normInputs.addAll(tr)
                val foldNorm = computeNorm(normInputs)

                val head = trainSingleHead(
                    seed = 1000 + fold * 97,
                    speakerTrainClips = trainSpeakerClips,
                    householdClips = trainHousehold,
                    talkClips = trainTalks,
                    similarClips = decodedSimilar,
                    negTrainClips = negPack.trainClips,
                    norm = foldNorm,
                    onEpochDone = ::tickEpoch,
                )

                val padBg = trainHousehold.first()
                val singleList = listOf(head)
                val spScores = valSpeakerClips.mapValues { (_, clips) ->
                    clips.map { c ->
                        scoreClipPairwise(padPositiveClip(c, padBg, 5), foldNorm.mean, foldNorm.scale, singleList)
                    }
                }
                val hhScore = valHousehold?.let {
                    scoreClipPairwise(it, foldNorm.mean, foldNorm.scale, singleList)
                }
                val tkScores = valTalks.map {
                    scoreClipPairwise(it, foldNorm.mean, foldNorm.scale, singleList)
                }
                FoldEval(spScores, hhScore, tkScores, head, foldNorm)
            }
        }.awaitAll()

        // Aggregate out-of-fold CV scores
        val allOutHits = ArrayList<Float>()
        val speakerMedians = LinkedHashMap<Int, Float>()
        for (sp in decodedSpeakers) {
            val scores = foldResults.flatMap { it.speakerScores[sp.number].orEmpty() }.sorted()
            allOutHits.addAll(scores)
            val mid = if (scores.isEmpty()) 0f else if (scores.size % 2 == 1) {
                scores[scores.size / 2]
            } else {
                (scores[scores.size / 2 - 1] + scores[scores.size / 2]) * 0.5f
            }
            speakerMedians[sp.number] = mid
        }
        allOutHits.sort()
        val householdMax = foldResults.mapNotNull { it.householdScore }.maxOrNull() ?: 0f
        val allTalkScores = foldResults.flatMap { it.talkScores }
        val talkMax = allTalkScores.maxOrNull()

        // Evaluate unseen generic validation clips across the 4 CV models (averaged probability)
        val genericScores = negPack.valClips.map { vClip ->
            var sum = 0f
            for (f in foldResults) {
                sum += scoreClipPairwise(vClip, f.norm.mean, f.norm.scale, listOf(f.head))
            }
            sum / foldResults.size
        }.sorted()
        val genericMax = genericScores.lastOrNull() ?: 0f
        val genericP95 = if (genericScores.size >= 3) {
            genericScores[genericScores.size - 3]
        } else {
            genericMax
        }

        val q20Idx = ((allOutHits.size - 1) * 0.20f).coerceAtLeast(0f)
        val qLo = allOutHits[floor(q20Idx).toInt()]
        val qHi = allOutHits[ceil(q20Idx).toInt()]
        val q20 = qLo + (qHi - qLo) * (q20Idx - floor(q20Idx))
        val minSpeakerHit = speakerMedians.values.minOrNull() ?: 0f

        val familyCutoff = min(
            (q20 * 100f).roundToInt() - 6,
            (minSpeakerHit * 100f).roundToInt() - 6,
        )
        val negFloor = maxOf(
            ceil(householdMax * 100f).toInt() + 5,
            ceil((talkMax ?: 0f) * 100f).toInt() + 5,
            ceil(genericP95 * 100f).toInt() + 8,
        )
        val target = if (familyCutoff >= negFloor) min(familyCutoff, 85) else negFloor
        val threshold = target.coerceIn(max(50, negFloor.coerceAtMost(93)), 95)

        val warning = when {
            minSpeakerHit < 0.55f || q20 < 0.45f -> QualityWarning.LOW_SPEAKER_HIT
            negFloor > familyCutoff + 5 || genericMax > 0.88f || (talkMax ?: 0f) > 0.82f ->
                QualityWarning.HIGH_FALSE_TRIGGER_RISK
            else -> null
        }

        // Phase 2: Full-data (100% of enrolled clips + variants + household + talk + similar) 3-seed Ensemble
        val fullSpeakerClips = decodedSpeakers.map { sp ->
            val all = ArrayList<FloatArray>(sp.primaries.size * 4)
            for (i in sp.primaries.indices) {
                all.add(sp.primaries[i])
                all.addAll(sp.variants[i])
            }
            all
        }
        val fullTalks = decodedSpeakers.flatMap { it.talks }
        val fullNormInputs = ArrayList<FloatArray>(
            negPack.trainClips.size + decodedHousehold.size + fullTalks.size + decodedSimilar.size + 64,
        )
        fullNormInputs.addAll(negPack.trainClips)
        fullNormInputs.addAll(decodedHousehold)
        fullNormInputs.addAll(fullTalks)
        fullNormInputs.addAll(decodedSimilar)
        for (tr in fullSpeakerClips) fullNormInputs.addAll(tr)
        val fullNorm = computeNorm(fullNormInputs)

        val ensembleSeeds = intArrayOf(4201, 7331, 9973)
        val ensembleHeads = (0 until ENSEMBLE_SEEDS).map { idx ->
            async(dispatcher) {
                trainSingleHead(
                    seed = ensembleSeeds[idx],
                    speakerTrainClips = fullSpeakerClips,
                    householdClips = decodedHousehold,
                    talkClips = fullTalks,
                    similarClips = decodedSimilar,
                    negTrainClips = negPack.trainClips,
                    norm = fullNorm,
                    onEpochDone = ::tickEpoch,
                )
            }
        }.awaitAll()

        val similarMax = if (decodedSimilar.isNotEmpty()) {
            decodedSimilar.maxOf { scoreClipPairwise(it, fullNorm.mean, fullNorm.scale, ensembleHeads) }
        } else {
            null
        }

        val finalModel = CustomWakeModel(
            threshold = threshold,
            center = fullNorm.mean,
            scale = fullNorm.scale,
            heads = ensembleHeads,
        )
        val evaluation = TrainingEvaluation(
            speakerHits = speakerMedians,
            minSpeakerHit = minSpeakerHit,
            householdMax = householdMax,
            talkMax = talkMax,
            similarMax = similarMax,
            genericMax = genericMax,
            recommendedThreshold = threshold,
            qualityWarning = warning,
        )
        onProgress(100)
        TrainedCandidate(
            modelNumber = profile.number,
            name = newName.checkedWakeLabel().ifBlank { profile.name },
            model = finalModel,
            evaluation = evaluation,
            aliases = newAliases.mapValues { (_, v) -> v.checkedWakeLabel() },
        )
    }
}
