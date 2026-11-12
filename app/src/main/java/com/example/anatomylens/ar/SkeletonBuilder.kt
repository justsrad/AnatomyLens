package com.example.anatomylens.ar

import androidx.compose.ui.geometry.Offset
import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.BodyView
import com.example.anatomylens.model.Side
import com.example.anatomylens.model.TrackedPart
import com.example.anatomylens.tracking.Detections
import com.example.anatomylens.tracking.FootGeometry
import com.example.anatomylens.tracking.HandDetection
import com.example.anatomylens.tracking.PosePoint
import com.example.anatomylens.tracking.SegmentBuilder
import kotlin.math.max

/**
 * Turns landmarks into rig poses for the 3D mesh.
 *
 * Space: x/y are image px (x right, y down) and z is depth in the same px units, positive
 * away from the camera. Depth comes from the landmark models' relative depth, so the overlay
 * always lines up with the 2D landmarks and depth only tilts/rotates the anatomy.
 *
 * Anterior directions follow from handedness: for a right-side segment, lateral x axis =
 * anterior, so anterior = lateral x axis (see [SegmentPose.between]).
 */
object SkeletonBuilder {
    private val TOWARD_CAMERA = Vec3(0f, 0f, -1f)

    // MediaPipe pose indices for the left side; the right side is index + 1.
    private const val SHOULDER = 11
    private const val ELBOW = 13
    private const val WRIST = 15
    private const val HIP = 23
    private const val KNEE = 25
    private const val ANKLE = 27
    private const val HEEL = 29
    private const val TOE = 31

