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
 * Physically based Filament material for living human muscle, dense collagen tendon/aponeurosis,
 * cortical/trabecular bone, and hyaline costal cartilage.
 *
 * Uses Filament's standard `LIT` model augmented with:
 * - **Plump convex fascicle profiles** + analytical surface normals + perimysial septa.
 * - **Per-pixel high-precision 3D procedural micro-detail** (Haversian bone pores, epimysial
 *   silver fascia, branching sub-epimysial micro-vessels, and collagen crimp shimmer) driven by
 *   rest-pose millimetre coordinates passed via `CUSTOM2`.
 * - **Dual-normal wet serous clear coat** (`clearCoatNormal` smoother than `normal` to mimic
 *   surface tension of living tissue fluid over bumpy muscle fibres).
 * - **Directional fibre anisotropy** (`anisotropy` along muscle/tendon fibres) and **colored
 *   vascular ambient occlusion** (creases deepen toward venous crimson rather than flat grey).
 * - **View-dependent subsurface blood glow** (`emissive` scaled by grazing `1 - NdV`).
 *
 * The material is compiled on-device with `filamat` on first launch and cached by [VERSION].
 * Bump [VERSION] whenever any shader string or builder flag changes.
 */
internal object AnatomyMaterial {
    private const val VERSION = 4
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
                // High precision varyings preserve sub-millimetre rest-pose coordinates in fragment.
                .variable(MaterialBuilder.Variable.CUSTOM0, "extra", MaterialBuilder.ParameterPrecision.HIGH)
                .variable(MaterialBuilder.Variable.CUSTOM1, "surface", MaterialBuilder.ParameterPrecision.HIGH)
                .variable(MaterialBuilder.Variable.CUSTOM2, "localPos", MaterialBuilder.ParameterPrecision.HIGH)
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

    /** Shared 3D value noise and ridged capillary noise in full `highp` precision. */
    private const val NOISE = """
        float hash13(highp vec3 p) {
            p = fract(p * 0.3183099 + 0.1);
            p *= 17.0;
            return fract(p.x * p.y * p.z * (p.x + p.y + p.z));
        }
        float valueNoise(highp vec3 x) {
            highp vec3 i = floor(x);
            highp vec3 f = fract(x);
            f = f * f * (3.0 - 2.0 * f);
            return mix(mix(mix(hash13(i), hash13(i + vec3(1.0, 0.0, 0.0)), f.x),
                           mix(hash13(i + vec3(0.0, 1.0, 0.0)), hash13(i + vec3(1.0, 1.0, 0.0)), f.x), f.y),
                       mix(mix(hash13(i + vec3(0.0, 0.0, 1.0)), hash13(i + vec3(1.0, 0.0, 1.0)), f.x),
                           mix(hash13(i + vec3(0.0, 1.0, 1.0)), hash13(i + vec3(1.0, 1.0, 1.0)), f.x), f.y), f.z);
        }
        // Ridged noise peaks sharply along thin meandering lines (ideal for sub-epimysial vessels).
        float ridgedNoise(highp vec3 x) {
            return 1.0 - abs(2.0 * valueNoise(x) - 1.0);
        }
    """

    /**
     * Evaluates macro-scale regional variations per vertex and forwards full-precision rest-pose
     * millimetre coordinates (`localPos`) so the fragment shader can resolve sub-mm pores,
     * vessels, and fascicles crisply at any zoom level.
     */
    private const val VERTEX = NOISE + """
        void materialVertex(inout MaterialVertexInputs material) {
            highp vec3 p = getPosition().xyz;   // rest pose, mm
            material.extra = getCustom0();
            material.surface = vec4(
                valueNoise(p * 0.085),
                valueNoise(p * 0.28),
                valueNoise(p * 0.042),
                valueNoise(p * 0.65)
            );
            material.localPos = vec4(p, 0.0);
        }
    """

