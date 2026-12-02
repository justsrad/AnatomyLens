package com.example.anatomylens.render

import android.content.Context
import android.graphics.PixelFormat
import android.opengl.GLSurfaceView
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.anatomylens.ar.ArCamera
import com.example.anatomylens.ar.Rig
import com.example.anatomylens.ar.Skeleton3D
import com.example.anatomylens.ar.Vec3
import com.example.anatomylens.render.filament.FilamentAnatomy
import com.example.anatomylens.render.filament.FilamentPicker
import org.json.JSONObject
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import kotlin.math.hypot

/** A named point on the mesh: [anchor] and outward [normal] in the local frame of rig segment [seg]. */
class MeshLabel(val name: String, val layer: Int, val seg: Int, val anchor: Vec3, val normal: Vec3)

private fun loadLabels(context: Context): List<MeshLabel> = try {
    val json = JSONObject(context.assets.open("anatomy/model.json").bufferedReader().use { it.readText() })
    val arr = json.getJSONArray("labels")
    List(arr.length()) { i ->
        val o = arr.getJSONObject(i)
        fun vec(key: String) = o.getJSONArray(key).let {
            Vec3(it.getDouble(0).toFloat(), it.getDouble(1).toFloat(), it.getDouble(2).toFloat())
        }
        MeshLabel(o.getString("name"), o.getInt("layer"), o.getInt("seg"), vec("anchor"), vec("normal"))
    }
} catch (e: Exception) {
    Log.e("MeshOverlay", "Could not read anatomy labels", e)
    emptyList()
}

/**
 * Display names of model.json "structures", by id: the BodyParts3D names without their side
 * word, since the one mesh is drawn mirrored for the left side too.
 */
fun loadStructureNames(context: Context): List<String> = try {
    val json = JSONObject(context.assets.open("anatomy/model.json").bufferedReader().use { it.readText() })
    val arr = json.getJSONArray("structures")
    List(arr.length()) { i ->
        arr.getJSONObject(i).getString("name").replace(SIDE_WORD, " ").replace("  ", " ").trim()
            .replaceFirstChar { it.uppercase() }
    }
} catch (e: Exception) {
    Log.e("MeshOverlay", "Could not read anatomy structures", e)
    emptyList()
}

private val SIDE_WORD = Regex("\\b(right|left)\\b", RegexOption.IGNORE_CASE)

/**
 * 3D anatomy over the camera preview: an OpenGL surface with the skinned mesh, plus labels
 * drawn on top. [skeleton] is in view px of this composable.
 *
 * The GL surface is a "media overlay": above the camera preview's own surface, below the
 * app window, so the rest of the Compose UI stays on top of the anatomy.
 *
 * With [ar] the surface is the camera view as well: it shows the ARCore camera image behind
 * the anatomy and runs the camera with the lifecycle, so it must stay in the composition even
 * when there is no anatomy to draw. [onArLost] is called if ARCore cannot start the camera.
 * [ar] must not change for one call site.
 *
 * With [filament] the anatomy is drawn by Filament ([FilamentAnatomy]) on top of this surface,
 * which then only shows the camera image (with ARCore) or nothing; labels stay on top of both.
 * [picker] then answers which structure is under a tap.
 */
@Composable
fun MeshOverlay(
    skeleton: Skeleton3D?,
    settings: OverlaySettings,
    modifier: Modifier = Modifier,
    sceneColor: FloatArray? = null,
    ar: ArCamera? = null,
    onArLost: () -> Unit = {},
    filament: Boolean = false,
    picker: FilamentPicker? = null,
) {
    val context = LocalContext.current
    val renderer = remember { MeshRenderer(context, ar) }
    val arLost = rememberUpdatedState(onArLost)
    val labels = remember { loadLabels(context) }
    val glView = remember {
        GLSurfaceView(context).apply {
            setEGLContextClientVersion(3)
            setEGLConfigChooser(SmoothEdgesConfigChooser())
            holder.setFormat(PixelFormat.TRANSLUCENT)
            setZOrderMediaOverlay(true)
            setRenderer(renderer)
            renderMode = if (ar != null) GLSurfaceView.RENDERMODE_CONTINUOUSLY else GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }.also { view -> renderer.displayRotation = { view.display?.rotation ?: android.view.Surface.ROTATION_0 } }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    if (ar != null && !ar.resume()) arLost.value()
                    glView.onResume()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    // Stop drawing first: the GL thread must not ask a paused session for frames.
                    glView.onPause()
                    ar?.pause()
                }
                else -> {}
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (ar != null) {
                glView.onPause()
                ar.pause()
            }
        }
    }

    Box(modifier) {
        AndroidView(
            factory = { glView },
            modifier = Modifier.fillMaxSize(),
            update = {
                renderer.skeleton = if (filament) null else skeleton
                renderer.settings = settings
                if (sceneColor != null) renderer.sceneColor = sceneColor
                // Animate at the display rate while there is something to draw (the camera image
                // always is); otherwise idle.
                val animate = ar != null || (!filament && skeleton != null && !skeleton.isEmpty)
                val mode = if (animate) GLSurfaceView.RENDERMODE_CONTINUOUSLY else GLSurfaceView.RENDERMODE_WHEN_DIRTY
                if (it.renderMode != mode) it.renderMode = mode
                it.requestRender()
            },
        )
        if (filament) FilamentAnatomy(skeleton, settings, Modifier.fillMaxSize(), picker)
        if (settings.showLabels && skeleton != null) MeshLabels(skeleton, labels, settings, Modifier.fillMaxSize())
    }
}

