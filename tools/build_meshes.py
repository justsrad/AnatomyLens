#!/usr/bin/env python3
"""
Builds AnatomyLens's skinned 3D anatomy asset from BodyParts3D.

  python3 tools/build_meshes.py <bodyparts3d-dir> [--preview out.png]

<bodyparts3d-dir> must contain isa_element_parts.txt and isa_BP3D_4.0_obj_99/ from
https://dbarchive.biosciencedbc.jp/data/bodyparts3d/LATEST/ (isa_BP3D_4.0_obj_99.zip).

Output: app/src/main/assets/anatomy/model.bin + model.json (right half of the body plus
midline structures; the app mirrors it for the left side). See ar/Rig.kt for the rig.
Then run tools/export_bind.py to add the rest pose the Filament renderer needs to model.json.

BodyParts3D axes: +x = body's left, +y = posterior, +z = up, millimetres.
"""
import colorsys, json, os, re, struct, sys, zlib
import numpy as np
from bp3d_select import HEAD_NECK, load_index, read_obj
from mesh_normals import split_normals

# ---- rig segment ids (keep in sync with ar/Rig.kt)
TORSO, UPPER_ARM, FOREARM, PALM, THUMB, INDEX, MIDDLE, RING, LITTLE, THIGH, CALF, FOOT, TORSO_MID = \
    0, 1, 2, 3, 4, 7, 10, 13, 16, 19, 20, 21, 22
SEG_COUNT = 23
ARM_CHAIN = list(range(UPPER_ARM, LITTLE + 3))
LEG_CHAIN = [THIGH, CALF, FOOT]
BONE, MUSCLE, TENDON = 0, 1, 2
ANT = np.array([0.0, -1.0, 0.0])
UP = np.array([0.0, 0.0, 1.0])
FINGERS = [("thumb", THUMB), ("index finger", INDEX), ("middle finger", MIDDLE), ("ring finger", RING), ("little finger", LITTLE)]
CARPALS = ["scaphoid", "lunate", "triquetral", "pisiform", "trapezium", "trapezoid", "capitate", "hamate"]

# model.bin vertex (44 bytes). Keep in sync with render/MeshRenderer.kt and render/filament/AnatomyMeshData.kt.
# `id` is the structure's index in model.json "structures" (one BodyParts3D part each).
VERTEX = [("p", "<f4", 3), ("p2", "<f4", 3), ("fibre", "<f4"), ("n", "i1", 3), ("seg", "u1"), ("n2", "i1", 3), ("seg2", "u1"),
          ("c", "u1", 3), ("t", "u1"), ("w2", "u1"), ("ao", "u1"), ("id", "<u2")]

# Structures that get an on-screen label: (substring of BodyParts3D name, label). First match wins.
LABELS = [
    ("humerus", "Humerus"), ("radius", "Radius"), ("ulna", "Ulna"), ("femur", "Femur"), ("tibia", "Tibia"),
    ("fibula", "Fibula"), ("patella", "Patella"), ("scapula", "Scapula"), ("clavicle", "Clavicle"),
    ("body of sternum", "Sternum"), ("hip bone", "Hip bone"), ("sacrum", "Sacrum"), ("calcaneus", "Calcaneus"),
    ("talus", "Talus"), ("sixth rib", "Ribs"), ("third lumbar vertebra", "Lumbar spine"),
    ("eighth thoracic vertebra", "Thoracic spine"), ("third metacarpal", "Metacarpals"),
    ("capitate", "Carpals"), ("proximal phalanx of right middle finger", "Phalanges"),
    ("third metatarsal", "Metatarsals"),
    ("acromial part of right deltoid", "Deltoid"), ("long head of right biceps brachii", "Biceps brachii"),
    ("lateral head of right triceps", "Triceps brachii"), ("brachialis", "Brachialis"),
    ("brachioradialis", "Brachioradialis"), ("flexor carpi radialis", "Flexor carpi radialis"),
    ("humeral head of right flexor carpi ulnaris", "Flexor carpi ulnaris"), ("palmaris longus", "Palmaris longus"),
    ("flexor digitorum superficialis", "Flexor digitorum superficialis"), ("right extensor digitorum$", "Extensor digitorum"),
    ("extensor carpi ulnaris", "Extensor carpi ulnaris"), ("extensor carpi radialis longus", "Extensor carpi radialis"),
    ("humeral head of right pronator teres", "Pronator teres"), ("abductor pollicis brevis", "Thenar muscles"),
    ("abductor digiti minimi of right hand", "Hypothenar muscles"), ("flexor retinaculum", "Flexor retinaculum"),
    ("sternocostal part of right pectoralis major", "Pectoralis major"), ("external oblique", "External oblique"),
    ("serratus anterior", "Serratus anterior"), ("transverse part of right trapezius", "Trapezius"),
    ("infraspinatus", "Infraspinatus"), ("longissimus thoracis", "Erector spinae"),
    ("gluteus maximus", "Gluteus maximus"), ("gluteus medius", "Gluteus medius"),
    ("rectus femoris", "Rectus femoris"), ("vastus lateralis", "Vastus lateralis"), ("vastus medialis", "Vastus medialis"),
    ("sartorius", "Sartorius"), ("adductor longus", "Adductor longus"), ("gracilis", "Gracilis"),
    ("long head of right biceps femoris", "Biceps femoris"), ("semitendinosus", "Semitendinosus"),
    ("semimembranosus", "Semimembranosus"), ("tensor fasciae latae", "Tensor fasciae latae"),
    ("iliotibial tract", "Iliotibial band"), ("medial head of right gastrocnemius", "Gastrocnemius"),
    ("soleus", "Soleus"), ("tibialis anterior", "Tibialis anterior"), ("fibularis longus", "Fibularis longus"),
    ("extensor digitorum longus", "Extensor digitorum longus"), ("calcaneal tendon", "Achilles tendon"),
    ("abductor hallucis", "Abductor hallucis"), ("extensor hallucis longus", "Extensor hallucis longus"),
    ("flexor digitorum brevis", "Flexor digitorum brevis"),
]


