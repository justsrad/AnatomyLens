#!/usr/bin/env python3
"""
Adds the rig's rest pose to model.json for the Filament renderer (render/filament/).

  python3 tools/export_bind.py app/src/main/assets/anatomy/model.bin app/src/main/assets/anatomy/model.json

Filament skins vertices the usual way: a vertex has one position in a shared "bind" space and
every bone matrix is pose * inverse(bind). model.bin stores each vertex in its own segment's
frame instead, so this writes, for every segment, the matrix that maps segment-local
coordinates to bind space ("bindMatrices", column-major 4x4).

Bind space is the torso frame in millimetres with its lateral axis flipped so it has the
handedness of the real (right) body: x down the torso, y towards the body's left, z anterior.
The left side is drawn mirrored across y = 0 ("mirrorAxis": 1).
"""
import json, os, sys
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import fix_model_normals as fm

MIRROR = np.diag([1.0, -1.0, 1.0, 1.0])


def bind_matrices(V):
    world = fm.rest_transforms(V)              # segment-local -> torso-local (torso length units)
    S = np.diag([fm.TORSO_MM] * 3 + [1.0])
    return {s: MIRROR @ S @ world[s] for s in range(fm.COUNT)}


def check(V, B):
    """How far the secondary (blend) position lands from the primary one, in mm."""
    seg, seg2, w2 = V["seg"].astype(int), V["seg2"].astype(int), V["w2"]
    k = (w2 > 0) & (seg != seg2)
    p = np.c_[V["p"][k], np.ones(k.sum())]
    p2 = np.c_[V["p2"][k], np.ones(k.sum())]
    a = np.einsum("nij,nj->ni", np.stack([B[s] for s in seg[k]]), p)[:, :3]
    b = np.einsum("nij,nj->ni", np.stack([B[s] for s in seg2[k]]), p2)[:, :3]
    err = np.linalg.norm(a - b, axis=1)
    return np.percentile(err, [50, 90, 99, 100]), np.average(err, weights=w2[k])


def main():
    model, meta_path = sys.argv[1], sys.argv[2]
    V, _ = fm.load(model)
    B = bind_matrices(V)
    pct, wmean = check(V, B)
    print("blend mismatch mm (50/90/99/max):", np.round(pct, 2), "weighted mean", round(float(wmean), 2))
    meta = json.load(open(meta_path))
    meta["bindMatrices"] = [[round(float(x), 6) for x in B[s].T.ravel()] for s in range(fm.COUNT)]
    meta["mirrorAxis"] = 1
    json.dump(meta, open(meta_path, "w"), indent=1)
    print("wrote", meta_path)


if __name__ == "__main__":
    main()
