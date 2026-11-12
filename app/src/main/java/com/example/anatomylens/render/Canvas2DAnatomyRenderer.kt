package com.example.anatomylens.render

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.anatomylens.anatomy.AnatomyCatalog
import com.example.anatomylens.anatomy.Geom
import com.example.anatomylens.anatomy.HandAnatomy
import com.example.anatomylens.anatomy.Structure
import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.Layer
import com.example.anatomylens.model.SegmentFrame
import com.example.anatomylens.model.TrackedPart
import com.example.anatomylens.model.lateralSign
import kotlin.math.sign

/** Phase 1 renderer: schematic 2D anatomy drawn with Compose Canvas. */
class Canvas2DAnatomyRenderer : AnatomyRenderer {

    @Composable
    override fun Render(parts: List<TrackedPart>, settings: OverlaySettings, modifier: Modifier) {
        val measurer = rememberTextMeasurer()
        // Flatten to a layer so opacity applies to the overlay as a whole.
        Canvas(modifier.graphicsLayer { alpha = settings.opacity }) {
            // Torso underneath, hands on top.
            val resolved = parts.filter { it.frame.length >= 1f }.sortedBy { drawOrder(it.part) }.map { it to resolve(it) }

            for (layer in Layer.entries) {
                if (!settings.shows(layer)) continue
                // Muscles go through a slightly translucent layer so bones stay faintly visible
                // beneath them without overlapping muscles darkening each other.
                val translucent = layer == Layer.MUSCLE && settings.showBones
                if (translucent) drawContext.canvas.saveLayer(Rect(Offset.Zero, size), Paint().apply { alpha = 0.86f })
                for ((_, r) in resolved) for (s in r.structures) if (s.layer == layer) drawStructure(s, r)
                if (translucent) drawContext.canvas.restore()
            }

            if (settings.showLabels) {
                val placedLabels = ArrayList<Rect>()
                for ((part, r) in resolved) {
                    if (part.frame.length < 90.dp.toPx()) continue
                    for (s in r.structures) {
                        if (s.label && settings.shows(s.layer)) drawLabel(s, r, part.frame, measurer, placedLabels)
                    }
                }
            }
        }
    }

    private fun OverlaySettings.shows(layer: Layer) = when (layer) {
        Layer.BONE -> showBones
        Layer.MUSCLE -> showMuscles
        Layer.TENDON -> showTendons
    }

    private fun drawOrder(part: BodyPart) = when (part) {
        BodyPart.TORSO -> 0
        BodyPart.HAND -> 2
        else -> 1
    }

    /** Structures for a part plus the mapping from their coordinates to the screen. */
    private class Resolved(val structures: List<Structure>, val map: (Offset) -> Offset, val widthScale: Float)

    private fun resolve(part: TrackedPart): Resolved {
        if (part.part == BodyPart.HAND) {
            if (part.landmarks.size < 21) return Resolved(emptyList(), { it }, 1f)
            return Resolved(HandAnatomy.structures(part.landmarks, part.view), { it }, HandAnatomy.unit(part.landmarks))
        }
        val f = part.frame
        val axis = f.end - f.start
        val normal = Offset(axis.y, -axis.x) / f.length * (f.halfWidth * lateralSign(part.side, part.view))
        return Resolved(
            AnatomyCatalog.structuresFor(part.part, part.view),
            { uv -> f.start + axis * uv.x + normal * uv.y },
            f.halfWidth,
        )
    }

    // ------------------------------------------------------------------ shapes

    /** Shadow, body and highlight tones that give each tissue a rounded, lit look. */
    private class Tones(val edge: Color, val dark: Color, val mid: Color, val light: Color)

    private val boneTones = Tones(Color(0xFF5E4E38), Color(0xFFC4B28C), Color(0xFFEDE3C8), Color(0xFFFFFDF4))
    private val muscleTones = Tones(Color(0xFF5E1511), Color(0xFF8A241D), Color(0xFFBF4338), Color(0xFFE27A6A))
    private val tendonTones = Tones(Color(0xFF4A6B79), Color(0xFF9DB7C3), Color(0xFFDCEAF0), Color(0xFFFFFFFF))

    private fun tones(layer: Layer) = when (layer) {
        Layer.BONE -> boneTones
        Layer.MUSCLE -> muscleTones
        Layer.TENDON -> tendonTones
    }

    private fun edgeColor(layer: Layer) = tones(layer).edge

