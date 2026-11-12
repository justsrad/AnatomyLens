package com.example.anatomylens.render

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import com.example.anatomylens.ar.Rig
import com.example.anatomylens.ar.SegmentPose
import com.example.anatomylens.ar.Skeleton3D
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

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
 */
class MeshRenderer(context: Context) : GLSurfaceView.Renderer {
    private val assets = context.applicationContext.assets

    /** Poses to draw, in view px. Set from any thread, then request a render. */
    @Volatile var skeleton: Skeleton3D? = null
    @Volatile var settings = OverlaySettings()

    /** Average colour of the camera image (linear-ish RGB, 0..1); lights the mesh to match the room. */
    @Volatile var sceneColor: FloatArray = floatArrayOf(0.6f, 0.6f, 0.6f)

    private val shown = Skeleton3D()
    private var lastFrameNs = 0L
    private val light = floatArrayOf(1f, 1f, 1f)
    private var uLight = 0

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
        try {
            val mesh = loadMesh()
            program = link(VERTEX_SHADER, FRAGMENT_SHADER)
            uSeg = GLES30.glGetUniformLocation(program, "uSeg")
            uView = GLES30.glGetUniformLocation(program, "uView")
            uShow = GLES30.glGetUniformLocation(program, "uShow")
            uOpacity = GLES30.glGetUniformLocation(program, "uOpacity")
            uLight = GLES30.glGetUniformLocation(program, "uLight")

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
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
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
        // Light the anatomy like the room: tinted and dimmed by the camera image's average colour.
        val scene = sceneColor
        val peak = max(max(scene[0], scene[1]), max(scene[2], 1e-3f))
        val level = (0.5f + 0.9f * (scene[0] + scene[1] + scene[2]) / 3f).coerceIn(0.6f, 1.15f)
        for (c in 0..2) {
            val wanted = (0.5f + 0.5f * scene[c] / peak) * level
            light[c] += (wanted - light[c]) * min(1f, dt * 3f)
        }
        val s = settings
        GLES30.glUseProgram(program)
        GLES30.glUniform3f(uView, 2f / width, 2f / height, 1f / (2f * max(width, height)))
        GLES30.glUniform3f(uShow, flag(s.showBones), flag(s.showMuscles), flag(s.showTendons))
        GLES30.glUniform1f(uOpacity, s.opacity)
        GLES30.glUniform3f(uLight, light[0], light[1], light[2])
        GLES30.glBindVertexArray(vao)
        draw(skel.right)
        draw(skel.left)
        GLES30.glBindVertexArray(0)
    }

    private fun draw(poses: Array<SegmentPose?>) {
        if (poses.all { it == null }) return
        for (i in 0 until Rig.COUNT) {
            val pose = poses[i]
            // An all-zero matrix marks a segment that isn't located; the shader drops it.
            if (pose == null) matrices.fill(0f, i * 16, i * 16 + 16)
            else pose.toMatrix(scratch).copyInto(matrices, i * 16)
        }
        GLES30.glUniformMatrix4fv(uSeg, Rig.COUNT, false, matrices, 0)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_INT, 0)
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

    private fun link(vertex: String, fragment: String): Int {
        fun compile(type: Int, src: String): Int {
            val id = GLES30.glCreateShader(type)
            GLES30.glShaderSource(id, src)
            GLES30.glCompileShader(id)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "Shader compile failed: " + GLES30.glGetShaderInfoLog(id) }
            return id
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vertex))
        GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fragment))
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Program link failed: " + GLES30.glGetProgramInfoLog(p) }
        return p
    }

    private companion object {
        const val TAG = "MeshRenderer"
        const val STRIDE = 44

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
                vColor = aColor;
                vAo = aBlend.y;
                vFibre = aFibre;
                vTissue = aTissue;
                gl_Position = vec4(p.x * uView.x - 1.0, 1.0 - p.y * uView.y, clamp(p.z * uView.z, -1.0, 1.0), 1.0);
            }
        """.trimIndent()

        val FRAGMENT_SHADER = """
            #version 300 es
            precision highp float;
            in vec3 vNormal;
            in vec3 vColor;
            in float vValid;
            in float vAo;
            in highp float vFibre;
            flat in float vTissue;
            uniform vec3 uShow;
            uniform float uOpacity;
            uniform vec3 uLight;
            out vec4 fragColor;

            // Stripes that fade out before they get finer than a pixel (no moire at a distance).
            float stripes(float x, float freq) {
                float s = 0.5 + 0.5 * sin(x * freq + 1.7 * sin(x * freq * 0.13));
                return mix(0.5, s, clamp(1.0 - fwidth(x * freq) * 0.6, 0.0, 1.0));
            }

            void main() {
                if (vValid < 0.999) discard;
                bool bone = vTissue < 0.5;
                bool muscle = !bone && vTissue < 1.5;
                float show = bone ? uShow.x : (muscle ? uShow.y : uShow.z);
                if (show < 0.5) discard;

                vec3 n = normalize(vNormal);
                if (n.z > 0.0) n = -n;                         // light whichever face we see
                vec3 albedo = pow(vColor, vec3(2.2));          // work in linear light
                float gloss = 18.0, specular = 0.10, wrap = 0.15;
                if (muscle) {
                    // Fibre bundles: coarse fascicles with a finer grain on top.
                    float f = 0.65 * stripes(vFibre, 2.3) + 0.35 * stripes(vFibre, 6.1);
                    albedo *= mix(0.66, 1.12, f);
                    gloss = 42.0; specular = 0.30; wrap = 0.32;   // moist surface, light bleeds round
                } else if (!bone) {
                    albedo *= mix(0.9, 1.05, stripes(vFibre, 5.0));
                    gloss = 70.0; specular = 0.38; wrap = 0.2;    // glossy tendon
                }

                float ao = mix(1.0, vAo, 0.92);
                vec3 key = normalize(vec3(-0.45, -0.60, -0.66));  // above left, towards the scene
                vec3 fill = normalize(vec3(0.70, 0.15, -0.70));
                float dKey = max((dot(n, key) + wrap) / (1.0 + wrap), 0.0);
                float dFill = max((dot(n, fill) + wrap) / (1.0 + wrap), 0.0);
                float sky = 0.16 + 0.10 * (-n.y);                 // brighter from above
                vec3 lit = albedo * uLight * (sky * ao + (0.95 * dKey + 0.28 * dFill) * mix(0.5, 1.0, ao));

                float facing = -n.z;                              // 1 = facing the camera
                float rim = pow(1.0 - facing, 3.0);
                lit *= 1.0 - 0.5 * rim;                           // edges fall away from the light
                if (muscle) lit += vec3(0.20, 0.015, 0.01) * rim * 0.35 * uLight;  // light scattered through flesh

                vec3 h = normalize(key + vec3(0.0, 0.0, -1.0));
                float spec = pow(max(dot(n, h), 0.0), gloss) * specular * ao;
                vec3 c = pow(clamp(lit + spec * uLight, 0.0, 1.0), vec3(1.0 / 2.2));
                // Premultiplied alpha: the surface is composited over the camera preview.
                fragColor = vec4(c * uOpacity, uOpacity);
            }
        """.trimIndent()
    }
}
