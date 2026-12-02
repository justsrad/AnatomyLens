package com.example.anatomylens.render.filament

import android.util.Half
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.Scene
import com.google.android.filament.Texture
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Surgical / anatomical studio lighting for the Filament 3D anatomy renderer.
 *
 * Combines three camera-attached directional lights with a procedural HDR image-based lighting
 * (IBL) environment:
 * 1. **Key light** (warm surgical white from upper-left-front) to sculpt form and muscle bellies.
 * 2. **Fill light** (cool clinical bounce from opposite side) to preserve detail in deep creases.
 * 3. **Rim light** (back-grazing kicker) to catch the wet serous film along anatomical contours.
 * 4. **Prefiltered 6-mip HDR cubemap** (`RGBA16F`) with dual softboxes + warm vascular lower-bounce
 *    so `clearCoat` wet reflections and tissue roughness behave like real living flesh and bone.
 * 5. **3-band Spherical Harmonics diffuse irradiance** integrated directly from the studio HDR dome.
 */
internal class AnatomyLighting(private val engine: Engine, private val scene: Scene) {
    private val key = EntityManager.get().create()
    private val fill = EntityManager.get().create()
    private val rim = EntityManager.get().create()
    private val cubemap: Texture
    private val ambient: IndirectLight

    init {
        // 1. Warm overhead-left surgical key light.
        buildDirectionalLight(
            entity = key,
            color = floatArrayOf(1.00f, 0.96f, 0.92f),
            level = KEY_LEVEL,
            direction = KEY_DIRECTION,
        )
        // 2. Cool clinical right-side fill light so shadow regions keep anatomical definition.
        buildDirectionalLight(
            entity = fill,
            color = floatArrayOf(0.76f, 0.86f, 1.00f),
            level = FILL_LEVEL,
            direction = FILL_DIRECTION,
        )
        // 3. Back-top grazing rim kicker to separate wet tissue silhouettes from the camera view.
        buildDirectionalLight(
            entity = rim,
            color = floatArrayOf(1.00f, 0.94f, 0.90f),
            level = RIM_LEVEL,
            direction = RIM_DIRECTION,
        )

        // 4. Procedural prefiltered HDR reflection cubemap + matching 3-band SH diffuse irradiance.
        cubemap = buildStudioReflectionCubemap(engine)
        val sh = computeStudioIrradianceSh(size = 16)
        ambient = IndirectLight.Builder()
            .reflections(cubemap)
            .irradiance(3, sh)
            .intensity(1f)
            .build(engine)
        scene.indirectLight = ambient
    }

    /** Creates a directional light entity oriented along [direction] and adds it to [scene]. */
    private fun buildDirectionalLight(
        entity: Int,
        color: FloatArray,
        level: Float,
        direction: FloatArray,
    ) {
        val (dx, dy, dz) = normalized(direction)
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(color[0], color[1], color[2])
            // Filament's Lambert term divides by pi, so pi * level lights a facing surface at level.
            .intensity((PI * level).toFloat())
            .direction(dx, dy, dz)
            .castShadows(false)
            .build(engine, entity)
        scene.addEntity(entity)
    }

    /** Releases all directional lights, the indirect light, and the reflection cubemap texture. */
    fun destroy() {
        scene.indirectLight = null
        engine.destroyIndirectLight(ambient)
        engine.destroyTexture(cubemap)
        for (entity in intArrayOf(key, fill, rim)) {
            scene.remove(entity)
            engine.destroyEntity(entity)
            EntityManager.get().destroy(entity)
        }
    }

