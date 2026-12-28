package jp.nuits.echomuse.ui

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Round-panel avatar framing.
 *
 * Avatar assets carry a white margin around the figure. We keep most of
 * the frame (90%) so the whole figure/body stays visible — an earlier
 * 60% crop showed little more than the face — and snap the crop to an
 * exact integer downscale ratio (1/k) when that does not hurt framing:
 * low-degradation scaling without face-only cropping.
 *
 * Examples (viewport 240px): a 1600px still crops the center 1440px and
 * scales 1/6; a 720px clip shows the full frame at 1/3; 1080px crops
 * 960px at 1/4. Sources too small for an integer downscale fall back to
 * a plain center-crop fill at whatever scale that needs.
 */
internal object AvatarCrop {
    /** Target fraction of the source kept by the crop. */
    const val CROP_FRACTION = 0.9f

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
