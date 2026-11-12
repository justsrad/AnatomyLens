package com.example.anatomylens.tracking

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Finds which way the limb leaves a hand or foot in a close-up, where the pose model sees no
 * body and so reports no elbow or knee.
 *
 * It learns the skin colour from points known to be on the hand/foot, then walks two circles
 * around the wrist/ankle looking for the arc of skin-coloured pixels that is not the hand/foot
 * itself: that arc is the forearm/shin. Returns null when there is no clear single arc (limb
 * out of frame, skin-coloured background, glove or sock), and the caller falls back to assuming
 * a straight limb.
 */
object LimbFinder {
    private const val STEPS = 90                  // 4 degree steps
    private const val EXCLUDE_DEG = 55f           // either side of the hand/foot direction
    private const val MIN_RUN = 3
    private const val MAX_RUN = 38

    /**
     * @param centre the wrist/ankle, image px
     * @param distal unit vector from [centre] towards the fingers/toes
     * @param radius distance at which the limb is sampled (about one palm length), px
     * @param skin points that lie on the hand/foot, used as the skin colour reference
     * @return unit vector from [centre] along the limb (towards the elbow/knee), or null
     */
    fun find(bitmap: Bitmap, centre: Offset, distal: Offset, radius: Float, skin: List<Offset>): Offset? {
        if (radius < 12f) return null
        val patch = max(1, (radius * 0.04f).toInt())
        val ref = skin.mapNotNull { chroma(bitmap, it, patch) }
        if (ref.size < 3) return null
        val r0 = ref.map { it[0] }.average().toFloat()
        val g0 = ref.map { it[1] }.average().toFloat()
        val s0 = ref.map { it[2] }.average().toFloat()
        val spread = sqrt(ref.map { (it[0] - r0) * (it[0] - r0) + (it[1] - g0) * (it[1] - g0) }.average().toFloat())
        val tolerance = (2.5f * spread).coerceIn(0.022f, 0.045f)
        fun isSkin(p: Offset): Boolean {
            val c = chroma(bitmap, p, patch) ?: return false
            val dr = c[0] - r0
            val dg = c[1] - g0
            return sqrt(dr * dr + dg * dg) < tolerance && c[2] > 0.5f * s0 && c[2] < 1.7f * s0
        }

        val base = atan2(distal.y, distal.x)
        val first = (EXCLUDE_DEG / 360f * STEPS).toInt() + 1
        val last = STEPS - first
        fun at(step: Int, r: Float): Offset {
            val a = base + step * (2f * Math.PI.toFloat() / STEPS)
            return centre + Offset(cos(a), sin(a)) * r
        }

        /** Centre step of the longest skin run on the circle of radius [r], within [from]..[to]. */
        fun arc(r: Float, from: Int, to: Int): Float? {
            var bestStart = -1; var bestLen = 0; var start = -1; var total = 0
            for (i in from..to + 1) {
                val on = i <= to && isSkin(at(i, r))
                if (on) {
                    total++
                    if (start < 0) start = i
                } else if (start >= 0) {
                    if (i - start > bestLen) { bestLen = i - start; bestStart = start }
                    start = -1
                }
            }
            // Too much skin colour all round means the background matches: no usable answer.
            if (bestLen < MIN_RUN || bestLen > MAX_RUN || total > 0.7f * (to - from + 1)) return null
            return bestStart + (bestLen - 1) / 2f
        }

        val near = arc(radius, first, last) ?: return null
        // A second, wider circle sharpens the direction when the limb is still in view there.
        val window = 9
        val far = arc(radius * 1.8f, max(first, (near - window).toInt()), min(last, (near + window).toInt()))
        val step = far ?: near
        val a = base + step * (2f * Math.PI.toFloat() / STEPS)
        return Offset(cos(a), sin(a))
    }

    /** Mean (r, g) chromaticity and brightness of a small patch; null if it is off the image. */
    private fun chroma(bitmap: Bitmap, p: Offset, patch: Int): FloatArray? {
        val x = p.x.toInt(); val y = p.y.toInt()
        if (x - patch < 0 || y - patch < 0 || x + patch >= bitmap.width || y + patch >= bitmap.height) return null
        var r = 0f; var g = 0f; var b = 0f
        for ((dx, dy) in OFFSETS) {
            val c = bitmap.getPixel(x + dx * patch, y + dy * patch)
            r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
        }
        val sum = r + g + b + 1f
        return floatArrayOf(r / sum, g / sum, sum / OFFSETS.size)
    }

    private val OFFSETS = listOf(0 to 0, 1 to 0, -1 to 0, 0 to 1, 0 to -1)

    /** Smooths a direction over time so the limb doesn't flicker between frames. */
    class DirectionSmoother {
        private var value: Offset? = null
        private var lastMs = 0L
        private var misses = 0

        fun update(found: Offset?, timeMs: Long): Offset? {
            if (timeMs - lastMs > 600) { value = null; misses = 0 }
            lastMs = timeMs
            val old = value
            if (found == null) {
                // Ride out a few failed frames with the last known direction.
                if (++misses > 6) value = null
                return value
            }
            misses = 0
            val mixed = if (old == null) found else old * 0.65f + found * 0.35f
            val len = mixed.getDistance()
            value = if (len < 1e-3f || abs(len) < 0.2f) found else mixed / len
            return value
        }
    }
}
