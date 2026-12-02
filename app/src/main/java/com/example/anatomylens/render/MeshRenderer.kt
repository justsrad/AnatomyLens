package com.example.anatomylens.render

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import android.view.Surface
import com.example.anatomylens.ar.ArCamera
import com.example.anatomylens.ar.Rig
import com.example.anatomylens.ar.SegmentPose
import com.example.anatomylens.ar.Skeleton3D
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Draws the skinned anatomy mesh (assets/anatomy/model.bin, built by tools/build_meshes.py)
 * on a transparent surface. Each vertex belongs to one rig segment; the vertex shader places
 * it with that segment's matrix. The mesh holds the right half of the body, so it is drawn
 * twice: once with the right-side poses and once, mirrored, with the left-side poses.
 *
 * Muscle and tendon vertices near a joint also carry a second segment and a blend weight, so
 * they bend smoothly across the joint instead of breaking (bones stay rigid).
 *
 * Poses are in view px (x right, y down, z = depth away from the camera) and projected
 * orthographically, so the mesh lands exactly on the 2D landmarks. Tracking runs slower than
 * the display, so every frame the drawn poses ease towards the latest tracked ones.
 *
 * With an [ar] camera the surface also shows the camera image (drawn first, the anatomy
 * blended over it), the light comes from ARCore's Environmental HDR estimate, and real things
 * well in front of the body hide the anatomy (ARCore depth). Without one the surface stays
 * transparent where there is no anatomy and sits over a separate camera preview.
 */
class MeshRenderer(context: Context, private val ar: ArCamera? = null) : GLSurfaceView.Renderer {
    private val assets = context.applicationContext.assets

    /** The display's current `Surface.ROTATION_*`, which ARCore needs to orient the camera image. */
    @Volatile var displayRotation: () -> Int = { Surface.ROTATION_0 }

    /** Poses to draw, in view px. Set from any thread, then request a render. */
    @Volatile var skeleton: Skeleton3D? = null
    @Volatile var settings = OverlaySettings()

    /**
     * What the camera image says about the room's light: average colour (linear-ish RGB, 0..1)
     * and, in [3] and [4], which way the image gets brighter (x right, y down, about -1..1).
     */
    @Volatile var sceneColor: FloatArray = floatArrayOf(0.6f, 0.6f, 0.6f, 0f, 0f)

    private val shown = Skeleton3D()
    private var lastFrameNs = 0L
    private val light = floatArrayOf(1f, 1f, 1f)
    private var uLight = 0
    private var uKeyDir = 0
    private var uRest = 0
    private var uShadow = 0
    private val keyDir = floatArrayOf(-0.35f, -0.55f, -0.7f)
    private var uSegDepth = 0
    private var uDepthOnly = 0
    private var uShadowZ = 0
    private var uOcclude = 0
    private var uDepthUv = 0
    private var uInvViewport = 0
    private var uDepth = 0
    private var uSh = 0
    private var uWorld = 0
    private var uEnv = 0
    private val segDepth = FloatArray(Rig.COUNT)
    private val depthSamples = IntArray(DEPTH_SAMPLE_AT.size)
    private val restLengthMm = FloatArray(Rig.COUNT) { 100f }

