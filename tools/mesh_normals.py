"""
Normals that survive decimation.

Vertex-clustering decimation (build_meshes.decimate) welds the two faces of thin structures
(tendons, aponeuroses, flat muscles) into the same vertices. A plain averaged vertex normal
then sums face normals that point in opposite directions: it comes out near zero or pointing
the wrong way, and the shader lights those areas as flat, speckled patches.

split_normals() gives every vertex one copy per smooth surface that meets there: incident
faces are grouped by (signed) normal direction, and a group that bends by more than
`crease_deg` gets its own copy of the vertex with its own angle-weighted normal. Opposite
sides of a welded sheet have opposite winding, so they always separate.
"""
import numpy as np


def face_normals(v, f):
    fn = np.cross(v[f[:, 1]] - v[f[:, 0]], v[f[:, 2]] - v[f[:, 0]])
    area = np.linalg.norm(fn, axis=1)
    return fn / np.maximum(area[:, None], 1e-12), area * 0.5


def corner_angles(v, f):
    ang = np.zeros(f.shape)
    for i in range(3):
        a = v[f[:, (i + 1) % 3]] - v[f[:, i]]
        b = v[f[:, (i + 2) % 3]] - v[f[:, i]]
        c = (a * b).sum(1) / np.maximum(np.linalg.norm(a, axis=1) * np.linalg.norm(b, axis=1), 1e-12)
        ang[:, i] = np.arccos(np.clip(c, -1, 1))
    return ang


def split_normals(v, f, crease_deg=70.0):
    """
    Returns (source, f2, n): `source[i]` is the original vertex that new vertex i copies,
    `f2` the faces over the new vertices, `n` the unit normal of every new vertex.
    """
    fn, area = face_normals(v, f)
    ok = area > 1e-12
    weight = corner_angles(v, f) * ok[:, None]          # angle-weighted: no long-sliver bias
    cos_crease = np.cos(np.radians(crease_deg))

    corners_v = f.ravel()
    corners_f = np.repeat(np.arange(len(f)), 3)
    order = np.argsort(corners_v, kind="stable")
    starts = np.searchsorted(corners_v[order], np.arange(len(v) + 1))

    new_index = np.empty(len(corners_v), np.int64)       # new vertex for every face corner
    source, normals = [], []
    w_flat = weight.ravel()
    for vi in range(len(v)):
        cs = order[starts[vi]:starts[vi + 1]]
        if len(cs) == 0:
            continue
        fs = corners_f[cs]
        # largest faces seed the groups
        rank = np.argsort(-(w_flat[cs] * area[fs]))
        group_n = []
        group_of = np.empty(len(cs), np.int64)
        for r in rank:
            n_f = fn[fs[r]]
            best, best_dot = -1, cos_crease
            for g, gn in enumerate(group_n):
                d = gn @ n_f / max(np.linalg.norm(gn), 1e-12)
                if d > best_dot:
                    best, best_dot = g, d
            if best < 0:
                group_n.append(n_f * max(w_flat[cs[r]], 1e-6))
                best = len(group_n) - 1
            else:
                group_n[best] = group_n[best] + n_f * max(w_flat[cs[r]], 1e-6)
            group_of[r] = best
        base = len(source)
        for gn in group_n:
            source.append(vi)
            normals.append(gn / max(np.linalg.norm(gn), 1e-12))
        new_index[cs] = base + group_of
    f2 = new_index.reshape(-1, 3)
    return np.array(source), f2, np.array(normals)