BONE_LABELS = next(i for i, (_, t) in enumerate(LABELS) if t == "Deltoid")  # LABELS lists bones first


# Which segments a muscle vertex may blend with across a joint (smooth skinning).
ADJACENT = {UPPER_ARM: [FOREARM], FOREARM: [UPPER_ARM, PALM], PALM: [FOREARM, THUMB, INDEX, MIDDLE, RING, LITTLE],
            THIGH: [CALF], CALF: [THIGH, FOOT], FOOT: [CALF]}
for _base in (THUMB, INDEX, MIDDLE, RING, LITTLE):
    ADJACENT[_base] = [PALM, _base + 1]
    ADJACENT[_base + 1] = [_base, _base + 2]
    ADJACENT[_base + 2] = [_base + 1]
# Trunk muscles that insert on the humerus / femur and must follow the limb near it.
TO_ARM = re.compile(r"pectoralis major|latissimus|teres m|infraspinatus|supraspinatus|subscapularis")
TO_LEG = re.compile(r"glute|iliacus|psoas|piriformis|obturator|gemellus|quadratus femoris")


def skin_weights(m, v, vseg, chain, d, frames):
    """
    Secondary segment and its weight for every vertex. Bones stay rigid. A muscle vertex bound
    to its nearest segment s blends with the neighbour n across the joint: 50/50 where the two
    are equally near (exactly where the binding switches, so there is no seam), fading to
    rigid over a blend width. Limb roots blend into the torso, and trunk muscles that insert
    on a limb follow it near the bone.
    """
    seg2 = vseg.copy()
    w2 = np.zeros(len(v))
    if m["kind"] == BONE:
        return seg2, w2

    def offer(mask, seg, w):
        idx = np.where(mask)[0]
        better = w > w2[idx]
        w2[idx[better]] = w[better]
        seg2[idx[better]] = seg

    if chain is not None:
        ds = d.min(1)
        for s in np.unique(vseg):
            k = vseg == s
            for n in ADJACENT.get(int(s), []):
                if n not in chain:
                    continue
                width = float(np.clip(0.09 * min(frames[int(s)].length, frames[n].length), 4, 35))
                offer(k, n, np.clip(0.5 * (1 - (d[k, chain.index(n)] - ds[k]) / width), 0, 0.5))
        root = chain[0]
        k = vseg == root
        if k.any():
            x = frames[root].to_local(v[k])[:, 0]
            w = np.clip(0.5 - x / 0.16, 0, 1)  # above the shoulder / hip joint the muscle belongs to the trunk
            if "deltoid" in m["low"]:
                away = seg_distance(v[k], frames[root].start, frames[root].end)
                w = np.maximum(w, np.where(x < 0.3, np.clip((away - 28) / 35, 0, 0.85), 0))
            offer(k, TORSO, w)
    elif TO_ARM.search(m["low"]):
        away = seg_distance(v, frames[UPPER_ARM].start, frames[UPPER_ARM].end)
        offer(np.ones(len(v), bool), UPPER_ARM, np.clip((60 - away) / 35, 0, 1))
    elif TO_LEG.search(m["low"]):
        away = seg_distance(v, frames[THIGH].start, frames[THIGH].end)
        offer(np.ones(len(v), bool), THIGH, np.clip((75 - away) / 40, 0, 1))
    return seg2, w2


def fibre_coordinate(v):
    """Position across a muscle's long axis (mm); the shader turns it into fibre striations."""
    c = v.mean(0)
    _, vec = np.linalg.eigh(np.cov((v - c).T))
    return (v - c) @ vec[:, 1]


