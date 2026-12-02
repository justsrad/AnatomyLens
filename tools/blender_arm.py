#!/usr/bin/env python3
"""
Builds a Blender scene of the right arm from AnatomyLens's model.bin and renders it with Cycles.

  python3 tools/blender_arm.py <model.bin> <out-dir> [--samples 128] [--no-render]
  (needs the `bpy` Python module, or run inside Blender: blender -b -P tools/blender_arm.py -- <model.bin> <out-dir>)

Writes <out-dir>/arm.blend, arm.glb and arm_render.png.

The arm (every triangle bound to the upper arm, forearm, palm or fingers) is placed in its rest
pose in metres, Z up, the front of the body facing -Y. It becomes three objects (Bones, Muscles,
Tendons) with physically based materials: subsurface scattering, a wet clear coat, and fibre
ridges driven by the mesh's "fibre" attribute (mm across each muscle's fibres).
"""
import math, os, sys
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import fix_model_normals as fm
import bpy

ARM_SEGS = range(1, 19)
NAMES = ["Bones", "Muscles", "Tendons"]


def load_arm(path):
    V, I = fm.load(path)
    world = fm.rest_transforms(V)
    seg = V["seg"].astype(int)
    M3 = np.stack([world[s][:3, :3] for s in range(fm.COUNT)])
    Mt = np.stack([world[s][:3, 3] for s in range(fm.COUNT)])
    W = (np.einsum("nij,nj->ni", M3[seg], V["p"].astype(float)) + Mt[seg]) * fm.TORSO_MM   # mm: down, lateral, anterior
    # -> Blender metres: X = body's left (so the right arm is on the viewer's left), Y = back, Z = up
    P = np.c_[-W[:, 1], -W[:, 2], -W[:, 0]] * 0.001
    arm = np.isin(seg, list(ARM_SEGS))
    tri = I[arm[I].all(1)]
    return V, P, tri


def make_object(name, V, P, tri):
    used, inv = np.unique(tri, return_inverse=True)
    f = inv.reshape(-1, 3)
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata(P[used].tolist(), [], f.tolist())
    mesh.validate()
    mesh.update()
    mesh.polygons.foreach_set("use_smooth", [True] * len(mesh.polygons))
    col = mesh.color_attributes.new("Col", "FLOAT_COLOR", "POINT")
    rgb = (V["c"][used] / 255.0) ** 2.2
    col.data.foreach_set("color", np.c_[rgb, np.ones(len(used))].astype(np.float32).ravel())
    for attr, values in (("fibre", V["fibre"][used]), ("ao", V["ao"][used] / 255.0)):
        a = mesh.attributes.new(attr, "FLOAT", "POINT")
        a.data.foreach_set("value", values.astype(np.float32))
    obj = bpy.data.objects.new(name, mesh)
    bpy.context.scene.collection.objects.link(obj)
    return obj


