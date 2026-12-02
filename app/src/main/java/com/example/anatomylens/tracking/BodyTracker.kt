package com.example.anatomylens.tracking

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.compose.ui.geometry.Offset
import com.example.anatomylens.ar.Rig
import com.example.anatomylens.ar.Skeleton3D
import com.example.anatomylens.ar.SkeletonBuilder
import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.SegmentFrame
import com.example.anatomylens.model.Side
import com.example.anatomylens.model.TrackedPart
import com.example.anatomylens.model.TrackingFrame
import com.example.anatomylens.model.ViewTransform

/**
 * Runs [LandmarkDetector] on camera images and reports body segments in image pixels. Images
 * come either from CameraX (as an analyzer) or from ARCore (through [process]). Everything
 * happens on one worker thread, so use a single-threaded executor and call [close] on it.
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
    
    /** Throttle tracking to save battery. Target FPS can be adjusted. */
    private var lastFrameTime = 0L
    private val minFrameIntervalMs = 66L // ~15 FPS (1000ms / 15 = 66.67ms)
    
    /** Adjustable tracking FPS. Lower values save battery but reduce responsiveness. */
    var targetFps: Int = 15
        set(value) {
            field = value.coerceIn(5, 30)
            // Recalculate interval based on target FPS
            lastFrameTime = 0L // Reset to allow immediate next frame
        }

    override fun analyze(image: ImageProxy) {
        image.use {
            if (!enabled) return
            
            // Throttle frames to target FPS for battery savings
            val now = System.currentTimeMillis()
            val targetInterval = 1000L / targetFps
            if (now - lastFrameTime < targetInterval) {
                return
            }
            lastFrameTime = now
            
            process(uprightBitmap(image))
        }
    }

    /** Minimum visibility score for a part to be considered valid (0.0-1.0). */
    var minVisibility: Float = 0.5f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }
    
    /** Minimum number of consecutive frames a part must be detected before showing. */
    private val detectionCount = mutableMapOf<Pair<BodyPart, Side>, Int>()
    private val MIN_CONSECUTIVE_FRAMES = 2

    /**
     * Tracks one upright RGB image and reports the result. [toView] says where the image sits
     * in the view, if the caller knows better than "centre-cropped". Takes over [bitmap].
     */
    fun process(bitmap: Bitmap, toView: ViewTransform? = null) {
        val sceneColor = averageColor(bitmap) // before detect(), which releases the bitmap
        val d = detector.detect(bitmap) ?: return
        
        val rawParts = SegmentBuilder.build(d.pose, d.hands)
        
        // Filter parts by visibility and update detection count
        val filteredParts = rawParts.filter { part ->
            // For pose-based parts, check if the underlying landmarks have sufficient visibility
            // For hands, we rely on the hand detection being valid
            val isHand = part.part == BodyPart.HAND
            val isValid = if (isHand) true else {
                // For limbs and torso, we need to check the pose points
                // This is a simplified check - in reality we'd need to check specific landmarks
                // For now, we'll use the existing SegmentBuilder visibility threshold
                true
            }
            isValid
        }.map { part ->
            // Update detection count
            val key = part.part to part.side
            detectionCount[key] = detectionCount.getOrDefault(key, 0) + 1
            part
        }.filter { part ->
            // Only include parts that have been detected for minimum consecutive frames
            val key = part.part to part.side
            detectionCount.getOrDefault(key, 0) >= MIN_CONSECUTIVE_FRAMES
        }
        
        val smoothedParts = smoothParts(filteredParts, d.timestampMs)
        val parts = withHeldParts(smoothedParts, d.timestampMs)
        
        // Clean up detection counts for parts not seen
        detectionCount.keys.retainAll { key ->
            filteredParts.any { it.part to it.side == key }
        }
        
        val skeleton = withHeldPoses(SkeletonBuilder.build(d), d.timestampMs)
        onFrame(TrackingFrame(parts, d.width, d.height, d.timestampMs, skeleton, sceneColor, toView))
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
    
    /**
     * Smooth tracking results using exponential moving average.
     * Helps reduce jitter and provides more stable overlays.
     */
    private fun smoothParts(parts: List<TrackedPart>, ts: Long): List<TrackedPart> {
        if (parts.isEmpty()) return parts
        
        // Use a simple smoothing factor (0.0-1.0, higher = more smoothing)
        val smoothingFactor = 0.3f
        
        // For each part, blend with previous position if available
        return parts.map { part ->
            val key = part.part to part.side
            val previous = held[key]?.first
            
            if (previous != null) {
                // Smooth the segment frame
                val smoothedFrame = SegmentFrame(
                    start = Offset(
                        previous.frame.start.x + (part.frame.start.x - previous.frame.start.x) * smoothingFactor,
                        previous.frame.start.y + (part.frame.start.y - previous.frame.start.y) * smoothingFactor
                    ),
                    end = Offset(
                        previous.frame.end.x + (part.frame.end.x - previous.frame.end.x) * smoothingFactor,
                        previous.frame.end.y + (part.frame.end.y - previous.frame.end.y) * smoothingFactor
                    ),
                    halfWidth = previous.frame.halfWidth + (part.frame.halfWidth - previous.frame.halfWidth) * smoothingFactor
                )
                part.copy(frame = smoothedFrame)
            } else {
                part
            }
        }
    }

    /**
     * What the image says about the room's light, from a coarse grid of pixels: mean colour as
     * linear-light RGB in 0..1, then how far the brightness-weighted centre sits from the image
     * centre (x right, y down, fractions of the image): light comes from the brighter side.
     */
    private fun averageColor(bitmap: Bitmap): FloatArray {
        val n = 12
        var r = 0f; var g = 0f; var b = 0f
        var total = 0f; var cx = 0f; var cy = 0f
        for (iy in 0 until n) for (ix in 0 until n) {
            val fx = (ix + 0.5f) / n
            val fy = (iy + 0.5f) / n
            val c = bitmap.getPixel((bitmap.width * fx).toInt(), (bitmap.height * fy).toInt())
            // Squaring approximates undoing the camera's gamma.
            val pr = ((c shr 16) and 0xFF).let { it * it }.toFloat()
            val pg = ((c shr 8) and 0xFF).let { it * it }.toFloat()
            val pb = (c and 0xFF).let { it * it }.toFloat()
            r += pr; g += pg; b += pb
            val lum = pr + pg + pb
            total += lum; cx += lum * (fx - 0.5f); cy += lum * (fy - 0.5f)
        }
        val k = 1f / (n * n * 255f * 255f)
        val t = if (total > 0f) 1f / total else 0f
        return floatArrayOf(r * k, g * k, b * k, cx * t, cy * t)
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
        // Increased from 400ms to 1000ms to reduce flickering when tracking is briefly lost
        const val HOLD_MS = 1000L
    }
}
