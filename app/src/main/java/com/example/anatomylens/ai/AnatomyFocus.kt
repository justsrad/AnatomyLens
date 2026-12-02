package com.example.anatomylens.ai

import android.content.Context
import android.util.Log
import androidx.compose.ui.geometry.Offset
import com.example.anatomylens.ar.Rig
import com.example.anatomylens.ar.SkeletonBuilder
import com.example.anatomylens.ar.Vec3
import com.example.anatomylens.ar.spun
import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.BodyView
import com.example.anatomylens.model.Layer
import com.example.anatomylens.model.Side
import com.example.anatomylens.ui.ManualPlacement
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max

/**
 * Spatial metadata for one anatomical structure from `assets/anatomy/model.json` and `model.bin`.
 *
 * Stores the primary rig segment that owns the structure, its centroid and bounding extent in
 * that segment's local coordinate frame, and a reliable outward direction vector used to spin the
 * 3D model so the structure faces the camera.
 */
data class AnatomyStructureEntry(
    val id: Int,
    val name: String,
    val layer: Layer,
    val primarySegment: Int,
    val bodyPart: BodyPart,
    val localCenter: Vec3,
    val localSpan: Float,
    val outwardDir: Vec3,
)

/**
 * Complete camera/rig/layer target computed for focusing on a structure or body region.
 *
 * Applied by [com.example.anatomylens.ui.AnatomyScreen] to smoothly zoom, rotate, center, and
 * highlight the requested anatomy in 3D Filament manual mode.
 */
data class AnatomyFocusState(
    val bodyPart: BodyPart,
    val structureId: Int,
    val label: String,
    val placement: ManualPlacement,
    val spin: Float,
    val tilt: Float,
    val showBones: Boolean,
    val showMuscles: Boolean,
    val showTendons: Boolean,
)

/**
 * Result of resolving a natural-language user question against the local structure index.
 */
data class ResolvedAnatomyTarget(
    val bodyPart: BodyPart,
    val primary: AnatomyStructureEntry?,
    val related: List<AnatomyStructureEntry> = emptyList(),
)

/**
 * Maps a skinning rig segment index (defined in [Rig]) to the user-facing [BodyPart] region.
 */
fun segToBodyPart(seg: Int): BodyPart = when (seg) {
    Rig.TORSO, Rig.TORSO_MID -> BodyPart.TORSO
    Rig.UPPER_ARM -> BodyPart.UPPER_ARM
    Rig.FOREARM -> BodyPart.FOREARM
    in Rig.PALM..(Rig.LITTLE + 2) -> BodyPart.HAND
    Rig.THIGH -> BodyPart.THIGH
    Rig.CALF -> BodyPart.CALF
    Rig.FOOT -> BodyPart.FOOT
    else -> BodyPart.FOREARM
}

/**
 * Holds all indexed anatomical structures from the 3D mesh asset and provides fast lookup
 * and compact catalog serialization for Gemini prompts.
 */
