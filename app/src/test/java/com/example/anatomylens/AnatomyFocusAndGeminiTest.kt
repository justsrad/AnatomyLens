package com.example.anatomylens

import com.example.anatomylens.ai.AiBackendSource
import com.example.anatomylens.ai.AnatomyFocusCalculator
import com.example.anatomylens.ai.AnatomyStructureEntry
import com.example.anatomylens.ai.AnatomyTargetResolver
import com.example.anatomylens.ai.GeminiResponseParser
import com.example.anatomylens.ar.Rig
import com.example.anatomylens.ar.SkeletonBuilder
import com.example.anatomylens.ar.Vec3
import com.example.anatomylens.ar.spun
import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.BodyView
import com.example.anatomylens.model.Layer
import com.example.anatomylens.model.Side
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos

/**
 * Unit tests for natural-language anatomy target resolution, 3D forward-kinematics centering
 * and spin math, and Gemini JSON / Nano response parsing.
 */
class AnatomyFocusAndGeminiTest {

    /** Sample catalog mirroring real segment assignments and coordinates from `model.json`. */
    private val sampleEntries = listOf(
        AnatomyStructureEntry(
            id = 11,
            name = "Lateral head of gastrocnemius",
            layer = Layer.MUSCLE,
            primarySegment = Rig.CALF,
            bodyPart = BodyPart.CALF,
            localCenter = Vec3(0.28f, 0.01f, -0.16f),
            localSpan = 0.58f,
            outwardDir = Vec3(0f, 0.01f, -0.16f),
        ),
        AnatomyStructureEntry(
            id = 12,
            name = "Long head of biceps femoris",
            layer = Layer.MUSCLE,
            primarySegment = Rig.THIGH,
            bodyPart = BodyPart.THIGH,
            localCenter = Vec3(0.54f, 0.02f, -0.08f),
            localSpan = 0.91f,
            outwardDir = Vec3(0f, 0.02f, -0.08f),
        ),
        AnatomyStructureEntry(
            id = 22,
            name = "Calcaneal tendon",
            layer = Layer.TENDON,
            primarySegment = Rig.CALF,
            bodyPart = BodyPart.CALF,
            localCenter = Vec3(0.67f, -0.04f, -0.15f),
            localSpan = 0.45f,
            outwardDir = Vec3(0f, -0.04f, -0.15f),
        ),
        AnatomyStructureEntry(
            id = 87,
            name = "Long head of biceps brachii",
            layer = Layer.MUSCLE,
            primarySegment = Rig.UPPER_ARM,
            bodyPart = BodyPart.UPPER_ARM,
            localCenter = Vec3(0.48f, 0.03f, 0.14f),
            localSpan = 0.68f,
            outwardDir = Vec3(0f, 0.03f, 0.14f),
        ),
        AnatomyStructureEntry(
            id = 172,
            name = "Distal phalanx of index finger",
            layer = Layer.BONE,
            primarySegment = Rig.INDEX + 2,
            bodyPart = BodyPart.HAND,
            localCenter = Vec3(0.42f, 0.01f, 0.01f),
            localSpan = 0.35f,
            outwardDir = Vec3(0f, 0.01f, 0.01f),
        ),
        AnatomyStructureEntry(
            id = 230,
            name = "Clavicle",
            layer = Layer.BONE,
            primarySegment = Rig.TORSO,
            bodyPart = BodyPart.TORSO,
            localCenter = Vec3(-0.05f, 0.16f, 0.04f),
            localSpan = 0.27f,
            outwardDir = Vec3(-0.03f, 0.03f, 0.11f),
        ),
        AnatomyStructureEntry(
            id = 232,
            name = "Femur",
            layer = Layer.BONE,
            primarySegment = Rig.THIGH,
            bodyPart = BodyPart.THIGH,
            localCenter = Vec3(0.46f, 0.01f, -0.01f),
            localSpan = 0.95f,
            outwardDir = Vec3(0f, 0.01f, 0.08f),
        ),
        AnatomyStructureEntry(
            id = 242,
            name = "Patella",
            layer = Layer.BONE,
            primarySegment = Rig.CALF,
            bodyPart = BodyPart.CALF,
            localCenter = Vec3(-0.04f, -0.02f, 0.07f),
            localSpan = 0.11f,
            outwardDir = Vec3(0f, -0.02f, 0.07f),
        ),
        AnatomyStructureEntry(
            id = 244,
            name = "Scaphoid",
            layer = Layer.BONE,
            primarySegment = Rig.PALM,
            bodyPart = BodyPart.HAND,
            localCenter = Vec3(0.10f, 0.11f, 0.04f),
            localSpan = 0.24f,
            outwardDir = Vec3(0f, 0.11f, 0.04f),
        ),
    )

    private val resolver = AnatomyTargetResolver(sampleEntries)

    @Test
    fun resolver_matchesCanonicalAndDisambiguatesBiceps() {
        val armBiceps = resolver.resolveFromText("What does the biceps brachii do?")
        assertNotNull(armBiceps)
        assertEquals(87, armBiceps!!.primary?.id)
        assertEquals(BodyPart.UPPER_ARM, armBiceps.bodyPart)

        val legBiceps = resolver.resolveFromText("Explain the biceps femoris muscle")
        assertNotNull(legBiceps)
        assertEquals(12, legBiceps!!.primary?.id)
        assertEquals(BodyPart.THIGH, legBiceps.bodyPart)

        val femur = resolver.resolveFromText("Show me the femur bone")
        assertEquals(232, femur?.primary?.id)
    }

