package com.example.anatomylens.anatomy

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.lerp
import com.example.anatomylens.model.BodyView
import com.example.anatomylens.model.Layer
import com.example.anatomylens.model.SegmentFrame

/**
 * Hand anatomy built directly on the 21 MediaPipe hand landmarks, so every finger bone and
 * tendon follows the real finger. Output points are in the same space as the landmarks
 * and widths are in units of hand size (wrist to middle knuckle).
 *
 * Landmarks: 0 wrist; thumb 1-4; index 5-8; middle 9-12; ring 13-16; little 17-20.
 */
object HandAnatomy {
    /** Hand size, the unit for all widths returned by [structures]. */
    fun unit(lm: List<Offset>): Float = (lm[9] - lm[0]).getDistance()

    fun structures(lm: List<Offset>, view: BodyView): List<Structure> {
        val out = ArrayList<Structure>()
        val wrist = lm[0]
        fun mix(a: Int, b: Int, t: Float) = lerp(lm[a], lm[b], t)
        val u = unit(lm).coerceAtLeast(1e-3f)
        val forward = (lm[9] - wrist) / u
        val across = (lm[5] - lm[17]).let { it / it.getDistance().coerceAtLeast(1e-3f) } // toward the thumb side

        // The wrist is one landmark; spread it into a row across the wrist so the carpals,
        // metacarpal bases and tendons sit side by side instead of meeting in a point.
        val spread = listOf(0.2f, 0.07f, -0.06f, -0.19f) // index .. little
        val wristRow = spread.map { wrist + across * (it * u) }
        val bases = List(4) { lerp(wristRow[it], lm[5 + 4 * it], 0.34f) }
        /** Tendons bunch together through the wrist, entering from the forearm. */
        fun tendonStart(offset: Float) = listOf(
            wrist + across * (offset * 0.55f * u) - forward * (0.22f * u),
            wrist + across * (offset * 0.55f * u) + forward * (0.05f * u),
        )

        // ---- bones
        listOf(0.09f, 0.22f).forEachIndexed { row, t ->
            for (i in 0 until 4) {
                val c = lerp(wristRow[i], lm[5 + 4 * i], t)
                val half = across * (0.035f * u)
                out += Structure("Carpals", Layer.BONE, Geom.Bone(listOf(c - half, c + half), 0.1f, 0.05f, 0.05f), label = row == 0 && i == 1)
            }
        }
        out += Structure("1st metacarpal", Layer.BONE, Geom.Bone(listOf(lm[1], lm[2]), 0.085f, 0.06f, 0.06f), label = false)
        out += Structure("Thumb phalanges", Layer.BONE, Geom.Bone(listOf(lm[2], lm[3]), 0.075f, 0.055f, 0.05f), label = false)
        out += Structure("Thumb phalanges", Layer.BONE, Geom.Bone(listOf(lm[3], lm[4]), 0.065f, 0.05f, 0.04f), label = false)
        for (f in 0 until 4) {
            val mcp = 5 + 4 * f
            out += Structure("Metacarpals", Layer.BONE, Geom.Bone(listOf(bases[f], lm[mcp]), 0.075f, 0.05f, 0.06f), label = f == 1)
            val names = listOf("Proximal phalanx", "Middle phalanx", "Distal phalanx")
            for (j in 0 until 3) {
                // Leave a small gap at each joint so the bones read as separate.
                val a = mix(mcp + j, mcp + j + 1, 0.08f)
                val b = mix(mcp + j, mcp + j + 1, 0.92f)
                val w = 0.07f - 0.008f * j
                out += Structure(names[j], Layer.BONE, Geom.Bone(listOf(a, b), w, w * 0.75f, w * 0.65f), label = f == 0)
            }
        }

        if (view == BodyView.FRONT) {
            // ---- palm: thenar / hypothenar muscles, flexor tendons
            out += Structure(
                "Thenar muscles", Layer.MUSCLE,
                Geom.Blob(listOf(mix(0, 1, 0.5f), lm[1], lm[2], lerp(lm[2], lm[5], 0.55f), mix(0, 5, 0.5f), mix(0, 9, 0.2f))),
            )
            out += Structure(
                "Hypothenar muscles", Layer.MUSCLE,
                Geom.Blob(listOf(mix(0, 17, 0.12f), mix(0, 17, 0.55f) + (lm[17] - lm[13]) * 0.35f, lm[17], mix(0, 13, 0.75f), mix(0, 13, 0.25f))),
            )
            for (f in 0 until 4) {
                val mcp = 5 + 4 * f
                out += Structure(
                    "Flexor tendons", Layer.TENDON,
                    Geom.Band(tendonStart(spread[f]) + listOf(lerp(bases[f], lm[mcp], 0.4f), lm[mcp], lm[mcp + 1], lm[mcp + 2], mix(mcp + 2, mcp + 3, 0.5f)), 0.024f),
                    label = f == 2,
                )
            }
            out += Structure("Flexor pollicis longus tendon", Layer.TENDON, Geom.Band(tendonStart(0.34f) + listOf(lm[1], lm[2], lm[3], mix(3, 4, 0.5f)), 0.024f), label = false)
            out += Structure("Flexor retinaculum", Layer.TENDON, Geom.Band(listOf(wrist + across * (0.27f * u) + forward * (0.06f * u), wrist - across * (0.25f * u) + forward * (0.06f * u)), 0.13f))
        } else {
            // ---- back of hand: interossei, extensor tendons
            out += Structure(
                "1st dorsal interosseous", Layer.MUSCLE,
                Geom.Blob(listOf(lm[1], lm[2], lerp(lm[2], lm[5], 0.6f), lm[5], bases[0])),
            )
            for (f in 0 until 3) {
                val a = lerp(bases[f], bases[f + 1], 0.5f)
                val b = lerp(lm[5 + 4 * f], lm[9 + 4 * f], 0.5f)
                val side = (lm[9 + 4 * f] - lm[5 + 4 * f]) * 0.22f
                val mid = lerp(a, b, 0.5f)
                out += Structure("Dorsal interossei", Layer.MUSCLE, Geom.Blob(listOf(a, mid + side, b, mid - side)), label = f == 1)
            }
            for (f in 0 until 4) {
                val mcp = 5 + 4 * f
                out += Structure(
                    "Extensor tendons", Layer.TENDON,
                    Geom.Band(tendonStart(spread[f]) + listOf(bases[f], lm[mcp], lm[mcp + 1], lm[mcp + 2], mix(mcp + 2, mcp + 3, 0.4f)), 0.024f),
                    label = f == 2,
                )
            }
            out += Structure("Extensor pollicis longus tendon", Layer.TENDON, Geom.Band(tendonStart(0.34f) + listOf(lm[1], lm[2], lm[3], mix(3, 4, 0.4f)), 0.024f), label = false)
            out += Structure("Extensor retinaculum", Layer.TENDON, Geom.Band(listOf(wrist + across * (0.3f * u) - forward * (0.04f * u), wrist - across * (0.28f * u) - forward * (0.04f * u)), 0.11f))
        }
        return out
    }

