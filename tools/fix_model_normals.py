#!/usr/bin/env python3
"""
Repairs the normals and ambient occlusion of an existing model.bin in place of a full rebuild
(no BodyParts3D download needed).

  python3 tools/fix_model_normals.py app/src/main/assets/anatomy/model.bin [out.bin]

The rest pose is recovered from the file itself: muscle vertices near a joint are stored in
two segments' frames, which pins down how the segments sit relative to each other. Vertices
are then split where decimation welded opposite surfaces (see mesh_normals.py), normals are
recomputed in that rest pose, and occlusion is re-baked along the corrected normals.
"""
import os, struct, sys
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from mesh_normals import split_normals

COUNT = 23
TORSO_MM = 505.58
VERTEX = [("p", "<f4", 3), ("p2", "<f4", 3), ("fibre", "<f4"), ("n", "i1", 3), ("seg", "u1"), ("n2", "i1", 3), ("seg2", "u1"),
          ("c", "u1", 3), ("t", "u1"), ("w2", "u1"), ("ao", "u1"), ("id", "<u2")]
REST_MM = [505.58, 278.26, 235.9, 92.84, 43.0, 29.85, 22.72, 39.46, 23.34, 17.89, 44.16, 28.63, 17.47, 41.73, 28.25,
           14.85, 33.92, 21.2, 14.83, 443.18, 389.47, 207.9, 505.58]


def load(path):
    b = open(path, "rb").read()
    assert b[:4] == b"ALM2", "not an ALM2 file"
    nv, ni = struct.unpack("<II", b[4:12])
    V = np.frombuffer(b, dtype=VERTEX, count=nv, offset=12).copy()
    I = np.frombuffer(b, dtype="<u4", count=ni, offset=12 + nv * 44).reshape(-1, 3).astype(np.int64)
    return V, I


def save(path, V, I):
    with open(path, "wb") as fh:
        fh.write(b"ALM2" + struct.pack("<II", len(V), I.size))
        fh.write(V.tobytes())
        fh.write(I.astype("<u4").tobytes())


def rest_transforms(V):
    """4x4 per segment: segment-local -> torso-local (torso length units)."""
    seg, seg2, w2 = V["seg"].astype(int), V["seg2"].astype(int), V["w2"]
    p, p2 = V["p"].astype(float), V["p2"].astype(float)
    rel = {}
    for a in range(COUNT):
        for b in range(COUNT):
            k = (seg == a) & (seg2 == b) & (w2 > 0) & (a != b)
            if k.sum() < 4:
                continue
            X = np.c_[p2[k], np.ones(k.sum())]
            sol, *_ = np.linalg.lstsq(X, p[k], rcond=None)
            M = np.eye(4); M[:3, :3] = sol[:3].T; M[:3, 3] = sol[3]
            rel[(a, b)] = M
    world = {0: np.eye(4), 22: np.eye(4)}
    changed = True
    while changed:
        changed = False
        for (a, b), M in rel.items():
            if a in world and b not in world:
                world[b] = world[a] @ M; changed = True
            elif b in world and a not in world:
                world[a] = world[b] @ np.linalg.inv(M); changed = True
    for s in range(COUNT):      # no blended vertices (thumb tip): straight on from the parent
        if s not in world and s - 1 in world:
            M = np.eye(4); M[:3, :3] *= REST_MM[s] / REST_MM[s - 1]; M[0, 3] = 1.0
            world[s] = world[s - 1] @ M
    # Re-orthonormalise each rotation part (the fit adds a little shear) and set its scale.
    for s, M in world.items():
        U, S, Wt = np.linalg.svd(M[:3, :3])
        M[:3, :3] = U @ Wt * (REST_MM[s] / TORSO_MM)
    return world


def components(n, f):
    """Connected pieces of the mesh (one per structure, near enough)."""
    parent = np.arange(n)

    def find(i):
        while parent[i] != i:
            parent[i] = parent[parent[i]]
            i = parent[i]
        return i

    for a, b in np.concatenate([f[:, [0, 1]], f[:, [1, 2]]]):
        ra, rb = find(a), find(b)
        if ra != rb:
            parent[ra] = rb
    return np.unique([find(i) for i in range(n)], return_inverse=True)[1].ravel()


