package com.example.anatomylens.render.filament

import android.content.Context
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.anatomylens.ar.Rig
import com.example.anatomylens.ar.SegmentPose
import com.example.anatomylens.ar.Skeleton3D
import com.example.anatomylens.render.OverlaySettings
import com.google.android.filament.AgxToneMapper
import com.google.android.filament.Camera
import com.google.android.filament.ColorGrading
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.SwapChain
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.android.UiHelper
import java.util.concurrent.Executors
import kotlin.math.exp
import kotlin.math.max

/**
 * The anatomy drawn by Filament, Google's physically based renderer, over the camera view.
 * [skeleton] is in view px of this composable (the same poses MeshRenderer draws).
 *
 * It renders into a translucent TextureView, so it sits in the normal view hierarchy: above
 * the camera surface, below labels and controls, and [OverlaySettings.opacity] is simply the
 * view's alpha. The anatomy itself is opaque, which lets Filament hide its insides.
 *
 * The look uses physically based surgical studio lighting ([AnatomyLighting]): a 3-point
 * key/fill/rim light rig with a procedural HDR reflection cubemap, AgX filmic tone mapping, and
 * temporal dithering so wet muscle fascia, collagen tendons, costal cartilage, and living bone
 * keep lifelike specular highlights without harsh clipping. It does not follow the room's light
 * or hide behind real things (ARCore depth) the way MeshRenderer does.
 */
/** A handle the screen keeps to ask the Filament anatomy what lies under a tap. */
class FilamentPicker {
    internal var view: FilamentAnatomyView? = null

    /** Structure id (index into model.json "structures") drawn at view px ([x], [y]), or -1. Main thread. */
    fun pick(x: Float, y: Float): Int = view?.pick(x, y) ?: -1
}

@Composable
fun FilamentAnatomy(
    skeleton: Skeleton3D?,
    settings: OverlaySettings,
    modifier: Modifier = Modifier,
    picker: FilamentPicker? = null,
) {
    val context = LocalContext.current
    val view = remember { FilamentAnatomyView(context) }
    DisposableEffect(picker) {
        picker?.view = view
        onDispose { if (picker != null && picker.view === view) picker.view = null }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> view.resume()
                Lifecycle.Event.ON_PAUSE -> view.pause()
                else -> {}
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.resume()
        onDispose {
            lifecycle.removeObserver(observer)
            view.destroy()
        }
    }
    AndroidView(
        factory = { view.textureView },
        modifier = modifier,
        update = {
            view.skeleton = skeleton
            view.settings = settings
            it.alpha = settings.opacity
        },
    )
}

/** Owns the Filament engine and draws on the main thread, in step with the display. */
internal class FilamentAnatomyView(context: Context) : Choreographer.FrameCallback {
    private val appContext = context.applicationContext
    val textureView = TextureView(context)

    var skeleton: Skeleton3D? = null
    var settings = OverlaySettings()
    /** Warm spotlight linear RGB multiplied over the selected structure while preserving surface detail. */
    var highlightTint = floatArrayOf(1.30f, 1.12f, 0.62f)

    private val engine: Engine
    private val renderer: Renderer
    private val scene: Scene
    private val view: View
    private val cameraEntity: Int
    private val camera: Camera
    private val colorGrading: ColorGrading
    private val lighting: AnatomyLighting
    private val uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
    private var swapChain: SwapChain? = null

    private val loader = Executors.newSingleThreadExecutor { r -> Thread(r, "anatomy-load").apply { isDaemon = true } }
    @Volatile private var loaded: Pair<AnatomyMeshData, ByteArray>? = null
    private var material: Material? = null
    private var materialInstance: MaterialInstance? = null
    private var mesh: AnatomyMesh? = null

    private val shown = Skeleton3D()
    private var lastFrameNs = 0L
    private var running = false
    private var destroyed = false
    private var drewEmpty = false
    private var width = 1
    private var height = 1