class AnatomySpatialIndex(
    val entries: List<AnatomyStructureEntry>,
) {
    private val byId: Map<Int, AnatomyStructureEntry> = entries.associateBy { it.id }

    /** Looks up an indexed structure by its numeric `model.json` ID, or returns null. */
    fun findById(id: Int): AnatomyStructureEntry? = byId[id]

    /**
     * Serializes every named structure into a compact `id:name|...` string (~6.2 KB) suitable
     * for inclusion in Gemini's `system_instruction` so the model always picks valid IDs.
     */
    fun compactCatalogForPrompt(): String = entries
        .asSequence()
        .filter { it.name.isNotEmpty() }
        .joinToString("|") { "${it.id}:${it.name}" }

    companion object {
        private const val TAG = "AnatomySpatialIndex"
        private const val CACHE_FILE = "anatomy_spatial_v1.bin"
        private const val CACHE_MAGIC = 0x41534931 // "ASI1"
        private const val ALM2_HEADER_BYTES = 12
        private const val SRC_VERTEX_STRIDE = 44

        /** Word-boundary regex for removing side words ("right"/"left") from mirrored mesh names. */
        private val SIDE_WORD = Regex("\\b(right|left)\\b", RegexOption.IGNORE_CASE)
        private val MULTI_SPACE = Regex("\\s+")

        /**
         * Loads the spatial index on a background thread. Reads from an app-private binary cache
         * when available; otherwise scans `anatomy/model.json` and `anatomy/model.bin` once and
         * writes the cache for sub-millisecond subsequent launches.
         */
        fun load(context: Context): AnatomySpatialIndex {
            val cache = File(context.filesDir, CACHE_FILE)
            readCache(cache)?.let { return AnatomySpatialIndex(it) }

            val entries = buildFromAssets(context)
            writeCache(cache, entries)
            return AnatomySpatialIndex(entries)
        }

        /** Reads previously computed structure bounds from the binary cache file, if valid. */
        private fun readCache(file: File): List<AnatomyStructureEntry>? {
            if (!file.isFile || file.length() < 8L) return null
            return try {
                DataInputStream(file.inputStream().buffered()).use { input ->
                    if (input.readInt() != CACHE_MAGIC) return null
                    val count = input.readInt()
                    if (count <= 0 || count > 2000) return null
                    List(count) {
                        val id = input.readInt()
                        val name = input.readUTF()
                        val layerOrd = input.readInt().coerceIn(0, Layer.entries.lastIndex)
                        val seg = input.readInt().coerceIn(0, Rig.COUNT - 1)
                        val cx = input.readFloat()
                        val cy = input.readFloat()
                        val cz = input.readFloat()
                        val span = input.readFloat()
                        val ox = input.readFloat()
                        val oy = input.readFloat()
                        val oz = input.readFloat()
                        AnatomyStructureEntry(
                            id = id,
                            name = name,
                            layer = Layer.entries[layerOrd],
                            primarySegment = seg,
                            bodyPart = segToBodyPart(seg),
                            localCenter = Vec3(cx, cy, cz),
                            localSpan = span,
                            outwardDir = Vec3(ox, oy, oz),
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read spatial index cache, rebuilding", e)
                null
            }
        }

        /** Persists computed structure bounds to app-private storage. */
        private fun writeCache(file: File, entries: List<AnatomyStructureEntry>) {
            try {
                DataOutputStream(file.outputStream().buffered()).use { out ->
                    out.writeInt(CACHE_MAGIC)
                    out.writeInt(entries.size)
                    for (e in entries) {
                        out.writeInt(e.id)
                        out.writeUTF(e.name)
                        out.writeInt(e.layer.ordinal)
                        out.writeInt(e.primarySegment)
                        out.writeFloat(e.localCenter.x)
                        out.writeFloat(e.localCenter.y)
                        out.writeFloat(e.localCenter.z)
                        out.writeFloat(e.localSpan)
                        out.writeFloat(e.outwardDir.x)
                        out.writeFloat(e.outwardDir.y)
                        out.writeFloat(e.outwardDir.z)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write spatial index cache", e)
            }
        }

        /**
         * Parses `anatomy/model.json` and performs two sequential passes over `anatomy/model.bin`
         * to compute each structure's primary segment, local centroid, bounding span, and outward
         * normal direction.
         */
        private fun buildFromAssets(context: Context): List<AnatomyStructureEntry> {
            val assets = context.applicationContext.assets
            val meta = JSONObject(assets.open("anatomy/model.json").bufferedReader().use { it.readText() })
            val structArr = meta.getJSONArray("structures")
            val structCount = structArr.length()

            // Parse curated surface labels (used as outward directions when matched to a structure).
            val labelNormals = ArrayList<Triple<String, Int, Vec3>>()
            val labelsArr = meta.optJSONArray("labels")
            if (labelsArr != null) {
                for (i in 0 until labelsArr.length()) {
                    val obj = labelsArr.getJSONObject(i)
                    val nArr = obj.getJSONArray("normal")
                    labelNormals += Triple(
                        obj.getString("name").lowercase().trim(),
                        obj.getInt("seg"),
                        Vec3(nArr.getDouble(0).toFloat(), nArr.getDouble(1).toFloat(), nArr.getDouble(2).toFloat()),
                    )
                }
            }

            // Read ALM2 binary vertex buffer.
            val binBytes = assets.open("anatomy/model.bin").use { it.readBytes() }
            val buf = ByteBuffer.wrap(binBytes).order(ByteOrder.LITTLE_ENDIAN)
            require(binBytes.size >= ALM2_HEADER_BYTES && String(binBytes, 0, 4, Charsets.US_ASCII) == "ALM2") {
                "model.bin: invalid ALM2 header"
            }
            val nVerts = buf.getInt(4)

            // Pass 1: count vertices per (structureId, segment) to pick each structure's primary segment.
            val segCounts = Array(structCount) { IntArray(Rig.COUNT) }
            for (i in 0 until nVerts) {
                val o = ALM2_HEADER_BYTES + i * SRC_VERTEX_STRIDE
                val seg = binBytes[o + 31].toInt() and 0xff
                val sid = buf.getShort(o + 42).toInt() and 0xffff
                if (sid < structCount && seg < Rig.COUNT) {
                    segCounts[sid][seg]++
                }
            }

            val primarySeg = IntArray(structCount) { sid ->
                var bestSeg = 0
                var bestCount = -1
                val counts = segCounts[sid]
                for (s in 0 until Rig.COUNT) {
                    if (counts[s] > bestCount) {
                        bestCount = counts[s]
                        bestSeg = s
                    }
                }
                bestSeg
            }

            // Pass 2: compute local centroid and bounding box within each structure's primary segment.
            val sumX = FloatArray(structCount)
            val sumY = FloatArray(structCount)
            val sumZ = FloatArray(structCount)
            val vCount = IntArray(structCount)
            val minX = FloatArray(structCount) { Float.POSITIVE_INFINITY }
            val minY = FloatArray(structCount) { Float.POSITIVE_INFINITY }
            val minZ = FloatArray(structCount) { Float.POSITIVE_INFINITY }
            val maxX = FloatArray(structCount) { Float.NEGATIVE_INFINITY }
            val maxY = FloatArray(structCount) { Float.NEGATIVE_INFINITY }
            val maxZ = FloatArray(structCount) { Float.NEGATIVE_INFINITY }

            for (i in 0 until nVerts) {
                val o = ALM2_HEADER_BYTES + i * SRC_VERTEX_STRIDE
                val seg = binBytes[o + 31].toInt() and 0xff
                val sid = buf.getShort(o + 42).toInt() and 0xffff
                if (sid >= structCount || seg != primarySeg[sid]) continue

                val px = buf.getFloat(o)
                val py = buf.getFloat(o + 4)
                val pz = buf.getFloat(o + 8)
                sumX[sid] += px
                sumY[sid] += py
                sumZ[sid] += pz
                vCount[sid]++
                if (px < minX[sid]) minX[sid] = px
                if (py < minY[sid]) minY[sid] = py
                if (pz < minZ[sid]) minZ[sid] = pz
                if (px > maxX[sid]) maxX[sid] = px
                if (py > maxY[sid]) maxY[sid] = py
                if (pz > maxZ[sid]) maxZ[sid] = pz
            }

            return List(structCount) { idx ->
                val obj = structArr.getJSONObject(idx)
                val sid = obj.optInt("id", idx)
                val cleanName = obj.getString("name")
                    .replace(SIDE_WORD, " ")
                    .replace(MULTI_SPACE, " ")
                    .trim()
                    .replaceFirstChar { it.uppercase() }
                val layer = when (obj.optInt("kind", 1)) {
                    0 -> Layer.BONE
                    2 -> Layer.TENDON
                    else -> Layer.MUSCLE
                }
                val seg = primarySeg[idx]
                val count = vCount[idx]
                val center = if (count > 0) {
                    Vec3(sumX[idx] / count, sumY[idx] / count, sumZ[idx] / count)
                } else {
                    Vec3(0.5f, 0f, 0f)
                }
                val span = if (count > 0) {
                    max(maxX[idx] - minX[idx], max(maxY[idx] - minY[idx], maxZ[idx] - minZ[idx]))
                        .coerceAtLeast(0.08f)
                } else {
                    0.4f
                }

                // Prefer curated label normal (because averaging closed-mesh vertex normals cancels
                // front/back faces to near zero); fall back to radial centroid offset (0, cy, cz).
                val lowerName = cleanName.lowercase()
                val matchedLabel = if (lowerName.isNotEmpty()) {
                    labelNormals.firstOrNull { (lblName, lblSeg, _) ->
                        lblSeg == seg && (lowerName.contains(lblName) || lblName.contains(lowerName))
                    }
                } else {
                    null
                }
                val outward = matchedLabel?.third ?: Vec3(0f, center.y, center.z)

                AnatomyStructureEntry(
                    id = sid,
                    name = cleanName,
                    layer = layer,
                    primarySegment = seg,
                    bodyPart = segToBodyPart(seg),
                    localCenter = center,
                    localSpan = span,
                    outwardDir = outward,
                )
            }
        }
    }
}

/**
 * Resolves natural-language anatomy questions (including common layperson terms and region names)
 * to concrete [AnatomyStructureEntry] and [BodyPart] targets without network latency.
 *
 * Pure Kotlin over an [AnatomyStructureEntry] list so it is straightforward to unit test on JVM.
 */
class AnatomyTargetResolver(
    private val entries: List<AnatomyStructureEntry>,
) {
    private val namedEntries = entries.filter { it.name.isNotEmpty() }

    /**
     * Resolves a user question or Gemini target hint into a [ResolvedAnatomyTarget], or returns
     * null if no anatomical structure or body region is mentioned.
     */
    fun resolveFromText(query: String): ResolvedAnatomyTarget? {
        val norm = normalize(query)
        if (norm.isEmpty()) return null

        // 1. Check curated multi-word and common layperson synonyms (ordered specific-first).
        val synonymMatch = matchSynonym(norm)
        if (synonymMatch != null) {
            val related = findRelated(synonymMatch, norm)
            return ResolvedAnatomyTarget(synonymMatch.bodyPart, synonymMatch, related)
        }

        // 2. Score named catalog entries by exact phrase hit and token overlap.
        val queryTokens = norm.split(' ').filter { it.length >= 3 }.toSet()
        var bestEntry: AnatomyStructureEntry? = null
        var bestScore = 0

        for (entry in namedEntries) {
            val entryNorm = normalize(entry.name)
            var score = 0
            if (norm.contains(entryNorm)) {
                // Strong preference for full canonical structure name matches.
                score = 100 + entryNorm.length
            } else {
                val entryTokens = entryNorm.split(' ').filter { it.length >= 3 && it !in STOP_WORDS }
                if (entryTokens.isNotEmpty()) {
                    val matched = entryTokens.count { token ->
                        queryTokens.any { qt -> qt == token || (token.length >= 5 && qt.startsWith(token)) }
                    }
                    // Require at least one distinctive token (or 2+ for multi-word names).
                    if (matched == entryTokens.size) {
                        score = 60 + matched * 10
                    } else if (matched >= 2) {
                        score = 30 + matched * 10
                    } else if (matched == 1 && entryTokens.size == 1) {
                        score = 50 + entryNorm.length
                    }
                }
            }
            if (score > bestScore) {
                bestScore = score
                bestEntry = entry
            }
        }

        if (bestEntry != null) {
            val related = findRelated(bestEntry, norm)
            return ResolvedAnatomyTarget(bestEntry.bodyPart, bestEntry, related)
        }

        // 3. Fall back to broad body region keywords (e.g., "forearm", "knee", "chest").
        for ((keyword, part) in REGION_KEYWORDS) {
            if (containsWord(norm, keyword)) {
                val regionSamples = namedEntries.filter { it.bodyPart == part }.take(4)
                return ResolvedAnatomyTarget(part, primary = null, related = regionSamples)
            }
        }

        return null
    }

    /** Finds up to 4 related structures in the same body region for quick-jump chips. */
    fun findRelated(primary: AnatomyStructureEntry, normalizedQuery: String = ""): List<AnatomyStructureEntry> {
        // Group family words (e.g., biceps, triceps, gastrocnemius, deltoid, pectoralis).
        val familyWord = normalize(primary.name)
            .split(' ')
            .lastOrNull { it.length >= 5 && it !in STOP_WORDS }
        val sameFamily = if (familyWord != null) {
            namedEntries.filter {
                it.id != primary.id && it.bodyPart == primary.bodyPart && normalize(it.name).contains(familyWord)
            }
        } else {
            emptyList()
        }

        val sameSegment = namedEntries.filter {
            it.id != primary.id && it.primarySegment == primary.primarySegment && it !in sameFamily
        }

        val queryBoosted = if (normalizedQuery.isNotEmpty()) {
            sameSegment.sortedByDescending { entry ->
                if (normalizedQuery.contains(normalize(entry.name))) 1 else 0
            }
        } else {
            sameSegment
        }

        return (sameFamily + queryBoosted).distinctBy { it.id }.take(4)
    }

    /** Matches common clinical/layperson terms to canonical catalog structures. */
    private fun matchSynonym(norm: String): AnatomyStructureEntry? {
        for ((phrase, targetSubstring) in SYNONYMS) {
            if (!containsWord(norm, phrase)) continue
            val hit = namedEntries.firstOrNull { normalize(it.name).contains(targetSubstring) }
            if (hit != null) return hit
        }
        return null
    }

    companion object {
        private val NON_ALNUM = Regex("[^a-z0-9]+")
        private val STOP_WORDS = setOf(
            "part", "head", "long", "short", "medial", "lateral", "anterior", "posterior",
            "superior", "inferior", "major", "minor", "superficial", "deep", "muscle", "bone",
            "tendon", "ligament", "hand", "foot", "finger", "toe", "first", "second", "third",
            "fourth", "fifth", "proximal", "middle", "distal",
        )

        /** Synonym entries: (user phrase, canonical name substring). */
        private val SYNONYMS = listOf(
            // Disambiguate leg biceps vs arm biceps before generic "biceps".
            "biceps femoris" to "long head of biceps femoris",
            "hamstring" to "long head of biceps femoris",
            "hamstrings" to "long head of biceps femoris",
            "biceps" to "long head of biceps brachii",
            "bicep" to "long head of biceps brachii",
            "triceps" to "long head of triceps brachii",
            "tricep" to "long head of triceps brachii",
            "achilles" to "calcaneal tendon",
            "heel cord" to "calcaneal tendon",
            "kneecap" to "patella",
            "collarbone" to "clavicle",
            "collar bone" to "clavicle",
            "shoulder blade" to "scapula",
            "breastbone" to "sternum",
            "thigh bone" to "femur",
            "thighbone" to "femur",
            "shin bone" to "tibia",
            "shinbone" to "tibia",
            "shin" to "tibialis anterior",
            "calf muscle" to "lateral head of gastrocnemius",
            "funny bone" to "humerus",
            "upper arm bone" to "humerus",
            "quadriceps" to "rectus femoris",
            "quads" to "rectus femoris",
            "quad" to "rectus femoris",
            "rotator cuff" to "infraspinatus",
            "supraspinatus" to "supraspinatus",
            "deltoid" to "acromial part of deltoid",
            "delts" to "acromial part of deltoid",
            "shoulder muscle" to "acromial part of deltoid",
            "pectoralis" to "sternocostal part of pectoralis major",
            "pecs" to "sternocostal part of pectoralis major",
            "chest muscle" to "sternocostal part of pectoralis major",
            "rectus abdominis" to "external oblique",
            "six pack" to "external oblique",
            "abs" to "external oblique",
            "oblique" to "external oblique",
            "glutes" to "gluteus maximus",
            "glute" to "gluteus maximus",
            "buttock" to "gluteus maximus",
            "it band" to "iliotibial tract",
            "iliotibial" to "iliotibial tract",
            "tailbone" to "sacrum",
            "foosh" to "scaphoid",
            "wrist bone" to "scaphoid",
            "heel bone" to "calcaneus",
            "lats" to "latissimus dorsi",
            "latissimus" to "latissimus dorsi",
            "traps" to "transverse part of trapezius",
            "trapezius" to "transverse part of trapezius",
        )

        /** Broad region keyword fallbacks mapped to [BodyPart]. */
        private val REGION_KEYWORDS = listOf(
            "upper arm" to BodyPart.UPPER_ARM,
            "shoulder" to BodyPart.UPPER_ARM,
            "forearm" to BodyPart.FOREARM,
            "elbow" to BodyPart.FOREARM,
            "wrist" to BodyPart.HAND,
            "hand" to BodyPart.HAND,
            "palm" to BodyPart.HAND,
            "finger" to BodyPart.HAND,
            "thumb" to BodyPart.HAND,
            "thigh" to BodyPart.THIGH,
            "hip" to BodyPart.THIGH,
            "knee" to BodyPart.THIGH,
            "calf" to BodyPart.CALF,
            "ankle" to BodyPart.CALF,
            "foot" to BodyPart.FOOT,
            "heel" to BodyPart.FOOT,
            "toe" to BodyPart.FOOT,
            "torso" to BodyPart.TORSO,
            "chest" to BodyPart.TORSO,
            "back" to BodyPart.TORSO,
            "spine" to BodyPart.TORSO,
            "rib" to BodyPart.TORSO,
            "pelvis" to BodyPart.TORSO,
            "abdomen" to BodyPart.TORSO,
        )

        private fun normalize(text: String): String =
            text.lowercase().replace(NON_ALNUM, " ").trim()

        private fun containsWord(haystack: String, needle: String): Boolean {
            if (haystack == needle) return true
            val idx = haystack.indexOf(needle)
            if (idx < 0) return false
            val beforeOk = idx == 0 || haystack[idx - 1] == ' '
            val end = idx + needle.length
            val afterOk = end == haystack.length || haystack[end] == ' '
            return beforeOk && afterOk
        }
    }
}

/**
 * Computes the exact 3D manual-mode placement, zoom level, axial spin rotation, and tissue layer
 * visibility needed to frame an anatomical structure cleanly in the upper viewport above the
 * Gemini chat sheet.
 */
object AnatomyFocusCalculator {
    private const val PI_F = Math.PI.toFloat()

    /**
     * Computes an [AnatomyFocusState] for either a specific [entry] or a whole [bodyPart].
     *
     * Uses forward kinematics through [ManualPlacement.toPart], [SkeletonBuilder.fromParts], and
     * [Skeleton3D.spun] so that [entry]'s 3D centroid lands directly on
     * `(targetCenterX * viewWidth, targetCenterY * viewHeight)`.
     */
    fun computeFocus(
        entry: AnatomyStructureEntry?,
        bodyPart: BodyPart = entry?.bodyPart ?: BodyPart.UPPER_ARM,
        viewWidth: Float = 1080f,
        viewHeight: Float = 2400f,
        targetCenterX: Float = 0.5f,
        targetCenterY: Float = 0.27f,
    ): AnatomyFocusState {
        val part = entry?.bodyPart ?: bodyPart

        // Natural upright anatomical pose on screen: limbs hang downward from proximal (top)
        // to distal (bottom) by rotating PI relative to ManualPlacement's default upward-pointing
        // angle; torso, hand, and foot already point naturally at angle = 0.
        val angle = when (part) {
            BodyPart.UPPER_ARM, BodyPart.FOREARM, BodyPart.THIGH, BodyPart.CALF -> PI_F
            BodyPart.TORSO, BodyPart.HAND, BodyPart.FOOT -> 0f
        }

        // Compute axial spin about the part's long axis so the structure's outward normal faces
        // the viewer (-z in view space, which corresponds to +w in SegmentPose).
        val spin = if (entry == null) {
            0f
        } else {
            val ry = entry.outwardDir.y
            val rz = entry.outwardDir.z
            when (part) {
                BodyPart.TORSO -> {
                    if (rz >= -0.015f) {
                        // Anterior torso: gentle turn toward lateral side so ribs/pectorals stay legible.
                        (-ry * 1.1f).coerceIn(-0.45f, 0.45f)
                    } else {
                        // Posterior torso (spine, scapula, trapezius, gluteus): rotate 180° to show back.
                        PI_F + (ry * 1.1f).coerceIn(-0.45f, 0.45f)
                    }
                }
                BodyPart.HAND, BodyPart.FOOT -> {
                    // Keep hand/foot flat so palmar vs dorsal surface is clean and recognizable.
                    if (rz >= -0.02f) 0f else PI_F
                }
                BodyPart.UPPER_ARM, BodyPart.FOREARM, BodyPart.THIGH, BodyPart.CALF -> {
                    // For cylindrical limbs, rotate around the long axis u by atan2(-ry, rz)
                    // so vector (0, ry, rz) turns onto (0, 0, +w) facing the camera.
                    if (hypot(ry, rz) > 0.025f) atan2(-ry, rz) else 0f
                }
            }
        }

        // Compute zoom scale (fraction of view height) inversely proportional to structure span.
        val length = when {
            entry == null -> 0.38f
            entry.primarySegment in Rig.THUMB..(Rig.LITTLE + 2) -> 0.78f
            entry.primarySegment == Rig.PALM -> 0.64f
            else -> (0.30f / entry.localSpan.coerceIn(0.24f, 0.85f)).coerceIn(0.40f, 1.10f)
        }

        // Forward-kinematics centering: place a reference pose at (0.5, 0.5), transform the
        // structure's localCenter into view pixels, and shift the placement center so the target
        // structure sits exactly at (targetCenterX, targetCenterY).
        val center = if (entry != null && viewWidth > 1f && viewHeight > 1f) {
            val refPlacement = ManualPlacement(center = Offset(0.5f, 0.5f), length = length, angle = angle)
            val refPart = refPlacement.toPart(part, Side.RIGHT, BodyView.FRONT, viewWidth, viewHeight)
            val flatSkeleton = SkeletonBuilder.fromParts(listOf(refPart))
            val spunSkeleton = if (spin == 0f) {
                flatSkeleton
            } else {
                val f = refPart.frame
                val mid = (f.start + f.end) / 2f
                val u = (f.end - f.start) / f.length.coerceAtLeast(1f)
                flatSkeleton.spun(Vec3(mid.x, mid.y, 0f), Vec3(u.x, u.y, 0f), spin, 0f)
            }
            val pose = spunSkeleton.right[entry.primarySegment] ?: spunSkeleton.right[Rig.TORSO]
            if (pose != null) {
                val worldPt = pose.point(entry.localCenter)
                val dx = (targetCenterX * viewWidth - worldPt.x) / viewWidth
                val dy = (targetCenterY * viewHeight - worldPt.y) / viewHeight
                Offset((0.5f + dx).coerceIn(-0.5f, 1.5f), (0.5f + dy).coerceIn(-0.5f, 1.5f))
            } else {
                Offset(targetCenterX, targetCenterY)
            }
        } else {
            Offset(targetCenterX, targetCenterY)
        }

        // Adjust visible tissue layers so opaque outer muscles never hide an asked-about bone
        // or deep interosseous membrane.
        val (showBones, showMuscles, showTendons) = when (entry?.layer) {
            Layer.BONE -> Triple(true, false, false)
            Layer.TENDON -> {
                val deepMembrane = entry.name.contains("interosseous membrane", ignoreCase = true)
                Triple(true, !deepMembrane, true)
            }
            else -> Triple(true, true, true)
        }

        return AnatomyFocusState(
            bodyPart = part,
            structureId = entry?.id ?: -1,
            label = entry?.name?.takeIf { it.isNotEmpty() } ?: part.label,
            placement = ManualPlacement(center = center, length = length, angle = angle),
            spin = spin,
            tilt = 0f,
            showBones = showBones,
            showMuscles = showMuscles,
            showTendons = showTendons,
        )
    }
}
