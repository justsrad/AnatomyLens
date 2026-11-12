package com.example.anatomylens.tracking

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.example.anatomylens.ar.Rig
import com.example.anatomylens.ar.Skeleton3D
import com.example.anatomylens.ar.SkeletonBuilder
import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.Side
import com.example.anatomylens.model.TrackedPart
import com.example.anatomylens.model.TrackingFrame

/**
 * 2D pipeline: runs [LandmarkDetector] on CameraX analysis frames and reports body segments
 * in image pixels. Everything happens on the analysis executor thread, so use a
 * single-threaded executor and call [close] on it.
 */
class BodyTracker(
    context: Context,
    private val onFrame: (TrackingFrame) -> Unit,
) : ImageAnalysis.Analyzer {

    private val detector = LandmarkDetector(context)
    private val held = LinkedHashMap<Pair<BodyPart, Side>, Pair<TrackedPart, Long>>()

    private val heldPoses = Skeleton3D()
    private val heldRightMs = LongArray(Rig.COUNT)
    private val heldLeftMs = LongArray(Rig.COUNT)

    /** Set false (e.g. in manual mode) to skip inference and save battery. */
    @Volatile var enabled = true

    override fun analyze(image: ImageProxy) {
        image.use {
            if (!enabled) return
            val bitmap = uprightBitmap(image)
            val sceneColor = averageColor(bitmap) // before detect(), which releases the bitmap
            val d = detector.detect(bitmap) ?: return
            val parts = withHeldParts(SegmentBuilder.build(d.pose, d.hands), d.timestampMs)
            val skeleton = withHeldPoses(SkeletonBuilder.build(d), d.timestampMs)
            onFrame(TrackingFrame(parts, d.width, d.height, d.timestampMs, skeleton, sceneColor))
        }
    }

    /** Keeps a part on screen for a moment after it is lost, so brief drop-outs don't flicker. */
    private fun withHeldParts(current: List<TrackedPart>, ts: Long): List<TrackedPart> {
        for (p in current) held[p.part to p.side] = p to ts
        held.values.removeAll { ts - it.second > HOLD_MS }
        return held.values.map { it.first }
    }

    /** Same hold as [withHeldParts], per rig segment. */
    private fun withHeldPoses(current: Skeleton3D, ts: Long): Skeleton3D {
        for (right in listOf(false, true)) {
            val now = current.side(right)
            val kept = heldPoses.side(right)
            val seen = if (right) heldRightMs else heldLeftMs
            for (i in 0 until Rig.COUNT) {
                val pose = now[i]
                if (pose != null) {
                    kept[i] = pose; seen[i] = ts
                } else if (ts - seen[i] <= HOLD_MS) {
                    now[i] = kept[i]
                } else {
                    kept[i] = null
                }
            }
        }
        return current
    }

    /** Mean colour over a coarse grid of pixels, as linear-light RGB in 0..1. */
    private fun averageColor(bitmap: Bitmap): FloatArray {
        val n = 12
        var r = 0f; var g = 0f; var b = 0f
        for (iy in 0 until n) for (ix in 0 until n) {
            val c = bitmap.getPixel((bitmap.width * (ix + 0.5f) / n).toInt(), (bitmap.height * (iy + 0.5f) / n).toInt())
            // Squaring approximates undoing the camera's gamma.
            r += ((c shr 16) and 0xFF).let { it * it }; g += ((c shr 8) and 0xFF).let { it * it }; b += (c and 0xFF).let { it * it }
        }
        val k = 1f / (n * n * 255f * 255f)
        return floatArrayOf(r * k, g * k, b * k)
    }

    private fun uprightBitmap(image: ImageProxy): Bitmap {
        val src = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        if (rotation == 0) return src
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    fun close() = detector.close()

    private companion object {
        const val HOLD_MS = 400L
    }
}