    private fun DrawScope.drawStructure(s: Structure, r: Resolved) {
        val t = tones(s.layer)
        val outline = 1.dp.toPx()
        val pts = s.geom.pts.map(r.map)
        when (val g = s.geom) {
            is Geom.Blob -> {
                val path = smoothPath(pts, closed = true)
                if (s.layer == Layer.MUSCLE) drawMuscleBelly(path, pts, t) else drawFlatBone(path, pts, t)
                drawPath(path, t.edge, style = Stroke(outline, join = StrokeJoin.Round))
            }

            is Geom.Band -> {
                if (g.endWidth != g.width) {
                    val w0 = g.width * r.widthScale
                    val w1 = g.endWidth * r.widthScale
                    val path = ribbonPath(pts, w0, w1)
                    drawPath(path, t.dark)
                    drawPath(ribbonPath(pts, w0 * 0.66f, w1 * 0.66f), t.mid)
                    drawPath(ribbonPath(pts, w0 * 0.25f, w1 * 0.25f), t.light)
                    drawPath(path, t.edge, style = Stroke(outline, join = StrokeJoin.Round))
                } else {
                    val w = (g.width * r.widthScale).coerceAtLeast(2.dp.toPx())
                    drawTube(smoothPath(pts, closed = false), w, t, outline)
                }
            }

            is Geom.Bone -> {
                val path = smoothPath(pts, closed = false)
                val w = g.shaft * r.widthScale
                val ends = listOf(pts.first() to g.head0 * r.widthScale, pts.last() to g.head1 * r.widthScale)
                drawPath(path, t.edge, style = roundStroke(w + 2 * outline))
                for ((c, rad) in ends) drawCircle(t.edge, rad + outline, c)
                drawPath(path, t.dark, style = roundStroke(w))
                for ((c, rad) in ends) {
                    if (rad < 0.5f) continue
                    // Off-centre highlight makes the joint end read as a rounded knob.
                    val brush = Brush.radialGradient(
                        0f to t.light, 0.55f to t.mid, 1f to t.dark,
                        center = c - Offset(rad * 0.25f, rad * 0.25f), radius = rad * 1.25f,
                    )
                    drawCircle(brush, rad, c)
                }
                drawPath(path, t.mid, style = roundStroke(w * 0.66f))
                drawPath(path, t.light, style = roundStroke(w * 0.25f))
            }
        }
    }

    private fun roundStroke(width: Float) = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

    /** A stroked path shaded like a cylinder: dark rim, lighter core, thin highlight. */
    private fun DrawScope.drawTube(path: Path, w: Float, t: Tones, outline: Float) {
        drawPath(path, t.edge, style = roundStroke(w + 2 * outline))
        drawPath(path, t.dark, style = roundStroke(w))
        drawPath(path, t.mid, style = roundStroke(w * 0.66f))
        drawPath(path, t.light, style = roundStroke(w * 0.22f))
    }

    private fun DrawScope.drawFlatBone(path: Path, pts: List<Offset>, t: Tones) {
        val (a, b) = longestSpan(pts)
        val c = (a + b) / 2f
        val radius = ((b - a).getDistance() / 2f).coerceAtLeast(1f)
        drawPath(path, Brush.radialGradient(0f to t.light, 0.6f to t.mid, 1f to t.dark, center = c, radius = radius))
    }

    /**
     * Muscle belly: shaded across its width so it looks rounded, striated with fibres that
     * converge on both ends, and fading to pale tendon where it attaches.
     */
    private fun DrawScope.drawMuscleBelly(path: Path, pts: List<Offset>, t: Tones) {
        val (a, b) = longestSpan(pts)
        val span = b - a
        val len = span.getDistance()
        if (len < 2f) {
            drawPath(path, t.mid)
            return
        }
        val unit = span / len
        val perp = Offset(unit.y, -unit.x)
        val mid = (a + b) / 2f
        val halfWidth = pts.maxOf { kotlin.math.abs((it - a).x * perp.x + (it - a).y * perp.y) }.coerceAtLeast(1f)

        drawPath(
            path,
            Brush.linearGradient(
                0f to t.dark, 0.3f to t.mid, 0.55f to t.light, 0.8f to t.mid, 1f to t.dark,
                start = mid - perp * halfWidth, end = mid + perp * halfWidth,
            ),
        )
        clipPath(path) {
            val count = (halfWidth / 2.5.dp.toPx()).toInt().coerceIn(2, 16)
            val fibres = Path()
            for (k in -count..count) {
                // Quadratic curve peaks at half its control offset, hence the factor 2.
                val ctrl = mid + perp * (2f * halfWidth * k / count)
                fibres.moveTo(a.x, a.y)
                fibres.quadraticTo(ctrl.x, ctrl.y, b.x, b.y)
            }
            drawPath(fibres, t.edge.copy(alpha = 0.33f), style = Stroke(0.8.dp.toPx()))
            val tendon = tendonTones.mid
            drawRect(
                Brush.linearGradient(
                    0f to tendon.copy(alpha = 0.75f), 0.14f to Color.Transparent,
                    0.86f to Color.Transparent, 1f to tendon.copy(alpha = 0.75f),
                    start = a, end = b,
                ),
            )
        }
    }