    fun build(d: Detections): Skeleton3D {
        val out = Skeleton3D()
        val wrists = HashMap<Boolean, Pair<Offset, Float>>() // right? -> wrist px, wrist depth
        val forearmFromPose = HashMap<Boolean, Vec3>()       // right? -> elbow

        val pose = d.pose?.takeIf { SegmentBuilder.usable(it, d.hands) }
        if (pose != null) {
            val ppm = SegmentBuilder.pxPerMeter(pose)
            fun vis(i: Int) = SegmentBuilder.visible(pose[i])
            fun joint(i: Int) = joint(pose[i], ppm)

            // ---- torso, which also tells us which way the body faces
            var anterior: Vec3? = null
            if (vis(SHOULDER) && vis(SHOULDER + 1)) {
                val ls = joint(SHOULDER); val rs = joint(SHOULDER + 1)
                val top = (ls + rs) * 0.5f
                if (vis(HIP) && vis(HIP + 1)) {
                    val bottom = (joint(HIP) + joint(HIP + 1)) * 0.5f
                    val a = (rs - ls).cross(bottom - top).normalized()
                    anterior = a
                    val len = (bottom - top).length
                    if (len > 1f) {
                        val half = max((rs - ls).length / 2f, 0.1f * ppm)
                        val vScale = (half / (len * Rig.TORSO_HALF_WIDTH_RATIO)).coerceIn(0.75f, 1.5f)
                        out.right[Rig.TORSO] = SegmentPose.between(top, bottom, a, true, vScale)
                        out.left[Rig.TORSO] = SegmentPose.between(top, bottom, a, false, vScale)
                        out.right[Rig.TORSO_MID] = out.right[Rig.TORSO]
                    }
                } else {
                    // Head-and-shoulders framing: assume an upright body.
                    anterior = (rs - ls).cross(Vec3(0f, 1f, 0f)).normalized()
                }
            }
            val front = anterior ?: TOWARD_CAMERA

            for (right in listOf(false, true)) {
                val o = if (right) 1 else 0
                val side = out.side(right)

                // ---- arm
                val elbowBend = if (vis(ELBOW + o) && vis(WRIST + o)) joint(WRIST + o) - joint(ELBOW + o) else null
                if (vis(SHOULDER + o) && vis(ELBOW + o)) {
                    val s = joint(SHOULDER + o); val e = joint(ELBOW + o)
                    // The elbow only flexes forwards, so a bent forearm shows where "anterior" is.
                    val flex = elbowBend?.let { it.rejectFrom((e - s).normalized()) * (1f / max(it.length, 1f)) }
                    side[Rig.UPPER_ARM] = SegmentPose.between(s, e, front * 0.35f + (flex ?: Vec3(0f, 0f, 0f)), right)
                }
                if (elbowBend != null) {
                    val e = joint(ELBOW + o); val w = joint(WRIST + o)
                    // Without a hand we can't see forearm rotation; assume the palm faces the
                    // inside of the elbow (towards the shoulder when bent).
                    val u = elbowBend.normalized()
                    val toShoulder = if (vis(SHOULDER + o)) (joint(SHOULDER + o) - e).normalized().rejectFrom(u) else Vec3(0f, 0f, 0f)
                    val hint = toShoulder + (side[Rig.UPPER_ARM]?.w ?: front) * 0.35f
                    side[Rig.FOREARM] = SegmentPose.between(e, w, hint, right)
                    forearmFromPose[right] = e
                }
                if (vis(WRIST + o)) wrists[right] = pose[WRIST + o].px to joint(WRIST + o).z

                // ---- leg
                val shin = if (vis(KNEE + o) && vis(ANKLE + o)) joint(ANKLE + o) - joint(KNEE + o) else null
                if (vis(HIP + o) && vis(KNEE + o)) {
                    val h = joint(HIP + o); val k = joint(KNEE + o)
                    // The knee only flexes backwards.
                    val flex = shin?.let { it.rejectFrom((k - h).normalized()) * (1f / max(it.length, 1f)) }
                    side[Rig.THIGH] = SegmentPose.between(h, k, front * 0.35f - (flex ?: Vec3(0f, 0f, 0f)), right)
                }
                val footAxis = if (vis(HEEL + o) && vis(TOE + o)) joint(TOE + o) - joint(HEEL + o) else null
                if (shin != null) {
                    val toes = footAxis?.let { it * (1f / max(it.length, 1f)) } ?: Vec3(0f, 0f, 0f)
                    val hint = toes + (side[Rig.THIGH]?.w ?: front) * 0.35f
                    side[Rig.CALF] = SegmentPose.between(joint(KNEE + o), joint(ANKLE + o), hint, right)
                }
                if (footAxis != null) {
                    // Top of the foot faces up the shin.
                    val dorsal = shin?.let { -it } ?: Vec3(0f, -1f, 0f)
                    side[Rig.FOOT] = SegmentPose.between(joint(HEEL + o), joint(TOE + o), dorsal, right)
                }
            }
        }

        for (hand in d.hands) {
            if (hand.points.size < 21) continue
            val wristPx = hand.points[0]
            val size = (hand.points[9] - wristPx).getDistance()
            if (size < 1f) continue
            // Same left/right rule as the 2D pipeline: trust the pose skeleton, else the hand
            // model's label (which assumes a mirrored image, so it is flipped).
            val nearest = wrists.minByOrNull { (it.value.first - wristPx).getDistance() }
                ?.takeIf { (it.value.first - wristPx).getDistance() < size * 1.5f }
            if (nearest == null && hand.isFoot) {
                // With a body in view the pose model already places the feet.
                if (pose == null) addFoot(out, hand)
                continue
            }
            val right = nearest?.key ?: hand.labelledLeft
            val pts = handPoints(hand, d.width.toFloat(), nearest?.value?.second ?: 0f)
            val palm = addHand(out, right, pts) ?: continue

            val elbow = forearmFromPose[right]?.takeIf { nearest != null }
            if (elbow != null) {
                // The palm shows the forearm's rotation, and joining at the hand's wrist avoids a gap.
                out.side(right)[Rig.FOREARM] = SegmentPose.between(elbow, pts[0], palm.w, right)
            } else if (nearest == null) {
                // Close-up with no body in view: a hand implies a forearm behind the wrist.
                val palmLen = max(palm.length, (pts[5] - pts[17]).length * 1.1f)
                // Follow the real forearm if it was found in the image, else assume a straight wrist.
                val back = hand.limbDir?.let { Vec3(it.x, it.y, 0f) } ?: -palm.u
                val start = pts[0] + back * (palmLen * Rig.FOREARM_PER_PALM)
                out.side(right)[Rig.FOREARM] = SegmentPose.between(start, pts[0], palm.w, right)
            }
        }
        return out
    }