    private var program = 0
    private var vao = 0
    private var indexCount = 0
    private var uSeg = 0
    private var uView = 0
    private var uShow = 0
    private var uOpacity = 0
    private var width = 1
    private var height = 1
    private val matrices = FloatArray(Rig.COUNT * 16)
    private val scratch = FloatArray(16)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = 0
        ar?.onSurfaceCreated()
        try {
            val mesh = loadMesh()
            program = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            uSeg = GLES30.glGetUniformLocation(program, "uSeg")
            uView = GLES30.glGetUniformLocation(program, "uView")
            uShow = GLES30.glGetUniformLocation(program, "uShow")
            uOpacity = GLES30.glGetUniformLocation(program, "uOpacity")
            uLight = GLES30.glGetUniformLocation(program, "uLight")
            uKeyDir = GLES30.glGetUniformLocation(program, "uKeyDir")
            uRest = GLES30.glGetUniformLocation(program, "uRest")
            uShadow = GLES30.glGetUniformLocation(program, "uShadow")
            uSegDepth = GLES30.glGetUniformLocation(program, "uSegDepth")
            uDepthOnly = GLES30.glGetUniformLocation(program, "uDepthOnly")
            uShadowZ = GLES30.glGetUniformLocation(program, "uShadowZ")
            uOcclude = GLES30.glGetUniformLocation(program, "uOcclude")
            uDepthUv = GLES30.glGetUniformLocation(program, "uDepthUv")
            uInvViewport = GLES30.glGetUniformLocation(program, "uInvViewport")
            uDepth = GLES30.glGetUniformLocation(program, "uDepth")
            uSh = GLES30.glGetUniformLocation(program, "uSh")
            uWorld = GLES30.glGetUniformLocation(program, "uWorld")
            uEnv = GLES30.glGetUniformLocation(program, "uEnv")
            loadRestLengths()

            val ids = IntArray(3)
            GLES30.glGenVertexArrays(1, ids, 0)
            GLES30.glGenBuffers(2, ids, 1)
            vao = ids[0]
            GLES30.glBindVertexArray(vao)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[1])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, mesh.vertices.remaining(), mesh.vertices, GLES30.GL_STATIC_DRAW)
            // Vertex layout (44 bytes), see VERTEX in tools/build_meshes.py.
            attrib(0, 3, GLES30.GL_FLOAT, false, 0)           // position in the primary segment
            attrib(1, 3, GLES30.GL_FLOAT, false, 12)          // position in the secondary segment
            attrib(2, 1, GLES30.GL_FLOAT, false, 24)          // across-fibre coordinate, mm
            attrib(3, 3, GLES30.GL_BYTE, true, 28)            // normal, primary
            attrib(4, 1, GLES30.GL_UNSIGNED_BYTE, false, 31)  // primary segment
            attrib(5, 3, GLES30.GL_BYTE, true, 32)            // normal, secondary
            attrib(6, 1, GLES30.GL_UNSIGNED_BYTE, false, 35)  // secondary segment
            attrib(7, 3, GLES30.GL_UNSIGNED_BYTE, true, 36)   // colour
            attrib(8, 1, GLES30.GL_UNSIGNED_BYTE, false, 39)  // tissue: 0 bone, 1 muscle, 2 tendon
            attrib(9, 2, GLES30.GL_UNSIGNED_BYTE, true, 40)   // secondary weight, ambient occlusion
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ids[2])
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, mesh.indices.remaining(), mesh.indices, GLES30.GL_STATIC_DRAW)
            GLES30.glBindVertexArray(0)
            indexCount = mesh.indexCount
        } catch (e: Exception) {
            Log.e(TAG, "Could not set up the 3D anatomy mesh", e)
            program = 0
        }
        GLES30.glClearColor(0f, 0f, 0f, 0f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        // Left-side poses are mirror images (flipped winding), so culling is left off;
        // the depth test hides back faces anyway.
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = max(w, 1); height = max(h, 1)
        GLES30.glViewport(0, 0, width, height)
        ar?.onSurfaceChanged(displayRotation(), width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        ar?.update() // draws the camera image
        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 1f else ((now - lastFrameNs) / 1e9f).coerceIn(0f, 1f)
        lastFrameNs = now
        val target = skeleton
        if (program == 0 || target == null || target.isEmpty) {
            shown.right.fill(null); shown.left.fill(null)
            return
        }
        // Ease towards the tracked poses (time constant ~45 ms) for fluid motion between tracking frames.
        val ease = 1f - exp(-dt / 0.045f)
        for (i in 0 until Rig.COUNT) {
            shown.right[i] = SegmentPose.ease(shown.right[i], target.right[i], ease)
            shown.left[i] = SegmentPose.ease(shown.left[i], target.left[i], ease)
        }
        val skel = shown
        val s = settings
        GLES30.glUseProgram(program)
        setLight(dt)
        GLES30.glUniform1fv(uRest, Rig.COUNT, restLengthMm, 0)
        GLES30.glUniform3f(uView, 2f / width, 2f / height, 1f / (2f * max(width, height)))
        GLES30.glUniform3f(uShow, flag(s.showBones), flag(s.showMuscles), flag(s.showTendons))
        GLES30.glUniform1f(uOpacity, s.opacity)
        val occlude = ar != null && ar.depthReady && s.occlusion
        GLES30.glUniform1f(uOcclude, flag(occlude))
        if (occlude) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ar.depthTexture)
            GLES30.glUniform1i(uDepth, 0)
            GLES30.glUniform2fv(uDepthUv, 3, ar.depthUv, 0)
            GLES30.glUniform2f(uInvViewport, 1f / width, 1f / height)
        }
        GLES30.glBindVertexArray(vao)

        // The anatomy is translucent but must not show its own insides, so only its nearest
        // surface may reach the screen. First lay that surface down in the depth buffer alone.
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LESS)
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glColorMask(false, false, false, false)
        GLES30.glUniform1f(uDepthOnly, 1f)
        GLES30.glUniform4f(uShadow, 0f, 0f, 0f, 0f)
        draw(skel.right, occlude)
        draw(skel.left, occlude)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glUniform1f(uDepthOnly, 0f)

        // Everything from here is blended (premultiplied alpha) over the camera image, or over
        // the transparent surface when the camera is a separate view underneath.
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        if (s.showShadow) {
            // Shadow the anatomy casts on the body behind it: the mesh drawn dark and flat,
            // shifted away from the light, behind the anatomy. Two steps (near and darker, far
            // and faint) stand in for a soft edge. Each is flat at its own depth, so the depth
            // test lets a pixel be darkened once only, by the nearest step that covers it.
            val len = max(sqrt(keyDir[0] * keyDir[0] + keyDir[1] * keyDir[1]), 0.05f)
            val reach = 0.007f * max(width, height)
            SHADOW_STEPS.forEachIndexed { i, (distance, darkness) ->
                GLES30.glUniform4f(uShadow, -keyDir[0] / len * reach * distance, -keyDir[1] / len * reach * distance, darkness, 1f)
                GLES30.glUniform1f(uShadowZ, 0.98f + 0.005f * i)
                draw(skel.right, occlude)
                draw(skel.left, occlude)
            }
        }
        // Then shade exactly the surface laid down in the first pass.
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDepthMask(false)
        GLES30.glUniform4f(uShadow, 0f, 0f, 0f, 0f)
        draw(skel.right, occlude)
        draw(skel.left, occlude)
        GLES30.glDepthMask(true)
        GLES30.glDepthFunc(GLES30.GL_LESS)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glBindVertexArray(0)
    }

    /** Works out this frame's light and hands it to the shader. */
    private fun setLight(dt: Float) {
        // Overall level and, without ARCore, the tint too: from the camera image's average colour.
        val scene = sceneColor
        val level = (0.5f + 0.9f * (scene[0] + scene[1] + scene[2]) / 3f).coerceIn(0.6f, 1.15f)
        val hdr = ar != null && ar.lightValid
        var envLevel = 0f
        val wantX: Float
        val wantY: Float
        val wantZ: Float
        if (hdr && ar != null) {
            // ARCore's Environmental HDR estimate gives the main light's direction and colour
            // and the ambient light around the scene. Its absolute scale is not relied on: the
            // overall level stays tied to the camera image, the estimate sets direction, tint
            // and how strong the main light is next to the ambient light.
            val key = ar.keyColor
            val sh = ar.ambientSh
            val keyPeak = max(max(key[0], key[1]), max(key[2], 1e-4f))
            val ambientLum = max(luminance(sh[0], sh[1], sh[2]), 1e-4f)
            val contrast = max(luminance(key[0], key[1], key[2]) / ambientLum, 1e-3f) / USUAL_KEY_TO_AMBIENT
            val keyGain = sqrt(contrast).coerceIn(0.6f, 1.3f)
            for (c in 0..2) {
                val wanted = (0.5f + 0.5f * key[c] / keyPeak) * level * keyGain
                light[c] += (wanted - light[c]) * min(1f, dt * 3f)
            }
            envLevel = level * USUAL_AMBIENT * sqrt(1f / contrast).coerceIn(0.6f, 1.6f) / ambientLum
            wantX = ar.keyDir[0]
            wantY = ar.keyDir[1]
            // A light behind the body would leave the side we look at unlit; keep it at least grazing.
            wantZ = min(ar.keyDir[2], 0.25f)
            GLES30.glUniform3fv(uSh, 9, sh, 0)
            GLES30.glUniformMatrix3fv(uWorld, 1, false, ar.worldFromView, 0)
        } else {
            val peak = max(max(scene[0], scene[1]), max(scene[2], 1e-3f))
            for (c in 0..2) {
                val wanted = (0.5f + 0.5f * scene[c] / peak) * level
                light[c] += (wanted - light[c]) * min(1f, dt * 3f)
            }
            // The main light comes from the brighter side of the camera image (usually above).
            wantX = (scene.getOrElse(3) { 0f } * 5f).coerceIn(-0.8f, 0.8f)
            wantY = (scene.getOrElse(4) { 0f } * 5f - 0.35f).coerceIn(-0.9f, 0.5f)
            wantZ = -0.5f // from above and to the side, not head-on, so the forms read
        }
        val turn = min(1f, dt * 2f)
        keyDir[0] += (wantX - keyDir[0]) * turn
        keyDir[1] += (wantY - keyDir[1]) * turn
        keyDir[2] += (wantZ - keyDir[2]) * turn
        GLES30.glUniform3f(uKeyDir, keyDir[0], keyDir[1], keyDir[2])
        GLES30.glUniform3f(uLight, light[0], light[1], light[2])
        GLES30.glUniform1f(uEnv, envLevel)
    }

    private fun luminance(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b

    private fun draw(poses: Array<SegmentPose?>, occlude: Boolean) {
        if (poses.all { it == null }) return
        for (i in 0 until Rig.COUNT) {
            val pose = poses[i]
            // An all-zero matrix marks a segment that isn't located; the shader drops it.
            if (pose == null) matrices.fill(0f, i * 16, i * 16 + 16)
            else pose.toMatrix(scratch).copyInto(matrices, i * 16)
        }
        GLES30.glUniformMatrix4fv(uSeg, Rig.COUNT, false, matrices, 0)
        if (occlude) measureDepths(poses)
        GLES30.glUniform1fv(uSegDepth, Rig.COUNT, segDepth, 0)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_INT, 0)
    }

    /**
     * How far from the camera each segment is, in mm, read from the depth image along the
     * segment's axis; 0 = unknown (no occlusion for that segment). The second-nearest sample
     * is used: one stray near reading is ignored, and the far background showing past a thin
     * limb only wins if nearly every sample misses the limb. If something does cover most of
     * the segment, its depth is what gets measured and the anatomy is drawn over it, which is
     * the safer way to be wrong. Implausible or inconsistent readings count as unknown.
     */
    private fun measureDepths(poses: Array<SegmentPose?>) {
        segDepth.fill(0f)
        val depth = ar ?: return
        for (i in 0 until Rig.COUNT) {
            if (i in FINGERS) continue
            val pose = poses[i] ?: continue
            var n = 0
            for (t in DEPTH_SAMPLE_AT) {
                val d = depth.depthMmAt(pose.origin.x + pose.u.x * pose.length * t, pose.origin.y + pose.u.y * pose.length * t)
                if (d > 0) depthSamples[n++] = d
            }
            if (n < 3) continue
            depthSamples.sort(0, n)
            val near = depthSamples[1]
            // ARCore's depth comes from camera motion and is often nonsense for a close or
            // moving body (a hand reading 10 m away, say). Only believe a distance a tracked
            // body can be at, and only if the readings along the segment agree.
            if (near > MAX_BODY_DEPTH_MM || depthSamples[n - 2] - near > 0.2f * near + 100f) continue
            segDepth[i] = near.toFloat()
        }
        // Fingers are thinner than a depth pixel; they are at the palm's distance, near enough.
        for (i in FINGERS) segDepth[i] = segDepth[Rig.PALM]
    }

    /** Segment lengths of the rest pose, so the shader can lay surface detail out in millimetres. */
    private fun loadRestLengths() {
        try {
            val rest = JSONObject(assets.open("anatomy/model.json").bufferedReader().use { it.readText() })
                .getJSONObject("restLengthMm")
            for (key in rest.keys()) key.toIntOrNull()?.takeIf { it in 0 until Rig.COUNT }?.let { restLengthMm[it] = rest.getDouble(key).toFloat() }
        } catch (e: Exception) {
            Log.w(TAG, "No rest lengths in model.json; surface detail scale will be approximate", e)
        }
    }

    private fun flag(on: Boolean) = if (on) 1f else 0f

    private fun attrib(index: Int, size: Int, type: Int, normalized: Boolean, offset: Int) {
        GLES30.glEnableVertexAttribArray(index)
        GLES30.glVertexAttribPointer(index, size, type, normalized, STRIDE, offset)
    }

    private class Mesh(val vertices: ByteBuffer, val indices: ByteBuffer, val indexCount: Int)

    private fun loadMesh(): Mesh {
        val bytes = assets.open("anatomy/model.bin").use { it.readBytes() }
        val all = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= 12 && bytes[0] == 'A'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
            bytes[2] == 'M'.code.toByte() && bytes[3] == '2'.code.toByte()) { "model.bin: not an ALM2 file" }
        val vertexCount = all.getInt(4)
        val indexCount = all.getInt(8)
        val vertexBytes = vertexCount * STRIDE
        val indexBytes = indexCount * 4
        require(bytes.size >= 12 + vertexBytes + indexBytes) { "model.bin: truncated" }
        fun direct(offset: Int, length: Int) = ByteBuffer.allocateDirect(length).order(ByteOrder.nativeOrder()).apply {
            put(bytes, offset, length)
            position(0)
        }
        // The file is little-endian, as is every Android ABI, so the bytes are used as they are.
        return Mesh(direct(12, vertexBytes), direct(12 + vertexBytes, indexBytes), indexCount)
    }

    private companion object {
        const val TAG = "MeshRenderer"
        const val STRIDE = 44

        /** (offset as a multiple of the shadow reach, darkness), nearest and darkest first. */
        val SHADOW_STEPS = listOf(1.0f to 0.30f, 1.5f to 0.14f)

        /** Where along a segment (0 = proximal joint, 1 = distal) the scene depth is read. */
        val DEPTH_SAMPLE_AT = floatArrayOf(0.15f, 0.33f, 0.5f, 0.67f, 0.85f)
        val FINGERS = Rig.THUMB until Rig.THIGH
        const val MAX_BODY_DEPTH_MM = 4000

        /** Main light over mean ambient light, and the ambient level, that the shading was tuned for. */
        const val USUAL_KEY_TO_AMBIENT = 12f
        const val USUAL_AMBIENT = 0.36f

        val VERTEX_SHADER = """
            #version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aPos2;
            layout(location = 2) in float aFibre;
            layout(location = 3) in vec3 aNormal;
            layout(location = 4) in float aSeg;
            layout(location = 5) in vec3 aNormal2;
            layout(location = 6) in float aSeg2;
            layout(location = 7) in vec3 aColor;
            layout(location = 8) in float aTissue;
            layout(location = 9) in vec2 aBlend;   // x = weight of the second segment, y = ambient occlusion
            uniform mat4 uSeg[${Rig.COUNT}];
            uniform vec3 uView;
            uniform float uRest[${Rig.COUNT}];
            uniform vec4 uShadow;    // xy = offset in px, z = darkness, w = 1 in the shadow pass
            uniform float uShadowZ;  // clip-space depth of the (flat) shadow
            uniform float uSegDepth[${Rig.COUNT}];  // camera distance of each segment in mm, 0 = unknown
            out highp float vSegDepth;
            out highp vec3 vPos;     // view px, for bump mapping
            out highp vec3 vLocal;   // rest-pose position in mm, for surface detail
            out vec3 vNormal;
            out vec3 vColor;
            out float vValid;
            out float vAo;
            out highp float vFibre;
            flat out float vTissue;
            void main() {
                mat4 a = uSeg[int(aSeg + 0.5)];
                mat4 b = uSeg[int(aSeg2 + 0.5)];
                // If the neighbouring segment isn't located, stay rigid on the primary one.
                float w = aBlend.x * b[3][3];
                vec4 p = mix(a * vec4(aPos, 1.0), b * vec4(aPos2, 1.0), w);
                vNormal = mix(normalize(mat3(a) * aNormal + 1e-6), normalize(mat3(b) * aNormal2 + 1e-6), w);
                vValid = a[3][3];
                vPos = p.xyz;
                vLocal = aPos * uRest[int(aSeg + 0.5)];
                vColor = aColor;
                vAo = aBlend.y;
                vFibre = aFibre;
                vTissue = aTissue;
                vSegDepth = uSegDepth[int(aSeg + 0.5)];
                p.xy += uShadow.xy;
                float z = uShadow.w > 0.5 ? uShadowZ : clamp(p.z * uView.z, -1.0, 0.95);
                gl_Position = vec4(p.x * uView.x - 1.0, 1.0 - p.y * uView.y, z, 1.0);
            }
        """.trimIndent()

        /**
         * Physically based shading without texture files: the surface detail a normal map and a
         * roughness map would carry is generated in the shader (muscle fibres, bone grain), then
         * lit with a GGX specular lobe, Fresnel, an ambient term and a tone-mapped output.
         */
        val FRAGMENT_SHADER = """
            #version 300 es
            precision highp float;
            in highp vec3 vPos;
            in highp vec3 vLocal;
            in vec3 vNormal;
            in vec3 vColor;
            in float vValid;
            in float vAo;
            in highp float vFibre;
            flat in float vTissue;
            uniform vec3 uShow;
            uniform float uOpacity;
            uniform vec3 uLight;     // colour and level of the room light
            uniform vec3 uKeyDir;    // towards the main light
            uniform vec4 uShadow;
            uniform float uDepthOnly;   // 1 in the depth-only pass
            uniform float uOcclude;     // 1 when the scene depth image is in use
            uniform highp sampler2D uDepth;
            uniform vec2 uDepthUv[3];   // depth-image coordinates of the screen: origin, x step, y step
            uniform vec2 uInvViewport;
            uniform vec3 uSh[9];        // ambient light (spherical harmonics, world space)
            uniform mat3 uWorld;        // this shader's directions to world space
            uniform float uEnv;         // level of uSh; 0 = use the built-in sky instead
            in highp float vSegDepth;
            out vec4 fragColor;

            float depthTexel(ivec2 at, ivec2 last) {
                vec2 bytes = texelFetch(uDepth, clamp(at, ivec2(0), last), 0).rg * 255.0;
                float mm = bytes.x + bytes.y * 256.0;
                return mm < 1.0 ? 65535.0 : mm;                 // no reading: nothing in the way
            }
            // Scene depth in mm, interpolated by hand because the texture holds split bytes.
            float sceneDepth(vec2 uv) {
                ivec2 size = textureSize(uDepth, 0);
                vec2 p = uv * vec2(size) - 0.5;
                ivec2 i = ivec2(floor(p));
                vec2 f = p - vec2(i);
                ivec2 last = size - 1;
                return mix(mix(depthTexel(i, last), depthTexel(i + ivec2(1, 0), last), f.x),
                           mix(depthTexel(i + ivec2(0, 1), last), depthTexel(i + ivec2(1, 1), last), f.x), f.y);
            }
            // Light arriving from direction d.
            vec3 environment(vec3 d) {
                if (uEnv <= 0.0) return mix(uLight * vec3(0.10, 0.08, 0.07), uLight * vec3(0.40, 0.41, 0.44), 0.5 - 0.5 * d.y);
                vec3 w = uWorld * d;
                vec3 e = uSh[0] + uSh[1] * w.y + uSh[2] * w.z + uSh[3] * w.x + uSh[4] * w.y * w.x + uSh[5] * w.y * w.z
                    + uSh[6] * (3.0 * w.z * w.z - 1.0) + uSh[7] * w.z * w.x + uSh[8] * (w.x * w.x - w.y * w.y);
                return max(e, vec3(0.0)) * uEnv;
            }

            float hash(vec3 p) {
                p = fract(p * 0.3183099 + 0.1);
                p *= 17.0;
                return fract(p.x * p.y * p.z * (p.x + p.y + p.z));
            }
            float noise(vec3 x) {
                vec3 i = floor(x), f = fract(x);
                f = f * f * (3.0 - 2.0 * f);
                return mix(mix(mix(hash(i), hash(i + vec3(1, 0, 0)), f.x), mix(hash(i + vec3(0, 1, 0)), hash(i + vec3(1, 1, 0)), f.x), f.y),
                           mix(mix(hash(i + vec3(0, 0, 1)), hash(i + vec3(1, 0, 1)), f.x), mix(hash(i + vec3(0, 1, 1)), hash(i + vec3(1, 1, 1)), f.x), f.y), f.z);
            }
            float ridged(vec3 x) {
                return 1.0 - abs(2.0 * noise(x) - 1.0);
            }
            // Plump convex fascicle bundle profile with narrow connective clefts, anti-aliased via fwidth.
            float fascicles(float x, float warp, float freq) {
                float a = x * freq + 1.8 * warp;
                float s = sin(a + 1.45 * sin(a * 0.14));
                float arch = clamp((sqrt(s * s + 0.025) - 0.158) / 0.854, 0.0, 1.0);
                return mix(0.58, arch, clamp(1.0 - fwidth(a) * 0.55, 0.0, 1.0));
            }
            // Tilts the normal by the slope of a height value (bump mapping from screen derivatives).
            vec3 bump(vec3 n, float height, float strength) {
                vec3 dpdx = dFdx(vPos), dpdy = dFdy(vPos);
                float dhdx = dFdx(height), dhdy = dFdy(height);
                vec3 r1 = cross(dpdy, n), r2 = cross(n, dpdx);
                float det = dot(dpdx, r1);
                vec3 grad = sign(det) * (dhdx * r1 + dhdy * r2);
                return normalize(abs(det) * n - strength * grad);
            }
            vec3 toneMap(vec3 x) {   // ACES filmic approximation
                return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
            }

            void main() {
                if (vValid < 0.999) discard;
                bool bone = vTissue < 0.5;
                bool muscle = !bone && vTissue < 1.5;
                float show = bone ? uShow.x : (muscle ? uShow.y : uShow.z);
                if (show < 0.5) discard;
                // Something real well in front of this part of the body hides the anatomy.
                float seen = 1.0;
                if (uOcclude > 0.5 && vSegDepth > 1.0) {
                    vec2 screen = gl_FragCoord.xy * uInvViewport;
                    float scene = sceneDepth(uDepthUv[0] + screen.x * uDepthUv[1] + screen.y * uDepthUv[2]);
                    // The depth image gets less exact with distance, so the margin grows with it.
                    float margin = 110.0 + 0.06 * vSegDepth;
                    seen = smoothstep(vSegDepth - margin - 70.0, vSegDepth - margin, scene);
                    if (seen < 0.02) discard;
                }
                if (uDepthOnly > 0.5) {
                    fragColor = vec4(0.0);
                    return;
                }
                if (uShadow.w > 0.5) {                          // shadow pass: translucent black
                    fragColor = vec4(0.0, 0.0, 0.0, uShadow.z * uOpacity * seen);
                    return;
                }

                vec3 n = normalize(vNormal);
                if (n.z > 0.0) n = -n;                          // shade whichever face we see
                vec3 v = vec3(0.0, 0.0, -1.0);                  // towards the camera
                vec3 albedo = pow(vColor, vec3(2.2));           // work in linear light
                float patchy = noise(vLocal * 0.085);           // macro perfusion / mineral variation
                float warp = noise(vLocal * 0.28);              // organic fascicle waviness
                float fasciaPatch = noise(vLocal * 0.042);      // epimysial silver-skin sheet coverage
                float grain = noise(vLocal * 2.2);              // fine tissue grain
                float roughness;     // base layer
                float coat;          // strength of the thin wet film on top (clear coat)
                float scatter;       // how far light wraps round (subsurface scattering)
                vec3 sss;            // colour light picks up inside the tissue
                float cavity;        // small-scale occlusion in grooves and pits

                if (muscle) {
                    // Living skeletal muscle: plump arterial-to-venous fascicles, perimysial septa,
                    // translucent epimysial silver fascia, and fine branching micro-vessels.
                    float f1 = fascicles(vFibre, warp, 2.1);
                    float f2 = fascicles(vFibre, warp * 1.4, 6.4);
                    float fibres = 0.68 * f1 + 0.32 * f2;
                    float septa = smoothstep(0.24, 0.03, f1) * 0.45 * clamp(1.0 - fwidth(vFibre * 2.1) * 0.7, 0.0, 1.0);
                    float epimysium = smoothstep(0.56, 0.84, fasciaPatch + 0.16 * (grain - 0.5)) * 0.34;
                    float vessel = pow(ridged(vLocal * vec3(0.55, 0.55, 0.22) + vec3(warp * 0.3)), 7.0)
                        * clamp(1.0 - fwidth(vLocal.x * 0.55) * 0.8, 0.0, 1.0);

                    albedo *= vec3(0.78, 0.44, 0.40) * mix(0.42, 1.08, fibres) * mix(0.76, 1.14, patchy);
                    albedo *= mix(1.0, 0.52, vessel * 0.65);
                    albedo = mix(albedo, vec3(0.58, 0.30, 0.28), septa);
                    albedo = mix(albedo, vec3(0.72, 0.56, 0.53), epimysium);

                    n = bump(n, fibres + 0.30 * grain, 1.6);
                    roughness = 0.36 + 0.14 * grain - 0.08 * epimysium;
                    coat = 0.92;
                    scatter = 0.55;
                    sss = vec3(0.76, 0.10, 0.06);
                    cavity = mix(0.50, 1.0, fibres);
                } else if (!bone) {
                    // Dense collagen tendon & aponeurosis: warm ivory cords + longitudinal crimp shimmer.
                    float cords = 0.64 * fascicles(vFibre, warp * 0.7, 5.2) + 0.36 * fascicles(vFibre, warp * 1.1, 13.5);
                    float crimp = 0.5 + 0.5 * sin(dot(vLocal, vec3(0.35, 0.35, 0.75)) * 1.9);
                    float crimpMod = mix(0.95, 0.89 + 0.14 * crimp, clamp(1.0 - fwidth(vLocal.z * 1.9) * 0.7, 0.0, 1.0));
                    albedo = mix(albedo, vec3(0.84, 0.80, 0.71), 0.58) * mix(0.76, 1.06, cords) * crimpMod;
                    n = bump(n, cords + 0.2 * grain, 0.8);
                    roughness = 0.28 + 0.09 * grain;
                    coat = 0.72;
                    scatter = 0.45;
                    sss = vec3(0.48, 0.32, 0.22);
                    cavity = mix(0.78, 1.0, cords);
                } else {
                    // Cortical bone (Haversian grain + micro-pores) vs hyaline costal cartilage.
                    float cartilage = smoothstep(-0.02, 0.05, vColor.b - vColor.r);
                    float haversian = noise(vLocal * vec3(2.2, 2.2, 0.55));
                    float pores = noise(vLocal * 3.8) * 0.65 + noise(vLocal * 8.5) * 0.35;
                    float poreMask = smoothstep(0.38, 0.16, pores) * clamp(1.0 - fwidth(vLocal.x * 3.8) * 0.6, 0.0, 1.0);
                    vec3 boneColor = albedo * vec3(0.95, 0.87, 0.71) * mix(0.74, 1.06, patchy) * mix(0.86, 1.04, haversian);
                    boneColor = mix(boneColor, boneColor * vec3(0.76, 0.62, 0.50), poreMask * 0.45);
                    vec3 cartilageColor = mix(albedo, vec3(0.68, 0.78, 0.83), 0.42) * mix(0.88, 1.06, patchy);

                    albedo = mix(boneColor, cartilageColor, cartilage);
                    n = bump(n, (0.65 * pores + 0.35 * haversian) * (1.0 - cartilage), 0.7);
                    roughness = mix(0.52 + 0.18 * haversian, 0.24 + 0.07 * grain, cartilage);
                    coat = mix(0.16, 0.70, cartilage);
                    scatter = mix(0.28, 0.40, cartilage);
                    sss = mix(vec3(0.42, 0.24, 0.12), vec3(0.26, 0.36, 0.42), cartilage);
                    cavity = mix(mix(0.72, 1.0, pores), 0.95, cartilage);
                }

                float ao = vAo * vAo * cavity;
                // Colored multi-scatter AO so vascular flesh creases warm toward deep crimson.
                vec3 aoTint = bone ? pow(vec3(ao), vec3(0.72, 0.88, 1.05)) : pow(vec3(ao), vec3(0.60, 1.10, 1.22));
                vec3 l = normalize(uKeyDir);
                vec3 h = normalize(l + v);
                float nl = dot(n, l);
                float NdL = max(nl, 0.0);
                float NdV = max(dot(n, v), 0.02);
                float NdH = max(dot(n, h), 0.0);
                float VdH = max(dot(v, h), 0.0);
                float Fv = pow(1.0 - VdH, 5.0);

                // Base layer: GGX specular, Smith visibility, Schlick Fresnel (dielectric, 4% head-on).
                float a2 = roughness * roughness * roughness * roughness;
                float d = NdH * NdH * (a2 - 1.0) + 1.0;
                float D = a2 / (3.14159 * d * d);
                float k = (roughness + 1.0) * (roughness + 1.0) / 8.0;
                float G = (NdL / (NdL * (1.0 - k) + k)) * (NdV / (NdV * (1.0 - k) + k));
                float F = 0.04 + 0.96 * Fv;
                float spec = D * G * F / (4.0 * NdL * NdV + 0.001);

                // Clear coat: a sharp wet highlight on top (Kelemen visibility), taking its share
                // of the light away from the layer below.
                float ca2 = 0.18 * 0.18 * 0.18 * 0.18;          // coat roughness 0.18
                float cd = NdH * NdH * (ca2 - 1.0) + 1.0;
                float Fc = (0.04 + 0.96 * Fv) * coat;
                float coatSpec = ca2 / (3.14159 * cd * cd) * Fc * 0.25 / max(VdH * VdH, 0.05);
                float under = 1.0 - Fc;

                // Diffuse with subsurface scattering: light wraps round soft tissue and the
                // shadow edge glows the tissue's inner colour.
                float wrapped = max((nl + scatter * 0.6) / (1.0 + scatter * 0.6), 0.0);
                float diffuse = mix(NdL, wrapped, scatter);
                vec3 bleed = sss * scatter * max(wrapped - NdL, 0.0);

                vec3 keyLight = uLight * 2.0;
                vec3 direct = ((albedo * diffuse + bleed * albedo * 1.5) * under + vec3(spec) * NdL * under + vec3(coatSpec) * NdL) * keyLight;
                // A weak fill from the opposite side and a back light that catches the silhouettes.
                vec3 fillDir = normalize(vec3(-l.x, 0.35, -0.6));
                direct += albedo * max(dot(n, fillDir), 0.0) * 0.12 * uLight;
                vec3 backDir = normalize(vec3(-l.x * 0.5, -0.5, 0.7));
                float back = max(dot(n, backDir), 0.0);
                direct += (albedo * 0.5 + vec3(0.25 * coat)) * back * back * 0.6 * uLight;

                // Ambient light and reflections: ARCore's estimate of the surroundings, or else
                // a simple sky-over-floor environment.
                vec3 ambient = albedo * environment(n) * under;
                vec3 r = reflect(-v, n);
                float fresnel = 0.04 + 0.96 * pow(1.0 - NdV, 5.0);
                vec3 reflection = environment(r) * fresnel * (1.0 - roughness) * 1.2 * under
                    + environment(r) * fresnel * coat * 1.4;

                vec3 c = (ambient + reflection) * aoTint + direct * mix(vec3(0.35), vec3(1.0), aoTint);
                c = pow(toneMap(c), vec3(1.0 / 2.2));
                // Premultiplied alpha: the surface is composited over the camera preview.
                fragColor = vec4(c * uOpacity * seen, uOpacity * seen);
            }
        """.trimIndent()
    }
}