def bake_occlusion(out):
    """
    Per-vertex ambient occlusion: how much other anatomy sits just above the surface. Bones are
    only shadowed by bones, so they still look right with the muscles switched off.
    """
    cell = 3.0

    def grid(points):
        return np.unique(np.floor(points / cell).astype(np.int64) @ np.array([1 << 42, 1 << 21, 1]))

    def occupied(g, points):
        key = np.floor(points / cell).astype(np.int64) @ np.array([1 << 42, 1 << 21, 1])
        i = np.clip(np.searchsorted(g, key), 0, len(g) - 1)
        return g[i] == key

    everything = grid(np.concatenate([m["v"] for m in out]))
    bones = grid(np.concatenate([m["v"] for m in out if m["kind"] == BONE]))
    for m in out:
        g = bones if m["kind"] == BONE else everything
        occ = np.zeros(len(m["v"]))
        for dist, weight in ((5.0, 0.24), (9.0, 0.2), (15.0, 0.16), (24.0, 0.1)):
            occ += weight * occupied(g, m["v"] + m["n"] * dist)
        # Blur over the mesh so the shading has no vertex-sized speckle.
        f = m["f"]
        for _ in range(3):
            acc = occ.copy(); cnt = np.ones(len(occ))
            for a, b in ((0, 1), (1, 2), (2, 0)):
                np.add.at(acc, f[:, a], occ[f[:, b]]); np.add.at(cnt, f[:, a], 1)
                np.add.at(acc, f[:, b], occ[f[:, a]]); np.add.at(cnt, f[:, b], 1)
            occ = acc / cnt
        m["ao"] = 1 - occ


def unit(v):
    return v / np.linalg.norm(v)


def bone_ends(v, frac=0.06):
    """Centroids of the two ends of a bone along its principal axis."""
    c = v.mean(0)
    w, vec = np.linalg.eigh(np.cov((v - c).T))
    t = (v - c) @ vec[:, -1]
    span = t.max() - t.min()
    return v[t < t.min() + frac * span].mean(0), v[t > t.max() - frac * span].mean(0)


def ordered_ends(v, near, frac=0.06):
    """Bone ends ordered (end nearest to `near`, far end)."""
    a, b = bone_ends(v, frac)
    return (a, b) if np.linalg.norm(a - near) < np.linalg.norm(b - near) else (b, a)


class Frame:
    """Rest pose of a rig segment: local = R^T (p - origin) / length."""

    def __init__(self, start, end, w_hint):
        self.start, self.end = start, end
        self.length = np.linalg.norm(end - start)
        u = (end - start) / self.length
        w = unit(w_hint - u * (w_hint @ u))
        v = np.cross(u, w)  # lateral for the right side
        self.R = np.stack([u, v, w], axis=1)

    def to_local(self, p):
        return (p - self.start) @ self.R / self.length

    def dir_to_local(self, d):
        return d @ self.R


def seg_distance(p, a, b):
    ab = b - a
    t = np.clip((p - a) @ ab / (ab @ ab), 0, 1)
    return np.linalg.norm(p - (a + t[:, None] * ab), axis=1)


def vertex_normals(v, f):
    n = np.zeros_like(v)
    fn = np.cross(v[f[:, 1]] - v[f[:, 0]], v[f[:, 2]] - v[f[:, 0]])
    for i in range(3):
        np.add.at(n, f[:, i], fn)
    ln = np.linalg.norm(n, axis=1, keepdims=True)
    return n / np.maximum(ln, 1e-12)


def decimate(v, f, cell):
    """Vertex-clustering decimation on a `cell`-mm grid."""
    if cell <= 0:
        return v, f
    key = np.floor(v / cell).astype(np.int64)
    _, inv, counts = np.unique(key, axis=0, return_inverse=True, return_counts=True)
    inv = inv.ravel()
    nv = np.zeros((len(counts), 3))
    np.add.at(nv, inv, v)
    nv /= counts[:, None]
    nf = inv[f]
    nf = nf[(nf[:, 0] != nf[:, 1]) & (nf[:, 1] != nf[:, 2]) & (nf[:, 0] != nf[:, 2])]
    return nv, nf


