package com.example.anatomylens.render.filament

import android.opengl.Matrix
import android.util.Log
import com.example.anatomylens.ar.Rig
import com.example.anatomylens.ar.Skeleton3D
import com.google.android.filament.Box
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.IndexBuffer
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.Scene
import com.google.android.filament.VertexBuffer
import com.google.android.filament.VertexBuffer.AttributeType
import com.google.android.filament.VertexBuffer.VertexAttribute
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The anatomy as Filament renderables: for each side of the body, one skinned renderable per rig
 * segment (the triangles bound to it), all sharing one vertex buffer per side.
 *
 * Every frame [update] turns the tracked segment poses into bone matrices:
 * bone = flip * pose * inverseBind, where pose maps segment-local coordinates to view px (as in
 * MeshRenderer) and flip turns view px (y down, z away) into Filament's world (y up, z towards
 * the viewer). A segment that isn't tracked is hidden, and its bone borrows the matrix of the
 * nearest tracked segment so vertices blending into it stay put, as the GL shader does.
 *
 * [pick] answers taps: which structure is drawn under a point of the view.
 */
internal class AnatomyMesh(
    private val engine: Engine,
    private val scene: Scene,
    private val data: AnatomyMeshData,
    material: MaterialInstance,
) {
    private val rm = engine.renderableManager
    private val indexBuffer: IndexBuffer = IndexBuffer.Builder()
        .indexCount(data.indexCount)
        .bufferType(IndexBuffer.Builder.IndexType.UINT)
        .build(engine)
        .also { it.setBuffer(engine, data.indices) }
    private val vertexBuffers: List<VertexBuffer> = data.sides.map { side ->
        VertexBuffer.Builder()
            .bufferCount(3)
            .vertexCount(data.vertexCount)
            .attribute(VertexAttribute.POSITION, 0, AttributeType.FLOAT3, 0, 12)
            .attribute(VertexAttribute.COLOR, 1, AttributeType.UBYTE4, 0, AnatomyMeshData.SHARED_STRIDE)
            .normalized(VertexAttribute.COLOR)
            .attribute(VertexAttribute.CUSTOM0, 1, AttributeType.FLOAT4, AnatomyMeshData.OFFSET_EXTRA, AnatomyMeshData.SHARED_STRIDE)
            .attribute(VertexAttribute.BONE_INDICES, 1, AttributeType.USHORT4, AnatomyMeshData.OFFSET_BONES, AnatomyMeshData.SHARED_STRIDE)
            .attribute(VertexAttribute.BONE_WEIGHTS, 1, AttributeType.FLOAT4, AnatomyMeshData.OFFSET_WEIGHTS, AnatomyMeshData.SHARED_STRIDE)
            .attribute(VertexAttribute.TANGENTS, 2, AttributeType.SHORT4, 0, 8)
            .normalized(VertexAttribute.TANGENTS)
            .build(engine)
            .also { vb ->
                vb.setBufferAt(engine, 0, side.positions)
                vb.setBufferAt(engine, 1, data.shared.duplicate())
                vb.setBufferAt(engine, 2, side.tangents)
            }
    }

    /** [side][segment] renderable entity; 0 where the segment has no triangles. */
    private val entities = Array(2) { IntArray(Rig.COUNT) }
    /** [side][segment]: drawn (tracked, and it has a renderable). */
    private val visible = Array(2) { BooleanArray(Rig.COUNT) }
    private val inverseBind = Array(2) { data.sides[it].inverseBind }
    /** Per side, the bone matrices of the last [update]: [Rig.COUNT] column-major 4x4. */
    private val bones = Array(2) { FloatArray(Rig.COUNT * 16) }
    private val tracked = Array(2) { BooleanArray(Rig.COUNT) }
    private val matrix = FloatArray(16)
    private var warnedMirrored = false
    private var pickData: PickData? = null

    init {
        for (side in 0..1) for (s in 0 until Rig.COUNT) {
            if (data.groupCount[s] == 0) continue
            if (side == 1 && s == Rig.TORSO_MID) continue // midline: drawn once, with the right side
            val e = EntityManager.get().create()
            RenderableManager.Builder(1)
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, vertexBuffers[side], indexBuffer,
                    data.groupStart[s], data.groupCount[s])
                .material(0, material)
                .culling(false) // skinned: the rest-pose bounds say nothing about where it is drawn
                // Bounds that hold any pose (skinned vertices end up in view px).
                .boundingBox(Box(0f, 0f, 0f, 1e5f, 1e5f, 1e5f))
                .castShadows(false)
                .receiveShadows(false)
                .skinning(Rig.COUNT)
                .build(engine, e)
            rm.setLayerMask(rm.getInstance(e), 0xff, 0) // hidden until tracked
            scene.addEntity(e)
            entities[side][s] = e
        }
    }

    fun update(skeleton: Skeleton3D) {
        for (side in 0..1) {
            val poses = if (side == 0) skeleton.right else skeleton.left
            val t = tracked[side]
            val b = bones[side]
            var any = false
            for (s in 0 until Rig.COUNT) {
                t[s] = poses[s] != null
                any = any || t[s]
            }
            if (any) {
                for (s in 0 until Rig.COUNT) {
                    val pose = poses[s] ?: continue
                    pose.toMatrix(matrix)
                    // view px (y down, z away) -> Filament world (y up, z towards the viewer)
                    for (c in 0..3) {
                        matrix[c * 4 + 1] = -matrix[c * 4 + 1]
                        matrix[c * 4 + 2] = -matrix[c * 4 + 2]
                    }
                    Matrix.multiplyMM(b, s * 16, matrix, 0, inverseBind[side], s * 16)
                    if (!warnedMirrored && det3(b, s * 16) < 0f) {
                        warnedMirrored = true
                        Log.w(TAG, "Bone $s on side $side is mirrored; normals on that side will be inverted")
                    }
                }
                for (s in 0 until Rig.COUNT) {
                    if (t[s]) continue
                    val from = nearestTracked(t, s)
                    if (from >= 0) b.copyInto(b, s * 16, from * 16, from * 16 + 16)
                    else b.fill(0f, s * 16, s * 16 + 16)
                }
            }
            for (s in 0 until Rig.COUNT) {
                val e = entities[side][s]
                if (e == 0) continue
                val instance = rm.getInstance(e)
                val show = t[s]
                if (show != visible[side][s]) {
                    rm.setLayerMask(instance, 0xff, if (show) 1 else 0)
                    visible[side][s] = show
                }
                if (show) rm.setBonesAsMatrices(instance, b, Rig.COUNT, 0)
            }
        }
    }

    /**
     * The structure (index into model.json "structures") drawn under the view-px point ([x], [y]),
     * or -1. Only segments being drawn count, and only the tissues in [show] (bone, muscle,
     * tendon), as in the shader. A CPU hit test: every vertex is skinned as the GPU skins it (two
     * bones, linear blend), then the nearest triangle under the point wins, like the depth test.
     * Main thread; some tens of milliseconds for a whole body, which a tap can afford.
     */
    fun pick(x: Float, y: Float, show: BooleanArray): Int {
        val p = pickData ?: PickData(data).also { pickData = it }
        val n = data.vertexCount
        val wx = x
        val wy = -y   // view px (y down) -> Filament world (y up)
        val sk = p.skinned
        var best = -1
        var bestZ = Float.NEGATIVE_INFINITY
        for (side in 0..1) {
            if (!visible[side].any { it }) continue
            val b = bones[side]
            val pos = p.positions[side]
            for (i in 0 until n) {
                val px = pos.get(i * 3); val py = pos.get(i * 3 + 1); val pz = pos.get(i * 3 + 2)
                val o = p.seg[i] * 16
                var sx = b[o] * px + b[o + 4] * py + b[o + 8] * pz + b[o + 12]
                var sy = b[o + 1] * px + b[o + 5] * py + b[o + 9] * pz + b[o + 13]
                var sz = b[o + 2] * px + b[o + 6] * py + b[o + 10] * pz + b[o + 14]
                val w2 = p.weight2[i]
                if (w2 > 0f) {
                    val q = p.seg2[i] * 16
                    val w1 = 1f - w2
                    sx = sx * w1 + (b[q] * px + b[q + 4] * py + b[q + 8] * pz + b[q + 12]) * w2
                    sy = sy * w1 + (b[q + 1] * px + b[q + 5] * py + b[q + 9] * pz + b[q + 13]) * w2
                    sz = sz * w1 + (b[q + 2] * px + b[q + 6] * py + b[q + 10] * pz + b[q + 14]) * w2
                }
                sk[i * 3] = sx; sk[i * 3 + 1] = sy; sk[i * 3 + 2] = sz
            }
            for (s in 0 until Rig.COUNT) {
                if (!visible[side][s]) continue
                var k = data.groupStart[s]
                val end = k + data.groupCount[s]
                while (k < end) {
                    val a = p.indices.get(k); val c1 = p.indices.get(k + 1); val c2 = p.indices.get(k + 2)
                    k += 3
                    if (!show[p.tissue[a].toInt().coerceIn(0, 2)]) continue
                    val ax = sk[a * 3]; val ay = sk[a * 3 + 1]
                    val bx = sk[c1 * 3]; val by = sk[c1 * 3 + 1]
                    val cx = sk[c2 * 3]; val cy = sk[c2 * 3 + 1]
                    if (wx < min(ax, min(bx, cx)) || wx > max(ax, max(bx, cx)) ||
                        wy < min(ay, min(by, cy)) || wy > max(ay, max(by, cy))) continue
                    val det = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
                    if (abs(det) < 1e-9f) continue
                    val l1 = ((by - cy) * (wx - cx) + (cx - bx) * (wy - cy)) / det
                    val l2 = ((cy - ay) * (wx - cx) + (ax - cx) * (wy - cy)) / det
                    val l3 = 1f - l1 - l2
                    if (l1 < -1e-4f || l2 < -1e-4f || l3 < -1e-4f) continue
                    val z = l1 * sk[a * 3 + 2] + l2 * sk[c1 * 3 + 2] + l3 * sk[c2 * 3 + 2]
                    if (z > bestZ) {
                        bestZ = z
                        best = p.structure[a]
                    }
                }
            }
        }
        return best
    }

    fun destroy() {
        for (side in 0..1) for (e in entities[side]) {
            if (e == 0) continue
            scene.remove(e)
            engine.destroyEntity(e)
            EntityManager.get().destroy(e)
        }
        vertexBuffers.forEach { engine.destroyVertexBuffer(it) }
        engine.destroyIndexBuffer(indexBuffer)
    }

    /** The tracked segment closest to [s] along the rig (breadth-first), or -1. */
    private fun nearestTracked(tracked: BooleanArray, s: Int): Int {
        val seen = BooleanArray(Rig.COUNT)
        val queue = ArrayDeque<Int>()
        queue += s
        seen[s] = true
        while (queue.isNotEmpty()) {
            val at = queue.removeFirst()
            if (tracked[at]) return at
            for (next in NEIGHBOURS[at]) if (!seen[next]) {
                seen[next] = true
                queue += next
            }
        }
        return -1
    }

    /** What [pick] needs per vertex, read out of [AnatomyMeshData]'s interleaved buffer on the first tap. */
    private class PickData(data: AnatomyMeshData) {
        val positions: Array<FloatBuffer> = Array(2) {
            data.sides[it].positions.duplicate().apply { clear() }.order(ByteOrder.nativeOrder()).asFloatBuffer()
        }
        val indices: IntBuffer = data.indices.duplicate().apply { clear() }.order(ByteOrder.nativeOrder()).asIntBuffer()
        val seg = ShortArray(data.vertexCount)
        val seg2 = ShortArray(data.vertexCount)
        val weight2 = FloatArray(data.vertexCount)
        val tissue = ByteArray(data.vertexCount)
        val structure = IntArray(data.vertexCount)
        val skinned = FloatArray(data.vertexCount * 3)

        init {
            val sh = data.shared.duplicate().apply { clear() }.order(ByteOrder.nativeOrder())
            for (i in 0 until data.vertexCount) {
                val o = i * AnatomyMeshData.SHARED_STRIDE
                tissue[i] = sh.getFloat(o + AnatomyMeshData.OFFSET_EXTRA + 8).toInt().toByte()
                structure[i] = sh.getFloat(o + AnatomyMeshData.OFFSET_EXTRA + 12).toInt()
                seg[i] = sh.getShort(o + AnatomyMeshData.OFFSET_BONES)
                seg2[i] = sh.getShort(o + AnatomyMeshData.OFFSET_BONES + 2)
                weight2[i] = sh.getFloat(o + AnatomyMeshData.OFFSET_WEIGHTS + 4)
            }
        }
    }

    private companion object {
        const val TAG = "AnatomyMesh"

        /** Parent of every segment in the rig (keep in sync with ar/Rig.kt). */
        val PARENT = intArrayOf(
            -1,                       // TORSO
            Rig.TORSO,                // UPPER_ARM
            Rig.UPPER_ARM,            // FOREARM
            Rig.FOREARM,              // PALM
            Rig.PALM, Rig.THUMB, Rig.THUMB + 1,
            Rig.PALM, Rig.INDEX, Rig.INDEX + 1,
            Rig.PALM, Rig.MIDDLE, Rig.MIDDLE + 1,
            Rig.PALM, Rig.RING, Rig.RING + 1,
            Rig.PALM, Rig.LITTLE, Rig.LITTLE + 1,
            Rig.TORSO,                // THIGH
            Rig.THIGH,                // CALF
            Rig.CALF,                 // FOOT
            Rig.TORSO,                // TORSO_MID
        )
        val NEIGHBOURS: Array<IntArray> = Array(Rig.COUNT) { s ->
            (listOfNotNull(PARENT[s].takeIf { it >= 0 }) + (0 until Rig.COUNT).filter { PARENT[it] == s }).toIntArray()
        }

        fun det3(m: FloatArray, o: Int): Float =
            m[o] * (m[o + 5] * m[o + 10] - m[o + 9] * m[o + 6]) -
                m[o + 4] * (m[o + 1] * m[o + 10] - m[o + 9] * m[o + 2]) +
                m[o + 8] * (m[o + 1] * m[o + 6] - m[o + 5] * m[o + 2])
    }
}
