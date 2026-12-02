package com.example.anatomylens.render.filament

import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.Scene
import kotlin.math.PI
import kotlin.math.sqrt

/**
 * The light on the anatomy, atlas style: one white directional key light fixed to the camera,
 * from over the viewer's left shoulder, and a flat ambient fill. Nothing else: no fill light,
 * no image-based light, no shadows, so the anatomy looks the same in every room and every pose.
 *
 * The camera is fixed in Filament's world (an orthographic view down -z, see FilamentAnatomy),
 * so a constant world-space direction is a camera-attached light.
 *
 * Levels, with the camera's exposure at 1 and no tone mapping: a surface facing the key light
 * gets [KEY_LEVEL] of its base colour from it, every surface gets [AMBIENT] of its base colour
 * from the fill, so a white surface facing the light comes out at 1.0.
 */
internal class AnatomyLighting(private val engine: Engine, private val scene: Scene) {
    private val key = EntityManager.get().create()
    private val ambient: IndirectLight

    init {
        val (dx, dy, dz) = normalized(KEY_DIRECTION)
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(1f, 1f, 1f)
            // Filament's Lambert term divides by pi, so pi * level lights a facing surface at level.
            .intensity((PI * KEY_LEVEL).toFloat())
            .direction(dx, dy, dz)
            .castShadows(false)
            .build(engine, key)
        scene.addEntity(key)
        // Flat ambient: one (band 0) spherical-harmonic coefficient is a constant irradiance.
        // No reflection cubemap, so there is no specular environment either.
        ambient = IndirectLight.Builder()
            .irradiance(1, floatArrayOf(AMBIENT, AMBIENT, AMBIENT))
            .intensity(1f)
            .build(engine)
        scene.indirectLight = ambient
    }

    fun destroy() {
        scene.indirectLight = null
        engine.destroyIndirectLight(ambient)
        scene.remove(key)
        engine.destroyEntity(key)
        EntityManager.get().destroy(key)
    }

    companion object {
        /** Share of the base colour a surface facing the key light gets from it. */
        const val KEY_LEVEL = 0.7f
        /** Share of the base colour every surface gets from the flat ambient fill. */
        const val AMBIENT = 0.3f
        /**
         * The direction the key light travels, in Filament's world (x right, y up, z towards the
         * viewer): rightwards, downwards and away, i.e. from over the viewer's left shoulder.
         */
        private val KEY_DIRECTION = floatArrayOf(0.35f, -0.55f, -0.75f)

        private fun normalized(v: FloatArray): Triple<Float, Float, Float> {
            val l = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
            return Triple(v[0] / l, v[1] / l, v[2] / l)
        }
    }
}