def tendon_mask(v, f):
    """
    Marks the thin, cord-like stretches of a muscle mesh as tendon. The mesh is sliced along
    its long axis; within each slice every connected strand is measured separately (so four
    finger tendons side by side still count as thin), and strands much thinner than the
    muscle's belly are tendon.
    """
    c = v.mean(0)
    w, vec = np.linalg.eigh(np.cov((v - c).T))
    axis = vec[:, -1]
    t = (v - c) @ axis
    span = t.max() - t.min()
    if span < 30:
        return np.zeros(len(v), bool)
    nbins = int(np.clip(span / 6.0, 8, 80))
    b = np.minimum(((t - t.min()) / span * nbins).astype(int), nbins - 1)
    # union-find over edges that stay within one slice
    parent = np.arange(len(v))

    def find(i):
        while parent[i] != i:
            parent[i] = parent[parent[i]]
            i = parent[i]
        return i

    edges = np.concatenate([f[:, [0, 1]], f[:, [1, 2]], f[:, [0, 2]]])
    edges = edges[b[edges[:, 0]] == b[edges[:, 1]]]
    for a_, b_ in edges:
        ra, rb = find(a_), find(b_)
        if ra != rb:
            parent[ra] = rb
    root = np.array([find(i) for i in range(len(v))])
    _, comp = np.unique(root, return_inverse=True)
    comp = comp.ravel()
    perp = (v - c) - np.outer(t, axis)
    n = comp.max() + 1
    cnt = np.bincount(comp, minlength=n).astype(float)
    cen = np.stack([np.bincount(comp, perp[:, i], n) for i in range(3)], 1) / cnt[:, None]
    rad = np.sqrt(np.bincount(comp, ((perp - cen[comp]) ** 2).sum(1), n) / cnt)
    belly = np.percentile(rad[comp], 92)
    thin = rad[comp] < max(0.3 * belly, 1.2)
    # Sheet-like muscles have no cord-like tendon; don't speckle them.
    if thin.mean() > 0.75:
        return np.zeros(len(v), bool)
    # Tendons are at the ends: keep only runs of mostly-thin slices that reach an end of the
    # muscle, so stray thin fragments inside the belly stay muscle-coloured.
    frac = np.bincount(b, thin, nbins) / np.maximum(np.bincount(b, minlength=nbins), 1)
    keep = np.zeros(nbins, bool)
    for order in (range(nbins), range(nbins - 1, -1, -1)):
        for i in order:
            if frac[i] < 0.5:
                break
            keep[i] = True
    return thin & keep[b]


