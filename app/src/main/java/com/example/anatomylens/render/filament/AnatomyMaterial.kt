package com.example.anatomylens.render.filament

import android.content.Context
import android.util.Log
import com.google.android.filament.Engine
import com.google.android.filament.Material
import com.google.android.filament.filamat.MaterialBuilder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The physically based material for bone, muscle and tendon (Filament's standard "lit" model:
 * GGX specular, clear coat for the wet film on living tissue, sheen for light scattered at
 * grazing angles, ambient occlusion).
 *
 * There is no prebuilt .filamat: the material is compiled on the device with filamat the first
 * time and cached in the app's files, so it can't go out of step with the Filament runtime.
 * Bump [VERSION] whenever the shader code changes.
 *
 * Per-vertex inputs (see [AnatomyMeshData]): COLOR = sRGB base colour, CUSTOM0 = (coordinate
 * across the muscle fibres in mm, baked ambient occlusion, tissue 0 bone / 1 muscle / 2 tendon,
 * structure id). Parameters: `show` (bones, muscles, tendons: 1 = drawn), `selected` (structure
 * id to highlight, -1 = none) and `tint` (linear RGB multiplied over the selected structure's
 * base colour).
 */
internal object AnatomyMaterial {
    private const val VERSION = 3
    private const val TAG = "AnatomyMaterial"

    /** The compiled material package; slow the first time (seconds), so call it off the main thread. */
    fun packageBytes(context: Context): ByteArray {
        val cache = File(context.filesDir, "filament/anatomy_v${VERSION}_${FilamentRuntime.VERSION}.filamat")
        if (cache.isFile && cache.length() > 0) return cache.readBytes()
        val bytes = compile()
        try {
            cache.parentFile?.mkdirs()
            cache.writeBytes(bytes)
        } catch (e: Exception) {
            Log.w(TAG, "Could not cache the compiled material", e)
        }
        return bytes
    }

    /** Main (Filament) thread. */
    fun create(engine: Engine, bytes: ByteArray): Material {
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buffer.put(bytes).flip()
        return Material.Builder().payload(buffer, buffer.remaining()).build(engine)
    }