def material(kind):
    m = bpy.data.materials.new(NAMES[kind])
    m.use_nodes = True
    nt = m.node_tree
    N, L = nt.nodes, nt.links
    bsdf = N["Principled BSDF"]

    def node(type_, **props):
        n = N.new(type_)
        for k, v in props.items():
            setattr(n, k, v)
        return n

    def math_(op, a, b=None):
        n = node("ShaderNodeMath", operation=op)
        for i, v in enumerate((a, b)):
            if v is None:
                continue
            if isinstance(v, (int, float)):
                n.inputs[i].default_value = v
            else:
                L.new(v, n.inputs[i])
        return n.outputs[0]

    def mix_rgb(blend, fac, a, b):
        n = node("ShaderNodeMix", data_type="RGBA", blend_type=blend)
        for sock, v in ((n.inputs["Factor"], fac), (n.inputs["A"], a), (n.inputs["B"], b)):
            if hasattr(v, "is_linked"):
                L.new(v, sock)
            elif isinstance(v, (int, float)):
                sock.default_value = v
            else:
                sock.default_value = (*v, 1.0)
        return n.outputs["Result"]

    col = node("ShaderNodeVertexColor", layer_name="Col").outputs["Color"]
    fibre = node("ShaderNodeAttribute", attribute_name="fibre").outputs["Fac"]
    ao = node("ShaderNodeAttribute", attribute_name="ao").outputs["Fac"]
    coords = node("ShaderNodeTexCoord").outputs["Object"]

    def noise(scale, detail=3.0):
        n = node("ShaderNodeTexNoise")
        n.inputs["Scale"].default_value = scale
        n.inputs["Detail"].default_value = detail
        L.new(coords, n.inputs["Vector"])
        return n.outputs["Fac"]

    patchy = noise(110.0)       # slow colour variation (object space is metres)
    grain = noise(1400.0)

    def stripes(freq):          # 0..1 ridges across the fibres; `fibre` is in mm
        wobble = math_("MULTIPLY", math_("SINE", math_("MULTIPLY", fibre, freq * 0.13)), 1.7)
        return math_("ADD", math_("MULTIPLY", math_("SINE", math_("ADD", math_("MULTIPLY", fibre, freq), wobble)), 0.5), 0.5)

    bump = node("ShaderNodeBump")
    L.new(bump.outputs["Normal"], bsdf.inputs["Normal"])

    if kind == 1:       # muscle: deep red, darker between fascicles, wet film, light scatters inside
        ridges = math_("ADD", math_("MULTIPLY", stripes(2.3), 0.6), math_("MULTIPLY", stripes(6.1), 0.4))
        base = mix_rgb("MULTIPLY", 1.0, col, (0.62, 0.42, 0.40))
        base = mix_rgb("MULTIPLY", 1.0, base, mix_rgb("MIX", ridges, (0.45, 0.45, 0.45), (1.0, 1.0, 1.0)))
        base = mix_rgb("MULTIPLY", 1.0, base, mix_rgb("MIX", patchy, (0.7, 0.7, 0.7), (1.1, 1.1, 1.1)))
        height = math_("ADD", ridges, math_("MULTIPLY", grain, 0.3))
        settings = dict(rough=0.48, sss=0.4, radius=(0.9, 0.25, 0.15), sss_scale=0.004, coat=0.55, coat_rough=0.28, bump=0.8, dist=0.0008)
    elif kind == 2:     # tendon: dense collagen, pearly white
        ridges = stripes(5.0)
        base = mix_rgb("MIX", 0.3, col, (0.78, 0.76, 0.68))
        base = mix_rgb("MULTIPLY", 1.0, base, mix_rgb("MIX", ridges, (0.8, 0.8, 0.8), (1.0, 1.0, 1.0)))
        height = math_("ADD", ridges, math_("MULTIPLY", grain, 0.2))
        settings = dict(rough=0.34, sss=0.25, radius=(0.8, 0.6, 0.45), sss_scale=0.002, coat=0.55, coat_rough=0.2, bump=0.35, dist=0.0003)
    else:               # bone: warm ivory, mottled and finely pitted, satin
        pits = noise(3100.0, 2.0)
        base = mix_rgb("MULTIPLY", 1.0, col, (0.92, 0.84, 0.68))
        base = mix_rgb("MULTIPLY", 1.0, base, mix_rgb("MIX", patchy, (0.7, 0.7, 0.7), (1.0, 1.0, 1.0)))
        height = math_("ADD", math_("MULTIPLY", pits, 0.6), math_("MULTIPLY", grain, 0.4))
        settings = dict(rough=0.6, sss=0.12, radius=(0.7, 0.5, 0.3), sss_scale=0.002, coat=0.1, coat_rough=0.35, bump=0.3, dist=0.0002)

    # Baked occlusion deepens the creases between structures.
    base = mix_rgb("MULTIPLY", 1.0, base, mix_rgb("MIX", ao, (0.45, 0.4, 0.4), (1.0, 1.0, 1.0)))
    L.new(base, bsdf.inputs["Base Color"])
    L.new(height, bump.inputs["Height"])
    bump.inputs["Strength"].default_value = settings["bump"]
    bump.inputs["Distance"].default_value = settings["dist"]
    L.new(math_("ADD", math_("MULTIPLY", grain, 0.14), settings["rough"]), bsdf.inputs["Roughness"])

    def put(names, value):
        for n in names:     # socket names differ between Blender 3.x and 4.x+
            if n in bsdf.inputs:
                bsdf.inputs[n].default_value = value
                return

    put(["Subsurface Weight", "Subsurface"], settings["sss"])
    put(["Subsurface Radius"], settings["radius"])
    put(["Subsurface Scale"], settings["sss_scale"])
    put(["Coat Weight", "Clearcoat"], settings["coat"])
    put(["Coat Roughness", "Clearcoat Roughness"], settings["coat_rough"])
    return m


