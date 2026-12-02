package com.example.anatomylens.tracking

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.geometry.Offset
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * MediaPipe Pose + Hand landmarkers behind one call. Shared by the 2D (CameraX) and 3D
 * (ARCore) pipelines. Not thread-safe: create, use and [close] it on a single worker thread
 * (models are loaded lazily on first [detect]).
 */
class LandmarkDetector(context: Context) {
    private val appContext = context.applicationContext
    private var pose: PoseLandmarker? = null
    private var hands: HandLandmarker? = null
    private var initFailed = false
    private var lastTimestamp = 0L

    private val poseSmoother = PointSetSmoother(33)
    private val handSmoothers = HashMap<Boolean, PointSetSmoother>()
    private val poseDepthSmoother = ScalarSetSmoother(33)
    private val handDepthSmoothers = HashMap<Boolean, ScalarSetSmoother>()

    // The two models run in parallel: pose on the caller's thread, hands on this one. A GPU
    // model must be created and used on one thread, so the hand model lives entirely here.
    private val handThread = Executors.newSingleThreadExecutor()
    private var useGpu = true

    private fun ensureModels(): Boolean {
        if (pose != null && hands != null) return true
        if (initFailed) return false
        try {
            fun base(asset: String) = BaseOptions.builder()
                .setModelAssetPath(asset)
                .setDelegate(if (useGpu) Delegate.GPU else Delegate.CPU)
                .build()
            pose = PoseLandmarker.createFromOptions(
                appContext,
                PoseLandmarker.PoseLandmarkerOptions.builder()
                    .setBaseOptions(base("pose_landmarker_full.task"))
                    .setRunningMode(RunningMode.VIDEO)
                    .setNumPoses(1)
                    // Stricter than the 0.5 defaults: background clutter otherwise yields phantom bodies.
                    .setMinPoseDetectionConfidence(0.65f)
                    .setMinPosePresenceConfidence(0.65f)
                    .setMinTrackingConfidence(0.65f)
                    .build(),
            )
            hands = handThread.submit(Callable { HandLandmarker.createFromOptions(
                appContext,
                HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(base("hand_landmarker.task"))
                    .setRunningMode(RunningMode.VIDEO)
                    .setNumHands(2)
                    .setMinHandDetectionConfidence(0.35f)
                    .setMinHandPresenceConfidence(0.35f)
                    .setMinTrackingConfidence(0.35f)
                    .build(),
            ) }).get()
            Log.i(TAG, "Models loaded on " + if (useGpu) "GPU" else "CPU")
            return true
        } catch (e: Exception) {
            closeModels()
            if (useGpu) {
                Log.w(TAG, "GPU models unavailable, using CPU", e)
                useGpu = false
                return ensureModels()
            }
            Log.e(TAG, "Failed to load MediaPipe models", e)
            initFailed = true
            return false
        }
    }

    /** Runs both models on an upright RGB bitmap. Returns null if the models can't run. */
    fun detect(bitmap: Bitmap): Detections? {
        if (!ensureModels()) return null
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        val mpImage = BitmapImageBuilder(bitmap).build()
        // MediaPipe VIDEO mode requires strictly increasing timestamps.
        val ts = maxOf(SystemClock.uptimeMillis(), lastTimestamp + 1)
        lastTimestamp = ts
        try {
            val handModel = hands!!
            val handFuture = handThread.submit(Callable { handModel.detectForVideo(mpImage, ts) })
            val poseResult = try {
                pose!!.detectForVideo(mpImage, ts)
            } finally {
                // Never release the image while the hand model may still be reading it.
                runCatching { handFuture.get() }
            }
            val handResult = handFuture.get()

            val posePoints = poseResult.landmarks().firstOrNull()?.let { lms ->
                val world = poseResult.worldLandmarks().firstOrNull()
                val px = poseSmoother.smooth(lms.map { Offset(it.x() * w, it.y() * h) }, ts)
                val depth = poseDepthSmoother.smooth(FloatArray(lms.size) { world?.getOrNull(it)?.z() ?: 0f }, ts)
                lms.mapIndexed { i, lm ->
                    val wl = world?.getOrNull(i)
                    PosePoint(
                        px[i],
                        if (wl != null) floatArrayOf(wl.x(), wl.y(), depth[i]) else FloatArray(3),
                        lm.visibility().orElse(1f),
                    )
                }
            }

            val handList = handResult.landmarks().mapIndexed { i, lms ->
                val left = handResult.handedness().getOrNull(i)?.firstOrNull()
                    ?.categoryName().equals("Left", ignoreCase = true)
                val smoother = handSmoothers.getOrPut(left) { PointSetSmoother(21) }
                val points = smoother.smooth(lms.map { Offset(it.x() * w, it.y() * h) }, ts)
                val world = handResult.worldLandmarks().getOrNull(i)?.map { floatArrayOf(it.x(), it.y(), it.z()) } ?: emptyList()
                val kind = footVotes.getOrPut(left) { FootVote() }.update(looksLikeFoot(points, world, w, h), ts)
                // While it is unclear whether this is a hand or a foot, draw neither.
                if (kind == Kind.UNSURE) return@mapIndexed null
                val isFoot = kind == Kind.FOOT
                HandDetection(
                    points = points,
                    labelledLeft = left,
                    isFoot = isFoot,
                    limbDir = limbSmoothers.getOrPut(left) { LimbFinder.DirectionSmoother() }
                        .update(findLimb(bitmap, points, isFoot), ts),
                    z = handDepthSmoothers.getOrPut(left) { ScalarSetSmoother(21) }
                        .smooth(FloatArray(lms.size) { lms[it].z() }, ts),
                    world = world,
                )
            }.filterNotNull()
            return Detections(bitmap.width, bitmap.height, posePoints, handList, ts)
        } catch (e: Exception) {
            Log.w(TAG, "Inference failed", e)
            if (useGpu) {
                // Some GPU drivers only fail at the first inference: reload on the CPU next frame.
                closeModels()
                useGpu = false
            }
            return null
        } finally {
            mpImage.close()
        }
    }

