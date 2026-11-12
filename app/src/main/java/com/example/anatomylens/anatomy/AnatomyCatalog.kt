package com.example.anatomylens.anatomy

import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.BodyView

/**
 * Schematic anatomy for each body segment and view, in segment space (see [Geom]).
 * +v is always the lateral side (thumb side of the forearm, little-toe side of the foot);
 * the renderer mirrors it for left/right and front/back.
 *
 * This is the content a 3D renderer would replace with meshes; names and layers carry over.
 * Hands are landmark-driven and live in [HandAnatomy].
 */
object AnatomyCatalog {

    fun structuresFor(part: BodyPart, view: BodyView): List<Structure> =
        cache.getOrPut(part to view) {
            val front = view == BodyView.FRONT
            when (part) {
                BodyPart.UPPER_ARM -> if (front) upperArmFront() else upperArmBack()
                BodyPart.FOREARM -> if (front) forearmFront() else forearmBack()
                BodyPart.THIGH -> if (front) thighFront() else thighBack()
                BodyPart.CALF -> if (front) calfFront() else calfBack()
                BodyPart.FOOT -> if (front) footDorsal() else footPlantar()
                BodyPart.TORSO -> if (front) torsoFront() else torsoBack()
                BodyPart.HAND -> emptyList()
            }
        }

    private val cache = HashMap<Pair<BodyPart, BodyView>, List<Structure>>()

    // ---------------------------------------------------------------- upper arm

    private fun StructureListBuilder.humerus() =
        bone("Humerus", 0.24f, 0.36f, 0.42f, 0f, -0.05f, 0.5f, 0.02f, 1f, 0f)

    private fun upperArmFront() = structures {
        humerus()
        muscle("Brachialis", 0.45f, -0.05f, 1.02f, -0.1f, 0.68f)
        muscleShape("Deltoid", -0.1f, -0.1f, -0.12f, 0.6f, 0.05f, 1.05f, 0.25f, 0.95f, 0.46f, 0.5f, 0.3f, 0.25f, 0.1f, 0.05f)
        muscle("Biceps brachii", 0.1f, 0f, 0.9f, 0f, 0.52f)
        muscle("Triceps (medial edge)", 0.2f, -0.8f, 0.85f, -0.75f, 0.16f, label = false)
        tendon("Biceps tendon", 0.14f, 0.86f, 0f, 0.98f, 0.08f, 1.1f, 0.2f)
        tendon("Biceps long-head tendon", 0.1f, 0.14f, 0.12f, 0.02f, 0.2f, -0.08f, 0.22f, label = false)
    }

    private fun upperArmBack() = structures {
        humerus()
        muscleShape("Deltoid", -0.1f, -0.1f, -0.12f, 0.6f, 0.05f, 1.05f, 0.25f, 0.95f, 0.46f, 0.5f, 0.3f, 0.25f, 0.1f, 0.05f)
        muscle("Triceps – long head", 0.08f, -0.4f, 0.7f, -0.2f, 0.42f)
        muscle("Triceps – lateral head", 0.2f, 0.4f, 0.72f, 0.2f, 0.36f)
        tendon("Triceps tendon", 0.6f, 0.62f, 0f, 0.85f, 0f, 1.03f, -0.05f, endWidth = 0.3f)
    }

    // ---------------------------------------------------------------- forearm

    private fun StructureListBuilder.forearmBones() {
        bone("Ulna", 0.16f, 0.3f, 0.17f, -0.04f, -0.4f, 0.5f, -0.5f, 0.98f, -0.48f)
        bone("Radius", 0.17f, 0.2f, 0.32f, 0.04f, 0.38f, 0.5f, 0.5f, 1f, 0.42f)
    }

