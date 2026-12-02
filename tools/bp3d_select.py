"""Shared helpers: load BodyParts3D, pick the structures AnatomyLens uses."""
# HEAD_NECK must only match head and neck names: a bare "oris" also matched "femoris", and a bare
# "longus" every "... longus" of the limbs, which dropped 15 limb muscles from the model.
import collections, os, re
import numpy as np

HEAD_NECK = re.compile(r"skull|mandib|maxill|hyoid|tooth|teeth|molar|incisor|canine|ossicle|malleus|incus|stapes|"
                       r"cervical|atlas|axis|occipit|frontal|pariet|tempor|sphenoid|ethmoid|nasal|lacrimal|zygomat|"
                       r"palatine|vomer|concha|capitis|colli|scalen|hyoid|pharyn|laryn|tongue|gloss|palat|ocul|"
                       r"rectus of|oblique of|levator palpebrae|mastic|masseter|pterygoid|bucc|\boris\b|platysma|"
                       r"auricular|nasalis|procerus|zygomaticus|risorius|mentalis|frontalis|epicrani|digastric|"
                       r"stylo|thyro|crico|aryten|vocal|sternocleido|perine|sphincter|coccyge|levator ani|"
                       r"bulbospong|ischiocavern|cremaster|diaphragm|papillary|uvula|tensor tympani|stapedius|"
                       r"longus (capitis|colli)|omohyoid|sternohyoid|sternothyroid|geniohyoid|mylohyoid|orbicularis|corrugator|depressor|"
                       r"levator labii|levator anguli|temporalis|temporopariet|occipitofront|salping", re.I)


def load_index(root):
    el = collections.defaultdict(set)
    for line in open(os.path.join(root, "isa_element_parts.txt"), encoding="utf-8").read().split("\n")[1:]:
        p = line.split("\t")
        if len(p) == 3:
            el[p[1]].add(p[2])
    return el


def read_obj(path):
    name = ""
    vs, fs = [], []
    with open(path, encoding="utf-8", errors="ignore") as f:
        for line in f:
            if line.startswith("v "):
                vs.append(line[2:])
            elif line.startswith("f "):
                fs.append([int(t.split("/")[0]) for t in line[2:].split()][:3])
            elif line.startswith("# English name :"):
                name = line.split(":", 1)[1].strip()
    v = np.array(" ".join(vs).split(), dtype=np.float64).reshape(-1, 3)
    f = np.array(fs, dtype=np.int64) - 1
    return name, v, f
