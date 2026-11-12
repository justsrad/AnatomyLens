package com.example.anatomylens.ar

import kotlin.math.sqrt

/** Minimal 3D vector; all AR maths is in metres, right-handed. */
data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
    operator fun unaryMinus() = Vec3(-x, -y, -z)
    fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    val length: Float get() = sqrt(dot(this))
    fun normalized(): Vec3 = length.let { if (it < 1e-6f) this else this * (1f / it) }

    /** This vector with its component along unit vector [axis] removed. */
    fun rejectFrom(axis: Vec3) = this - axis * dot(axis)
}

/**
 * The skinning skeleton shared by the mesh asset (tools/build_meshes.py) and the runtime.
 * Each mesh vertex is bound to exactly one segment and stored in that segment's local frame:
 * x along the segment (0 = proximal joint, 1 = distal joint), y lateral, z anterior/palmar/
 * dorsal-of-foot, all in units of the segment's length.
 */
object Rig {
    const val TORSO = 0
    const val UPPER_ARM = 1
    const val FOREARM = 2
    const val PALM = 3
    const val THUMB = 4      // +0 metacarpal, +1 proximal, +2 distal phalanx
    const val INDEX = 7      // +0 proximal, +1 middle, +2 distal phalanx
    const val MIDDLE = 10
    const val RING = 13
    const val LITTLE = 16
    const val THIGH = 19
    const val CALF = 20
    const val FOOT = 21
    const val TORSO_MID = 22 // midline structures (spine, sternum): drawn once, not mirrored
    const val COUNT = 23

    /** Shoulder-joint half width over torso length in the mesh's rest pose (model.json). */
    const val TORSO_HALF_WIDTH_RATIO = 0.32f

    /** Forearm length over palm length (wrist to middle knuckle) in the rest pose. */
    const val FOREARM_PER_PALM = 2.54f
}

/**
 * Where one rig segment currently is: [origin] at the proximal joint, orthonormal axes
 * ([u] along the segment, [v] lateral, [w] anterior) and its [length] in metres.
 * [vScale] stretches the lateral axis only (used to fit the torso to shoulder width).
 */
class SegmentPose(val origin: Vec3, val u: Vec3, val v: Vec3, val w: Vec3, val length: Float, val vScale: Float = 1f) {
    /** Column-major 4x4 mapping segment-local coordinates to this pose's space. */
    fun toMatrix(out: FloatArray = FloatArray(16)): FloatArray {
        val lv = length * vScale
        out[0] = u.x * length; out[1] = u.y * length; out[2] = u.z * length; out[3] = 0f
        out[4] = v.x * lv; out[5] = v.y * lv; out[6] = v.z * lv; out[7] = 0f
        out[8] = w.x * length; out[9] = w.y * length; out[10] = w.z * length; out[11] = 0f
        out[12] = origin.x; out[13] = origin.y; out[14] = origin.z; out[15] = 1f
        return out
    }

    /** The same pose after a uniform scale and an x/y shift (image px to view px). */
    fun transformed(scale: Float, dx: Float, dy: Float) =
        SegmentPose(Vec3(origin.x * scale + dx, origin.y * scale + dy, origin.z * scale), u, v, w, length * scale, vScale)

    /** Maps a segment-local point to this pose's space. */
    fun point(local: Vec3): Vec3 =
        origin + u * (local.x * length) + v * (local.y * length * vScale) + w * (local.z * length)

    /** Maps a segment-local direction to this pose's space. */
    fun direction(local: Vec3): Vec3 = u * local.x + v * local.y + w * local.z

    companion object {
        /**
         * Moves [from] a fraction [t] of the way to [to], keeping the axes orthonormal. A segment
         * that appears, disappears or jumps (a new detection elsewhere) switches at once.
         */
        fun ease(from: SegmentPose?, to: SegmentPose?, t: Float): SegmentPose? {
            if (from == null || to == null || t >= 1f) return to
            if ((to.origin - from.origin).length > 1.5f * to.length) return to
            fun mix(a: Vec3, b: Vec3) = a + (b - a) * t
            val u = mix(from.u, to.u).normalized()
            val w = mix(from.w, to.w).rejectFrom(u).normalized()
            if (u.length < 0.5f || w.length < 0.5f) return to
            val handed = if (to.u.cross(to.w).dot(to.v) >= 0f) 1f else -1f
            return SegmentPose(
                mix(from.origin, to.origin), u, u.cross(w) * handed, w,
                from.length + (to.length - from.length) * t, from.vScale + (to.vScale - from.vScale) * t,
            )
        }

        /**
         * Builds a pose from two joints and a rough anterior direction. [right] selects the
         * handedness: the left limb is the mirror image of the right.
         */
        fun between(start: Vec3, end: Vec3, anteriorHint: Vec3, right: Boolean, vScale: Float = 1f): SegmentPose? {
            val axis = end - start
            val len = axis.length
            if (len < 1e-4f) return null
            val u = axis * (1f / len)
            var w = anteriorHint.rejectFrom(u)
            if (w.length < 1e-3f) {
                // Hint is parallel to the limb: any perpendicular will do.
                w = (if (kotlin.math.abs(u.y) < 0.9f) Vec3(0f, 1f, 0f) else Vec3(1f, 0f, 0f)).rejectFrom(u)
            }
            w = w.normalized()
            val v = u.cross(w) * (if (right) 1f else -1f)
            return SegmentPose(start, u, v, w, len, vScale)
        }
    }
}

/** Poses for both sides of the body; null = that segment isn't currently located. */
class Skeleton3D {
    val right = arrayOfNulls<SegmentPose>(Rig.COUNT)
    val left = arrayOfNulls<SegmentPose>(Rig.COUNT)
    fun side(right: Boolean) = if (right) this.right else left
    val isEmpty: Boolean get() = right.all { it == null } && left.all { it == null }

    fun transformed(scale: Float, dx: Float, dy: Float) = Skeleton3D().also { out ->
        for (i in 0 until Rig.COUNT) {
            out.right[i] = right[i]?.transformed(scale, dx, dy)
            out.left[i] = left[i]?.transformed(scale, dx, dy)
        }
    }
}