    private fun forearmFront() = structures {
        forearmBones()
        muscle("Flexor digitorum superficialis", 0.12f, -0.2f, 0.74f, -0.1f, 0.42f)
        muscleBand("Pronator teres", 0.26f, -0.02f, -0.6f, 0.15f, -0.1f, 0.36f, 0.5f)
        muscle("Flexor carpi ulnaris", 0f, -0.75f, 0.68f, -0.72f, 0.22f)
        muscle("Palmaris longus", 0.02f, -0.45f, 0.45f, -0.05f, 0.13f)
        muscle("Flexor carpi radialis", 0.02f, -0.3f, 0.56f, 0.25f, 0.19f)
        muscle("Brachioradialis", -0.08f, 0.72f, 0.58f, 0.72f, 0.28f)
        tendon("FDS tendons", 0.07f, 0.72f, -0.16f, 1.02f, -0.3f, label = false)
        tendon("FDS tendons", 0.07f, 0.72f, -0.1f, 1.02f, -0.14f)
        tendon("FDS tendons", 0.07f, 0.72f, -0.05f, 1.02f, 0.14f, label = false)
        tendon("Flexor carpi ulnaris tendon", 0.1f, 0.66f, -0.72f, 1.01f, -0.66f, label = false)
        tendon("Palmaris longus tendon", 0.07f, 0.43f, -0.07f, 0.75f, 0f, 1.04f, 0f)
        tendon("Flexor carpi radialis tendon", 0.09f, 0.54f, 0.23f, 0.8f, 0.3f, 1.02f, 0.3f)
        tendon("Brachioradialis tendon", 0.1f, 0.56f, 0.72f, 0.97f, 0.62f, label = false)
    }

    private fun forearmBack() = structures {
        forearmBones()
        muscleShape("Anconeus", -0.02f, -0.05f, 0.02f, -0.55f, 0.2f, -0.5f, label = false)
        muscle("Extensor carpi ulnaris", 0.03f, -0.35f, 0.62f, -0.6f, 0.2f)
        muscle("Extensor digitorum", 0.02f, 0.1f, 0.62f, 0f, 0.28f)
        muscle("Extensor carpi radialis", -0.06f, 0.7f, 0.52f, 0.62f, 0.24f)
        muscleBand("Abductor pollicis longus", 0.2f, 0.52f, 0.05f, 0.7f, 0.4f, 0.86f, 0.72f)
        tendon("Extensor tendons", 0.07f, 0.6f, 0f, 1.02f, -0.3f, label = false)
        tendon("Extensor tendons", 0.07f, 0.6f, 0f, 1.02f, -0.1f)
        tendon("Extensor tendons", 0.07f, 0.6f, 0f, 1.02f, 0.1f, label = false)
        tendon("Extensor tendons", 0.07f, 0.6f, 0f, 1.02f, 0.3f, label = false)
        tendon("Extensor carpi ulnaris tendon", 0.09f, 0.6f, -0.6f, 1.02f, -0.62f, label = false)
        tendon("Extensor carpi radialis tendon", 0.1f, 0.5f, 0.62f, 1.02f, 0.5f, label = false)
        tendon("Extensor retinaculum", 0.1f, 0.95f, -0.8f, 0.94f, 0f, 0.95f, 0.8f)
    }

    // ---------------------------------------------------------------- thigh

    private fun StructureListBuilder.femur() =
        bone("Femur", 0.24f, 0.3f, 0.5f, 0f, -0.2f, 0.07f, 0.35f, 0.5f, 0.12f, 0.97f, 0f)