    /**
     * Open-hand pose for manual mode: (along, across) in units of hand length (wrist to
     * middle fingertip); across is positive toward the thumb.
     */
    private val canonical = floatArrayOf(
        0f, 0f,
        0.12f, 0.15f, 0.25f, 0.28f, 0.38f, 0.36f, 0.5f, 0.42f,
        0.5f, 0.14f, 0.7f, 0.17f, 0.83f, 0.18f, 0.94f, 0.19f,
        0.52f, 0.02f, 0.74f, 0.02f, 0.89f, 0.02f, 1f, 0.02f,
        0.49f, -0.09f, 0.69f, -0.11f, 0.82f, -0.12f, 0.93f, -0.12f,
        0.43f, -0.19f, 0.58f, -0.23f, 0.68f, -0.25f, 0.78f, -0.26f,
    )

    /** Landmarks for an open hand laid along [frame]; [thumbSign] = +1 puts the thumb on the frame's +v side. */
    fun canonicalLandmarks(frame: SegmentFrame, thumbSign: Float): List<Offset> {
        val axis = frame.end - frame.start
        val normal = Offset(axis.y, -axis.x)
        return List(21) { i ->
            frame.start + axis * canonical[2 * i] + normal * (canonical[2 * i + 1] * thumbSign)
        }
    }
}