    private fun compile(): ByteArray {
        val start = System.nanoTime()
        try {
            System.loadLibrary("filamat-jni")   // normally loaded by MaterialBuilder itself; harmless twice
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "filamat-jni not loaded explicitly", e)
        }
        MaterialBuilder.init()
        try {
            val pkg = MaterialBuilder()
                .name("anatomy")
                .shading(MaterialBuilder.Shading.LIT)
                .require(MaterialBuilder.VertexAttribute.COLOR)
                .require(MaterialBuilder.VertexAttribute.CUSTOM0)
                .variable(MaterialBuilder.Variable.CUSTOM0, "extra")
                .variable(MaterialBuilder.Variable.CUSTOM1, "surface")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT3, "show")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT, "selected")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT3, "tint")
                .doubleSided(true)
                .specularAntiAliasing(true)
                .multiBounceAmbientOcclusion(true)
                .specularAmbientOcclusion(MaterialBuilder.SpecularAmbientOcclusion.SIMPLE)
                .materialVertex(VERTEX)
                .material(FRAGMENT)
                .platform(MaterialBuilder.Platform.MOBILE)
                .targetApi(MaterialBuilder.TargetApi.OPENGL)
                .optimization(MaterialBuilder.Optimization.PERFORMANCE)
                .build()
            check(pkg.isValid) { "The anatomy material did not compile (see logcat for the shader error)" }
            val buffer = pkg.buffer
            val out = ByteArray(buffer.remaining())
            buffer.get(out)
            Log.i(TAG, "Compiled the anatomy material in ${(System.nanoTime() - start) / 1_000_000} ms")
            return out
        } finally {
            MaterialBuilder.shutdown()
        }
    }

    private const val NOISE = """
        float hash13(vec3 p) {
            p = fract(p * 0.3183099 + 0.1);
            p *= 17.0;
            return fract(p.x * p.y * p.z * (p.x + p.y + p.z));
        }
        float valueNoise(vec3 x) {
            vec3 i = floor(x);
            vec3 f = fract(x);
            f = f * f * (3.0 - 2.0 * f);
            return mix(mix(mix(hash13(i), hash13(i + vec3(1.0, 0.0, 0.0)), f.x),
                           mix(hash13(i + vec3(0.0, 1.0, 0.0)), hash13(i + vec3(1.0, 1.0, 0.0)), f.x), f.y),
                       mix(mix(hash13(i + vec3(0.0, 0.0, 1.0)), hash13(i + vec3(1.0, 0.0, 1.0)), f.x),
                           mix(hash13(i + vec3(0.0, 1.0, 1.0)), hash13(i + vec3(1.0, 1.0, 1.0)), f.x), f.y), f.z);
        }
    """

    /**
     * The surface noise is evaluated per vertex, in the vertex shader's full precision: the
     * rest-pose position is in millimetres and too large for half floats in the fragment shader.
     */
    private const val VERTEX = NOISE + """
        void materialVertex(inout MaterialVertexInputs material) {
            highp vec3 p = getPosition().xyz;   // rest pose, mm
            material.extra = getCustom0();
            material.surface = vec4(valueNoise(p * 0.11), valueNoise(p * 1.4), valueNoise(p * 3.1), valueNoise(p * 0.045));
        }
    """

    private const val FRAGMENT = """
        // Stripes across the muscle fibres (x in mm) that fade out before they get finer than a
        // pixel; `slope` receives their derivative per mm, which tilts the normal.
        float fibreStripes(float x, float freq, out float slope) {
            float a = x * freq;
            float wobble = 1.7 * sin(a * 0.13);
            float fade = clamp(1.0 - fwidth(a) * 0.6, 0.0, 1.0);
            slope = fade * 0.5 * cos(a + wobble) * freq * (1.0 + 0.221 * cos(a * 0.13));
            return mix(0.5, 0.5 + 0.5 * sin(a + wobble), fade);
        }

        void material(inout MaterialInputs material) {
            float fibre = variable_extra.x;
            float ao = variable_extra.y;
            float tissue = variable_extra.z;
            float structure = variable_extra.w;
            float patchy = variable_surface.x;      // slow colour variation
            float grain = variable_surface.y;       // fine grain
            float pits = variable_surface.z;        // bone pitting
            bool bone = tissue < 0.5;
            bool muscle = !bone && tissue < 1.5;
            float shown = bone ? materialParams.show.x : (muscle ? materialParams.show.y : materialParams.show.z);
            if (shown < 0.5) discard;

            vec3 albedo = pow(getColor().rgb, vec3(2.2));   // vertex colours are sRGB
            float slope = 0.0;
            float roughness;
            float coat;
            float coatRoughness;
            float cavity;
            vec3 sheen;
            // The values below are the Blender (Cycles) materials of art/arm.blend, see tools/blender_arm.py.
            if (!bone) {
                // Muscle runs into tendon gradually: 0 = muscle, 1 = tendon.
                float k = clamp(tissue - 1.0, 0.0, 1.0);
                float s1;
                float s2;
                float s3;
                float fascicles = 0.6 * fibreStripes(fibre, 2.3, s1) + 0.4 * fibreStripes(fibre, 6.1, s2);
                float cords = fibreStripes(fibre, 5.0, s3);
                // Living skeletal muscle: deep red, darker in the grooves between fascicles, under
                // a wet film; here and there a thin pale sheet of fascia lies over the belly.
                float film = clamp((variable_surface.w - 0.55) * 2.2, 0.0, 1.0) * 0.35;
                vec3 muscleColor = albedo * vec3(0.62, 0.42, 0.40) * mix(0.45, 1.0, fascicles) * mix(0.7, 1.1, patchy);
                muscleColor = mix(muscleColor, vec3(0.80, 0.66, 0.62), film);
                // Tendon and aponeurosis: dense collagen, silvery white with a pearly sheen.
                vec3 tendonColor = mix(albedo, vec3(0.78, 0.76, 0.68), 0.3) * mix(0.80, 1.0, cords);
                albedo = mix(muscleColor, tendonColor, k);
                slope = mix(0.35 * (0.6 * s1 + 0.4 * s2), 0.12 * s3, k);
                roughness = mix(0.48 + 0.14 * grain, 0.34 + 0.10 * grain, k);
                coat = mix(0.55 + 0.4 * film, 0.55, k);
                coatRoughness = mix(0.28, 0.20, k);
                sheen = mix(vec3(0.22, 0.03, 0.02), vec3(0.10, 0.08, 0.06), k);
                cavity = mix(mix(0.55, 1.0, fascicles), mix(0.8, 1.0, cords), k);
            } else {
                // Bone: warm ivory, mottled and pitted, satin rather than glossy.
                albedo *= vec3(0.92, 0.84, 0.68) * mix(0.70, 1.0, patchy) * mix(0.85, 1.0, pits);
                roughness = 0.60 + 0.20 * grain;
                coat = 0.10;
                coatRoughness = 0.35;
                sheen = vec3(0.0);
                cavity = mix(0.8, 1.0, pits);
            }
            // Selection highlight: the tint colour multiplied over the selected structure.
            if (abs(structure - materialParams.selected) < 0.5) albedo *= materialParams.tint;
            // Ray-traced occlusion (tools/bake_ao.py): creases are a little darker in direct light
            // too, and get less ambient light.
            albedo *= 0.6 + 0.4 * ao;
            // Tangent space: x runs across the fibres (see AnatomyMeshData's tangents).
            material.normal = normalize(vec3(-slope, 0.0, 1.0));
            prepareMaterial(material);
            material.baseColor = vec4(albedo, 1.0);
            material.metallic = 0.0;
            material.reflectance = 0.5;             // 4 % at normal incidence, like water
            material.roughness = roughness;
            material.clearCoat = coat;
            material.clearCoatRoughness = coatRoughness;
            material.sheenColor = sheen;
            material.sheenRoughness = 0.5;
            material.ambientOcclusion = ao * cavity;
        }
    """
}