    private fun thighFront() = structures {
        femur()
        muscle("Adductors", 0.03f, -0.6f, 0.72f, -0.5f, 0.3f)
        muscle("Vastus lateralis", 0.12f, 0.55f, 0.93f, 0.45f, 0.32f)
        muscle("Vastus medialis", 0.45f, -0.45f, 0.99f, -0.4f, 0.3f)
        muscle("Rectus femoris", 0.02f, 0.2f, 0.84f, 0.02f, 0.3f)
        muscle("Tensor fasciae latae", -0.05f, 0.7f, 0.25f, 0.85f, 0.16f)
        muscleBand("Sartorius", 0.16f, -0.05f, 0.55f, 0.3f, -0.1f, 0.7f, -0.7f, 1.06f, -0.6f)
        flatBone("Patella", 0.93f, 0f, 0.96f, 0.22f, 1.03f, 0.2f, 1.06f, 0f, 1.03f, -0.2f, 0.96f, -0.22f)
        tendon("Quadriceps tendon", 0.34f, 0.82f, 0.02f, 0.94f, 0f)
        tendon("Patellar ligament", 0.24f, 1.05f, 0f, 1.17f, 0f)
        tendon("Iliotibial band", 0.12f, 0.25f, 0.9f, 0.7f, 0.85f, 1.08f, 0.68f)
    }

    private fun thighBack() = structures {
        femur()
        muscle("Adductor magnus", 0.05f, -0.75f, 0.8f, -0.6f, 0.2f)
        muscle("Semimembranosus", 0.2f, -0.45f, 0.93f, -0.45f, 0.24f)
        muscle("Semitendinosus", 0.08f, -0.15f, 0.76f, -0.3f, 0.22f)
        muscle("Biceps femoris", 0.08f, 0.1f, 0.9f, 0.42f, 0.3f)
        muscleShape("Gluteus maximus", -0.3f, -0.5f, -0.35f, 0.3f, -0.15f, 0.95f, 0.15f, 1f, 0.3f, 0.6f, 0.1f, -0.2f, -0.1f, -0.7f)
        tendon("Semitendinosus tendon", 0.09f, 0.74f, -0.3f, 0.95f, -0.5f, 1.1f, -0.5f)
        tendon("Biceps femoris tendon", 0.1f, 0.88f, 0.42f, 1.08f, 0.62f)
        tendon("Iliotibial band", 0.12f, 0.25f, 0.92f, 0.7f, 0.88f, 1.06f, 0.75f)
    }

    // ---------------------------------------------------------------- calf

    private fun StructureListBuilder.legBones() {
        bone("Fibula", 0.1f, 0.17f, 0.18f, 0.07f, 0.68f, 0.5f, 0.62f, 1.03f, 0.55f)
        bone("Tibia", 0.26f, 0.5f, 0.36f, 0.02f, -0.1f, 0.5f, -0.2f, 1f, -0.15f)
    }

    private fun calfFront() = structures {
        legBones()
        muscle("Gastrocnemius (medial)", 0.04f, -0.78f, 0.5f, -0.7f, 0.2f)
        muscle("Fibularis longus", 0.08f, 0.88f, 0.62f, 0.8f, 0.14f)
        muscle("Extensor digitorum longus", 0.08f, 0.58f, 0.68f, 0.5f, 0.15f)
        muscle("Tibialis anterior", 0.05f, 0.28f, 0.62f, 0.18f, 0.22f)
        tendon("Tibialis anterior tendon", 0.1f, 0.6f, 0.18f, 0.85f, 0f, 1.04f, -0.2f)
        tendon("Extensor digitorum tendon", 0.09f, 0.66f, 0.5f, 1.04f, 0.2f, label = false)
        tendon("Fibularis tendon", 0.08f, 0.6f, 0.8f, 1.04f, 0.72f, label = false)
    }

    private fun calfBack() = structures {
        legBones()
        muscle("Soleus", 0.12f, 0f, 0.78f, 0f, 0.78f)
        muscle("Gastrocnemius – medial head", -0.03f, -0.35f, 0.52f, -0.3f, 0.42f)
        muscle("Gastrocnemius – lateral head", -0.03f, 0.38f, 0.48f, 0.3f, 0.36f)
        tendon("Achilles tendon", 0.6f, 0.5f, 0f, 0.8f, 0f, 1.06f, 0f, endWidth = 0.22f)
    }

