package com.example.anatomylens.tracking

import androidx.compose.ui.geometry.Offset
import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.BodyView
import com.example.anatomylens.model.SegmentFrame
import com.example.anatomylens.model.Side
import com.example.anatomylens.model.TrackedPart
import kotlin.math.max

/** One pose landmark: image-px position, metric world position, and visibility score. */
class PosePoint(val px: Offset, val world: FloatArray, val visibility: Float)

/**
 * A detected hand: 21 image-px landmarks and whether MediaPipe labelled it "Left".
 * [z] is each landmark's depth relative to the wrist in image-width units (negative = nearer);
 * [world] are metric positions relative to the hand centre. Both are only used for 3D.
 */
class HandDetection(
    val points: List<Offset>,
    val labelledLeft: Boolean,
    val z: FloatArray = FloatArray(21),
    val world: List<FloatArray> = emptyList(),
    /** True when this "hand" has a foot's proportions (the hand model also fires on bare feet). */
    val isFoot: Boolean = false,
    /** Unit image-px direction from the wrist/ankle along the forearm/shin, if [LimbFinder] found it. */
    val limbDir: Offset? = null,
)

/**
 * Where a foot is, worked out from the hand model's landmarks on it. The model puts its
 * "wrist" on the instep, its "knuckles" at the toe bases and its "thumb" on the big toe.
 * Assumes the top of the foot is in view (looking down at your own foot).
 */
class FootGeometry(val heel: Offset, val ankle: Offset, val toe: Offset, val right: Boolean) {
    val length: Float get() = (toe - heel).getDistance()

    companion object {
        /** Calf length over foot length (heel to toe tip) in the mesh's rest pose. */
        const val CALF_PER_FOOT = 1.87f

        fun from(p: List<Offset>): FootGeometry? {
            val instep = p[0]
            val axis = (p[9] - instep).let { val d = it.getDistance(); if (d < 1f) return null; it / d }
            val reach = listOf(4, 8, 12, 16, 20).maxOf { (p[it] - instep).let { v -> v.x * axis.x + v.y * axis.y } }
            if (reach < 1f) return null
            // Seen from above, a right foot has the same handedness as the back of a right hand.
            val a = p[5] - instep
            val b = p[17] - instep
            return FootGeometry(
                heel = instep - axis * (reach * 1.15f),
                ankle = instep - axis * (reach * 0.65f),
                toe = instep + axis * reach,
                right = a.x * b.y - a.y * b.x > 0,
            )
        }
    }
}

/** Everything the landmark models found in one upright image of [width] x [height] px. */
class Detections(val width: Int, val height: Int, val pose: List<PosePoint>?, val hands: List<HandDetection>, val timestampMs: Long)

/**
 * Turns raw landmarks into body segments. Pure geometry, no Android/MediaPipe types,
 * so it can be reused unchanged when a 3D renderer replaces the 2D one.
 */
object SegmentBuilder {
    private const val MIN_VISIBILITY = 0.5f
    private const val PALM_METERS = 0.095f // wrist to middle knuckle, adult average

    // MediaPipe pose landmark indices.
    private const val L_SHOULDER = 11
    private const val R_SHOULDER = 12
    private const val L_HIP = 23
    private const val R_HIP = 24

    /** (part, left-side proximal index, left-side distal index); right side is index + 1. */
    private val limbs = listOf(
        Triple(BodyPart.UPPER_ARM, 11, 13),
        Triple(BodyPart.FOREARM, 13, 15),
        Triple(BodyPart.THIGH, 23, 25),
        Triple(BodyPart.CALF, 25, 27),
        Triple(BodyPart.FOOT, 29, 31),
    )