def main():
    root = sys.argv[1]
    preview = sys.argv[sys.argv.index("--preview") + 1] if "--preview" in sys.argv else None
    el = load_index(root)
    obj_dir = os.path.join(root, "isa_BP3D_4.0_obj_99")
    load = lambda fj: read_obj(os.path.join(obj_dir, fj + ".obj"))

    kinds = {}
    for fj in el["muscle organ"] | el["head of muscle organ"] | el["zone of muscle organ"] \
            | el["set of dorsal interossei of right hand"] | el["set of palmar interossei of right hand"]:
        kinds[fj] = MUSCLE
    for name in ["calcaneal tendon", "iliotibial tract", "flexor retinaculum of right wrist", "long plantar ligament",
                 "interosseous membrane of right forearm", "interosseous membrane of right leg", "linea alba"]:
        for fj in el.get(name, ()):
            kinds[fj] = TENDON
    # The sternum is filed as three zones (manubrium, body, xiphoid process), not as a bone organ.
    for fj in el["bone organ"] | el["costal cartilage"] | el["manubrium"] | el["body of sternum"] | el["xiphoid process"]:
        kinds[fj] = BONE
    arm_muscles = el["muscle of free upper limb"] | el["set of dorsal interossei of right hand"] | el["set of palmar interossei of right hand"]
    leg_muscles = el["muscle of free lower limb"]

    # ---- load everything on the right side or the midline
    meshes = []
    for fj, kind in sorted(kinds.items()):
        name, v, f = load(fj)
        low = name.lower()
        cx = v[:, 0].mean()
        if "left" in low.split() or cx > 20:  # a few left-side parts are named "right" in BodyParts3D
            if "right" in low.split():
                print("skipping mislabelled left-side part:", name)
            continue
        if HEAD_NECK.search(low) and kind != BONE:
            continue
        mid = "right" not in low.split() and abs(cx) <= 20
        meshes.append(dict(fj=fj, name=name, low=low, kind=kind, v=v, f=f, mid=mid))
    by = lambda sub: next(m for m in meshes if sub in m["low"])["v"]

    # ---- rest-pose joints from the bones
    hum, rad, uln = by("right humerus"), by("right radius"), by("right ulna")
    fem, tib = by("right femur"), by("right tibia")
    top = lambda v: v[np.argmax(v[:, 2])]
    hum_p, hum_d = ordered_ends(hum, top(hum), 0.12)
    shoulder, elbow = hum_p, bone_ends(hum, 0.05)[0] if bone_ends(hum, 0.05)[0][2] < hum_p[2] else bone_ends(hum, 0.05)[1]
    rad_p, rad_d = ordered_ends(rad, elbow)
    uln_p, uln_d = ordered_ends(uln, elbow)
    wrist = (rad_d + uln_d) / 2
    mc = [by(f"right {n} metacarpal bone") for n in ["first", "second", "third", "fourth", "fifth"]]
    mc_ends = [ordered_ends(m, wrist, 0.1) for m in mc]
    phal = {}
    for fname, seg in FINGERS:
        names = ["proximal", "distal"] if fname == "thumb" else ["proximal", "middle", "distal"]
        phal[fname] = [ordered_ends(by(f"{n} phalanx of right {fname}"), wrist, 0.1) for n in names]
    palm_w = np.cross(mc_ends[1][1] - mc_ends[4][1], mc_ends[2][1] - wrist)  # v x u = palmar
    palm_w = unit(palm_w)

    femur_top = fem[fem[:, 2] > fem[:, 2].max() - 0.18 * np.ptp(fem[:, 2])]
    hip = femur_top[femur_top[:, 0] > np.percentile(femur_top[:, 0], 60)].mean(0)  # femoral head = medial part
    fem_d = ordered_ends(fem, top(fem))[1]
    tib_p, tib_d = ordered_ends(tib, fem_d)
    knee = (fem_d + tib_p) / 2
    ankle = (tib_d + by("right talus").mean(0)) / 2
    calc = by("right calcaneus")
    heel = calc[calc[:, 1] > np.percentile(calc[:, 1], 90)].mean(0)
    toe_bone = by("distal phalanx of right big toe")
    toe = toe_bone[toe_bone[:, 1] < np.percentile(toe_bone[:, 1], 15)].mean(0)
    mid_x = by("sacrum")[:, 0].mean()
    sh_mid = np.array([mid_x, shoulder[1], shoulder[2]])
    hip_mid = np.array([mid_x, hip[1], hip[2]])

    frames = {
        TORSO: Frame(sh_mid, hip_mid, ANT), TORSO_MID: Frame(sh_mid, hip_mid, ANT),
        UPPER_ARM: Frame(shoulder, elbow, ANT),
        FOREARM: Frame(elbow, wrist, np.cross(rad_d - uln_d, wrist - elbow)),
        THIGH: Frame(hip, knee, ANT), CALF: Frame(knee, ankle, ANT), FOOT: Frame(heel, toe, UP),
    }
    mcp = lambda i, fname: (mc_ends[i][1] + phal[fname][0][0]) / 2
    frames[PALM] = Frame(wrist, mcp(2, "middle finger"), palm_w)
    t = phal["thumb"]
    thumb_j = [mc_ends[0][0], mcp(0, "thumb"), (t[0][1] + t[1][0]) / 2, t[1][1]]
    for k in range(3):
        frames[THUMB + k] = Frame(thumb_j[k], thumb_j[k + 1], palm_w)
    for i, (fname, seg) in enumerate(FINGERS[1:], start=1):
        p = phal[fname]
        j = [mcp(i, fname), (p[0][1] + p[1][0]) / 2, (p[1][1] + p[2][0]) / 2, p[2][1]]
        for k in range(3):
            frames[seg + k] = Frame(j[k], j[k + 1], palm_w)

    # ---- bind every vertex to a segment
    def bone_segment(low):
        if "humerus" in low: return UPPER_ARM
        if "radius" in low or "ulna" in low: return FOREARM
        if any(c in low for c in CARPALS): return PALM
        if "metacarpal" in low: return THUMB if "first" in low else PALM
        for fname, seg in FINGERS:
            if f"right {fname}" in low and "phalanx" in low:
                order = ["proximal", "distal"] if fname == "thumb" else ["proximal", "middle", "distal"]
                return seg + (1 if fname == "thumb" else 0) + next(i for i, n in enumerate(order) if n in low)
        if "femur" in low: return THIGH
        if "tibia" in low or "fibula" in low or "patella" in low: return CALF
        if re.search(r"calcaneus|talus|navicular|cuboid|cuneiform|metatarsal|toe|sesamoid", low): return FOOT
        return None

    out = []
    for m in meshes:
        v, f, low, kind = m["v"], m["f"], m["low"], m["kind"]
        cz = v[:, 2].mean()
        seg = None
        chain = None
        if kind == BONE:
            seg = bone_segment(low)
            if seg is None:
                if cz > shoulder[2] + 70 or HEAD_NECK.search(low):
                    continue
                seg = TORSO_MID if m["mid"] else TORSO
        else:
            d_arm = min(seg_distance(v.mean(0)[None], frames[s].start, frames[s].end)[0] for s in ARM_CHAIN)
            d_leg = min(seg_distance(v.mean(0)[None], frames[s].start, frames[s].end)[0] for s in LEG_CHAIN)
            trunk_name = re.search(r"pectoralis|trapezius|latissimus|serratus|rhomboid|levator scapulae|subclavius|"
                                   r"supraspinatus|infraspinatus|subscapularis|teres m|glute|iliacus|psoas|piriformis|"
                                   r"obturator|gemellus|quadratus femoris|(external|internal) oblique|linea", low)
            if m["fj"] in arm_muscles or "deltoid" in low or "retinaculum" in low or "forearm" in low or (not trunk_name and d_arm < 45 and d_arm < d_leg):
                chain = ARM_CHAIN
            elif not trunk_name and (m["fj"] in leg_muscles or d_leg < 70 or "plantar" in low or "leg" in low.split()):
                chain = LEG_CHAIN
            elif cz > shoulder[2] + 70 or cz < hip[2] - 160:
                continue
            else:
                seg = TORSO
        m["chain"] = "arm" if chain is ARM_CHAIN else "leg" if chain is LEG_CHAIN else "torso"

        cell = 1.0 if (seg is not None and PALM <= seg < THIGH) or seg == FOOT else 2.2 if kind == BONE else 2.6
        if chain is ARM_CHAIN:
            cell = 1.6
        v, f = decimate(v, f, cell)
        if len(f) == 0:
            continue
        # Decimation welds the two faces of thin structures together; split those vertices so
        # each surface keeps its own normal (see mesh_normals.py).
        src, f, n = split_normals(v, f)
        v = v[src]
        d = None
        if seg is not None:
            vseg = np.full(len(v), seg)
        else:
            d = np.stack([seg_distance(v, frames[s].start, frames[s].end) for s in chain], 1)
            vseg = np.array(chain)[d.argmin(1)]
        seg2, w2 = skin_weights(m, v, vseg, chain, d, frames)
        tissue = np.full(len(v), kind)
        if kind == MUSCLE:
            tissue[tendon_mask(v, f)] = TENDON
            # Forearm (calf) muscles that reach the hand (foot) are all tendon past the wrist (ankle).
            if chain is ARM_CHAIN and (vseg == FOREARM).any():
                tissue[(vseg >= PALM) & (vseg < THIGH)] = TENDON
            elif chain is LEG_CHAIN and (vseg == CALF).any():
                tissue[vseg == FOOT] = TENDON

        local = np.zeros_like(v)
        nloc = np.zeros_like(v)
        for s in np.unique(vseg):
            k = vseg == s
            local[k] = frames[s].to_local(v[k])
            nloc[k] = frames[s].dir_to_local(n[k])
        local2 = local.copy()
        nloc2 = nloc.copy()
        for s in np.unique(seg2):
            k = (seg2 == s) & (w2 > 0)
            local2[k] = frames[s].to_local(v[k])
            nloc2[k] = frames[s].dir_to_local(n[k])
        fibre = fibre_coordinate(v) if kind == MUSCLE else np.zeros(len(v))
        if np.abs(local).max() > 2.5:
            print("far from its segment:", m["name"], "seg", np.bincount(vseg).argmax(), "max local", round(float(np.abs(local).max()), 1))
        m.update(v=v, f=f, n=n, seg=vseg, tissue=tissue, local=local, nloc=nloc,
                 seg2=seg2, w2=w2, local2=local2, nloc2=nloc2, fibre=fibre)
        out.append(m)

    # ---- colours: slight per-structure variation so neighbours can be told apart
    def colour(m):
        h = (zlib.crc32(m["name"].encode()) % 1000) / 1000.0
        if m["kind"] == BONE:
            base = np.array([0.93, 0.89, 0.78]) if "cartilage" not in m["low"] else np.array([0.80, 0.86, 0.88])
            return base * (0.94 + 0.06 * h)
        if m["kind"] == TENDON:
            return np.array([0.90, 0.92, 0.88])
        return np.array(colorsys.hsv_to_rgb(0.995 + 0.03 * h - 0.015, 0.72 - 0.12 * h, 0.62 + 0.14 * ((h * 7) % 1)))

    bake_occlusion(out)
    tendon_rgb = np.array([0.91, 0.90, 0.84])
    labels = []
    structures = []
    used = set()
    vb, ib, base = [], [], 0
    for sid, m in enumerate(out):
        structures.append(dict(id=sid, name=m["name"], kind=int(m["kind"]), bp3d=m["fj"]))
        col = np.tile(colour(m), (len(m["v"]), 1))
        col[(m["tissue"] == TENDON) & (m["kind"] == MUSCLE)] = tendon_rgb
        rec = np.zeros(len(m["v"]), dtype=VERTEX)
        rec["p"] = m["local"]
        rec["n"] = np.clip(np.round(m["nloc"] * 127), -127, 127)
        rec["seg"] = m["seg"]
        rec["p2"] = m["local2"]
        rec["n2"] = np.clip(np.round(m["nloc2"] * 127), -127, 127)
        rec["seg2"] = m["seg2"]
        rec["w2"] = np.round(m["w2"] * 255)
        rec["ao"] = np.round(np.clip(m["ao"], 0, 1) * 255)
        rec["fibre"] = m["fibre"]
        rec["c"] = np.round(col * 255)
        rec["t"] = m["tissue"]
        rec["id"] = sid
        vb.append(rec)
        ib.append((m["f"] + base).astype("<u4"))
        base += len(m["v"])

        for li, (sub, text) in enumerate(LABELS):
            # Bone labels only match bones ("ulna" must not match flexor carpi ulnaris).
            # A key ending in "$" must end the name ("extensor digitorum$" is not "... longus").
            found = m["low"].endswith(sub[:-1]) if sub.endswith("$") else sub in m["low"]
            if found and text not in used and (li < BONE_LABELS) == (m["kind"] == BONE):
                used.add(text)
                # Anchor on the surface, at the outermost point of the middle of the structure.
                s = np.bincount(m["seg"]).argmax()
                fr = frames[s]
                k = np.where(m["seg"] == s)[0]
                loc = m["local"][k]
                mid = np.abs(loc[:, 0] - np.median(loc[:, 0])) < 0.15 * max(np.ptp(loc[:, 0]), 1e-6)
                cand = k[mid] if mid.any() else k
                axis_d = seg_distance(m["v"][cand], fr.start, fr.end) if s not in (TORSO, TORSO_MID) else \
                    np.linalg.norm((m["v"][cand] - m["v"].mean(0))[:, :2], axis=1) + np.abs(m["v"][cand][:, 1] - fr.start[1])
                a = cand[axis_d.argmax()]
                labels.append(dict(name=text, layer=int(m["kind"]), seg=int(s), anchor=[round(float(x), 4) for x in m["local"][a]],
                                   normal=[round(float(x), 3) for x in m["nloc"][a]]))
                break

    V = np.concatenate(vb)
    I = np.concatenate(ib).ravel()
    dst = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "assets", "anatomy")
    os.makedirs(dst, exist_ok=True)
    with open(os.path.join(dst, "model.bin"), "wb") as fh:
        fh.write(b"ALM2" + struct.pack("<II", len(V), len(I)))
        fh.write(V.tobytes())
        fh.write(I.tobytes())
    meta = dict(
        attribution="BodyParts3D, (c) The Database Center for Life Science, licensed under CC Attribution 4.0 International",
        segmentCount=SEG_COUNT,
        restLengthMm={str(s): round(float(fr.length), 2) for s, fr in frames.items()},
        torsoHalfWidthRatio=round(float(abs(shoulder[0] - mid_x) / frames[TORSO].length), 4),
        labels=labels,
        structures=structures,
    )
    json.dump(meta, open(os.path.join(dst, "model.json"), "w"), indent=1)
    print(f"{len(out)} structures, {len(V)} vertices, {len(I) // 3} triangles, {os.path.getsize(os.path.join(dst, 'model.bin')) / 1e6:.1f} MB")
    for c in ("arm", "leg", "torso"):
        print(c, sum(len(m["f"]) for m in out if m["chain"] == c or (c == "torso" and m["kind"] == BONE and False)))
    print("unlabelled:", [t for _, t in LABELS if t not in used])
    print("rest lengths mm:", meta["restLengthMm"])
    if preview:
        render_preview(out, frames, preview)
        render_posed(out, frames, preview.replace(".png", "_posed.png"))
    return out


