package com.example.anatomylens.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.anatomylens.anatomy.HandAnatomy
import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.BodyView
import com.example.anatomylens.model.SegmentFrame
import com.example.anatomylens.model.Side
import com.example.anatomylens.model.TrackedPart
import com.example.anatomylens.model.lateralSign
import kotlin.math.cos
import kotlin.math.sin

/**
 * User-adjusted placement for manual mode. [center] is a fraction of the view size,
 * [length] a fraction of the view height, [angle] in radians (0 = proximal end at the bottom).
 */
data class ManualPlacement(
    val center: Offset = Offset(0.5f, 0.34f),
    val length: Float = 0.36f,
    val angle: Float = 0f,
) {
    fun toPart(part: BodyPart, side: Side, view: BodyView, viewWidth: Float, viewHeight: Float): TrackedPart {
        val c = Offset(center.x * viewWidth, center.y * viewHeight)
        val len = length * viewHeight
        // Angle 0 points up the screen: looking down at your own limb, the far joint is at the top.
        // The torso is the exception: it is viewed on someone else, shoulders up.
        val a = if (part == BodyPart.TORSO) angle + Math.PI.toFloat() else angle
        val half = Offset(sin(a), -cos(a)) * (len / 2f)
        val frame = SegmentFrame(c - half, c + half, len * part.widthRatio)
        val effectiveSide = if (part == BodyPart.TORSO) Side.CENTER else side
        val landmarks = if (part == BodyPart.HAND) {
            HandAnatomy.canonicalLandmarks(frame, lateralSign(effectiveSide, view))
        } else emptyList()
        return TrackedPart(part, effectiveSide, view, frame, landmarks)
    }
}

/** Dashed limb outline with joint markers that the user lines up with the real body part. */
@Composable
fun AlignmentGuide(part: TrackedPart, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    Canvas(modifier) {
        val f = part.frame
        if (f.length < 1f) return@Canvas
        val axis = (f.end - f.start) / f.length
        val n = Offset(axis.y, -axis.x) * f.halfWidth
        val dash = PathEffect.dashPathEffect(floatArrayOf(14.dp.toPx(), 9.dp.toPx()))

        // Limb silhouette: two edges, slightly longer than the joint-to-joint axis.
        val a = f.start - axis * (f.length * 0.04f)
        val b = f.end + axis * (f.length * 0.04f)
        val outline = Path().apply {
            moveTo((a + n).x, (a + n).y); lineTo((b + n).x, (b + n).y)
            moveTo((a - n).x, (a - n).y); lineTo((b - n).x, (b - n).y)
        }
        drawPath(outline, Color.Black.copy(alpha = 0.5f), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round, pathEffect = dash))
        drawPath(outline, Color.White, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, pathEffect = dash))

        // Joint lines + names at both ends.
        val style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        for ((p, name, dir) in listOf(Triple(f.start, part.part.proximal, -1f), Triple(f.end, part.part.distal, 1f))) {
            drawLine(Color.Black.copy(alpha = 0.5f), p - n, p + n, 4.dp.toPx(), StrokeCap.Round)
            drawLine(Color(0xFF7FDBFF), p - n, p + n, 2.dp.toPx(), StrokeCap.Round)
            val text = measurer.measure(name, style)
            val at = p + axis * (dir * 22.dp.toPx()) - Offset(text.size.width / 2f, text.size.height / 2f)
            drawText(text, color = Color.Black, topLeft = at + Offset(1.dp.toPx(), 1.dp.toPx()))
            drawText(text, topLeft = at)
        }
    }
}