    fun build(pose: List<PosePoint>?, hands: List<HandDetection>): List<TrackedPart> {
        val parts = ArrayList<TrackedPart>()
        var wrists: Map<Side, Offset> = emptyMap()
        var hasBody = false

        if (pose != null && usable(pose, hands)) {
            hasBody = true
            val facing = bodyFacing(pose)
            val pxPerMeter = pxPerMeter(pose)

            for ((part, a, b) in limbs) {
                for ((side, offset) in listOf(Side.LEFT to 0, Side.RIGHT to 1)) {
                    val p = pose[a + offset]
                    val d = pose[b + offset]
                    if (!visible(p) || !visible(d)) continue
                    val imageLen = (d.px - p.px).getDistance()
                    // Use true (metric) limb length for the width so a limb pointing at the
                    // camera doesn't become needle-thin.
                    val len = max(imageLen, worldDistance(p, d) * pxPerMeter)
                    parts += TrackedPart(part, side, facing, SegmentFrame(p.px, d.px, len * part.widthRatio))
                }
            }

            val ls = pose[L_SHOULDER]; val rs = pose[R_SHOULDER]
            val lh = pose[L_HIP]; val rh = pose[R_HIP]
            if (listOf(ls, rs, lh, rh).all(::visible)) {
                val top = (ls.px + rs.px) / 2f
                val bottom = (lh.px + rh.px) / 2f
                val half = max(
                    max((ls.px - rs.px).getDistance(), (lh.px - rh.px).getDistance() * 1.3f) / 2f,
                    0.12f * pxPerMeter, // side-on view: shoulders overlap in the image
                )
                // Torso anatomy is authored for a "left" frame; see AnatomyCatalog mirroring.
                parts += TrackedPart(BodyPart.TORSO, Side.CENTER, facing, SegmentFrame(top, bottom, half))
            }

            wrists = buildMap {
                if (visible(pose[15])) put(Side.LEFT, pose[15].px)
                if (visible(pose[16])) put(Side.RIGHT, pose[16].px)
            }
        }

        for (hand in hands) {
            if (hand.points.size < 21) continue
            val wrist = hand.points[0]
            val size = (hand.points[9] - wrist).getDistance()
            // Prefer the pose skeleton to decide left/right; fall back to the hand model's label.
            // MediaPipe handedness assumes a mirrored (selfie) image, so it is flipped for the rear camera.
            val nearest = wrists.minByOrNull { (it.value - wrist).getDistance() }
                ?.takeIf { (it.value - wrist).getDistance() < size * 1.5f }
            if (nearest == null && hand.isFoot) {
                // With a body in view the pose model already places the feet.
                if (!hasBody) addFoot(parts, hand)
                continue
            }
            val side = nearest?.key ?: if (hand.labelledLeft) Side.RIGHT else Side.LEFT

            // Winding of wrist -> index knuckle -> pinky knuckle tells palm from back of hand.
            val a = hand.points[5] - wrist
            val b = hand.points[17] - wrist
            val cross = a.x * b.y - a.y * b.x
            val palm = if (side == Side.RIGHT) cross < 0 else cross > 0
            val view = if (palm) BodyView.FRONT else BodyView.BACK

            parts += TrackedPart(
                BodyPart.HAND, side, view,
                SegmentFrame(wrist, hand.points[12], size * 0.45f),
                hand.points,
            )
            // The palm side of the hand tells us which side of the forearm we are looking at
            // (forearm rotation is invisible to the pose model).
            val i = parts.indexOfFirst { it.part == BodyPart.FOREARM && it.side == side }
            if (nearest != null && i >= 0) {
                parts[i] = parts[i].copy(view = view)
            } else if (nearest == null) {
                // Close-up: the pose model can't see a body, but a hand implies a forearm.
                // Extend back from the wrist along the hand's axis using typical proportions
                // (forearm is about 2.7 palm lengths). Palm width guards against a foreshortened palm.
                val palm = max(size, (hand.points[5] - hand.points[17]).getDistance() * 1.1f)
                if (size > 1f) {
                    // Follow the real forearm if it was found in the image, else assume a straight wrist.
                    val dir = hand.limbDir ?: ((wrist - hand.points[9]) / size)
                    val len = palm * 2.7f
                    parts += TrackedPart(
                        BodyPart.FOREARM, side, view,
                        SegmentFrame(wrist + dir * len, wrist, len * BodyPart.FOREARM.widthRatio),
                    )
                }
            }
        }
        return parts
    }

