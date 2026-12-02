package com.example.anatomylens.model

import androidx.compose.ui.geometry.Offset
import com.example.anatomylens.ar.Skeleton3D

/** Body regions the app can overlay. [proximal]/[distal] name the two ends of the segment axis. */
enum class BodyPart(val label: String, val proximal: String, val distal: String, val widthRatio: Float) {
    UPPER_ARM("Upper arm", "Shoulder", "Elbow", 0.17f),
    FOREARM("Forearm", "Elbow", "Wrist", 0.16f),
    HAND("Hand", "Wrist", "Fingertips", 0.36f),
    THIGH("Thigh", "Hip", "Knee", 0.20f),
    CALF("Calf", "Knee", "Ankle", 0.15f),
    FOOT("Foot", "Heel", "Toes", 0.20f),
    TORSO("Torso", "Shoulders", "Hips", 0.42f),
}

enum class Side(val label: String) { LEFT("Left"), RIGHT("Right"), CENTER("") }

/** Which surface of the part faces the camera. FRONT = anterior / palmar / dorsum of foot. */
enum class BodyView { FRONT, BACK }

enum class Layer { BONE, MUSCLE, TENDON }

/**
 * Anatomy is authored with +v = lateral. This gives the sign that maps "lateral" onto the
 * segment frame's normal (axis rotated 90° counter-clockwise on screen) for a given side and view.
 * The torso (CENTER) is authored with +v = the person's left.
 */
fun lateralSign(side: Side, view: BodyView): Float =
    if ((side == Side.RIGHT) != (view == BodyView.BACK)) -1f else 1f

/**
 * Placement of one body segment: an axis from [start] (proximal joint) to [end] (distal joint)
 * and the limb's half width, all in the same 2D space (image px or view px).
 *
 * Phase 2: add the ARCore-depth-derived 3D pose here; renderers that don't need it ignore it.
 */
data class SegmentFrame(val start: Offset, val end: Offset, val halfWidth: Float) {
    val length: Float get() = (end - start).getDistance()

    fun transformed(scale: Float, translate: Offset) = SegmentFrame(
        start * scale + translate, end * scale + translate, halfWidth * scale
    )
}

/**
 * A body part located in the camera image (by tracking or manual alignment).
 * [landmarks] is only set for hands: the 21 MediaPipe hand keypoints.
 */
data class TrackedPart(
    val part: BodyPart,
    val side: Side,
    val view: BodyView,
    val frame: SegmentFrame,
    val landmarks: List<Offset> = emptyList(),
) {
    fun transformed(scale: Float, translate: Offset) = copy(
        frame = frame.transformed(scale, translate),
        landmarks = landmarks.map { it * scale + translate },
    )
}

/** Result of analysing one camera frame. Coordinates are px in the upright image. */
data class TrackingFrame(
    val parts: List<TrackedPart> = emptyList(),
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val timestampMs: Long = 0,
    /** 3D rig poses in the same image-px space (depth in px too); null if nothing was built. */
    val skeleton: Skeleton3D? = null,
    /** Average colour of the camera image (RGB, 0..1), used to light the 3D anatomy like the room. */
    val sceneColor: FloatArray? = null,
    /** Where the upright image sits in the view, when the camera source knows (ARCore); null = centre-cropped. */
    val toView: ViewTransform? = null,
)

/** Maps upright-image px to view px: scale, then shift. */
class ViewTransform(val scale: Float, val dx: Float, val dy: Float)
