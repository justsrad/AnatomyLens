package com.example.anatomylens.render.filament

import android.content.Context
import android.opengl.Matrix
import com.example.anatomylens.ar.Rig
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The anatomy mesh in the form Filament skins: one bind-pose position per vertex plus bone
 * indices and weights, instead of the per-segment local positions in assets/anatomy/model.bin.
 *
 * It is converted from the same model.bin the GL renderer uses, with the rest pose from
 * model.json ("bindMatrices", written by tools/export_bind.py), so there is only one mesh asset.
 * [load] does all of the CPU work and can run on any thread; [AnatomyMesh] uploads the result.
 *
 * Bind space is the torso frame in mm with the handedness of the real right side. The left side
 * is the same mesh mirrored across the body's midline (bind-space axis [mirrorAxis]), with its
 * own vertex positions and tangent frames, so every bone matrix keeps a positive determinant.
 *
 * Triangles are grouped by the rig segment most of their vertices belong to, so a segment that
 * isn't tracked can be hidden as a whole renderable.
 */
internal class AnatomyMeshData(
    val vertexCount: Int,
    /** [0] right side, [1] left side (mirrored). */
    val sides: Array<Side>,
    /** Colour, extra (fibre mm, ao, tissue, structure id), bone indices and weights; [SHARED_STRIDE] bytes each. */
    val shared: ByteBuffer,
    /** uint32 indices, grouped by segment. */
    val indices: ByteBuffer,
    val indexCount: Int,
    /** First index and number of indices of each segment's group. */
    val groupStart: IntArray,
    val groupCount: IntArray,
) {
    class Side(
        /** float3 bind-pose positions, mm. */
        val positions: ByteBuffer,
        /** short4 normalized tangent-frame quaternions. */
        val tangents: ByteBuffer,
        /** Per segment, column-major 4x4: bind space -> segment-local (the "inverse bind matrix"). */
        val inverseBind: FloatArray,
    )

    companion object {
        /** Colour ubyte4 + extra float4 + bone indices ushort4 + bone weights float4. */
        const val SHARED_STRIDE = 4 + 16 + 8 + 16
        const val OFFSET_EXTRA = 4
        const val OFFSET_BONES = 20
        const val OFFSET_WEIGHTS = 28

        /** model.bin vertex, see tools/build_meshes.py VERTEX. */
        private const val SRC_STRIDE = 44

        fun load(context: Context): AnatomyMeshData {
            val assets = context.applicationContext.assets
            val bytes = assets.open("anatomy/model.bin").use { it.readBytes() }
            val src = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "ALM2") { "model.bin: not an ALM2 file" }
            val n = src.getInt(4)
            val indexCount = src.getInt(8)
            require(bytes.size >= 12 + n * SRC_STRIDE + indexCount * 4) { "model.bin: truncated" }

            val meta = JSONObject(assets.open("anatomy/model.json").bufferedReader().use { it.readText() })
            val bindJson = meta.optJSONArray("bindMatrices")
                ?: error("model.json has no bindMatrices; run tools/export_bind.py")
            val bind = FloatArray(Rig.COUNT * 16)
            for (s in 0 until Rig.COUNT) {
                val m = bindJson.getJSONArray(s)
                for (k in 0 until 16) bind[s * 16 + k] = m.getDouble(k).toFloat()
            }
            val mirrorAxis = meta.optInt("mirrorAxis", 1)

            // ---- per vertex: bind-pose position and normal, shared attributes
            val pos = FloatArray(n * 3)
            val nrm = FloatArray(n * 3)
            val fibre = FloatArray(n)
            val seg = IntArray(n)
            val shared = direct(n * SHARED_STRIDE)
            for (i in 0 until n) {
                val o = 12 + i * SRC_STRIDE
                val s = bytes[o + 31].toInt() and 0xff
                val s2 = bytes[o + 35].toInt() and 0xff
                require(s < Rig.COUNT && s2 < Rig.COUNT) { "model.bin: bad segment at vertex $i" }
                seg[i] = s
                val px = src.getFloat(o); val py = src.getFloat(o + 4); val pz = src.getFloat(o + 8)
                val b = s * 16
                pos[i * 3] = bind[b] * px + bind[b + 4] * py + bind[b + 8] * pz + bind[b + 12]
                pos[i * 3 + 1] = bind[b + 1] * px + bind[b + 5] * py + bind[b + 9] * pz + bind[b + 13]
                pos[i * 3 + 2] = bind[b + 2] * px + bind[b + 6] * py + bind[b + 10] * pz + bind[b + 14]
                // The bind matrices are a rotation (possibly a reflection) times a uniform scale,
                // so they carry normals as they are, outward staying outward.
                val nx = bytes[o + 28] / 127f; val ny = bytes[o + 29] / 127f; val nz = bytes[o + 30] / 127f
                var mx = bind[b] * nx + bind[b + 4] * ny + bind[b + 8] * nz
                var my = bind[b + 1] * nx + bind[b + 5] * ny + bind[b + 9] * nz
                var mz = bind[b + 2] * nx + bind[b + 6] * ny + bind[b + 10] * nz
                val len = sqrt(mx * mx + my * my + mz * mz)
                if (len > 1e-6f) { mx /= len; my /= len; mz /= len } else { mx = 0f; my = 0f; mz = 1f }
                nrm[i * 3] = mx; nrm[i * 3 + 1] = my; nrm[i * 3 + 2] = mz
                fibre[i] = src.getFloat(o + 24)

                shared.put(bytes[o + 36]).put(bytes[o + 37]).put(bytes[o + 38]).put(255.toByte())
                val w2 = (bytes[o + 40].toInt() and 0xff) / 255f
                val ao = (bytes[o + 41].toInt() and 0xff) / 255f
                val tissue = (bytes[o + 39].toInt() and 0xff).toFloat()
                // Index into model.json "structures" (one BodyParts3D part each); exact as a float below 2^24.
                val structure = (src.getShort(o + 42).toInt() and 0xffff).toFloat()
                shared.putFloat(fibre[i]).putFloat(ao).putFloat(tissue).putFloat(structure)
                shared.putShort(s.toShort()).putShort(s2.toShort()).putShort(0).putShort(0)
                shared.putFloat(1f - w2).putFloat(w2).putFloat(0f).putFloat(0f)
            }
            shared.flip()

            val idx = IntArray(indexCount)
            val ib = 12 + n * SRC_STRIDE
            for (k in 0 until indexCount) idx[k] = src.getInt(ib + k * 4)

            // ---- tangents: along the surface, in the direction the fibre coordinate grows
            // (across the muscle's fibres), so the shader's fibre ridges have a frame to live in.
            val grad = FloatArray(n * 3)
            var t = 0
            while (t < indexCount) {
                val a = idx[t]; val b = idx[t + 1]; val c = idx[t + 2]
                t += 3
                val e1x = pos[b * 3] - pos[a * 3]; val e1y = pos[b * 3 + 1] - pos[a * 3 + 1]; val e1z = pos[b * 3 + 2] - pos[a * 3 + 2]
                val e2x = pos[c * 3] - pos[a * 3]; val e2y = pos[c * 3 + 1] - pos[a * 3 + 1]; val e2z = pos[c * 3 + 2] - pos[a * 3 + 2]
                val fx = e1y * e2z - e1z * e2y; val fy = e1z * e2x - e1x * e2z; val fz = e1x * e2y - e1y * e2x
                val len2 = fx * fx + fy * fy + fz * fz
                if (len2 < 1e-12f) continue
                val d1 = fibre[b] - fibre[a]; val d2 = fibre[c] - fibre[a]
                // grad f = (d1 (e2 x fn) + d2 (fn x e1)) / |fn|^2, weighted by area (|fn| / 2)
                val w = 0.5f / sqrt(len2)
                val gx = (d1 * (e2y * fz - e2z * fy) + d2 * (fy * e1z - fz * e1y)) * w
                val gy = (d1 * (e2z * fx - e2x * fz) + d2 * (fz * e1x - fx * e1z)) * w
                val gz = (d1 * (e2x * fy - e2y * fx) + d2 * (fx * e1y - fy * e1x)) * w
                for (v in intArrayOf(a, b, c)) {
                    grad[v * 3] += gx; grad[v * 3 + 1] += gy; grad[v * 3 + 2] += gz
                }
            }
            val tan = FloatArray(n * 3)
            for (i in 0 until n) {
                val nx = nrm[i * 3]; val ny = nrm[i * 3 + 1]; val nz = nrm[i * 3 + 2]
                var gx = grad[i * 3]; var gy = grad[i * 3 + 1]; var gz = grad[i * 3 + 2]
                val d = gx * nx + gy * ny + gz * nz
                gx -= nx * d; gy -= ny * d; gz -= nz * d
                var len = sqrt(gx * gx + gy * gy + gz * gz)
                if (len < 1e-6f) {
                    // No fibre direction (bone, flat spots): any direction in the surface.
                    if (abs(nx) < 0.9f) { gx = 0f; gy = nz; gz = -ny } else { gx = -nz; gy = 0f; gz = nx }
                    len = sqrt(gx * gx + gy * gy + gz * gz)
                }
                tan[i * 3] = gx / len; tan[i * 3 + 1] = gy / len; tan[i * 3 + 2] = gz / len
            }

            // ---- the two sides
            val mirror = FloatArray(16).also { Matrix.setIdentityM(it, 0); it[mirrorAxis * 5] = -1f }
            val sides = Array(2) { side ->
                val flip = if (side == 1) mirrorAxis else -1
                val p = direct(n * 12)
                val q = direct(n * 8)
                val nn = FloatArray(3); val tt = FloatArray(3)
                for (i in 0 until n) {
                    for (k in 0..2) {
                        val sign = if (k == flip) -1f else 1f
                        p.putFloat(pos[i * 3 + k] * sign)
                        nn[k] = nrm[i * 3 + k] * sign
                        tt[k] = tan[i * 3 + k] * sign
                    }
                    putTangentFrame(q, nn, tt)
                }
                p.flip(); q.flip()
                // right: inverse(B); left: inverse(M B) = inverse(B) M
                val inv = FloatArray(Rig.COUNT * 16)
                val tmp = FloatArray(16)
                for (s in 0 until Rig.COUNT) {
                    check(Matrix.invertM(tmp, 0, bind, s * 16)) { "bind matrix $s is not invertible" }
                    if (side == 1) Matrix.multiplyMM(inv, s * 16, tmp, 0, mirror, 0) else tmp.copyInto(inv, s * 16)
                }
                Side(p, q, inv)
            }

            // ---- triangles grouped by segment (the one most of their vertices are bound to)
            val triCount = indexCount / 3
            val group = IntArray(triCount)
            val count = IntArray(Rig.COUNT)
            for (f in 0 until triCount) {
                val a = seg[idx[f * 3]]; val b = seg[idx[f * 3 + 1]]; val c = seg[idx[f * 3 + 2]]
                val g = if (b == c) b else a
                group[f] = g
                count[g] += 3
            }
            val start = IntArray(Rig.COUNT)
            for (s in 1 until Rig.COUNT) start[s] = start[s - 1] + count[s - 1]
            val fill = start.copyOf()
            val sorted = IntArray(indexCount)
            for (f in 0 until triCount) {
                val at = fill[group[f]]
                sorted[at] = idx[f * 3]; sorted[at + 1] = idx[f * 3 + 1]; sorted[at + 2] = idx[f * 3 + 2]
                fill[group[f]] += 3
            }
            val indices = direct(indexCount * 4)
            indices.asIntBuffer().put(sorted)
            indices.position(0)

            return AnatomyMeshData(n, sides, shared, indices, indexCount, start, count)
        }

        /**
         * Filament's tangent frame: a unit quaternion rotating +x to the tangent and +z to the
         * normal, packed as normalized shorts, w kept positive (bitangent = normal x tangent).
         */
        private fun putTangentFrame(out: ByteBuffer, n: FloatArray, t: FloatArray) {
            val bx = n[1] * t[2] - n[2] * t[1]
            val by = n[2] * t[0] - n[0] * t[2]
            val bz = n[0] * t[1] - n[1] * t[0]
            // rotation matrix with columns (t, b, n)
            val m00 = t[0]; val m01 = bx; val m02 = n[0]
            val m10 = t[1]; val m11 = by; val m12 = n[1]
            val m20 = t[2]; val m21 = bz; val m22 = n[2]
            var x: Float; var y: Float; var z: Float; var w: Float
            val trace = m00 + m11 + m22
            if (trace > 0f) {
                val s = sqrt(trace + 1f) * 2f
                w = 0.25f * s; x = (m21 - m12) / s; y = (m02 - m20) / s; z = (m10 - m01) / s
            } else if (m00 > m11 && m00 > m22) {
                val s = sqrt(1f + m00 - m11 - m22) * 2f
                w = (m21 - m12) / s; x = 0.25f * s; y = (m01 + m10) / s; z = (m02 + m20) / s
            } else if (m11 > m22) {
                val s = sqrt(1f + m11 - m00 - m22) * 2f
                w = (m02 - m20) / s; x = (m01 + m10) / s; y = 0.25f * s; z = (m12 + m21) / s
            } else {
                val s = sqrt(1f + m22 - m00 - m11) * 2f
                w = (m10 - m01) / s; x = (m02 + m20) / s; y = (m12 + m21) / s; z = 0.25f * s
            }
            val len = sqrt(x * x + y * y + z * z + w * w)
            x /= len; y /= len; z /= len; w /= len
            if (w < 0f) { x = -x; y = -y; z = -z; w = -w }
            // w must not be 0: its sign carries the bitangent's handedness.
            val bias = 1f / 32767f
            if (w < bias) {
                w = bias
                val f = sqrt(1f - bias * bias)
                x *= f; y *= f; z *= f
            }
            out.putShort(pack(x)).putShort(pack(y)).putShort(pack(z)).putShort(pack(w))
        }

        private fun pack(v: Float): Short = (v.coerceIn(-1f, 1f) * 32767f).let { kotlin.math.round(it) }.toInt().toShort()

        private fun direct(size: Int): ByteBuffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
    }
}