    init {
        FilamentRuntime.init()
        engine = Engine.create(Engine.Backend.OPENGL)
        renderer = engine.createRenderer()
        scene = engine.createScene()
        view = engine.createView()
        cameraEntity = EntityManager.get().create()
        camera = engine.createCamera(cameraEntity)
        // Exposure 1 and a linear tone curve: AnatomyLighting's levels reach the screen as they are.
        camera.setExposure(1f)
        view.setScene(scene)
        view.setCamera(camera)
        // Transparent wherever there is no anatomy, composited over the camera image.
        view.setBlendMode(View.BlendMode.TRANSLUCENT)
        renderer.setClearOptions(Renderer.ClearOptions().apply {
            clear = true
            clearColor = doubleArrayOf(0.0, 0.0, 0.0, 0.0)
        })
        // AgX Punchy filmic tone mapping compresses bright wet-tissue specular highlights smoothly
        // without hue shifting, while gentle contrast/vibrance enhances muscle-to-bone separation.
        val agx = AgxToneMapper(AgxToneMapper.AgxLook.PUNCHY)
        colorGrading = ColorGrading.Builder()
            .toneMapper(agx)
            .contrast(1.05f)
            .vibrance(1.06f)
            .build(engine)
        view.setColorGrading(colorGrading)
        view.setDithering(View.Dithering.TEMPORAL)
        view.setMultiSampleAntiAliasingOptions(View.MultiSampleAntiAliasingOptions().apply {
            enabled = true
            sampleCount = 4
        })
        lighting = AnatomyLighting(engine, scene)

        uiHelper.renderCallback = object : UiHelper.RendererCallback {
            override fun onNativeWindowChanged(surface: Surface) {
                swapChain?.let { engine.destroySwapChain(it) }
                swapChain = engine.createSwapChain(surface)
            }

            override fun onDetachedFromSurface() {
                swapChain?.let {
                    engine.destroySwapChain(it)
                    engine.flushAndWait() // the surface goes away when this returns
                }
                swapChain = null
            }

            override fun onResized(w: Int, h: Int) = resize(w, h)
        }
        uiHelper.isOpaque = false
        uiHelper.attachTo(textureView)

        // Converting the mesh and (first run only) compiling the material take a moment.
        loader.execute {
            try {
                val data = AnatomyMeshData.load(appContext)
                val bytes = AnatomyMaterial.packageBytes(appContext)
                loaded = data to bytes
            } catch (e: Throwable) {
                Log.e(TAG, "Could not prepare the Filament anatomy", e)
            }
        }
    }

    fun resume() {
        if (destroyed || running) return
        running = true
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    fun pause() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    fun destroy() {
        if (destroyed) return
        pause()
        destroyed = true
        loader.shutdownNow()
        uiHelper.detach()
        mesh?.destroy()
        materialInstance?.let { engine.destroyMaterialInstance(it) }
        material?.let { engine.destroyMaterial(it) }
        lighting.destroy()
        engine.destroyColorGrading(colorGrading)
        engine.destroyCameraComponent(cameraEntity)
        EntityManager.get().destroy(cameraEntity)
        engine.destroyView(view)
        engine.destroyScene(scene)
        engine.destroyRenderer(renderer)
        swapChain?.let { engine.destroySwapChain(it) }
        engine.destroy()
    }

    private fun resize(w: Int, h: Int) {
        width = max(w, 1)
        height = max(h, 1)
        view.setViewport(Viewport(0, 0, width, height))
        // Orthographic, in view px like the poses: x right, y up (so the view spans -height..0),
        // looking down -z from far enough away to see every depth the poses use.
        val reach = max(width, height).toDouble()
        camera.setProjection(Camera.Projection.ORTHO, 0.0, width.toDouble(), -height.toDouble(), 0.0, reach, 9.0 * reach)
        camera.lookAt(0.0, 0.0, 5.0 * reach, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running || destroyed) return
        Choreographer.getInstance().postFrameCallback(this)

        if (mesh == null) loaded?.let { (data, bytes) ->
            loaded = null
            try {
                val m = AnatomyMaterial.create(engine, bytes)
                val mi = m.createInstance()
                material = m
                materialInstance = mi
                mesh = AnatomyMesh(engine, scene, data, mi)
            } catch (e: Throwable) {
                Log.e(TAG, "Could not create the Filament anatomy", e)
            }
        }

        val dt = if (lastFrameNs == 0L) 1f else ((frameTimeNanos - lastFrameNs) / 1e9f).coerceIn(0f, 1f)
        lastFrameNs = frameTimeNanos
        // Ease towards the tracked poses (time constant ~45 ms), as MeshRenderer does.
        val target = skeleton
        val ease = 1f - exp(-dt / 0.045f)
        var empty = true
        for (i in 0 until Rig.COUNT) {
            shown.right[i] = SegmentPose.ease(shown.right[i], target?.right?.get(i), ease)
            shown.left[i] = SegmentPose.ease(shown.left[i], target?.left?.get(i), ease)
            if (shown.right[i] != null || shown.left[i] != null) empty = false
        }

        val s = settings
        materialInstance?.let { mi ->
            mi.setParameter("show", flag(s.showBones), flag(s.showMuscles), flag(s.showTendons))
            mi.setParameter("selected", s.selectedStructure.toFloat())
            mi.setParameter("tint", highlightTint[0], highlightTint[1], highlightTint[2])
        }
        mesh?.update(shown)

        // Nothing to draw and the surface already cleared: skip the frame.
        if (empty && drewEmpty) return
        val chain = swapChain ?: return
        if (!uiHelper.isReadyToRender) return
        if (renderer.beginFrame(chain, frameTimeNanos)) {
            renderer.render(view)
            renderer.endFrame()
            drewEmpty = empty
        }
    }

    /** Structure drawn at view px ([x], [y]) with the current settings, or -1; see [AnatomyMesh.pick]. */
    fun pick(x: Float, y: Float): Int {
        val s = settings
        return mesh?.pick(x, y, booleanArrayOf(s.showBones, s.showMuscles, s.showTendons)) ?: -1
    }

    private fun flag(on: Boolean) = if (on) 1f else 0f

    private companion object {
        const val TAG = "FilamentAnatomy"
    }
}
