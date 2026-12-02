#!/usr/bin/env python3
"""
Checks and repairs where the on-screen labels point (model.json "labels").

  python3 tools/fix_labels.py app/src/main/assets/anatomy/model.bin app/src/main/assets/anatomy/model.json [--check]

build_meshes.py anchors a label at the point of its structure farthest from the limb's axis,
which can lie on a deep or hidden face (under another muscle, against the ribs). The label is
then drawn over whatever covers that point. This tool finds each label's structure in
model.bin (the connected piece of mesh the old anchor sits on) and moves the anchor to a point
that is really exposed: nothing else lies outside it along its normal. Among exposed points it
takes one near the middle of the structure, facing the way most of its exposed surface faces.

Only structures of the same region (arm, leg or trunk) count as cover: in the rest pose the arm
hangs beside the trunk, but it moves, so the trunk must not hide the inside of the arm.

Bone labels are tested against other bones only (they show when the muscles are off).
--check reports without writing.
"""
import json, os, sys
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import fix_model_normals as fm

CELL = 4.0          # mm, occupancy grid
REACH = 300.0       # mm, how far outside a point must be clear: far enough to cross the hollow trunk


def rest_pose(V):
    world = fm.rest_transforms(V)
    seg = V["seg"].astype(int)
    M3 = np.stack([world[s][:3, :3] for s in range(fm.COUNT)])
    Mt = np.stack([world[s][:3, 3] for s in range(fm.COUNT)])
    W = (np.einsum("nij,nj->ni", M3[seg], V["p"].astype(float)) + Mt[seg]) * fm.TORSO_MM
    N = np.einsum("nij,nj->ni", M3[seg], V["n"] / 127.0)
    N /= np.maximum(np.linalg.norm(N, axis=1, keepdims=True), 1e-9)
    return W, N, M3, Mt


def structures(V, W, I):
    """
    Connected pieces of mesh, one per anatomical structure. Vertices that were split for
    normals are joined again; they share position, colour, tissue and fibre coordinate.
    Position alone is not enough: neighbouring BodyParts3D structures share boundary points.
    """
    key = np.c_[np.round(W, 3), V["c"].astype(float), V["t"].astype(float), V["fibre"].astype(float)]
    _, weld = np.unique(key, axis=0, return_inverse=True)
    weld = weld.ravel()
    comp = fm.components(weld.max() + 1, weld[I])
    return comp[weld]


def keys(p):
    return np.floor(p / CELL).astype(np.int64) @ np.array([1 << 42, 1 << 21, 1])


class Occupancy:
    """Which grid cells hold surface of which structure (vertices and triangle centres)."""

    def __init__(self, W, I, comp, use):
        pts = np.concatenate([W[use], W[I].mean(1)[use[I[:, 0]]]])
        owner = np.concatenate([comp[use], comp[I[:, 0]][use[I[:, 0]]]])
        k = keys(pts)
        order = np.lexsort((owner, k))
        self.k, self.owner = k[order], owner[order]

    def blocked(self, pts, own):
        """True where a cell holds a structure other than `own`."""
        k = keys(pts)
        lo = np.searchsorted(self.k, k, "left")
        hi = np.searchsorted(self.k, k, "right")
        out = np.zeros(len(pts), bool)
        for i in np.nonzero(hi > lo)[0]:
            out[i] = (self.owner[lo[i]:hi[i]] != own).any()
        return out


def clear_distance(occ, W, N, idx, own):
    """Per vertex in idx: distance (mm) along its normal to the first other structure, up to REACH."""
    steps = np.arange(5.0, REACH + 0.1, 3.0)
    dist = np.full(len(idx), REACH)
    alive = np.ones(len(idx), bool)
    for t in steps:
        a = np.nonzero(alive)[0]
        if len(a) == 0:
            break
        hit = occ.blocked(W[idx[a]] + N[idx[a]] * t, own)
        dist[a[hit]] = t
        alive[a[hit]] = False
    return dist


def main():
    model, meta_path = sys.argv[1], sys.argv[2]
    check_only = "--check" in sys.argv
    V, I = fm.load(model)
    W, N, M3, Mt = rest_pose(V)
    comp = structures(V, W, I)
    tissue = V["t"]
    seg_all = V["seg"].astype(int)
    region = np.where(seg_all == 22, 0, np.where(seg_all >= 19, 2, np.where(seg_all >= 1, 1, 0)))  # trunk, arm, leg
    occ_all = [Occupancy(W, I, comp, region == r) for r in range(3)]
    occ_bone = [Occupancy(W, I, comp, (region == r) & (tissue == 0)) for r in range(3)]
    meta = json.load(open(meta_path))
    moved = 0
    for lab in meta["labels"]:
        s = lab["seg"]
        a = (M3[s] @ np.array(lab["anchor"]) + Mt[s]) * fm.TORSO_MM
        d = np.linalg.norm(W - a, axis=1)
        v0 = int(d.argmin())
        if d[v0] > 2.0:
            print(f"!! {lab['name']}: old anchor is {d[v0]:.1f} mm from the mesh; left alone")
            continue
        c = comp[v0]
        idx = np.nonzero(comp == c)[0]
        r = np.bincount(region[idx], minlength=3).argmax()
        occ = (occ_bone if lab["layer"] == 0 else occ_all)[r]
        clear = clear_distance(occ, W, N, idx, c)
        before = clear[np.nonzero(idx == v0)[0][0]]
        exposed = clear >= REACH
        if not exposed.any():
            exposed = clear >= clear.max() - 1e-6       # deep structure: the least covered points
        # Which way the exposed surface mostly faces, and the middle of the structure's length.
        face = N[idx[exposed]].mean(0)
        face /= max(np.linalg.norm(face), 1e-9)
        P = W[idx]
        cen = P.mean(0)
        _, vec = np.linalg.eigh(np.cov((P - cen).T))
        t = (P - cen) @ vec[:, -1]
        span = max(np.ptp(t), 1e-6)
        score = N[idx] @ face - 1.5 * np.abs(t - np.median(t[exposed])) / span
        score[~exposed] = -1e9
        v1 = int(idx[score.argmax()])
        after = clear[score.argmax()]
        flag = "ok   " if before >= REACH else "MOVED"
        if before < REACH:
            moved += 1
        ant = N[v1] @ np.array([0.0, 0.0, 1.0])  # torso frame: z anterior
        print(f"{flag} {lab['name']:32s} clear {before:4.0f} -> {after:4.0f} mm  faces {'anterior' if ant > 0.35 else 'posterior' if ant < -0.35 else 'side'} {'lateral' if N[v1][1] > 0.35 else 'medial' if N[v1][1] < -0.35 else ''}"
              f"  ({len(idx)} verts)")
        if before < REACH:
            lab["seg"] = int(V["seg"][v1])
            lab["anchor"] = [round(float(x), 4) for x in V["p"][v1]]
            n = V["n"][v1] / 127.0
            lab["normal"] = [round(float(x), 3) for x in n / max(np.linalg.norm(n), 1e-9)]
    print(f"{moved} of {len(meta['labels'])} labels were anchored on a covered point")
    if not check_only:
        json.dump(meta, open(meta_path, "w"), indent=1)
        print("wrote", meta_path)


if __name__ == "__main__":
    main()