def render_preview(out, frames, path):
    """Orthographic front/back renders coloured by tissue and by bound segment (debug aid)."""
    from PIL import Image
    v = np.concatenate([m["v"] for m in out])
    n = np.concatenate([m["n"] for m in out])
    tissue = np.concatenate([m["tissue"] for m in out])
    seg = np.concatenate([m["seg"] for m in out])
    f = np.concatenate([m["f"] + o for m, o in zip(out, np.cumsum([0] + [len(m["v"]) for m in out[:-1]]))])
    # sample points on triangles for a dense splat
    rng = np.random.default_rng(0)
    area = np.linalg.norm(np.cross(v[f[:, 1]] - v[f[:, 0]], v[f[:, 2]] - v[f[:, 0]]), axis=1)
    pick = rng.choice(len(f), 3_000_000, p=area / area.sum())
    r = rng.random((len(pick), 2)); r[r.sum(1) > 1] = 1 - r[r.sum(1) > 1]
    bary = np.c_[1 - r.sum(1), r]
    P = (v[f[pick]] * bary[:, :, None]).sum(1)
    N = (n[f[pick]] * bary[:, :, None]).sum(1)
    T = tissue[f[pick][:, 0]]; S = seg[f[pick][:, 0]]
    tis_col = np.array([[0.93, 0.89, 0.78], [0.72, 0.22, 0.2], [0.95, 0.95, 1.0]])
    seg_col = np.array([colorsys.hsv_to_rgb((i * 0.381) % 1, 0.8, 1) for i in range(SEG_COUNT)])
    scale, W, H = 0.62, 330, 1000
    panels = []
    for sign in (-1, 1):  # view from front (-y) and from back
        for cols in (tis_col[T], seg_col[S]):
            x = ((P[:, 0] * -sign + 330) * scale).astype(int)
            y = ((1480 - P[:, 2]) * scale).astype(int)
            depth = P[:, 1] * sign
            shade = 0.35 + 0.65 * np.clip(N[:, 1] * -sign * -1, 0, 1)
            ok = (x >= 0) & (x < W) & (y >= 0) & (y < H)
            order = np.argsort(-depth[ok])
            img = np.full((H, W, 3), 0.12)
            img[y[ok][order], x[ok][order]] = cols[ok][order] * shade[ok][order, None]
            panels.append(img)
    Image.fromarray((np.concatenate(panels, 1) * 255).astype(np.uint8)).save(path)


