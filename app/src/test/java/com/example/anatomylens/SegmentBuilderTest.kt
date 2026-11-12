package com.example.anatomylens

import androidx.compose.ui.geometry.Offset
import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.BodyView
import com.example.anatomylens.model.Side
import com.example.anatomylens.tracking.HandDetection
import com.example.anatomylens.tracking.PosePoint
import com.example.anatomylens.tracking.SegmentBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentBuilderTest {
    /** Standing person; [facingCamera] puts their left side on the right of the image. */
    private fun pose(facingCamera: Boolean, legsVisible: Boolean = true): List<PosePoint> {
        val s = if (facingCamera) 1f else -1f
        val pts = MutableList(33) { PosePoint(Offset(500f, 100f), FloatArray(3), 0f) }
        fun set(leftIndex: Int, dx: Float, y: Float, vis: Float = 1f) {
            pts[leftIndex] = PosePoint(Offset(500f + s * dx, y), floatArrayOf(dx / 1000f, y / 1000f, 0f), vis)
            pts[leftIndex + 1] = PosePoint(Offset(500f - s * dx, y), floatArrayOf(-dx / 1000f, y / 1000f, 0f), vis)
        }
        val leg = if (legsVisible) 1f else 0.1f
        set(11, 180f, 300f); set(13, 220f, 600f); set(15, 240f, 850f)
        set(23, 110f, 850f); set(25, 115f, 1250f, leg); set(27, 115f, 1650f, leg)
        set(29, 110f, 1700f, leg); set(31, 130f, 1750f, leg)
        return pts
    }

    @Test fun facingCamera_isFrontView_withAllSegments() {
        val parts = SegmentBuilder.build(pose(facingCamera = true), emptyList())
        assertTrue(parts.all { it.view == BodyView.FRONT })
        assertEquals(11, parts.size) // 5 limb segments x 2 sides + torso
        val forearm = parts.first { it.part == BodyPart.FOREARM && it.side == Side.LEFT }
        assertEquals(Offset(720f, 600f), forearm.frame.start)
        assertTrue(forearm.frame.halfWidth > 20f)
    }

    @Test fun facingAway_isBackView_andHiddenLegsAreSkipped() {
        val parts = SegmentBuilder.build(pose(facingCamera = false, legsVisible = false), emptyList())
        assertTrue(parts.all { it.view == BodyView.BACK })
        assertNull(parts.firstOrNull { it.part == BodyPart.CALF })
        assertTrue(parts.any { it.part == BodyPart.TORSO })
    }

    @Test fun handAlone_palmAndBackAreDistinguished() {
        // Fingers up, thumb/index on the image right: a right palm or the back of a left hand.
        val pts = MutableList(21) { Offset(500f, 500f) }
        pts[5] = Offset(560f, 300f); pts[9] = Offset(510f, 290f); pts[17] = Offset(430f, 330f); pts[12] = Offset(510f, 100f)
        // MediaPipe labels assume a mirrored image, so "Left" means a right hand here.
        val right = SegmentBuilder.build(null, listOf(HandDetection(pts, labelledLeft = true))).single { it.part == BodyPart.HAND }
        assertEquals(Side.RIGHT, right.side); assertEquals(BodyView.FRONT, right.view)
        val parts = SegmentBuilder.build(null, listOf(HandDetection(pts, labelledLeft = false)))
        val left = parts.single { it.part == BodyPart.HAND }
        // With no body in view, a forearm is inferred behind the wrist (below it, fingers being up).
        val forearm = parts.single { it.part == BodyPart.FOREARM }
        assertEquals(Offset(500f, 500f), forearm.frame.end)
        assertTrue(forearm.frame.start.y > 900f)
        assertEquals(Side.LEFT, left.side); assertEquals(BodyView.BACK, left.view)
    }
}
