package com.example.anatomylens.render

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.example.anatomylens.model.TrackedPart

data class OverlaySettings(
    val showBones: Boolean = true,
    val showMuscles: Boolean = true,
    val showTendons: Boolean = true,
    val showLabels: Boolean = true,
    val opacity: Float = 0.8f,
    /** 3D only: the anatomy casts a soft shadow on the body behind it. */
    val showShadow: Boolean = true,
    /** 3D with ARCore depth only: real things in front of the body hide the anatomy. */
    val occlusion: Boolean = true,
    /** Filament only: index into model.json "structures" of the structure drawn with the highlight tint; -1 = none. */
    val selectedStructure: Int = -1,
)

/**
 * Draws anatomy on top of the camera preview for a set of located body parts.
 *
 * This is the seam between "where is the body" (tracking / manual alignment) and "how is
 * anatomy drawn". Phase 1 uses [Canvas2DAnatomyRenderer]; Phase 2 can add an implementation
 * that renders 3D models at ARCore-depth anchors without touching tracking or UI code.
 */
interface AnatomyRenderer {
    /** [parts] are in view pixels of the composable this renders into. */
    @Composable
    fun Render(parts: List<TrackedPart>, settings: OverlaySettings, modifier: Modifier)
}
