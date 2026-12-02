package com.example.anatomylens.ar

import android.graphics.Bitmap
import android.media.Image
import android.util.Half
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.util.Log
import com.example.anatomylens.model.ViewTransform
import com.example.anatomylens.render.linkProgram
import com.example.anatomylens.tracking.BodyTracker
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.LightEstimate
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.SessionPausedException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The ARCore side of the 3D view. It owns a configured [session] and, on the GL thread, does
 * everything that needs the current ARCore frame:
 *
 *  - draws the camera image as the background of the GL surface,
 *  - hands camera images to [tracker] (on [worker]) for landmark detection,
 *  - reads the Environmental HDR light estimate,
 *  - keeps the depth image as a texture (for occlusion in the mesh shader) and for [depthMmAt].
 *
 * [resume], [pause] and [close] are for the main thread; the `onSurface*` functions, [update]
 * and the light and depth values are for the GL thread.
 */
class ArCamera(
    private val session: Session,
    private val tracker: BodyTracker,
    private val worker: ExecutorService,
) {
    private val lock = Any()
    private var closed = false
    private var resumed = false
    private val depthEnabled = session.config.depthMode != Config.DepthMode.DISABLED

    // ---- main thread

    /** Starts the camera. False if ARCore could not, in which case this camera is unusable. */
    fun resume(): Boolean = synchronized(lock) {
        if (closed) return false
        if (resumed) return true
        try {
            session.resume()
            resumed = true
            true
        } catch (e: Exception) {
            Log.w(TAG, "ARCore could not start the camera", e)
            false
        }
    }

    fun pause() = synchronized(lock) {
        if (!closed && resumed) {
            session.pause()
            resumed = false
        }
    }

    fun close() = synchronized(lock) {
        if (!closed) {
            closed = true
            session.close()
            yuv.close()
        }
    }

    // ---- GL thread: light and depth of the latest frame

    /** Whether [keyDir], [keyColor], [ambientSh] and [worldFromView] describe the current scene. */
    var lightValid = false
        private set

    /** Unit vector towards the main light, in the mesh renderer's space (x right, y down, z away). */
    val keyDir = FloatArray(3)

    /** Linear HDR colour of the main light. */
    val keyColor = FloatArray(3)

    /**
     * Ambient light as 9 RGB spherical-harmonic coefficients in world space, already scaled so
     * that the irradiance along a unit normal n is
     * c0 + c1 n.y + c2 n.z + c3 n.x + c4 n.y n.x + c5 n.y n.z + c6 (3 n.z^2 - 1) + c7 n.z n.x + c8 (n.x^2 - n.y^2).
     */
    val ambientSh = FloatArray(27)

    /** Column-major 3x3 that turns a direction in the mesh renderer's space into world space. */
    val worldFromView = FloatArray(9)

    /** The latest light estimate as a copy for other threads (the Filament renderer); null when invalid. */
    @Volatile var lightSnapshot: ArLight? = null
        private set

    /** ARCore's latest HDR cubemap of the surroundings, refreshed every few frames; for other threads. */
    @Volatile var cubeMap: ArCubeMap? = null
        private set

    private var lightFrames = 0

    /** Whether [depthTexture] and [depthMmAt] hold a depth image. */
    var depthReady = false
        private set

    /** Depth in mm as a 16-bit value split over the R (low byte) and G (high byte) channels. */
    var depthTexture = 0
        private set

    /**
     * Depth-texture coordinates of a screen position: [0..1] + sx * [2..3] + sy * [4..5], with
     * sx, sy in 0..1 from the bottom-left corner of the surface.
     */
    val depthUv = FloatArray(6)

    private var viewWidth = 1
    private var viewHeight = 1
    private var depthWidth = 0
    private var depthHeight = 0
    private var depthBytes: ByteBuffer? = null
    private var depthTimestamp = 0L

    private var cameraTexture = 0
    private var program = 0
    private var uvReady = false
    private var hasImage = false
    private var lastTimestamp = 0L
    private val quad: FloatBuffer = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val quadUv: FloatBuffer = floats(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
    private val ndcCorners = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val uvCorners = FloatArray(8)

    private val yuv = YuvCopy()
    private val trackerBusy = AtomicBoolean(false)
    private var feedFailureLogged = false
    private val imageCorners = FloatArray(6)
    private val viewCorners = FloatArray(6)

    fun onSurfaceCreated() {
        val ids = IntArray(2)
        GLES30.glGenTextures(2, ids, 0)
        cameraTexture = ids[0]
        depthTexture = ids[1]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        for (target in intArrayOf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_2D)) {
            if (target == GLES30.GL_TEXTURE_2D) GLES30.glBindTexture(target, depthTexture)
            // The depth bytes must not be blended by the sampler; the mesh shader interpolates.
            val filter = if (target == GLES30.GL_TEXTURE_2D) GLES30.GL_NEAREST else GLES30.GL_LINEAR
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, filter)
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, filter)
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }
        // A new GL context has none of the old textures' contents.
        hasImage = false
        depthReady = false
        depthTimestamp = 0L
        program = try {
            linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        } catch (e: Exception) {
            Log.e(TAG, "Could not set up the camera background", e)
            0
        }
        synchronized(lock) { if (!closed) session.setCameraTextureName(cameraTexture) }
    }

    /** [rotation] is the display's `Surface.ROTATION_*`. */
    fun onSurfaceChanged(rotation: Int, width: Int, height: Int) {
        viewWidth = width
        viewHeight = height
        uvReady = false
        synchronized(lock) { if (!closed) session.setDisplayGeometry(rotation, width, height) }
    }

    /**
     * Advances ARCore to the latest camera frame, refreshes the light and depth values and
     * draws the camera image over the whole surface. Changes the bound program and textures
     * and leaves the depth test off.
     */
    fun update() {
        synchronized(lock) {
            if (closed || !resumed) return@synchronized
            try {
                val frame = session.update()
                if (frame.timestamp == 0L) return@synchronized
                hasImage = true
                if (!uvReady || frame.hasDisplayGeometryChanged()) updateUvs(frame)
                if (frame.timestamp != lastTimestamp) {
                    lastTimestamp = frame.timestamp
                    feedTracker(frame)
                    if (depthEnabled) updateDepth(frame)
                }
                updateLight(frame)
            } catch (e: SessionPausedException) {
                // Paused between the check above and update(); the surface is about to stop too.
            } catch (e: Exception) {
                Log.w(TAG, "ARCore frame update failed", e)
            }
        }
        drawBackground()
    }

    /** Scene depth in mm under a view position (px, y down); 0 where there is none. */
    fun depthMmAt(x: Float, y: Float): Int {
        val depth = depthBytes
        if (!depthReady || depth == null) return 0
        val sx = x / viewWidth
        val sy = 1f - y / viewHeight
        val u = depthUv[0] + sx * depthUv[2] + sy * depthUv[4]
        val v = depthUv[1] + sx * depthUv[3] + sy * depthUv[5]
        if (u < 0f || v < 0f || u >= 1f || v >= 1f) return 0
        val px = (u * depthWidth).toInt()
        val py = (v * depthHeight).toInt()
        return depth.getShort((py * depthWidth + px) * 2).toInt() and 0xFFFF
    }

    private fun updateUvs(frame: Frame) {
        frame.transformCoordinates2d(
            Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, ndcCorners,
            Coordinates2d.TEXTURE_NORMALIZED, uvCorners,
        )
        quadUv.position(0)
        quadUv.put(uvCorners).position(0)
        // The depth image shares the camera texture's coordinates.
        depthUv[0] = uvCorners[0]; depthUv[1] = uvCorners[1]
        depthUv[2] = uvCorners[2] - uvCorners[0]; depthUv[3] = uvCorners[3] - uvCorners[1]
        depthUv[4] = uvCorners[4] - uvCorners[0]; depthUv[5] = uvCorners[5] - uvCorners[1]
        uvReady = true
    }

    /** Copies the camera image out and runs landmark detection on it, one image at a time. */
    private fun feedTracker(frame: Frame) {
        if (!tracker.enabled || !trackerBusy.compareAndSet(false, true)) return
        var submitted = false
        try {
            frame.acquireCameraImage().use { image ->
                yuv.load(image)
                imageCorners[2] = image.width.toFloat()
                imageCorners[5] = image.height.toFloat()
            }
            frame.transformCoordinates2d(Coordinates2d.IMAGE_PIXELS, imageCorners, Coordinates2d.VIEW, viewCorners)
            // Where the image's corner (0,0), its x axis and its y axis land in the view.
            val ox = viewCorners[0]; val oy = viewCorners[1]
            val xx = viewCorners[2] - ox; val xy = viewCorners[3] - oy
            val yx = viewCorners[4] - ox; val yy = viewCorners[5] - oy
            // Quarter turns clockwise that make the image upright in the view.
            val turns = if (abs(xx) >= abs(xy)) (if (xx > 0f) 0 else 2) else (if (xy > 0f) 1 else 3)
            val scale = hypot(xx, xy) / yuv.outWidth
            // View position of the upright bitmap's top-left corner.
            val toView = when (turns) {
                0 -> ViewTransform(scale, ox, oy)
                1 -> ViewTransform(scale, ox + yx, oy + yy)
                2 -> ViewTransform(scale, ox + xx + yx, oy + xy + yy)
                else -> ViewTransform(scale, ox + xx, oy + xy)
            }
            worker.execute {
                try {
                    tracker.process(yuv.toUprightBitmap(turns), toView)
                } catch (e: Exception) {
                    Log.w(TAG, "Tracking a camera image failed", e)
                } finally {
                    trackerBusy.set(false)
                }
            }
            submitted = true
        } catch (e: NotYetAvailableException) {
            // No image for this frame yet: try the next.
        } catch (e: Exception) {
            if (!feedFailureLogged) Log.w(TAG, "Could not hand a camera image to tracking", e)
            feedFailureLogged = true
        } finally {
            if (!submitted) trackerBusy.set(false)
        }
    }

    private fun updateDepth(frame: Frame) {
        try {
            frame.acquireDepthImage16Bits().use { image ->
                if (image.timestamp == depthTimestamp && depthReady) return
                depthTimestamp = image.timestamp
                val w = image.width
                val h = image.height
                val plane = image.planes[0]
                val src = plane.buffer
                var dst = depthBytes
                if (dst == null || dst.capacity() != w * h * 2) {
                    dst = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.LITTLE_ENDIAN)
                    depthBytes = dst
                }
                dst.position(0)
                for (row in 0 until h) {
                    src.limit(row * plane.rowStride + w * 2)
                    src.position(row * plane.rowStride)
                    dst.put(src)
                }
                dst.position(0)
                depthWidth = w
                depthHeight = h
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depthTexture)
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RG8, w, h, 0, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, dst)
                depthReady = true
            }
        } catch (e: Exception) {
            // Depth takes a few frames (and some camera movement) to become available.
        }
    }

    private fun updateLight(frame: Frame) {
        val estimate = frame.lightEstimate
        val camera = frame.camera
        // The estimate is in world space, which only means something while ARCore is tracking.
        if (estimate.state != LightEstimate.State.VALID || camera.trackingState != TrackingState.TRACKING) {
            lightValid = false
            lightSnapshot = null
            return
        }
        // The display-oriented camera looks down -z with +y up; the mesh renderer has y and z flipped.
        val pose = camera.displayOrientedPose
        val x = pose.xAxis
        val y = pose.yAxis
        val z = pose.zAxis
        for (i in 0..2) {
            worldFromView[i] = x[i]
            worldFromView[3 + i] = -y[i]
            worldFromView[6 + i] = -z[i]
        }
        val dir = estimate.environmentalHdrMainLightDirection
        for (axis in 0..2) {
            keyDir[axis] = dir[0] * worldFromView[axis * 3] + dir[1] * worldFromView[axis * 3 + 1] + dir[2] * worldFromView[axis * 3 + 2]
        }
        estimate.environmentalHdrMainLightIntensity.copyInto(keyColor)
        val sh = estimate.environmentalHdrAmbientSphericalHarmonics
        for (i in 0 until 27) ambientSh[i] = sh[i] * SH_FACTORS[i / 3]
        lightValid = true
        lightSnapshot = ArLight(keyDir.copyOf(), keyColor.copyOf(), ambientSh.copyOf(), worldFromView.copyOf())
        if (lightFrames++ % CUBE_MAP_EVERY == 0) readCubeMap(estimate)
    }

    /** Copies ARCore's HDR cubemap (six small RGBA half-float images) into [cubeMap]. */
    private fun readCubeMap(estimate: LightEstimate) {
        val faces = try {
            estimate.acquireEnvironmentalHdrCubeMap()
        } catch (e: Exception) {
            return
        }
        try {
            if (faces.size < 6) return
            val size = faces[0].width
            val out = FloatArray(6 * size * size * 3)
            for (f in 0 until 6) {
                val plane = faces[f].planes[0]
                val buffer = plane.buffer.order(ByteOrder.nativeOrder())
                val pixel = plane.pixelStride
                val row = plane.rowStride
                for (y in 0 until size) for (x in 0 until size) {
                    val o = y * row + x * pixel
                    val i = ((f * size + y) * size + x) * 3
                    for (c in 0..2) out[i + c] = Half.toFloat(buffer.getShort(o + 2 * c))
                }
            }
            cubeMap = ArCubeMap(size, out)
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the HDR cubemap", e)
        } finally {
            faces.forEach { it.close() }
        }
    }

    private fun drawBackground() {
        if (program == 0 || !hasImage || !uvReady) return
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        // The quad comes from client memory, which needs the default vertex state.
        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, quadUv)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glDepthMask(true)
    }

    /** A copy of a YUV_420_888 camera image, so the ARCore image can be released at once. */
    private class YuvCopy {
        var width = 0
        var height = 0
        private var y = ByteArray(0)
        private var u = ByteArray(0)
        private var v = ByteArray(0)
        private var yRowStride = 0
        private var uvRowStride = 0
        private var uvPixelStride = 0
        private var pixels = IntArray(0)
        private val helpers = Executors.newFixedThreadPool(BANDS - 1)

        /**
         * Size of the bitmap before it is turned upright: the image scaled down to at most
         * [MAX_LONG_SIDE], the size the landmark models were tuned with on the CameraX path.
         */
        val outWidth: Int get() = min(width, MAX_LONG_SIDE)
        private val outHeight: Int get() = (height.toLong() * outWidth / max(width, 1)).toInt()

        fun load(image: Image) {
            width = image.width
            height = image.height
            val planes = image.planes
            y = read(planes[0].buffer, y)
            u = read(planes[1].buffer, u)
            v = read(planes[2].buffer, v)
            yRowStride = planes[0].rowStride
            uvRowStride = planes[1].rowStride
            uvPixelStride = planes[1].pixelStride
        }

        private fun read(src: ByteBuffer, into: ByteArray): ByteArray {
            val n = src.remaining()
            val out = if (into.size >= n) into else ByteArray(n)
            src.get(out, 0, n)
            return out
        }

        /** Converts to RGB, rotated clockwise by [turns] quarter turns. */
        fun toUprightBitmap(turns: Int): Bitmap {
            val w = outWidth
            val h = outHeight
            if (pixels.size < w * h) pixels = IntArray(w * h)
            // The rows are independent, so they are shared out over a few threads.
            val bands = (0 until BANDS).map { band ->
                Callable { convertRows(turns, w, h, h * band / BANDS, h * (band + 1) / BANDS) }
            }
            val pending = bands.drop(1).map(helpers::submit)
            bands[0].call()
            pending.forEach { it.get() }
            return if (turns % 2 == 0) Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
            else Bitmap.createBitmap(pixels, h, w, Bitmap.Config.ARGB_8888)
        }

        private fun convertRows(turns: Int, w: Int, h: Int, fromRow: Int, toRow: Int) {
            val out = pixels
            // Output index of pixel (i, j) of the scaled image is base + i * di + j * dj.
            val base: Int
            val di: Int
            val dj: Int
            when (turns) {
                0 -> { base = 0; di = 1; dj = w }
                1 -> { base = h - 1; di = h; dj = -1 }
                2 -> { base = w * h - 1; di = -1; dj = -w }
                else -> { base = (w - 1) * h; di = -h; dj = 1 }
            }
            // Source position per output pixel, in 16.16 fixed point (nearest neighbour).
            val stepX = (width shl 16) / w
            val stepY = (height shl 16) / h
            for (j in fromRow until toRow) {
                val sy = (j * stepY) shr 16
                val yRow = sy * yRowStride
                val cRow = (sy shr 1) * uvRowStride
                var o = base + j * dj
                var fx = 0
                for (i in 0 until w) {
                    val sx = fx shr 16
                    fx += stepX
                    val c = cRow + (sx shr 1) * uvPixelStride
                    val luma = (y[yRow + sx].toInt() and 0xFF) shl 10
                    val cb = (u[c].toInt() and 0xFF) - 128
                    val cr = (v[c].toInt() and 0xFF) - 128
                    // Full-range BT.601, in 10-bit fixed point.
                    val r = ((luma + 1436 * cr) shr 10).coerceIn(0, 255)
                    val g = ((luma - 352 * cb - 731 * cr) shr 10).coerceIn(0, 255)
                    val b = ((luma + 1815 * cb) shr 10).coerceIn(0, 255)
                    out[o] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    o += di
                }
            }
        }

        fun close() {
            helpers.shutdown()
        }

        private companion object {
            const val MAX_LONG_SIDE = 1024
            const val BANDS = 4
        }
    }

    private companion object {
        const val TAG = "ArCamera"

        /** Read the HDR cubemap every this many light estimates (it changes slowly). */
        const val CUBE_MAP_EVERY = 15

        /**
         * Per-coefficient constants (basis function times the cosine-lobe convolution) that
         * turn ARCore's spherical harmonics into the irradiance polynomial of [ambientSh].
         */
        val SH_FACTORS = floatArrayOf(
            0.282095f, -0.325735f, 0.325735f, -0.325735f, 0.273137f, -0.273137f, 0.078848f, -0.273137f, 0.136569f,
        )

        fun floats(vararg values: Float): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(values)
                position(0)
            }

        val VERTEX_SHADER = """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUv;
            out vec2 vUv;
            void main() {
                vUv = aUv;
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """.trimIndent()

        val FRAGMENT_SHADER = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES uCamera;
            in vec2 vUv;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(texture(uCamera, vUv).rgb, 1.0);
            }
        """.trimIndent()
    }
}
