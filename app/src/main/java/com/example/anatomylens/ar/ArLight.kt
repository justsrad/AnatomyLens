package com.example.anatomylens.ar

/**
 * One frame's Environmental HDR light estimate, copied so another thread (the Filament
 * renderer) can read it while ARCore moves on. Same meaning as the fields of [ArCamera].
 */
class ArLight(
    /** Unit vector towards the main light, renderer space (x right, y down, z away). */
    val keyDir: FloatArray,
    /** Linear HDR colour of the main light. */
    val keyColor: FloatArray,
    /** 9 RGB irradiance coefficients in ARCore world space (see [ArCamera.ambientSh]). */
    val ambientSh: FloatArray,
    /** Column-major 3x3: renderer-space direction -> ARCore world space. */
    val worldFromView: FloatArray,
)

/**
 * ARCore's HDR picture of the surroundings as a cubemap, in ARCore world space: six square
 * faces (+X, -X, +Y, -Y, +Z, -Z), rows top to bottom, linear RGB floats.
 */
class ArCubeMap(val size: Int, val rgb: FloatArray)