HAND = range(3, 19)         # PALM .. LITTLE + 2
FOOT, FOREARM, CALF = 21, 2, 20
TENDON_RGB = np.array([0.91, 0.90, 0.84])


def extrinsic_tendons(V, I):
    """
    Muscles whose belly lies in the forearm (or calf) and that reach into the hand (or foot):
    everything past the wrist (or ankle) is tendon. Returns the vertices to mark as tendon.
    """
    seg, t = V["seg"].astype(int), V["t"]
    comp = components(len(V), I)
    mark = np.zeros(len(V), bool)
    for c in np.unique(comp[t > 0]):
        k = comp == c
        if (t[k] == 0).any():
            continue
        segs = set(np.unique(seg[k]).tolist())
        if FOREARM in segs and segs & set(HAND):
            mark |= k & np.isin(seg, list(HAND))
        if CALF in segs and FOOT in segs:
            mark |= k & (seg == FOOT)
    return mark


def bake_occlusion(v, n, f, bone):
    """Same model as build_meshes.bake_occlusion, on the repaired normals (mm)."""
    cell = 3.0
    key = lambda pts: np.floor(pts / cell).astype(np.int64) @ np.array([1 << 42, 1 << 21, 1])
    everything = np.unique(key(v))
    bones = np.unique(key(v[bone]))

    def occupied(g, pts):
        k = key(pts)
        i = np.clip(np.searchsorted(g, k), 0, len(g) - 1)
        return g[i] == k

    occ = np.zeros(len(v))
    for dist, weight in ((5.0, 0.24), (9.0, 0.2), (15.0, 0.16), (24.0, 0.1)):
        q = v + n * dist
        occ += weight * np.where(bone, occupied(bones, q), occupied(everything, q))
    for _ in range(3):
        acc = occ.copy(); cnt = np.ones(len(occ))
        for a, b in ((0, 1), (1, 2), (2, 0)):
            np.add.at(acc, f[:, a], occ[f[:, b]]); np.add.at(cnt, f[:, a], 1)
            np.add.at(acc, f[:, b], occ[f[:, a]]); np.add.at(cnt, f[:, b], 1)
        occ = acc / cnt
    return 1 - occ


def main():
    src = sys.argv[1]
    dst = sys.argv[2] if len(sys.argv) > 2 else src
    V, I = load(src)
    tendon = extrinsic_tendons(V, I) & (V["t"] == 1)
    V["t"][tendon] = 2
    V["c"][tendon] = np.round(TENDON_RGB * 255)
    print(f"{tendon.sum()} vertices of forearm/calf muscles past the wrist/ankle marked as tendon")
    world = rest_transforms(V)
    seg = V["seg"].astype(int)
    seg2 = V["seg2"].astype(int)
    M3 = np.stack([world[s][:3, :3] for s in range(COUNT)])
    Mt = np.stack([world[s][:3, 3] for s in range(COUNT)])
    W = (np.einsum("nij,nj->ni", M3[seg], V["p"].astype(float)) + Mt[seg]) * TORSO_MM   # rest pose, mm

    source, F, N = split_normals(W, I)
    print(f"vertices {len(V)} -> {len(source)} after splitting welded surfaces")
    out = V[source].copy()

    def to_local(normals, segs):
        inv = np.linalg.inv(M3[segs])
        # directions: local = M^-1 world (rotation + uniform scale, so no inverse-transpose needed)
        loc = np.einsum("nij,nj->ni", inv, normals)
        return loc / np.maximum(np.linalg.norm(loc, axis=1, keepdims=True), 1e-12)

    s1, s2 = seg[source], seg2[source]
    out["n"] = np.clip(np.round(to_local(N, s1) * 127), -127, 127)
    out["n2"] = np.clip(np.round(to_local(N, s2) * 127), -127, 127)
    ao = bake_occlusion(W[source], N, F, out["t"] == 0)
    out["ao"] = np.round(np.clip(ao, 0, 1) * 255)
    save(dst, out, F)
    print(f"wrote {dst}: {len(out)} vertices, {len(F)} triangles, {os.path.getsize(dst) / 1e6:.1f} MB")


if __name__ == "__main__":
    main()
