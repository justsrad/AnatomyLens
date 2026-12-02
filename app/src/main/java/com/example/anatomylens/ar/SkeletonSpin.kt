package com.example.anatomylens.ar

import kotlin.math.cos
import kotlin.math.sin

/**
 * Turns a whole skeleton in 3D about [pivot] (view px), for looking round a manually placed
 * part: first [spin] radians about [axis] (the part's long axis, a unit vector in the screen
 * plane), then [tilt] radians about the in-plane axis across it, which tips the far end of the
 * part towards or away from the camera.
 *
 * Positive [spin] carries the surface facing the camera towards (-axis.y, axis.x); positive
 * [tilt] carries it along [axis]. These are the directions a finger drags it.
 */
fun Skeleton3D.spun(pivot: Vec3, axis: Vec3, spin: Float, tilt: Float): Skeleton3D {
    val across = Vec3(axis.y, -axis.x, 0f)
    fun turn(v: Vec3) = rotate(rotate(v, axis, spin), across, tilt)
    fun turn(p: SegmentPose) = SegmentPose(pivot + turn(p.origin - pivot), turn(p.u), turn(p.v), turn(p.w), p.length, p.vScale)
    val out = Skeleton3D()
    for (i in 0 until Rig.COUNT) {
        out.right[i] = right[i]?.let(::turn)
        out.left[i] = left[i]?.let(::turn)
    }
    return out
}

/** Rodrigues' rotation of [v] about unit vector [k] by [angle] radians. */
private fun rotate(v: Vec3, k: Vec3, angle: Float): Vec3 {
    val c = cos(angle)
    val s = sin(angle)
    return v * c + k.cross(v) * s + k * (k.dot(v) * (1f - c))
}