    /**
     * Flat, camera-facing poses for parts that were only located in 2D (manual alignment).
     * FRONT turns the anterior / palmar / top-of-foot surface towards the camera.
     */
    fun fromParts(parts: List<TrackedPart>): Skeleton3D {
        val out = Skeleton3D()
        for (p in parts) {
            val a = Vec3(p.frame.start.x, p.frame.start.y, 0f)
            val b = Vec3(p.frame.end.x, p.frame.end.y, 0f)
            val facing = if (p.view == BodyView.FRONT) TOWARD_CAMERA else -TOWARD_CAMERA
            val right = p.side == Side.RIGHT
            val side = out.side(right)
            when (p.part) {
                BodyPart.TORSO -> {
                    val len = (b - a).length
                    if (len < 1f) continue
                    val vScale = (p.frame.halfWidth * 0.85f / (len * Rig.TORSO_HALF_WIDTH_RATIO)).coerceIn(0.75f, 1.5f)
                    out.right[Rig.TORSO] = SegmentPose.between(a, b, facing, true, vScale)
                    out.left[Rig.TORSO] = SegmentPose.between(a, b, facing, false, vScale)
                    out.right[Rig.TORSO_MID] = out.right[Rig.TORSO]
                }
                BodyPart.HAND -> if (p.landmarks.size >= 21) {
                    // The landmark layout already encodes palm vs back through its winding.
                    addHand(out, right, p.landmarks.map { Vec3(it.x, it.y, 0f) })
                }
                BodyPart.UPPER_ARM -> side[Rig.UPPER_ARM] = SegmentPose.between(a, b, facing, right)
                BodyPart.FOREARM -> side[Rig.FOREARM] = SegmentPose.between(a, b, facing, right)
                BodyPart.THIGH -> side[Rig.THIGH] = SegmentPose.between(a, b, facing, right)
                BodyPart.CALF -> side[Rig.CALF] = SegmentPose.between(a, b, facing, right)
                BodyPart.FOOT -> side[Rig.FOOT] = SegmentPose.between(a, b, facing, right)
            }
        }
        return out
    }

    /** Close-up of a bare foot seen from above, plus the calf when the shin was found in the image. */
    private fun addFoot(out: Skeleton3D, hand: HandDetection) {
        val foot = FootGeometry.from(hand.points) ?: return
        fun flat(o: Offset) = Vec3(o.x, o.y, 0f)
        val side = out.side(foot.right)
        side[Rig.FOOT] = SegmentPose.between(flat(foot.heel), flat(foot.toe), TOWARD_CAMERA, foot.right)
        val shin = hand.limbDir ?: return
        val knee = flat(foot.ankle + shin * (foot.length * FootGeometry.CALF_PER_FOOT))
        // The front of the shin faces the camera and leans towards the toes.
        val toes = (flat(foot.toe) - flat(foot.heel)).normalized()
        side[Rig.CALF] = SegmentPose.between(knee, flat(foot.ankle), TOWARD_CAMERA + toes * 0.5f, foot.right)
    }

    private fun joint(p: PosePoint, pxPerMeter: Float) = Vec3(p.px.x, p.px.y, p.world[2] * pxPerMeter)

    /** Hand landmark depth is relative to the wrist, in units of the image width. */
    private fun handPoints(hand: HandDetection, imageWidth: Float, wristDepth: Float) = List(21) {
        Vec3(hand.points[it].x, hand.points[it].y, wristDepth + hand.z.getOrElse(it) { 0f } * imageWidth)
    }

    /** Poses the palm and the 15 finger segments from 21 hand points; returns the palm pose. */
    private fun addHand(out: Skeleton3D, right: Boolean, p: List<Vec3>): SegmentPose? {
        val side = out.side(right)
        // lateral (thumb side) x axis = palmar for a right hand; mirrored for a left hand.
        val palmar = (p[5] - p[17]).cross(p[9] - p[0]) * (if (right) 1f else -1f)
        val palm = SegmentPose.between(p[0], p[9], palmar, right) ?: return null
        side[Rig.PALM] = palm
        // Fingers hinge about the palm's side-to-side axis, so that axis (not the palm normal,
        // which a curled finger can point straight along) fixes each phalanx's rotation.
        val hinge = palm.v * (if (right) 1f else -1f)
        for ((seg, base) in FINGER_CHAINS) {
            for (k in 0 until 3) {
                val a = p[base + k]; val b = p[base + k + 1]
                val hint = if (seg == Rig.THUMB) palm.w else hinge.cross((b - a).normalized())
                side[seg + k] = SegmentPose.between(a, b, hint, right)
            }
        }
        return palm
    }

    /** (first rig segment, first landmark) of each finger's three-segment chain. */
    private val FINGER_CHAINS = listOf(Rig.THUMB to 1, Rig.INDEX to 5, Rig.MIDDLE to 9, Rig.RING to 13, Rig.LITTLE to 17)
}