    /**
     * Whether this frame's "hand" has a foot's proportions. Toes are short, so on a bare foot
     * the index/middle/ring "fingers" measure well under the palm length both in the image
     * (about 0.5-0.75, against 1.0-1.3 for an open hand) and in the model's metric landmarks
     * (about 0.8-0.95, against 1.0-1.3). Both must agree, because a curled or foreshortened
     * hand also looks short in the image. A hand cut off by the frame edge is never a foot:
     * its fingertips are guesses.
     */
    private fun looksLikeFoot(p: List<Offset>, world: List<FloatArray>, w: Float, h: Float): Boolean {
        if (p.size < 21 || world.size < 21) return false
        if (p.any { it.x < 0f || it.y < 0f || it.x > w || it.y > h }) return false
        fun d3(a: Int, b: Int): Float {
            val dx = world[a][0] - world[b][0]; val dy = world[a][1] - world[b][1]; val dz = world[a][2] - world[b][2]
            return kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
        }
        fun d2(a: Int, b: Int) = (p[a] - p[b]).getDistance()
        val palm3 = d3(0, 9); val palm2 = d2(0, 9)
        if (palm3 < 1e-4f || palm2 < 1f) return false
        val fingers = listOf(5, 9, 13)
        val metric = fingers.map { d3(it, it + 1) + d3(it + 1, it + 2) + d3(it + 2, it + 3) }.average().toFloat() / palm3
        val image = fingers.map { d2(it, it + 1) + d2(it + 1, it + 2) + d2(it + 2, it + 3) }.average().toFloat() / palm2
        return metric < 0.97f && image < 0.82f
    }

    private enum class Kind { HAND, FOOT, UNSURE }

    /**
     * Hand-or-foot decision over time. A hand is the default; calling it a foot takes several
     * foot-like frames in a row, and a few hand-like frames switch it straight back.
     *
     * Once it has clearly been a hand for a while it is "settled": a curled or foreshortened
     * hand can measure like a foot for a few frames, so a settled hand stays drawn as a hand
     * (no blank "unsure" frames) and only a long unbroken foot-like run turns it into a foot.
     */
    private class FootVote {
        private var lastMs = 0L
        private var foot = false
        private var footRun = 0
        private var handRun = 0
        private var settledHand = false

        fun update(footLike: Boolean, timeMs: Long): Kind {
            if (timeMs - lastMs > 600) { foot = false; footRun = 0; handRun = 0; settledHand = false }
            lastMs = timeMs
            if (footLike) { footRun++; handRun = 0 } else { handRun++; footRun = 0 }
            if (footRun >= (if (settledHand) SETTLED_FOOT_FRAMES else FOOT_FRAMES)) { foot = true; settledHand = false }
            if (handRun >= 3) foot = false
            if (!foot && handRun >= SETTLE_FRAMES) settledHand = true
            return when {
                foot -> Kind.FOOT
                footRun > 0 && !settledHand -> Kind.UNSURE
                else -> Kind.HAND
            }
        }

        private companion object {
            const val FOOT_FRAMES = 5
            const val SETTLE_FRAMES = 10
            const val SETTLED_FOOT_FRAMES = 30
        }
    }

    private val footVotes = HashMap<Boolean, FootVote>()
    private val limbSmoothers = HashMap<Boolean, LimbFinder.DirectionSmoother>()

    /** Looks in the image for the forearm behind a hand, or the shin behind a foot. */
    private fun findLimb(bitmap: Bitmap, p: List<Offset>, isFoot: Boolean): Offset? {
        if (p.size < 21) return null
        val skin = listOf(5, 9, 13, 17).map { p[0] + (p[it] - p[0]) * 0.55f } + (p[5] + p[17]) / 2f + (p[9] + p[13]) / 2f
        if (isFoot) {
            val foot = FootGeometry.from(p) ?: return null
            val distal = (foot.toe - foot.heel) / foot.length.coerceAtLeast(1f)
            return LimbFinder.find(bitmap, foot.ankle, distal, foot.length * 0.4f, skin)
        }
        val palm = (p[9] - p[0]).getDistance()
        if (palm < 1f) return null
        return LimbFinder.find(bitmap, p[0], (p[9] - p[0]) / palm, palm, skin)
    }

    fun close() {
        closeModels()
        handThread.shutdown()
    }

    private fun closeModels() {
        runCatching { pose?.close() }
        pose = null
        val h = hands
        hands = null
        if (h != null && !handThread.isShutdown) runCatching { handThread.submit { h.close() }.get() }
    }

    private companion object {
        const val TAG = "LandmarkDetector"
    }
}