    @Test
    fun resolver_matchesLaypersonSynonymsAndRegions() {
        val achilles = resolver.resolveFromText("Where is my Achilles tendon?")
        assertEquals(22, achilles?.primary?.id)
        assertEquals(BodyPart.CALF, achilles?.bodyPart)

        val kneecap = resolver.resolveFromText("Why does my kneecap hurt when running?")
        assertEquals(242, kneecap?.primary?.id)

        val collarbone = resolver.resolveFromText("How does the collarbone connect?")
        assertEquals(230, collarbone?.primary?.id)

        val forearmOnly = resolver.resolveFromText("Which muscles live in the forearm?")
        assertNotNull(forearmOnly)
        assertNull(forearmOnly!!.primary)
        assertEquals(BodyPart.FOREARM, forearmOnly.bodyPart)
    }

    @Test
    fun focusCalculator_centersExact3DPointInUpperViewport() {
        val viewW = 1080f
        val viewH = 2400f
        val targetX = 0.5f
        val targetY = 0.27f

        // Check centering across Torso, Upper Arm, Hand Finger Phalanx, Thigh, and Calf.
        val testIds = listOf(230, 87, 172, 232, 11)
        for (id in testIds) {
            val entry = sampleEntries.first { it.id == id }
            val focus = AnatomyFocusCalculator.computeFocus(
                entry = entry,
                bodyPart = entry.bodyPart,
                viewWidth = viewW,
                viewHeight = viewH,
                targetCenterX = targetX,
                targetCenterY = targetY,
            )

            // Reconstruct the exact 3D pose produced by AnatomyScreen and verify the centroid projects
            // directly onto (targetX * viewW, targetY * viewH).
            val part = focus.placement.toPart(focus.bodyPart, Side.RIGHT, BodyView.FRONT, viewW, viewH)
            val flat = SkeletonBuilder.fromParts(listOf(part))
            val f = part.frame
            val mid = (f.start + f.end) / 2f
            val u = (f.end - f.start) / f.length
            val spun = flat.spun(Vec3(mid.x, mid.y, 0f), Vec3(u.x, u.y, 0f), focus.spin, focus.tilt)
            val pose = spun.right[entry.primarySegment]!!
            val worldPt = pose.point(entry.localCenter)

            assertEquals("X centering failed for ${entry.name}", targetX * viewW, worldPt.x, 1.5f)
            assertEquals("Y centering failed for ${entry.name}", targetY * viewH, worldPt.y, 1.5f)
        }
    }

    @Test
    fun focusCalculator_rotatesPosteriorAndRevealsBones() {
        val gastroc = sampleEntries.first { it.id == 11 } // posterior calf (cz = -0.16)
        val gastrocFocus = AnatomyFocusCalculator.computeFocus(gastroc)
        assertTrue("Posterior muscle should rotate ~180 deg", cos(gastrocFocus.spin) < -0.5f)
        assertTrue(gastrocFocus.showMuscles)
        assertTrue(gastrocFocus.showBones)

        val biceps = sampleEntries.first { it.id == 87 } // anterior arm (cz = +0.14)
        val bicepsFocus = AnatomyFocusCalculator.computeFocus(biceps)
        assertTrue("Anterior muscle should face forward", cos(bicepsFocus.spin) > 0.5f)

        val clavicle = sampleEntries.first { it.id == 230 } // Layer.BONE
        val boneFocus = AnatomyFocusCalculator.computeFocus(clavicle)
        assertTrue(boneFocus.showBones)
        assertFalse("Opaque muscles must hide when focusing on a bone", boneFocus.showMuscles)
        assertFalse(boneFocus.showTendons)
    }

    @Test
    fun responseParser_parsesCloudJsonAndNanoText() {
        val fencedJson = """
            ```json
            {
              "answer": "The **scaphoid** is the most commonly fractured carpal bone.",
              "primaryStructureId": 244,
              "bodyPart": "HAND",
              "relatedStructureIds": [244, 172, 230],
              "followUpSuggestions": ["Why is scaphoid blood supply special?", "Anatomical snuffbox landmarks"]
            }
            ```
        """.trimIndent()

        val cloud = GeminiResponseParser.parseCloudJson(fencedJson)
        assertNotNull(cloud)
        assertEquals(244, cloud!!.primaryStructureId)
        assertEquals(BodyPart.HAND, cloud.bodyPart)
        // Primary ID is excluded from relatedStructureIds automatically.
        assertEquals(listOf(172, 230), cloud.relatedStructureIds)
        assertEquals(2, cloud.followUpSuggestions.size)
        assertEquals(AiBackendSource.CLOUD_GEMINI, cloud.source)

        val nanoRaw = """
            ANATOMY_TARGET: Achilles tendon
            The **calcaneal tendon** connects the calf muscles to the heel bone.
            - Strongest tendon in the human body
        """.trimIndent()

        val nano = GeminiResponseParser.parseNanoResponse(nanoRaw, resolver)
        assertEquals(22, nano.primaryStructureId)
        assertEquals(BodyPart.CALF, nano.bodyPart)
        assertFalse(nano.answer.contains("ANATOMY_TARGET"))
        assertTrue(abs(nano.followUpSuggestions.size - 3) == 0)
        assertEquals(AiBackendSource.ON_DEVICE_NANO, nano.source)
    }
}