    private const val FRAGMENT = NOISE + """
        /**
         * Plump convex cylindrical fascicle profile (`sqrt(sin^2 + eps)`) across `x` (mm) with
         * narrow dark connective clefts and exact analytical slope, anti-aliased via `fwidth`.
         */
        float fascicleBundles(highp float x, float warp, float freq, out float slope) {
            highp float a = x * freq + 1.8 * warp;
            float wobble = 1.45 * sin(a * 0.14);
            float ph = a + wobble;
            float s = sin(ph);
            float c = cos(ph);
            float arch = sqrt(s * s + 0.025);
            float normArch = clamp((arch - 0.158) / 0.854, 0.0, 1.0);
            float fade = clamp(1.0 - fwidth(a) * 0.55, 0.0, 1.0);
            slope = fade * (s * c / arch) * freq * (1.0 + 0.203 * cos(a * 0.14));
            return mix(0.58, normArch, fade);
        }

        void material(inout MaterialInputs material) {
            float fibre = variable_extra.x;
            float ao = variable_extra.y;
            float tissue = variable_extra.z;
            float structure = variable_extra.w;
            highp vec3 p = variable_localPos.xyz;

            float patchy = variable_surface.x;      // macro perfusion / mineral variation
            float warp = variable_surface.y;        // organic fascicle waviness
            float fasciaPatch = variable_surface.z; // epimysial silver-skin sheet coverage
            float fineVar = variable_surface.w;     // medium-scale variation

            bool bone = tissue < 0.5;
            bool muscle = !bone && tissue < 1.5;
            float shown = bone ? materialParams.show.x : (muscle ? materialParams.show.y : materialParams.show.z);
            if (shown < 0.5) discard;

            vec3 rawCol = getColor().rgb;
            vec3 albedo = pow(rawCol, vec3(2.2));   // vertex colours are sRGB
            float nx = 0.0;
            float ny = 0.0;
            float roughness;
            float coat;
            float coatRoughness;
            float reflectance = 0.50;
            float anisotropy = 0.0;
            float cavity;
            vec3 sheen;
            float sheenRoughness = 0.45;
            vec3 sssGlow = vec3(0.0);

            if (!bone) {
                // Feather the myotendinous junction along fascicle clefts so collagen interdigitates
                // naturally into skeletal muscle bellies instead of cutting across triangles.
                float s1;
                float s2;
                float s3;
                float s4;
                float f1 = fascicleBundles(fibre, warp, 2.1, s1);
                float f2 = fascicleBundles(fibre, warp * 1.4, 6.4, s2);
                float fascicles = 0.68 * f1 + 0.32 * f2;
                float fascicleSlope = 0.68 * s1 + 0.32 * s2;

                float c1 = fascicleBundles(fibre, warp * 0.7, 5.2, s3);
                float c2 = fascicleBundles(fibre, warp * 1.1, 13.5, s4);
                float cords = 0.64 * c1 + 0.36 * c2;
                float cordSlope = 0.64 * s3 + 0.36 * s4;

                float k = clamp((tissue - 1.0) + (0.5 - f1) * 0.22 + (fineVar - 0.5) * 0.14, 0.0, 1.0);

                // Per-pixel fine cellular/collagen grain and branching sub-epimysial capillaries.
                float microGrain = valueNoise(p * 2.4);
                float vessel = pow(ridgedNoise(p * vec3(0.55, 0.55, 0.22) + vec3(warp * 0.3)), 7.0);
                float vesselFade = clamp(1.0 - fwidth(p.x * 0.55) * 0.8, 0.0, 1.0);
                vessel *= vesselFade;

                // Delicate pale pinkish-silver perimysial septa tucked inside deep fascicle clefts,
                // plus broader translucent epimysial fascia ("silver skin") sheets over muscle bellies.
                float septaFade = clamp(1.0 - fwidth(fibre * 2.1) * 0.7, 0.0, 1.0);
                float septa = smoothstep(0.24, 0.03, f1) * 0.48 * septaFade;
                float epimysium = smoothstep(0.56, 0.84, fasciaPatch + 0.16 * (fineVar - 0.5)) * 0.34;

                // Living skeletal muscle: arterial-to-venous crimson perfusion with deep clefts.
                vec3 muscleBase = albedo * vec3(0.78, 0.44, 0.40);
                vec3 muscleColor = muscleBase * mix(0.42, 1.08, fascicles) * mix(0.76, 1.14, patchy);
                muscleColor *= mix(1.0, 0.52, vessel * 0.65);
                muscleColor = mix(muscleColor, vec3(0.58, 0.30, 0.28), septa);
                muscleColor = mix(muscleColor, vec3(0.72, 0.56, 0.53), epimysium);

                // Dense collagen tendon & aponeurosis: warm pearly ivory with longitudinal crimp shimmer.
                float crimp = 0.5 + 0.5 * sin(dot(p, vec3(0.35, 0.35, 0.75)) * 1.9);
                float crimpFade = clamp(1.0 - fwidth(p.z * 1.9) * 0.7, 0.0, 1.0);
                float crimpMod = mix(0.95, 0.89 + 0.14 * crimp, crimpFade);
                vec3 tendonBase = mix(albedo, vec3(0.84, 0.80, 0.71), 0.58);
                vec3 tendonColor = tendonBase * mix(0.76, 1.06, cords) * crimpMod * mix(0.90, 1.06, patchy);
                // Subtle pinkish vascular blush where muscle fibres transition into tendon.
                float myoBlush = 4.0 * k * (1.0 - k);
                tendonColor = mix(tendonColor, vec3(0.68, 0.32, 0.28), myoBlush * 0.28);

                albedo = mix(muscleColor, tendonColor, k);
                nx = -mix(0.34 * fascicleSlope, 0.14 * cordSlope, k);
                ny = (microGrain - 0.5) * mix(0.14, 0.06, k);

                roughness = mix(0.38 + 0.14 * microGrain - 0.08 * epimysium, 0.28 + 0.09 * microGrain, k);
                coat = mix(0.86 + 0.10 * epimysium, 0.72, k);
                coatRoughness = mix(0.09 + 0.05 * microGrain, 0.12 + 0.04 * microGrain, k);
                anisotropy = mix(0.42, 0.70, k);
                sheen = mix(vec3(0.32, 0.04, 0.03), vec3(0.18, 0.15, 0.12), k);
                sheenRoughness = mix(0.46, 0.34, k);
                cavity = mix(mix(0.50, 1.0, fascicles), mix(0.78, 1.0, cords), k);
                sssGlow = mix(vec3(0.24, 0.020, 0.012), vec3(0.12, 0.08, 0.045), k);
            } else {
                // Distinguish hyaline costal cartilage (bluish tint in model.bin) from cortical bone.
                float cartilage = smoothstep(-0.02, 0.05, rawCol.b - rawCol.r);

                // Per-pixel Haversian osteon grain (elongated along limb axis) + nutrient micro-pores.
                float haversian = valueNoise(p * vec3(2.2, 2.2, 0.55));
                float pores = valueNoise(p * 3.8) * 0.65 + valueNoise(p * 8.5) * 0.35;
                float poreMask = smoothstep(0.38, 0.16, pores);
                float poreFade = clamp(1.0 - fwidth(p.x * 3.8) * 0.6, 0.0, 1.0);

                // Finite-difference micro-normal relief for bone pitting and trabecular texture.
                float eps = 0.25;
                float hx = valueNoise((p + vec3(eps, 0.0, 0.0)) * 3.8) - valueNoise((p - vec3(eps, 0.0, 0.0)) * 3.8);
                float hy = valueNoise((p + vec3(0.0, eps, 0.0)) * 3.8) - valueNoise((p - vec3(0.0, eps, 0.0)) * 3.8);

                // Living cortical bone: warm ivory ridges with subtle vascular marrow/periosteum warmth.
                vec3 boneColor = albedo * vec3(0.95, 0.87, 0.71);
                boneColor *= mix(0.74, 1.06, patchy) * mix(0.86, 1.04, haversian);
                boneColor = mix(boneColor, boneColor * vec3(0.76, 0.62, 0.50), poreMask * 0.45 * poreFade);
                boneColor = mix(boneColor * vec3(1.04, 0.90, 0.78), boneColor, smoothstep(0.15, 0.75, ao));

                // Hyaline costal cartilage: smooth, opalescent bluish-ivory with glossy perichondrium.
                vec3 cartilageColor = mix(albedo, vec3(0.68, 0.78, 0.83), 0.42) * mix(0.88, 1.06, patchy);

                albedo = mix(boneColor, cartilageColor, cartilage);
                float relief = (1.0 - cartilage) * poreFade;
                nx = -hx * 0.95 * relief;
                ny = -hy * 0.95 * relief;

                roughness = mix(0.54 + 0.18 * haversian, 0.24 + 0.07 * fineVar, cartilage);
                coat = mix(0.16, 0.70, cartilage);
                coatRoughness = mix(0.32, 0.12, cartilage);
                reflectance = mix(0.44, 0.52, cartilage);
                sheen = mix(vec3(0.06, 0.04, 0.03), vec3(0.14, 0.18, 0.22), cartilage);
                sheenRoughness = 0.40;
                cavity = mix(mix(0.72, 1.0, pores), 0.95, cartilage);
                sssGlow = mix(vec3(0.075, 0.036, 0.018), vec3(0.07, 0.11, 0.13), cartilage);
            }

            // Highlight selected structure with warm spotlight tint while preserving all surface micro-detail.
            bool isSelected = abs(structure - materialParams.selected) < 0.5;
            if (isSelected) {
                albedo *= materialParams.tint;
            }

            // Colored multi-scatter AO: blood-rich crevices darken to deep crimson instead of flat grey.
            float occ = clamp(ao * (0.62 + 0.38 * cavity), 0.0, 1.0);
            vec3 coloredAo = bone
                ? pow(vec3(occ), vec3(0.68, 0.86, 1.06))
                : pow(vec3(occ), vec3(0.58, 1.12, 1.26));
            albedo *= mix(vec3(0.42, 0.36, 0.34), vec3(1.0), coloredAo);

            // Base tissue normal + smoother serous wet-film clear-coat normal (liquid surface tension).
            material.normal = normalize(vec3(nx, ny, 1.0));
            material.clearCoatNormal = normalize(vec3(nx * 0.28, ny * 0.28, 1.0));
            prepareMaterial(material);

            material.baseColor = vec4(albedo, 1.0);
            material.metallic = 0.0;
            material.reflectance = reflectance;
            material.roughness = roughness;
            material.clearCoat = coat;
            material.clearCoatRoughness = coatRoughness;
            material.anisotropy = anisotropy;
            material.anisotropyDirection = vec3(0.0, 1.0, 0.0);
            material.sheenColor = sheen;
            material.sheenRoughness = sheenRoughness;
            material.ambientOcclusion = ao * cavity;

            // View-dependent subsurface scatter glow (and golden edge rim when selected).
            float NdV = clamp(dot(getWorldNormalVector(), getWorldViewVector()), 0.0, 1.0);
            float rimWrap = pow(1.0 - NdV, 2.2);
            vec3 emissiveGlow = sssGlow * (0.28 + 0.72 * rimWrap) * (0.35 + 0.65 * ao);
            if (isSelected) {
                emissiveGlow += vec3(0.28, 0.21, 0.05) * pow(1.0 - NdV, 2.5);
            }
            material.emissive = vec4(emissiveGlow, 0.0);
        }
    """
}