def light(name, kind, location, energy, size, color=(1, 1, 1), target=None):
    data = bpy.data.lights.new(name, kind)
    data.energy = energy
    data.color = color
    if kind == "AREA":
        data.size = size
    obj = bpy.data.objects.new(name, data)
    obj.location = location
    bpy.context.scene.collection.objects.link(obj)
    if target is not None:
        c = obj.constraints.new("TRACK_TO")
        c.target = target
    return obj


def main():
    args = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else sys.argv[1:]
    model, out = args[0], args[1]
    samples = int(args[args.index("--samples") + 1]) if "--samples" in args else 128
    os.makedirs(out, exist_ok=True)

    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    V, P, tri = load_arm(model)
    # A triangle belongs to the tissue most of its corners have.
    t = V["t"][tri]
    kind = np.where(t[:, 1] == t[:, 2], t[:, 1], t[:, 0])
    objs = []
    for k in range(3):
        if (kind == k).any():
            o = make_object(NAMES[k], V, P, tri[kind == k])
            o.data.materials.append(material(k))
            objs.append(o)

    lo, hi = P[np.unique(tri)].min(0), P[np.unique(tri)].max(0)
    centre = (lo + hi) / 2
    height = hi[2] - lo[2]
    aim = bpy.data.objects.new("Aim", None)
    aim.location = centre
    scene.collection.objects.link(aim)

    cam_data = bpy.data.cameras.new("Camera")
    cam_data.lens = 85
    cam = bpy.data.objects.new("Camera", cam_data)
    # From the front and a little to the outside of the arm.
    cam.location = (centre[0] - 0.55 * height, centre[1] - 2.9 * height, centre[2] + 0.1 * height)
    scene.collection.objects.link(cam)
    cam.constraints.new("TRACK_TO").target = aim
    scene.camera = cam

    r = height
    light("Key", "AREA", (centre[0] - 1.4 * r, centre[1] - 1.6 * r, centre[2] + 1.3 * r), 55 * r * r * 4, 1.6 * r, (1.0, 0.97, 0.93), aim)
    light("Fill", "AREA", (centre[0] + 1.8 * r, centre[1] - 1.2 * r, centre[2] - 0.2 * r), 9 * r * r * 4, 1.6 * r, (0.85, 0.9, 1.0), aim)
    light("Rim", "AREA", (centre[0] + 0.9 * r, centre[1] + 1.8 * r, centre[2] + 0.9 * r), 60 * r * r * 4, 0.7 * r, (1.0, 1.0, 1.0), aim)

    world = bpy.data.worlds.new("World")
    world.use_nodes = True
    bg = world.node_tree.nodes["Background"]
    bg.inputs["Color"].default_value = (0.012, 0.014, 0.018, 1)
    bg.inputs["Strength"].default_value = 1.0
    scene.world = world

    scene.render.engine = "CYCLES"
    scene.cycles.samples = samples
    scene.cycles.use_denoising = True
    scene.render.resolution_x = 1080
    scene.render.resolution_y = 1920
    scene.view_settings.view_transform = "Filmic" if bpy.app.version < (4, 0, 0) else "AgX"
    scene.view_settings.look = "None" if bpy.app.version < (4, 0, 0) else "AgX - Medium High Contrast"
    scene.render.filepath = os.path.join(out, "arm_render.png")

    bpy.ops.wm.save_as_mainfile(filepath=os.path.join(out, "arm.blend"))
    try:
        bpy.ops.export_scene.gltf(filepath=os.path.join(out, "arm.glb"), export_format="GLB")
    except Exception as e:
        print("glTF export skipped:", e)
    print("triangles:", len(tri), "arm height m:", round(float(height), 3))
    if "--no-render" not in args:
        bpy.ops.render.render(write_still=True)
        print("rendered", scene.render.filepath)


if __name__ == "__main__":
    main()