/** Translucent RGBA8 surface with depth, 4x anti-aliased where the device offers it. */
private class SmoothEdgesConfigChooser : GLSurfaceView.EGLConfigChooser {
    override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
        fun pick(samples: Int, depth: Int): EGLConfig? {
            val attrs = intArrayOf(
                EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, depth,
                EGL10.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT
                EGL10.EGL_SAMPLE_BUFFERS, if (samples > 0) 1 else 0,
                EGL10.EGL_SAMPLES, samples,
                EGL10.EGL_NONE,
            )
            val found = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            return if (egl.eglChooseConfig(display, attrs, found, 1, count) && count[0] > 0) found[0] else null
        }
        return pick(4, 24) ?: pick(0, 24) ?: pick(0, 16) ?: error("No usable EGL config")
    }
}

private val labelStyle = TextStyle(color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium)
private const val MAX_LABELS = 14

@Composable
private fun MeshLabels(skeleton: Skeleton3D, labels: List<MeshLabel>, settings: OverlaySettings, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    Canvas(modifier) {
        val placed = ArrayList<Rect>()
        val pad = 4.dp.toPx()
        val reach = 26.dp.toPx()
        for (label in labels) {
            if (placed.size >= MAX_LABELS) break
            val shown = when (label.layer) {
                0 -> settings.showBones && (!settings.showMuscles || barelyCovered(label.seg))
                1 -> settings.showMuscles
                else -> settings.showTendons
            }
            if (!shown) continue
            // Each structure exists on both sides; label whichever side is facing the camera.
            for (pose in listOf(skeleton.right[label.seg], skeleton.left[label.seg])) {
                if (pose == null) continue
                val n = pose.direction(label.normal)
                if (n.z > -0.2f) continue // on the far side of the limb
                val p = pose.point(label.anchor)
                val at = Offset(p.x, p.y)
                if (at.x < 0f || at.y < 0f || at.x > size.width || at.y > size.height) continue

                // Pull the label off the surface along the outward normal as seen on screen.
                val nLen = hypot(n.x, n.y)
                val dir = if (nLen > 0.15f) Offset(n.x / nLen, n.y / nLen) else Offset(1f, 0f)
                val text = measurer.measure(label.name, labelStyle, maxLines = 1)
                val w = text.size.width + 2 * pad
                val h = text.size.height + 2 * pad
                val centre = at + dir * (reach + (if (dir.x != 0f) w / 2f * kotlin.math.abs(dir.x) else 0f))
                val left = (centre.x - w / 2f).coerceIn(0f, (size.width - w).coerceAtLeast(0f))
                val top = (centre.y - h / 2f).coerceIn(0f, (size.height - h).coerceAtLeast(0f))
                val rect = Rect(left, top, left + w, top + h)
                if (placed.any { it.overlaps(rect) }) continue
                placed += rect

                drawLine(Color.Black.copy(alpha = 0.55f), at, rect.center, 3.dp.toPx())
                drawLine(Color.White, at, rect.center, 1.dp.toPx())
                drawCircle(Color.Black.copy(alpha = 0.55f), 4.dp.toPx(), at)
                drawCircle(Color.White, 2.5.dp.toPx(), at)
                drawRoundRect(Color(0xCC101418), rect.topLeft, Size(w, h), CornerRadius(h / 2f))
                drawText(text, topLeft = Offset(left + pad, top + pad))
                break
            }
        }
    }
}

/** Hands and feet have little muscle over the bones, so bone labels still make sense there. */
private fun barelyCovered(seg: Int) = seg in Rig.PALM until Rig.THIGH || seg == Rig.FOOT