    /** The two points of [pts] farthest apart: a cheap estimate of a shape's long axis. */
    private fun longestSpan(pts: List<Offset>): Pair<Offset, Offset> {
        var best = pts[0] to pts[0]
        var bestD = -1f
        for (i in pts.indices) for (j in i + 1 until pts.size) {
            val d = (pts[i] - pts[j]).getDistanceSquared()
            if (d > bestD) { bestD = d; best = pts[i] to pts[j] }
        }
        return best
    }

    /** Catmull-Rom spline through [p]. */
    private fun smoothPath(p: List<Offset>, closed: Boolean): Path {
        val path = Path()
        val n = p.size
        if (n == 0) return path
        path.moveTo(p[0].x, p[0].y)
        if (n == 1) return path
        fun at(i: Int) = if (closed) p[(i % n + n) % n] else p[i.coerceIn(0, n - 1)]
        val segments = if (closed) n else n - 1
        for (i in 0 until segments) {
            val p0 = at(i - 1); val p1 = at(i); val p2 = at(i + 1); val p3 = at(i + 2)
            val c1 = p1 + (p2 - p0) / 6f
            val c2 = p2 - (p3 - p1) / 6f
            path.cubicTo(c1.x, c1.y, c2.x, c2.y, p2.x, p2.y)
        }
        if (closed) path.close()
        return path
    }

    /** Polygon around a polyline whose width goes from [w0] to [w1]. */
    private fun ribbonPath(p: List<Offset>, w0: Float, w1: Float): Path {
        val path = Path()
        if (p.size < 2) return path
        val left = ArrayList<Offset>()
        val right = ArrayList<Offset>()
        for (i in p.indices) {
            val dir = p[(i + 1).coerceAtMost(p.lastIndex)] - p[(i - 1).coerceAtLeast(0)]
            val len = dir.getDistance().coerceAtLeast(1e-3f)
            val half = (w0 + (w1 - w0) * i / p.lastIndex) / 2f
            val n = Offset(dir.y, -dir.x) / len * half
            left += p[i] + n
            right += p[i] - n
        }
        val all = left + right.reversed()
        path.moveTo(all[0].x, all[0].y)
        for (i in 1 until all.size) path.lineTo(all[i].x, all[i].y)
        path.close()
        return path
    }

    // ------------------------------------------------------------------ labels

    private val labelStyle = TextStyle(color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium)

    private fun DrawScope.drawLabel(s: Structure, r: Resolved, frame: SegmentFrame, measurer: TextMeasurer, placed: MutableList<Rect>) {
        val pts = s.geom.pts.map(r.map)
        val anchor = pts.fold(Offset.Zero) { a, b -> a + b } / pts.size.toFloat()

        // Push the label out to the nearer edge of the limb, perpendicular to its axis.
        val axis = (frame.end - frame.start) / frame.length
        val normal = Offset(axis.y, -axis.x)
        val rel = anchor - frame.start
        val across = rel.x * normal.x + rel.y * normal.y
        val along = rel.x * axis.x + rel.y * axis.y
        val side = if (across == 0f) 1f else sign(across)
        val target = frame.start + axis * along + normal * (side * (frame.halfWidth * 1.15f + 14.dp.toPx()))

        val text = measurer.measure(s.name, labelStyle, maxLines = 1)
        val pad = 4.dp.toPx()
        val w = text.size.width + 2 * pad
        val h = text.size.height + 2 * pad
        val left = if (target.x >= anchor.x) target.x else target.x - w
        var rect = Rect(left, target.y - h / 2, left + w, target.y + h / 2)

        var tries = 0
        while (placed.any { it.overlaps(rect) } && tries < 4) {
            rect = rect.translate(0f, h + 2.dp.toPx())
            tries++
        }
        val onScreen = rect.left >= 0f && rect.right <= size.width && rect.top >= 0f && rect.bottom <= size.height
        if (!onScreen || placed.any { it.overlaps(rect) }) return
        placed += rect

        val lineEnd = Offset(if (target.x >= anchor.x) rect.left else rect.right, rect.center.y)
        drawLine(Color.Black.copy(alpha = 0.6f), anchor, lineEnd, 2.5.dp.toPx())
        drawLine(Color.White, anchor, lineEnd, 1.dp.toPx())
        drawCircle(Color.White, 3.dp.toPx(), anchor)
        drawCircle(edgeColor(s.layer), 2.dp.toPx(), anchor)
        drawRoundRect(Color(0xD9101418), rect.topLeft, Size(rect.width, rect.height), CornerRadius(h / 2))
        drawText(text, topLeft = Offset(rect.left + pad, rect.top + pad))
    }
}
