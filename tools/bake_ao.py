#!/usr/bin/env python3
"""
Ray-traced ambient occlusion for the anatomy mesh, per vertex.

  python3 tools/bake_ao.py app/src/main/assets/anatomy/model.bin [out.bin] [--samples 64]
  (needs the trimesh and embreex Python modules; run after build_meshes.py)

build_meshes.py estimates occlusion from a coarse occupancy grid. This replaces that estimate
(the `ao` byte of every vertex) with a measurement: rays are cast over the hemisphere above
the vertex, and anatomy within a few centimetres blocks them, nearer anatomy counting more. The whole body is in the scene,
including a mirrored left half, so the trunk shades the inside of the arm and the two sides
shade each other at the midline.

Bones are baked a second time against bones only and keep the brighter of the two values
blended towards it, so they still look right with the muscles switched off.
"""
import os, sys
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import fix_model_normals as fm

DISTANCE_MM = 40.0      # anatomy farther away than this casts no occlusion
LIFT_MM = 0.8           # rays start this far above the surface, clear of its own roughness
TORSO_MID = 22


def rest_positions(V):
    world = fm.rest_transforms(V)
    seg = V["seg"].astype(int)
    M3 = np.stack([world[s][:3, :3] for s in range(fm.COUNT)])
    Mt = np.stack([world[s][:3, 3] for s in range(fm.COUNT)])
    return (np.einsum("nij,nj->ni", M3[seg], V["p"].astype(float)) + Mt[seg]) * fm.TORSO_MM


def bake(P, N, tri_all, samples, seed=0):
    """
    Occlusion per vertex (1 = open, 0 = fully covered) of points P with unit normals N against
    the triangles `tri_all` = (points, triangles). Cosine-weighted rays; a hit at distance d
    blocks (1 - d / DISTANCE_MM) of its ray, so near contact is dark and distant cover is soft.
    """
    import trimesh
    from trimesh.ray.ray_pyembree import RayMeshIntersector
    pts, faces = tri_all
    rays = RayMeshIntersector(trimesh.Trimesh(pts, faces, process=False))
    rng = np.random.default_rng(seed)
    # tangent frame per vertex
    a = np.where(np.abs(N[:, :1]) < 0.9, [[1.0, 0, 0]], [[0, 1.0, 0]])
    T = np.cross(N, a); T /= np.linalg.norm(T, axis=1, keepdims=True)
    B = np.cross(N, T)
    origin = P + N * LIFT_MM
    blocked = np.zeros(len(P))
    for _ in range(samples):
        u1, u2 = rng.random(len(P)), rng.random(len(P))
        r, phi = np.sqrt(u1), 2 * np.pi * u2
        d = T * (r * np.cos(phi))[:, None] + B * (r * np.sin(phi))[:, None] + N * np.sqrt(1 - u1)[:, None]
        loc, ray, _ = rays.intersects_location(origin, d, multiple_hits=False)
        dist = np.linalg.norm(loc - origin[ray], axis=1)
        near = dist < DISTANCE_MM
        np.add.at(blocked, ray[near], 1 - dist[near] / DISTANCE_MM)
    return 1 - blocked / samples


def smooth(ao, tri, rounds):
    """Averages over mesh neighbours: per-vertex samples are noisy where structures touch."""
    for _ in range(rounds):
        acc = ao.copy(); cnt = np.ones(len(ao))
        for a, b in ((0, 1), (1, 2), (2, 0)):
            np.add.at(acc, tri[:, a], ao[tri[:, b]]); np.add.at(cnt, tri[:, a], 1)
            np.add.at(acc, tri[:, b], ao[tri[:, a]]); np.add.at(cnt, tri[:, b], 1)
        ao = acc / cnt
    return ao


def main():
    args = sys.argv[1:]
    src = args[0]
    dst = args[1] if len(args) > 1 and not args[1].startswith("--") else src
    samples = int(args[args.index("--samples") + 1]) if "--samples" in args else 64
    V, I = fm.load(src)
    W = rest_positions(V)
    world = fm.rest_transforms(V)
    seg = V["seg"].astype(int)
    N = np.einsum("nij,nj->ni", np.stack([world[s][:3, :3] for s in range(fm.COUNT)])[seg], V["n"] / 127.0)
    N /= np.maximum(np.linalg.norm(N, axis=1, keepdims=True), 1e-9)

    def scene(tri):
        """The triangles plus their mirror image across the midline (midline structures only once)."""
        side = tri[(seg[tri] != TORSO_MID).all(1)]
        return np.concatenate([W, W * [1.0, -1.0, 1.0]]), np.concatenate([tri, side[:, ::-1] + len(W)])

    ao = smooth(bake(W, N, scene(I), samples), I, 2)
    bone = V["t"] == 0
    bone_tri = I[bone[I].all(1)]
    alone = ao.copy()
    alone[bone] = smooth(bake(W, N, scene(bone_tri), samples), bone_tri, 2)[bone]
    # Bones: mostly as they are with nothing around them, a little of what the muscles add.
    ao = np.where(bone, 0.75 * alone + 0.25 * ao, ao)
    print("ao percentiles (5/25/50/75/95): muscle+tendon", np.round(np.percentile(ao[~bone], [5, 25, 50, 75, 95]), 2),
          "bone", np.round(np.percentile(ao[bone], [5, 25, 50, 75, 95]), 2))
    print("previous values:                muscle+tendon", np.round(np.percentile(V["ao"][~bone] / 255, [5, 25, 50, 75, 95]), 2),
          "bone", np.round(np.percentile(V["ao"][bone] / 255, [5, 25, 50, 75, 95]), 2))
    V["ao"] = np.round(np.clip(ao, 0, 1) * 255)
    fm.save(dst, V, I)
    print("wrote", dst)


if __name__ == "__main__":
    main()
