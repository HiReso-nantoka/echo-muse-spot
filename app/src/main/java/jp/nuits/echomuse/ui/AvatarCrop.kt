package jp.nuits.echomuse.ui

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Round-panel avatar framing.
 *
 * Avatar assets carry a wide white margin around the figure, so fitting the
 * whole asset into the standby card left a large white ring. Instead we
 * center-crop a tighter square and pick the crop so the downscale to the
 * viewport is an exact integer ratio (1/k) whenever the source is large
 * enough: no fractional resampling, the figure fills the card.
 *
 * Examples (viewport 240px): a 1600px still crops the center 960px and
 * scales 1/4; a 720px clip crops 480px at 1/2; 1080px crops 720px at 1/3.
 * Sources too small for an integer downscale fall back to a plain
 * center-crop fill at whatever scale that needs (never below the crop
 * fraction, so the framing stays consistent).
 */
internal object AvatarCrop {
    /** Target fraction of the source kept by the crop. */
    const val CROP_FRACTION = 0.6f

    data class Framing(
        /** Side of the square source region shown, in source pixels. */
        val cropSide: Float,
        /** Scale from source pixels to viewport pixels. */
        val scale: Float,
        /** Integer downscale divisor when [scale] is exactly 1/k, else 0. */
        val integerDivisor: Int,
    )

    fun framing(sourceW: Int, sourceH: Int, viewportPx: Int): Framing? {
        if (sourceW <= 0 || sourceH <= 0 || viewportPx <= 0) return null
        val sourceSide = minOf(sourceW, sourceH).toFloat()
        val targetCrop = sourceSide * CROP_FRACTION
        // k = crop / viewport, snapped to an integer so scale = 1/k exactly.
        val k = (targetCrop / viewportPx).roundToInt()
        return if (k >= 1 && viewportPx * k <= sourceSide) {
            Framing(cropSide = (viewportPx * k).toFloat(), scale = 1f / k, integerDivisor = k)
        } else {
            // Source smaller than the viewport (or no integer crop fits):
            // keep the same framing fraction and scale as needed.
            val crop = max(targetCrop, 1f)
            Framing(cropSide = crop, scale = viewportPx / crop, integerDivisor = 0)
        }
    }
}