    companion object {
        /** Share of base colour a surface facing the warm surgical key light receives. */
        const val KEY_LEVEL = 0.86f

        /** Share of base colour from the opposite cool fill light. */
        const val FILL_LEVEL = 0.24f

        /** Grazing rim intensity catching wet serous tissue edges. */
        const val RIM_LEVEL = 0.60f

        /** Overall gain applied to the 3-band diffuse IBL irradiance. */
        const val AMBIENT_GAIN = 0.52f

        /** Cubemap base face resolution and mip chain length (32 -> 16 -> 8 -> 4 -> 2 -> 1). */
        const val CUBE_SIZE = 32
        const val MIP_LEVELS = 6

        // Directional vectors in Filament world space (x right, y up, z towards viewer).
        private val KEY_DIRECTION = floatArrayOf(0.38f, -0.52f, -0.76f)
        private val FILL_DIRECTION = floatArrayOf(-0.68f, 0.22f, -0.70f)
        private val RIM_DIRECTION = floatArrayOf(-0.46f, -0.48f, 0.74f)

        // Normalized incoming directions (from surface toward light) for studio IBL softboxes.
        private val IBL_SOFTBOX_PRIMARY = normalizeArray(-0.38f, 0.56f, 0.73f)
        private val IBL_SOFTBOX_SECONDARY = normalizeArray(0.64f, 0.30f, 0.71f)
        private val IBL_SOFTBOX_RIM = normalizeArray(0.42f, 0.52f, -0.74f)

        /**
         * Builds a 6-mip prefiltered `RGBA16F` cubemap representing a dual-softbox surgical studio
         * dome with cool overhead fill and warm crimson tissue bounce from below.
         */
        private fun buildStudioReflectionCubemap(engine: Engine): Texture {
            val texture = Texture.Builder()
                .width(CUBE_SIZE)
                .height(CUBE_SIZE)
                .levels(MIP_LEVELS)
                .sampler(Texture.Sampler.SAMPLER_CUBEMAP)
                .format(Texture.InternalFormat.RGBA16F)
                .build(engine)

            val rgb = FloatArray(3)
            val oneHalf = Half.toHalf(1f)
            for (mip in 0 until MIP_LEVELS) {
                val size = max(1, CUBE_SIZE shr mip)
                // Map mip level [0..MIP_LEVELS-1] to perceptual roughness [0..1].
                val roughness = mip.toFloat() / (MIP_LEVELS - 1).toFloat()
                val byteCount = size * size * 8 // 4 channels * 2 bytes (RGBA16F)
                for (face in 0 until 6) {
                    val buf = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
                    val shorts = buf.asShortBuffer()
                    for (py in 0 until size) {
                        for (px in 0 until size) {
                            val dir = cubemapDirection(face, px, py, size)
                            sampleStudioRadiance(dir[0], dir[1], dir[2], roughness, rgb)
                            shorts.put(Half.toHalf(rgb[0]))
                            shorts.put(Half.toHalf(rgb[1]))
                            shorts.put(Half.toHalf(rgb[2]))
                            shorts.put(oneHalf)
                        }
                    }
                    buf.position(0)
                    texture.setImage(
                        engine,
                        mip,
                        0,
                        0,
                        face,
                        size,
                        size,
                        1,
                        Texture.PixelBufferDescriptor(
                            buf,
                            Texture.Format.RGBA,
                            Texture.Type.HALF,
                            1,
                            0,
                            0,
                            0,
                            null,
                            null,
                        ),
                    )
                }
            }
            return texture
        }

        /**
         * Maps a cubemap `(face, px, py)` texel coordinate in `[0..size-1]` to a unit 3D direction
         * following Filament / OpenGL cubemap face conventions (`0:+X, 1:-X, 2:+Y, 3:-Y, 4:+Z, 5:-Z`).
         */
        internal fun cubemapDirection(face: Int, px: Int, py: Int, size: Int): FloatArray {
            val u = 2f * (px + 0.5f) / size.toFloat() - 1f
            val v = 2f * (py + 0.5f) / size.toFloat() - 1f
            val rx: Float
            val ry: Float
            val rz: Float
            when (face) {
                0 -> { rx = 1f; ry = -v; rz = -u }   // +X
                1 -> { rx = -1f; ry = -v; rz = u }   // -X
                2 -> { rx = u; ry = 1f; rz = v }     // +Y
                3 -> { rx = u; ry = -1f; rz = -v }   // -Y
                4 -> { rx = u; ry = -v; rz = 1f }    // +Z
                else -> { rx = -u; ry = -v; rz = -1f } // -Z
            }
            val invLen = 1f / sqrt(rx * rx + ry * ry + rz * rz)
            return floatArrayOf(rx * invLen, ry * invLen, rz * invLen)
        }

        /**
         * Evaluates prefiltered HDR linear radiance arriving from unit direction `(dx, dy, dz)`
         * at reflection [roughness] in `[0, 1]` and writes RGB into [out].
         */
        internal fun sampleStudioRadiance(
            dx: Float,
            dy: Float,
            dz: Float,
            roughness: Float,
            out: FloatArray,
        ) {
            // Smoothly blend warm vascular lower bounce -> neutral horizon -> cool surgical ceiling.
            val skyT = (dy * 0.5f + 0.5f).coerceIn(0f, 1f)
            val smoothY = skyT * (1f - 0.35f * roughness) + 0.5f * 0.35f * roughness
            var r: Float
            var g: Float
            var b: Float
            if (smoothY < 0.5f) {
                val t = smoothY * 2f
                r = lerp(0.17f, 0.16f, t)
                g = lerp(0.075f, 0.18f, t)
                b = lerp(0.065f, 0.22f, t)
            } else {
                val t = (smoothY - 0.5f) * 2f
                r = lerp(0.16f, 0.22f, t)
                g = lerp(0.18f, 0.26f, t)
                b = lerp(0.22f, 0.33f, t)
            }

            val sharpness = (1f - roughness).coerceIn(0f, 1f).pow(2.4f)
            val r2 = roughness * roughness

            // Primary overhead-left surgical softbox (produces crisp glossy speculars on wet fascia).
            val dot1 = max(0f, dx * IBL_SOFTBOX_PRIMARY[0] + dy * IBL_SOFTBOX_PRIMARY[1] + dz * IBL_SOFTBOX_PRIMARY[2])
            val lobe1 = dot1.pow(44f * sharpness + 1.8f) * (3.6f / (1f + 5.2f * r2))
            r += lobe1 * 1.00f
            g += lobe1 * 0.97f
            b += lobe1 * 0.93f

            // Secondary cool strip softbox on the viewer's right (creates realistic dual wet highlights).
            val dot2 = max(0f, dx * IBL_SOFTBOX_SECONDARY[0] + dy * IBL_SOFTBOX_SECONDARY[1] + dz * IBL_SOFTBOX_SECONDARY[2])
            val lobe2 = dot2.pow(58f * sharpness + 2.0f) * (2.0f / (1f + 5.2f * r2))
            r += lobe2 * 0.86f
            g += lobe2 * 0.93f
            b += lobe2 * 1.00f

            // Back-top rim strip catching grazing Fresnel angles.
            val dot3 = max(0f, dx * IBL_SOFTBOX_RIM[0] + dy * IBL_SOFTBOX_RIM[1] + dz * IBL_SOFTBOX_RIM[2])
            val lobe3 = dot3.pow(36f * (1f - roughness).coerceIn(0f, 1f).pow(2.2f) + 1.8f) * (2.2f / (1f + 4.8f * r2))
            r += lobe3 * 1.00f
            g += lobe3 * 0.95f
            b += lobe3 * 0.90f

            out[0] = r
            out[1] = g
            out[2] = b
        }

        /**
         * Integrates [sampleStudioRadiance] over all 6 faces of a cubemap using exact texel solid
         * angles to produce 9-coefficient (3-band) RGB spherical harmonics (27 floats) in the
         * pre-scaled polynomial layout expected by Filament's `IndirectLight.Builder.irradiance`.
         */
        internal fun computeStudioIrradianceSh(size: Int = 16): FloatArray {
            val sh = FloatArray(27)
            val rgb = FloatArray(3)
            val invFourPi = 1f / (4f * PI.toFloat())
            val texelArea = 4f / (size * size).toFloat()

            for (face in 0 until 6) {
                for (py in 0 until size) {
                    val v = 2f * (py + 0.5f) / size.toFloat() - 1f
                    for (px in 0 until size) {
                        val u = 2f * (px + 0.5f) / size.toFloat() - 1f
                        val dir = cubemapDirection(face, px, py, size)
                        val dx = dir[0]
                        val dy = dir[1]
                        val dz = dir[2]

                        // Solid angle differential dw = texelArea / (1 + u^2 + v^2)^(3/2).
                        val distSq = 1f + u * u + v * v
                        val dw = texelArea / (distSq * sqrt(distSq))
                        sampleStudioRadiance(dx, dy, dz, roughness = 0f, out = rgb)

                        val k = dw * invFourPi * AMBIENT_GAIN
                        val b0 = 1.0f * k
                        val b1y = 2.0f * dy * k
                        val b1z = 2.0f * dz * k
                        val b1x = 2.0f * dx * k
                        val b2yx = 3.75f * dy * dx * k
                        val b2yz = 3.75f * dy * dz * k
                        val b2zz = 0.3125f * (3f * dz * dz - 1f) * k
                        val b2zx = 3.75f * dz * dx * k
                        val b2xx = 1.875f * (dx * dx - dy * dy) * k

                        for (c in 0 until 3) {
                            val rad = rgb[c]
                            sh[0 * 3 + c] += rad * b0
                            sh[1 * 3 + c] += rad * b1y
                            sh[2 * 3 + c] += rad * b1z
                            sh[3 * 3 + c] += rad * b1x
                            sh[4 * 3 + c] += rad * b2yx
                            sh[5 * 3 + c] += rad * b2yz
                            sh[6 * 3 + c] += rad * b2zz
                            sh[7 * 3 + c] += rad * b2zx
                            sh[8 * 3 + c] += rad * b2xx
                        }
                    }
                }
            }
            return sh
        }

        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        private fun normalizeArray(x: Float, y: Float, z: Float): FloatArray {
            val l = sqrt(x * x + y * y + z * z)
            return floatArrayOf(x / l, y / l, z / l)
        }

        private fun normalized(v: FloatArray): Triple<Float, Float, Float> {
            val l = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
            return Triple(v[0] / l, v[1] / l, v[2] / l)
        }
    }
}