    // ---------------------------------------------------------------- foot (u: heel -> toes)

    /** Toe rays, big toe (medial, -v) to little toe: v at metatarsal base, v at toe, toe-tip u. */
    private val rays = listOf(
        floatArrayOf(-0.38f, -0.62f, 1.0f),
        floatArrayOf(-0.16f, -0.26f, 0.98f),
        floatArrayOf(0.06f, 0.06f, 0.94f),
        floatArrayOf(0.28f, 0.36f, 0.89f),
        floatArrayOf(0.48f, 0.64f, 0.82f),
    )

    private fun StructureListBuilder.footBones() {
        flatBone("Calcaneus", 0f, 0.1f, 0.04f, 0.42f, 0.2f, 0.5f, 0.32f, 0.38f, 0.3f, 0f, 0.14f, -0.22f, 0.03f, -0.15f)
        flatBone("Talus", 0.16f, -0.38f, 0.2f, 0.12f, 0.33f, 0.1f, 0.36f, -0.3f, 0.26f, -0.48f)
        flatBone("Tarsals", 0.36f, -0.5f, 0.35f, 0.5f, 0.42f, 0.66f, 0.5f, 0.55f, 0.5f, -0.45f, 0.43f, -0.58f)
        rays.forEachIndexed { i, r ->
            val tip = r[2]
            val mtp = 0.5f + (tip - 0.5f) * 0.52f
            bone("Metatarsals", if (i == 0) 0.2f else 0.12f, 0.1f, 0.11f, 0.51f, r[0], mtp, r[1], label = i == 2)
            bone("Phalanges", if (i == 0) 0.17f else 0.1f, 0.09f, 0.07f, mtp + 0.03f, r[1], tip, r[1], label = i == 1)
        }
    }

    private fun footDorsal() = structures {
        footBones()
        muscle("Extensor digitorum brevis", 0.26f, 0.3f, 0.58f, 0.25f, 0.2f)
        tendon("Extensor hallucis longus tendon", 0.08f, 0.16f, -0.15f, 0.5f, -0.4f, 0.95f, -0.62f)
        rays.drop(1).forEachIndexed { i, r ->
            tendon("Extensor digitorum longus tendons", 0.06f, 0.16f, 0.05f, 0.5f, r[0], r[2] - 0.04f, r[1], label = i == 2)
        }
        tendon("Tibialis anterior tendon", 0.09f, 0.12f, -0.3f, 0.42f, -0.58f, label = false)
    }

    private fun footPlantar() = structures {
        footBones()
        muscle("Abductor hallucis", 0.06f, -0.3f, 0.62f, -0.72f, 0.16f)
        muscle("Abductor digiti minimi", 0.06f, 0.35f, 0.62f, 0.75f, 0.14f)
        muscle("Flexor digitorum brevis", 0.12f, 0.05f, 0.62f, 0.05f, 0.3f)
        rays.forEachIndexed { i, r ->
            tendon("Plantar fascia", 0.1f, 0.08f, 0.08f, 0.4f, r[0] * 0.8f, 0.72f, r[1], label = i == 2)
        }
    }

    // ---------------------------------------------------------------- torso (u: shoulders -> hips)

    /** Runs [block] for the right (-1) and left (+1) half; only one half gets labels. */
    private inline fun StructureListBuilder.bothSides(block: StructureListBuilder.(s: Float, label: Boolean) -> Unit) {
        block(-1f, false)
        block(1f, true)
    }

    private fun StructureListBuilder.ribs(back: Boolean) {
        for (i in 0 until 10) {
            val u = 0.06f + i * 0.048f
            val reach = (0.62f + 0.03f * i).coerceAtMost(0.8f)
            val drop = if (back) -0.02f else 0.05f
            bothSides { s, l ->
                boneLine("Ribs", 0.07f, u, s * 0.08f, u + drop * 0.5f, s * reach * 0.6f, u + drop, s * reach, label = l && i == 5)
            }
        }
    }

