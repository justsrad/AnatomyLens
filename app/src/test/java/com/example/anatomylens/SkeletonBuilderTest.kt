package com.example.anatomylens

import androidx.compose.ui.geometry.Offset
import com.example.anatomylens.ar.Rig
import com.example.anatomylens.ar.SkeletonBuilder
import com.example.anatomylens.tracking.Detections
import com.example.anatomylens.tracking.HandDetection
import com.example.anatomylens.tracking.PosePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkeletonBuilderTest {
    /** Standing person, flat in the image plane; [facingCamera] puts their left on the image right. */
    private fun pose(facingCamera: Boolean): List<PosePoint> {
        val s = if (facingCamera) 1f else -1f
        val pts = MutableList(33) { PosePoint(Offset(500f, 100f), FloatArray(3), 0f) }
        fun set(leftIndex: Int, dx: Float, y: Float) {
            pts[leftIndex] = PosePoint(Offset(500f + s * dx, y), floatArrayOf(dx / 1000f, y / 1000f, 0f), 1f)
            pts[leftIndex + 1] = PosePoint(Offset(500f - s * dx, y), floatArrayOf(-dx / 1000f, y / 1000f, 0f), 1f)
        }
        set(11, 180f, 300f); set(13, 220f, 600f); set(15, 240f, 850f)
        set(23, 110f, 850f); set(25, 115f, 1250f); set(27, 115f, 1650f)
        set(29, 110f, 1700f); set(31, 130f, 1750f)
        return pts
    }

    private fun build(pose: List<PosePoint>?, hands: List<HandDetection> = emptyList()) =
        SkeletonBuilder.build(Detections(1000, 2000, pose, hands, 0))

    @Test fun facingCamera_anteriorPointsAtCamera_andSidesMirror() {
        val sk = build(pose(facingCamera = true))
        val torso = sk.right[Rig.TORSO]!!
        assertTrue(torso.w.z < -0.9f)          // chest towards the camera
        assertTrue(torso.v.x < -0.9f)          // the person's right is on the image left
        assertTrue(sk.left[Rig.TORSO]!!.v.x > 0.9f)
        assertEquals(550f, torso.length, 1f)
        for (seg in listOf(Rig.UPPER_ARM, Rig.FOREARM, Rig.THIGH, Rig.CALF, Rig.FOOT)) {
            assertNotNull(sk.right[seg]); assertNotNull(sk.left[seg])
        }
        assertTrue(sk.right[Rig.THIGH]!!.w.z < -0.9f)
        assertEquals(320f, sk.right[Rig.UPPER_ARM]!!.origin.x, 0.01f)
        assertNull(sk.right[Rig.PALM])
    }

    @Test fun facingAway_anteriorPointsAwayFromCamera() {
        val sk = build(pose(facingCamera = false))
        assertTrue(sk.right[Rig.TORSO]!!.w.z > 0.9f)
        assertTrue(sk.right[Rig.THIGH]!!.w.z > 0.9f)
    }

    @Test fun handAlone_getsAllFingerSegments_palmSideAndAForearm() {
        // Open hand, fingers up, thumb on the image right.
        val pts = MutableList(21) { Offset(500f, 500f) }
        val cols = listOf(620f, 570f, 510f, 460f, 420f) // thumb .. little
        for (f in 0 until 5) for (k in 0 until 4) {
            pts[1 + 4 * f + k] = Offset(cols[f], (if (f == 0) 460f else 300f) - 60f * k)
        }
        // "Left" label on an unmirrored image = a right hand; this winding shows its palm.
        val right = build(null, listOf(HandDetection(pts, labelledLeft = true)))
        val palm = right.right[Rig.PALM]!!
        assertTrue(palm.w.z < -0.9f)
        for (seg in Rig.THUMB until Rig.THIGH) assertNotNull("segment $seg", right.right[seg])
        assertTrue(right.right[Rig.INDEX]!!.w.z < -0.9f)
        val forearm = right.right[Rig.FOREARM]!!
        assertEquals(500f, forearm.origin.x + forearm.u.x * forearm.length, 1f) // ends at the wrist
        assertTrue(forearm.origin.y > 900f)                                    // and extends below it
        assertNull(right.left[Rig.PALM])

        // The same image as a left hand shows the back of the hand.
        val left = build(null, listOf(HandDetection(pts, labelledLeft = false)))
        assertTrue(left.left[Rig.PALM]!!.w.z > 0.9f)
    }
}