def render_posed(out, frames, path):
    """Bends the elbow, wrist, fingers, hip and knee and renders the skinned result (debug aid)."""
    from PIL import Image

    def rot(axis, deg):
        a = np.radians(deg); axis = unit(axis)
        K = np.array([[0, -axis[2], axis[1]], [axis[2], 0, -axis[0]], [-axis[1], axis[0], 0]])
        return np.eye(3) + np.sin(a) * K + (1 - np.cos(a)) * K @ K

    # world transform (R, t) per segment: p' = R p + t, built down each chain
    T = {s: (np.eye(3), np.zeros(3)) for s in range(SEG_COUNT)}

    def bend(seg, parent, deg, axis=None):
        Rp, tp = T[parent]
        pivot = frames[seg].start
        R = Rp @ rot(frames[seg].R[:, 1] if axis is None else axis, deg)
        T[seg] = (R, Rp @ pivot + tp - R @ pivot)

    bend(UPPER_ARM, TORSO, 40, np.array([0.0, 1.0, 0.0]))   # abduct the arm
    bend(FOREARM, UPPER_ARM, -80)
    bend(PALM, FOREARM, -35)
    for base in (THUMB, INDEX, MIDDLE, RING, LITTLE):
        bend(base, PALM, -15 if base == THUMB else -50)
        bend(base + 1, base, -50)
        bend(base + 2, base + 1, -30)
    bend(THIGH, TORSO, -50)
    bend(CALF, THIGH, 80)
    bend(FOOT, CALF, 0)

    pts, cols = [], []
    rng = np.random.default_rng(1)
    for m in out:
        v, f = m["v"], m["f"]
        A = np.stack([T[int(s)][0] for s in m["seg"]]); a = np.stack([T[int(s)][1] for s in m["seg"]])
        B = np.stack([T[int(s)][0] for s in m["seg2"]]); b = np.stack([T[int(s)][1] for s in m["seg2"]])
        w = m["w2"][:, None]
        pv = (1 - w) * (np.einsum("nij,nj->ni", A, v) + a) + w * (np.einsum("nij,nj->ni", B, v) + b)
        nv = unit_rows((1 - w) * np.einsum("nij,nj->ni", A, m["n"]) + w * np.einsum("nij,nj->ni", B, m["n"]))
        area = np.linalg.norm(np.cross(pv[f[:, 1]] - pv[f[:, 0]], pv[f[:, 2]] - pv[f[:, 0]]), axis=1) + 1e-9
        pick = rng.choice(len(f), max(200, int(area.sum() * 2.5)), p=area / area.sum())
        r = rng.random((len(pick), 2)); r[r.sum(1) > 1] = 1 - r[r.sum(1) > 1]
        bary = np.c_[1 - r.sum(1), r]
        P = (pv[f[pick]] * bary[:, :, None]).sum(1)
        N = (nv[f[pick]] * bary[:, :, None]).sum(1)
        base = np.array([0.93, 0.89, 0.78]) if m["kind"] == BONE else np.array([0.72, 0.22, 0.2])
        tis = m["tissue"][f[pick][:, 0]]
        c = np.where((tis == TENDON)[:, None], np.array([0.92, 0.92, 0.88]), base)
        ao = (m["ao"][f[pick]] * bary).sum(1)
        pts.append(np.c_[P, N]); cols.append(c * ao[:, None])
    P = np.concatenate(pts); C = np.concatenate(cols)
    scale, W, H = 0.62, 620, 1000
    panels = []
    # front view, then a view from the body's right side (so elbow and knee flexion show)
    for ax, flip, depth_axis, depth_sign, offset in ((0, 1.0, 1, -1.0, 500), (1, -1.0, 0, -1.0, 420)):
        x = ((P[:, ax] * flip + offset) * scale).astype(int)
        y = ((1480 - P[:, 2]) * scale).astype(int)
        depth = P[:, depth_axis] * depth_sign          # larger = nearer the viewer
        shade = 0.45 + 0.55 * np.clip(P[:, 3 + depth_axis] * depth_sign, 0, 1)
        ok = (x >= 0) & (x < W) & (y >= 0) & (y < H)
        order = np.argsort(depth[ok])
        img = np.full((H, W, 3), 0.12)
        img[y[ok][order], x[ok][order]] = np.clip(C[ok][order] * 1.35 * shade[ok][order, None], 0, 1)
        panels.append(img)
    Image.fromarray((np.concatenate(panels, 1) * 255).astype(np.uint8)).save(path)


def unit_rows(a):
    return a / np.maximum(np.linalg.norm(a, axis=1, keepdims=True), 1e-9)


if __name__ == "__main__":
    main()