    /** Close-up of a bare foot: the foot itself, plus the calf when the shin was found in the image. */
    private fun addFoot(parts: MutableList<TrackedPart>, hand: HandDetection) {
        val foot = FootGeometry.from(hand.points) ?: return
        val side = if (foot.right) Side.RIGHT else Side.LEFT
        parts += TrackedPart(BodyPart.FOOT, side, BodyView.FRONT, SegmentFrame(foot.heel, foot.toe, foot.length * BodyPart.FOOT.widthRatio))
        val shin = hand.limbDir ?: return
        val len = foot.length * FootGeometry.CALF_PER_FOOT
        parts += TrackedPart(
            BodyPart.CALF, side, BodyView.FRONT,
            SegmentFrame(foot.ankle + shin * len, foot.ankle, len * BodyPart.CALF.widthRatio),
        )
    }

    /**
     * In close-ups the pose model sometimes "sees" a tiny body in background clutter. A real
     * body can't have a hand several times bigger than its own scale allows, so a detected
     * hand that large means the pose is a phantom and must be ignored.
     */
    /** Whether [pose] is a believable body; shared by the 2D and 3D builders. */
    internal fun usable(pose: List<PosePoint>, hands: List<HandDetection>): Boolean =
        pose.size >= 33 && consistentWithHands(pose, hands) && !upsideDown(pose)

    /**
     * Head below shoulders below hips. The pose model produces this when it misreads clutter
     * or a body whose face is hidden (e.g. behind the phone in a mirror); real upside-down
     * subjects are rare enough to give up.
     */
    private fun upsideDown(pose: List<PosePoint>): Boolean {
        val shoulders = (pose[L_SHOULDER].px.y + pose[R_SHOULDER].px.y) / 2f
        val hips = (pose[L_HIP].px.y + pose[R_HIP].px.y) / 2f
        return pose[0].px.y > shoulders && shoulders > hips
    }

    private fun consistentWithHands(pose: List<PosePoint>, hands: List<HandDetection>): Boolean {
        val scale = pxPerMeter(pose)
        if (scale <= 0f) return true
        val expectedPalm = PALM_METERS * scale
        return hands.none { it.points.size >= 21 && (it.points[9] - it.points[0]).getDistance() > 3f * expectedPalm }
    }

    internal fun visible(p: PosePoint) = p.visibility >= MIN_VISIBILITY

    /**
     * Rear camera, unmirrored: a person facing the camera has their left shoulder on the
     * right of the image. Uses whichever of shoulders / hips is seen more confidently.
     */
    private fun bodyFacing(pose: List<PosePoint>): BodyView {
        val shoulderScore = pose[L_SHOULDER].visibility + pose[R_SHOULDER].visibility
        val hipScore = pose[L_HIP].visibility + pose[R_HIP].visibility
        val (l, r) = if (shoulderScore >= hipScore) pose[L_SHOULDER] to pose[R_SHOULDER] else pose[L_HIP] to pose[R_HIP]
        return if (l.px.x >= r.px.x) BodyView.FRONT else BodyView.BACK
    }

    /** Image scale from the least foreshortened visible limb. */
    internal fun pxPerMeter(pose: List<PosePoint>): Float {
        var best = 0f
        for ((_, a, b) in limbs) for (o in 0..1) {
            val p = pose[a + o]; val d = pose[b + o]
            if (!visible(p) || !visible(d)) continue
            val w = worldDistance(p, d)
            if (w > 0.05f) best = max(best, (d.px - p.px).getDistance() / w)
        }
        return best
    }

    private fun worldDistance(a: PosePoint, b: PosePoint): Float {
        val dx = a.world[0] - b.world[0]
        val dy = a.world[1] - b.world[1]
        val dz = a.world[2] - b.world[2]
        return kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
    }
}
