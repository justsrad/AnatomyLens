package com.example.anatomylens.anatomy

import androidx.compose.ui.geometry.Offset
import com.example.anatomylens.model.Layer

/**
 * 2D drawing primitives for anatomy. Points are in "segment space" unless stated otherwise:
 * x = u, along the limb axis (0 = proximal joint, 1 = distal joint);
 * y = v, across the limb in half-widths (+1 = lateral edge, -1 = medial edge).
 * Widths are in half-widths too.
 */
sealed interface Geom {
    val pts: List<Offset>

    /** Closed, smoothed, filled outline (muscle bellies, flat bones). */
    data class Blob(override val pts: List<Offset>) : Geom

    /** Smoothed open line of the given width, optionally tapering to [endWidth]. */
    data class Band(override val pts: List<Offset>, val width: Float, val endWidth: Float = width) : Geom

    /** Long bone: a shaft through [pts] with rounded ends of radius [head0] / [head1]. */
    data class Bone(override val pts: List<Offset>, val shaft: Float, val head0: Float, val head1: Float) : Geom
}

/** One named anatomical structure. [label] = false hides the name (e.g. repeated ribs). */
data class Structure(
    val name: String,
    val layer: Layer,
    val geom: Geom,
    val label: Boolean = true,
)

/** Small DSL for authoring the catalog. */
class StructureListBuilder {
    val items = ArrayList<Structure>()

    private fun pts(vararg c: Float) = List(c.size / 2) { Offset(c[2 * it], c[2 * it + 1]) }

    fun bone(name: String, shaft: Float, head0: Float, head1: Float, vararg uv: Float, label: Boolean = true) {
        items += Structure(name, Layer.BONE, Geom.Bone(pts(*uv), shaft, head0, head1), label)
    }

    fun flatBone(name: String, vararg uv: Float, label: Boolean = true) {
        items += Structure(name, Layer.BONE, Geom.Blob(pts(*uv)), label)
    }

    fun boneLine(name: String, width: Float, vararg uv: Float, label: Boolean = true) {
        items += Structure(name, Layer.BONE, Geom.Band(pts(*uv), width), label)
    }

    /** Fusiform muscle belly from (u0,v0) to (u1,v1) with maximum half-thickness [hw]. */
    fun muscle(name: String, u0: Float, v0: Float, u1: Float, v1: Float, hw: Float, label: Boolean = true) {
        fun at(t: Float, k: Float) = Offset(u0 + (u1 - u0) * t, v0 + (v1 - v0) * t + k * hw)
        items += Structure(
            name, Layer.MUSCLE,
            Geom.Blob(
                listOf(
                    at(0f, 0f), at(0.2f, 0.7f), at(0.45f, 1f), at(0.8f, 0.55f),
                    at(1f, 0f), at(0.8f, -0.55f), at(0.45f, -1f), at(0.2f, -0.7f),
                )
            ),
            label,
        )
    }

    fun muscleShape(name: String, vararg uv: Float, label: Boolean = true) {
        items += Structure(name, Layer.MUSCLE, Geom.Blob(pts(*uv)), label)
    }

    /** Strap-like muscle following a path. */
    fun muscleBand(name: String, width: Float, vararg uv: Float, label: Boolean = true) {
        items += Structure(name, Layer.MUSCLE, Geom.Band(pts(*uv), width), label)
    }

    fun tendon(name: String, width: Float, vararg uv: Float, endWidth: Float = width, label: Boolean = true) {
        items += Structure(name, Layer.TENDON, Geom.Band(pts(*uv), width, endWidth), label)
    }
}

inline fun structures(block: StructureListBuilder.() -> Unit): List<Structure> =
    StructureListBuilder().apply(block).items