    private fun StructureListBuilder.pelvis() = bothSides { s, l ->
        flatBone("Pelvis (ilium)", 0.9f, s * 0.15f, 0.84f, s * 0.55f, 0.87f, s * 0.9f, 0.98f, s * 0.95f, 1.08f, s * 0.6f, 1.12f, s * 0.2f, label = l)
    }

    private fun torsoFront() = structures {
        ribs(back = false)
        boneLine("Lumbar spine", 0.16f, 0.58f, 0f, 0.95f, 0f)
        pelvis()
        flatBone("Sternum", 0.02f, -0.1f, 0.02f, 0.1f, 0.3f, 0.07f, 0.4f, 0f, 0.3f, -0.07f)
        bothSides { s, l -> bone("Clavicle", 0.06f, 0.05f, 0.05f, 0.02f, s * 0.1f, -0.03f, s * 0.5f, -0.02f, s * 0.92f, label = l) }
        bothSides { s, l ->
            muscleShape("External oblique", 0.42f, s * 0.42f, 0.4f, s * 0.78f, 0.7f, s * 0.82f, 0.9f, s * 0.8f, 0.98f, s * 0.4f, 0.7f, s * 0.36f, label = l)
            muscleShape("Rectus abdominis", 0.36f, s * 0.04f, 0.36f, s * 0.34f, 0.7f, s * 0.34f, 1.04f, s * 0.16f, 1.04f, s * 0.04f, label = l)
            muscleShape("Pectoralis major", 0.04f, s * 0.1f, 0.02f, s * 0.6f, 0.1f, s * 1f, 0.2f, s * 0.9f, 0.34f, s * 0.55f, 0.33f, s * 0.12f, label = l)
        }
        tendon("Linea alba", 0.05f, 0.34f, 0f, 1.06f, 0f)
        for (u in listOf(0.5f, 0.62f, 0.74f)) tendon("Tendinous intersections", 0.04f, u, -0.33f, u, 0.33f, label = u == 0.62f)
        bothSides { s, l -> tendon("Inguinal ligament", 0.06f, 0.92f, s * 0.85f, 1.12f, s * 0.12f, label = l) }
    }

    private fun torsoBack() = structures {
        ribs(back = true)
        pelvis()
        flatBone("Sacrum", 0.92f, -0.2f, 0.92f, 0.2f, 1.16f, 0f)
        boneLine("Spine", 0.12f, -0.14f, 0f, 0.4f, 0f, 0.95f, 0f)
        bothSides { s, l -> flatBone("Scapula", 0.02f, s * 0.3f, 0f, s * 0.9f, 0.14f, s * 0.75f, 0.33f, s * 0.42f, label = l) }
        bothSides { s, l ->
            muscleShape("Erector spinae", 0.5f, s * 0.05f, 0.5f, s * 0.22f, 0.98f, s * 0.26f, 0.98f, s * 0.05f, label = l)
            muscleShape("Latissimus dorsi", 0.36f, s * 0.08f, 0.16f, s * 0.98f, 0.5f, s * 0.86f, 0.84f, s * 0.6f, 0.86f, s * 0.2f, label = l)
            muscleShape("Infraspinatus", 0.1f, s * 0.35f, 0.08f, s * 0.86f, 0.3f, s * 0.48f, label = l)
            muscleShape("Trapezius", -0.16f, s * 0.04f, -0.06f, s * 0.5f, 0f, s * 0.9f, 0.1f, s * 0.5f, 0.56f, s * 0.02f, label = l)
            muscleShape("Gluteus medius", 0.88f, s * 0.5f, 0.9f, s * 0.92f, 1.08f, s * 0.98f, 1.06f, s * 0.55f, label = l)
        }
        tendon("Thoracolumbar fascia", 0.22f, 0.72f, 0f, 1.02f, 0f, endWidth = 0.5f)
    }
}
