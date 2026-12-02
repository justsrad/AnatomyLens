package com.example.anatomylens

import com.example.anatomylens.render.filament.AnatomyLighting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/**
 * Unit tests for [AnatomyLighting]'s procedural HDR studio reflection cubemap math and
 * 3-band Spherical Harmonics diffuse irradiance integration.
 */
class AnatomyLightingTest {

    @Test
    fun cubemapDirection_returnsUnitVectorsInExpectedFaceHemispheres() {
        val size = 8
        for (face in 0 until 6) {
            val d = AnatomyLighting.cubemapDirection(face, px = 3, py = 4, size = size)
            val len = sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
            assertEquals("Face $face direction must be unit length", 1f, len, 1e-4f)
            when (face) {
                0 -> assertTrue("Face 0 must point +X", d[0] > 0.5f)
                1 -> assertTrue("Face 1 must point -X", d[0] < -0.5f)
                2 -> assertTrue("Face 2 must point +Y", d[1] > 0.5f)
                3 -> assertTrue("Face 3 must point -Y", d[1] < -0.5f)
                4 -> assertTrue("Face 4 must point +Z", d[2] > 0.5f)
                5 -> assertTrue("Face 5 must point -Z", d[2] < -0.5f)
            }
        }
    }

    @Test
    fun sampleStudioRadiance_peaksAtSoftboxAndSoftensWithRoughness() {
        // Direction pointing directly toward the primary overhead-left surgical softbox.
        val boxLen = sqrt(0.38f * 0.38f + 0.56f * 0.56f + 0.73f * 0.73f)
        val kx = -0.38f / boxLen
        val ky = 0.56f / boxLen
        val kz = 0.73f / boxLen

        val sharpKey = FloatArray(3)
        val roughKey = FloatArray(3)
        val opposite = FloatArray(3)
        AnatomyLighting.sampleStudioRadiance(kx, ky, kz, roughness = 0f, out = sharpKey)
        AnatomyLighting.sampleStudioRadiance(kx, ky, kz, roughness = 1f, out = roughKey)
        AnatomyLighting.sampleStudioRadiance(-kx, -ky, -kz, roughness = 0f, out = opposite)

        for (c in 0 until 3) {
            assertTrue("HDR radiance must be finite and positive", sharpKey[c].isFinite() && sharpKey[c] > 0f)
            assertTrue("Softbox direction must exceed opposite hemisphere", sharpKey[c] > opposite[c] * 3f)
            assertTrue("Mip roughness = 1 must soften peak hotspot", sharpKey[c] > roughKey[c] * 2f)
        }
    }

    @Test
    fun computeStudioIrradianceSh_isFiniteAndNonNegativeAcrossAllAxes() {
        val sh = AnatomyLighting.computeStudioIrradianceSh(size = 16)
        assertEquals(27, sh.size)
        for (value in sh) {
            assertTrue("All SH coefficients must be finite", value.isFinite())
        }
        // Band-0 mean ambient irradiance must be well above zero for all RGB channels.
        for (c in 0 until 3) {
            assertTrue("Band-0 irradiance[$c] too low: ${sh[c]}", sh[c] > 0.10f)
        }

        // Reconstruct Filament's 3-band irradiance E(n) along all 6 cardinal axes.
        val dirs = listOf(
            floatArrayOf(1f, 0f, 0f),
            floatArrayOf(-1f, 0f, 0f),
            floatArrayOf(0f, 1f, 0f),
            floatArrayOf(0f, -1f, 0f),
            floatArrayOf(0f, 0f, 1f),
            floatArrayOf(0f, 0f, -1f),
        )
        for (n in dirs) {
            val nx = n[0]
            val ny = n[1]
            val nz = n[2]
            for (c in 0 until 3) {
                val e = sh[0 * 3 + c] +
                    sh[1 * 3 + c] * ny +
                    sh[2 * 3 + c] * nz +
                    sh[3 * 3 + c] * nx +
                    sh[4 * 3 + c] * (ny * nx) +
                    sh[5 * 3 + c] * (ny * nz) +
                    sh[6 * 3 + c] * (3f * nz * nz - 1f) +
                    sh[7 * 3 + c] * (nz * nx) +
                    sh[8 * 3 + c] * (nx * nx - ny * ny)
                assertTrue("Reconstructed irradiance must be non-negative ($e)", e > 0f)
            }
        }
    }
}
