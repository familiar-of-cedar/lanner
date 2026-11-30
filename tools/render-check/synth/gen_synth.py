#!/usr/bin/env python3
"""Generate the synthetic Spine 4.2 rigs for the render-check: one tiny skeleton per feature the census found in the
game's data, plus combinations the game uses, and transition rigs (animation A leaves state B must reset).
No game data: every number here is made up. Output: DIR/<key>.skel (binary 4.2, plus <key>.json as the readable source), DIR/<key>.atlas (all share DIR/synth.png) and
DIR/list.tsv (key<TAB>dir:DIR) for sweep.py.

  gen_synth.py DIR
"""
import json, math, os, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import skelbin
from PIL import Image, ImageDraw

SEQ_COUNT = 3


def make_png(path):
    im = Image.new("RGBA", (256, 256), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    # sq: 64x64 gradient with a dark corner marker (top-left) so flips and rotations show
    for y in range(64):
        for x in range(64):
            d.point((x, y), (int(255 * x / 63), int(255 * y / 63), 160, 255))
    d.rectangle((0, 0, 15, 15), fill=(20, 20, 20, 255))
    # bar: 128x16 stripes, at (64,0)
    for x in range(128):
        c = (230, 200, 40, 255) if (x // 8) % 2 == 0 else (200, 60, 60, 255)
        d.line((64 + x, 0, 64 + x, 15), fill=c)
    # seqNN: 32x32 solid frames at y=64
    for i, c in enumerate([(255, 60, 60, 255), (60, 255, 60, 255), (60, 60, 255, 255)]):
        d.rectangle((i * 32, 64, i * 32 + 31, 95), fill=c)
    # ball: 32x32 half-transparent disc at (96,64) for blend tests
    d.ellipse((96, 64, 127, 95), fill=(255, 255, 255, 200))
    im.save(path)


ATLAS = """synth.png
size: 256,256
format: RGBA8888
filter: Linear,Linear
repeat: none
sq
bounds: 0,0,64,64
bar
bounds: 64,0,128,16
seq01
bounds: 0,64,32,32
seq02
bounds: 32,64,32,32
seq03
bounds: 64,64,32,32
ball
bounds: 96,64,32,32
"""
UV = {"sq": (0, 0, 64, 64), "bar": (64, 0, 128, 16), "ball": (96, 64, 32, 32)}


def region(name, w=64, h=64, x=0, y=0, rot=0, **kw):
    d = {"name": name, "path": name, "x": x, "y": y, "rotation": rot, "width": w, "height": h}
    d.update(kw)
    return d


def quad_mesh(path="sq", w=64.0, h=64.0, nx=2, ny=2, weighted=None, bones=None):
    """A grid mesh, hull first as Spine requires. Vertices in attachment space centred on the origin."""
    # Build all grid vertices; hull = ring, then interior.
    pts, uv = [], []
    ring = []
    for i in range(nx + 1):
        ring.append((i, 0))
    for j in range(1, ny + 1):
        ring.append((nx, j))
    for i in range(nx - 1, -1, -1):
        ring.append((i, ny))
    for j in range(ny - 1, 0, -1):
        ring.append((0, j))
    inner = [(i, j) for j in range(1, ny) for i in range(1, nx)]
    order = ring + inner
    idx = {p: n for n, p in enumerate(order)}
    for (i, j) in order:
        pts.append((-w / 2 + w * i / nx, h / 2 - h * j / ny))
        uv.append((i / nx, j / ny))
    tris = []
    for j in range(ny):
        for i in range(nx):
            a, b, c, d = idx[(i, j)], idx[(i + 1, j)], idx[(i + 1, j + 1)], idx[(i, j + 1)]
            tris += [a, b, c, a, c, d]
    hull = len(ring)
    verts = []
    if weighted is None:
        for x, y in pts:
            verts += [x, y]
    else:
        # weighted: each vertex blended between two bones by x position
        b0, b1 = weighted
        for x, y in pts:
            t = (x + w / 2) / w
            verts += [2, b0, x, y, round(1 - t, 4), b1, x - 40, y, round(t, 4)]
    m = {"type": "mesh", "path": path, "uvs": [v for p in uv for v in p], "triangles": tris, "vertices": verts, "hull": hull, "width": w, "height": h}
    return m, len(pts)


def curve(kind, ch=1):
    """Bezier handles are 4 numbers per channel (translate 2 channels, rgba 4): a short list crashes the runtime."""
    return {} if kind == "linear" else ({"curve": "stepped"} if kind == "stepped" else {"curve": [0.25, 0.0, 0.75, 1.0] * ch})


def skeleton(bones, slots, skins_att, anims, extra=None, **kw):
    d = {"skeleton": {"hash": "synth", "spine": "4.2.43", "x": -120, "y": -120, "width": 240, "height": 240, "fps": 30},
         "bones": bones, "slots": slots, "skins": [{"name": "default", "attachments": skins_att}], "animations": anims}
    d.update(extra or {})
    d.update(kw)
    return d


def rig_chain3(inherit="normal", sx=1.5, sy=0.6, root_rot=30):
    bones = [{"name": "root"},
             {"name": "a", "parent": "root", "length": 50, "x": 0, "y": 0, "rotation": root_rot, "scaleX": sx, "scaleY": sy, "shearX": 10},
             {"name": "b", "parent": "a", "length": 40, "x": 50, "y": 0, "rotation": 20, "inherit": inherit}]
    slots = [{"name": "sa", "bone": "a", "attachment": "bar"}, {"name": "sb", "bone": "b", "attachment": "sq"}]
    att = {"sa": {"bar": region("bar", 50, 12, 25, 0)}, "sb": {"sq": region("sq", 30, 30, 15, 0)}}
    anim = {"spin": {"bones": {"a": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 70, **curve("bezier")}, {"time": 2, "value": -30}],
                                      "scale": [{"time": 0}, {"time": 1, "x": 1.3, "y": 1.4}, {"time": 2}]},
                               "b": {"rotate": [{"time": 0, "value": 0}, {"time": 2, "value": 40}]}}}}
    return bones, slots, att, anim


def build():
    R = {}
    # ---- bones: every inherit mode, shear, negative scale ----
    for mode in ["normal", "onlyTranslation", "noRotationOrReflection", "noScale", "noScaleOrReflection"]:
        b, s, a, an = rig_chain3(mode)
        R["bone_inherit_" + mode] = skeleton(b, s, a, an)
    b, s, a, an = rig_chain3("normal", sx=-1.2, sy=1.0)
    R["bone_negative_scale"] = skeleton(b, s, a, an)
    b, s, a, an = rig_chain3("noScaleOrReflection", sx=-1.2, sy=0.7)
    R["bone_negative_scale_noreflect"] = skeleton(b, s, a, an)
    # inherit timeline switches the mode during the animation
    b, s, a, an = rig_chain3("normal")
    an["spin"]["bones"]["b"]["inherit"] = [{"time": 0, "inherit": "normal"}, {"time": 1, "inherit": "noScale"}, {"time": 1.5, "inherit": "onlyTranslation"}]
    R["timeline_inherit"] = skeleton(b, s, a, an)

    # ---- slots: blend modes and colours ----
    for blend in ["normal", "additive", "multiply", "screen"]:
        bones = [{"name": "root"}]
        slots = [{"name": "back", "bone": "root", "attachment": "sq"},
                 {"name": "front", "bone": "root", "attachment": "ball", "blend": blend, "color": "ffff80c0"}]
        att = {"back": {"sq": region("sq", 100, 100)}, "front": {"ball": region("ball", 70, 70, 20, 10)}}
        an = {"a": {"slots": {"front": {"rgba": [{"time": 0, "color": "ffff80c0"}, {"time": 1, "color": "40ff80ff", **curve("bezier", 4)}]}}, "bones": {"root": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 20}]}}}}
        R["slot_blend_" + blend] = skeleton(bones, slots, att, an)
    bones = [{"name": "root"}]
    slots = [{"name": "s", "bone": "root", "attachment": "sq", "color": "ffffffff", "dark": "000000"}]
    att = {"s": {"sq": region("sq", 100, 100)}}
    an = {"tint": {"slots": {"s": {"rgba2": [{"time": 0, "light": "ffffffff", "dark": "000000"}, {"time": 1, "light": "80c0ffff", "dark": "ff0000", **curve("linear")}]}}},
          "rgb": {"slots": {"s": {"rgb": [{"time": 0, "color": "ffffff"}, {"time": 1, "color": "ff8000"}]}}},
          "alpha": {"slots": {"s": {"alpha": [{"time": 0, "value": 1}, {"time": 1, "value": 0.3}]}}},
          "rgb2": {"slots": {"s": {"rgb2": [{"time": 0, "light": "ffffff", "dark": "000000"}, {"time": 1, "light": "ffffff", "dark": "00ff00"}]}}}}
    R["slot_two_color_tint"] = skeleton(bones, slots, att, an)

    # ---- attachments ----
    bones = [{"name": "root"}, {"name": "arm", "parent": "root", "length": 60, "x": 0, "y": 0}]
    m, n = quad_mesh("sq", 90, 90, 3, 3)
    slots = [{"name": "m", "bone": "arm", "attachment": "mesh"}]
    an = {"move": {"bones": {"arm": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 45}, {"time": 2, "value": 0}]}}}}
    R["attachment_mesh"] = skeleton(bones, slots, {"m": {"mesh": m}}, an)
    # weighted mesh between two bones that bend
    bones = [{"name": "root"}, {"name": "b0", "parent": "root", "length": 50, "x": -40}, {"name": "b1", "parent": "b0", "length": 50, "x": 50}]
    m, n = quad_mesh("sq", 100, 60, 4, 2, weighted=(1, 2))
    slots = [{"name": "m", "bone": "root", "attachment": "mesh"}]
    an = {"bend": {"bones": {"b1": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 70}, {"time": 2, "value": 0}]},
                             "b0": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": -20}, {"time": 2, "value": 0}]}}}}
    R["attachment_mesh_weighted"] = skeleton(bones, slots, {"m": {"mesh": m}}, an)
    # linked mesh (shares parent's geometry, own path) + deform on the parent with timelines:true
    bones = [{"name": "root"}]
    m, n = quad_mesh("sq", 70, 70, 2, 2)
    slots = [{"name": "p", "bone": "root", "attachment": "parent"}]
    att = {"p": {"parent": m, "linked": {"type": "linkedmesh", "path": "sq", "parent": "parent", "timelines": True, "width": 70, "height": 70}}}
    dv = [0.0] * (n * 2)
    for i in range(n):
        dv[i * 2] = 12.0 * math.sin(i)
        dv[i * 2 + 1] = 15.0
    an = {"wobble": {"attachments": {"default": {"p": {"parent": {"deform": [{"time": 0}, {"time": 1, "vertices": dv, **curve("bezier")}, {"time": 2}]}}}},
                     "slots": {"p": {"attachment": [{"time": 0, "name": "parent"}, {"time": 1, "name": "linked"}]}},
                     "bones": {"root": {"translate": [{"time": 0, "x": -30, "y": 0}, {"time": 2, "x": 30, "y": 0}]}}}}
    R["attachment_linked_mesh_deform"] = skeleton(bones, slots, att, an)
    # clipping: a triangle clips a big square
    bones = [{"name": "root"}, {"name": "clipper", "parent": "root"}]
    slots = [{"name": "clip", "bone": "clipper", "attachment": "c"}, {"name": "big", "bone": "root", "attachment": "sq"}, {"name": "after", "bone": "root", "attachment": "ball"}]
    att = {"clip": {"c": {"type": "clipping", "end": "big", "vertexCount": 3, "vertices": [-40, -40, 50, 0, -40, 50]}},
           "big": {"sq": region("sq", 140, 140)}, "after": {"ball": region("ball", 60, 60)}}
    an = {"turn": {"bones": {"clipper": {"rotate": [{"time": 0, "value": 0}, {"time": 2, "value": 180}]}}}}
    R["attachment_clipping"] = skeleton(bones, slots, att, an)
    # sequence
    bones = [{"name": "root"}]
    slots = [{"name": "s", "bone": "root", "attachment": "seq"}]
    att = {"s": {"seq": {"name": "seq", "path": "seq", "width": 60, "height": 60, "sequence": {"count": 3, "start": 1, "digits": 2, "setupIndex": 0}}}}
    an = {"play": {"attachments": {"default": {"s": {"seq": {"sequence": [{"time": 0, "mode": "loop", "index": 0, "delay": 0.3}]}}}}},
          "hold": {"attachments": {"default": {"s": {"seq": {"sequence": [{"time": 0, "mode": "hold", "index": 2, "delay": 0}]}}}}}}
    R["attachment_sequence"] = skeleton(bones, slots, att, an)
    # point and bounding box: present but never drawn
    bones = [{"name": "root"}, {"name": "pt", "parent": "root", "x": 20}]
    slots = [{"name": "p", "bone": "pt", "attachment": "point"}, {"name": "bb", "bone": "root", "attachment": "box"}, {"name": "v", "bone": "root", "attachment": "sq"}]
    att = {"p": {"point": {"type": "point", "x": 10, "y": 10, "rotation": 30}},
           "bb": {"box": {"type": "boundingbox", "vertexCount": 4, "vertices": [-200, -200, 200, -200, 200, 200, -200, 200]}},
           "v": {"sq": region("sq", 60, 60)}}
    an = {"m": {"bones": {"pt": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 90}]}}}}
    R["attachment_point_boundingbox"] = skeleton(bones, slots, att, an)

    # ---- timelines ----
    bones = [{"name": "root"}]
    slots = [{"name": "x", "bone": "root", "attachment": "sq", "color": "ffffffff"}, {"name": "y", "bone": "root", "attachment": "ball"}, {"name": "z", "bone": "root"}]
    att = {"x": {"sq": region("sq", 70, 70, -20, 0)}, "y": {"ball": region("ball", 70, 70, 10, 10)}, "z": {"ball": region("ball", 50, 50, 30, -20), "sq": region("sq", 40, 40, 30, -20)}}
    an = {"attach": {"slots": {"z": {"attachment": [{"time": 0.5, "name": "ball"}, {"time": 1.0, "name": "sq"}, {"time": 1.5, "name": None}]}}},
          "order": {"drawOrder": [{"time": 0.5, "offsets": [{"slot": "x", "offset": 2}]}, {"time": 1.0}, {"time": 1.5, "offsets": [{"slot": "z", "offset": -2}]}]},
          "events": {"events": [{"time": 0.5, "name": "hit"}], "bones": {"root": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 5}]}}},
          "none": {"bones": {"root": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 1}]}}}}
    R["timeline_attachment_draworder_event"] = skeleton(bones, slots, att, an, extra={"events": {"hit": {}}})
    # curves: stepped, bezier and linear on one bone each channel
    bones = [{"name": "root"}, {"name": "s", "parent": "root", "length": 40, "x": 0}]
    slots = [{"name": "q", "bone": "s", "attachment": "sq"}]
    att = {"q": {"sq": region("sq", 40, 40, 20, 0)}}
    an = {"curves": {"bones": {"s": {"rotate": [{"time": 0, "value": 0, **curve("stepped")}, {"time": 0.5, "value": 40, **curve("bezier")}, {"time": 1.2, "value": -20}],
                                      "translate": [{"time": 0, **curve("bezier", 2)}, {"time": 1, "x": 40, "y": 20}],
                                      "scale": [{"time": 0}, {"time": 1, "x": 1.5, "y": 0.5, **curve("bezier", 2)}],
                                      "shear": [{"time": 0}, {"time": 1, "x": 25, "y": -10}],
                                      }}}}
    R["timeline_curves_split_channels"] = skeleton(bones, slots, att, an)

    # ---- constraints ----
    bones = [{"name": "root"}, {"name": "s", "parent": "root", "length": 40, "x": 0}]
    slots = [{"name": "q", "bone": "s", "attachment": "sq"}]
    att = {"q": {"sq": region("sq", 40, 40, 20, 0)}}
    an = {"split": {"bones": {"s": {"translatex": [{"time": 0, "value": 0}, {"time": 1, "value": 30}], "translatey": [{"time": 0, "value": 0}, {"time": 1, "value": -20}],
                                      "scalex": [{"time": 0, "value": 1}, {"time": 1, "value": 1.5}], "scaley": [{"time": 0, "value": 1}, {"time": 1, "value": 0.6}],
                                      "shearx": [{"time": 0, "value": 0}, {"time": 1, "value": 25}], "sheary": [{"time": 0, "value": 0}, {"time": 1, "value": -15}]}}}}
    R["timeline_split_channels"] = skeleton(bones, slots, att, an)

    def two_bone(name_extra, ik_props, tx=60, ty=40, anim_target=True):
        bones = [{"name": "root"}, {"name": "u", "parent": "root", "length": 60, "x": -50, "y": -10}, {"name": "l", "parent": "u", "length": 60, "x": 60},
                 {"name": "tgt", "parent": "root", "x": tx, "y": ty}]
        slots = [{"name": "su", "bone": "u", "attachment": "bar"}, {"name": "sl", "bone": "l", "attachment": "bar"}, {"name": "st", "bone": "tgt", "attachment": "ball"}]
        att = {"su": {"bar": region("bar", 60, 10, 30, 0)}, "sl": {"bar": region("bar", 60, 10, 30, 0)}, "st": {"ball": region("ball", 16, 16)}}
        ik = [dict({"name": "ik", "bones": ["u", "l"], "target": "tgt"}, **ik_props)]
        an = {"reach": {"bones": {"tgt": {"translate": [{"time": 0, "x": 0, "y": 0}, {"time": 1, "x": -50, "y": 60, **curve("bezier", 2)}, {"time": 2, "x": 40, "y": -60}]}}},
              "mix": {"ik": {"ik": [{"time": 0, "mix": 1}, {"time": 1, "mix": 0.3}]}, "bones": {"tgt": {"translate": [{"time": 0, "x": 20, "y": 30}, {"time": 1, "x": 20, "y": 30}]}}}}
        return skeleton(bones, slots, att, an, extra={"ik": ik})
    R["constraint_ik_two_bone"] = two_bone("", {})
    R["constraint_ik_two_bone_bend_neg"] = two_bone("", {"bendPositive": False})
    R["constraint_ik_softness"] = two_bone("", {"softness": 25})
    R["constraint_ik_stretch"] = two_bone("", {"stretch": True}, tx=170, ty=20)
    R["constraint_ik_compress"] = two_bone("", {"compress": True}, tx=15, ty=5)
    R["constraint_ik_uniform"] = two_bone("", {"stretch": True, "uniform": True}, tx=170, ty=20)
    # one-bone ik
    bones = [{"name": "root"}, {"name": "u", "parent": "root", "length": 60, "x": -30}, {"name": "tgt", "parent": "root", "x": 40, "y": 40}]
    slots = [{"name": "su", "bone": "u", "attachment": "bar"}]
    att = {"su": {"bar": region("bar", 60, 10, 30, 0)}}
    an = {"aim": {"bones": {"tgt": {"translate": [{"time": 0, "x": 0, "y": 0}, {"time": 1, "x": -60, "y": 40}, {"time": 2, "x": 20, "y": -50}]}}}}
    R["constraint_ik_one_bone"] = skeleton(bones, slots, att, an, extra={"ik": [{"name": "ik", "bones": ["u"], "target": "tgt"}]})
    # transform constraints: world/local x absolute/relative
    for local in (False, True):
        for rel in (False, True):
            bones = [{"name": "root"}, {"name": "drv", "parent": "root", "length": 40, "x": -40, "rotation": 10}, {"name": "fol", "parent": "root", "length": 40, "x": 40, "rotation": -30, "scaleX": 1.2}]
            slots = [{"name": "sd", "bone": "drv", "attachment": "bar"}, {"name": "sf", "bone": "fol", "attachment": "bar"}]
            att = {"sd": {"bar": region("bar", 40, 10, 20, 0)}, "sf": {"bar": region("bar", 40, 10, 20, 0)}}
            tc = {"name": "tc", "bones": ["fol"], "target": "drv", "local": local, "relative": rel, "rotation": 15, "x": 5, "y": 8, "scaleX": 0.1, "mixRotate": 0.8, "mixX": 0.7, "mixY": 0.7, "mixScaleX": 0.5, "mixScaleY": 0.0, "mixShearY": 0.0}
            an = {"go": {"bones": {"drv": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 80}, {"time": 2, "value": 0}], "translate": [{"time": 0}, {"time": 1, "x": 20, "y": 30}], "scale": [{"time": 0}, {"time": 1, "x": 1.4, "y": 1.1}]}},
                         "transform": {"tc": [{"time": 0, "mixRotate": 1, "mixX": 1, "mixY": 1}, {"time": 1.5, "mixRotate": 0.2, "mixX": 0.2, "mixY": 0.2}]}}}
            R["constraint_transform_%s_%s" % ("local" if local else "world", "relative" if rel else "absolute")] = skeleton(bones, slots, att, an, extra={"transform": [tc]})
    # path constraint modes
    for pm, sm, rm in [("percent", "length", "tangent"), ("fixed", "fixed", "chain"), ("percent", "percent", "chainScale"), ("percent", "proportional", "tangent")]:
        bones = [{"name": "root"}] + [{"name": "p%d" % i, "parent": "root" if i == 0 else "p%d" % (i - 1), "length": 25, "x": 0 if i == 0 else 25} for i in range(4)]
        slots = [{"name": "path", "bone": "root", "attachment": "pth"}] + [{"name": "s%d" % i, "bone": "p%d" % i, "attachment": "bar"} for i in range(4)]
        att = {"path": {"pth": {"type": "path", "closed": False, "constantSpeed": True, "lengths": [120, 240], "vertexCount": 9,
                                  "vertices": [-80, 0, -60, 40, -40, 60, -20, 20, 0, 0, 20, -40, 40, -50, 60, -30, 80, 0]}},
               **{"s%d" % i: {"bar": region("bar", 25, 10, 12, 0)} for i in range(4)}}
        pc = {"name": "pc", "bones": ["p0", "p1", "p2", "p3"], "target": "path", "positionMode": pm, "spacingMode": sm, "rotateMode": rm, "position": 0.0 if pm == "percent" else 0, "spacing": 0.2 if sm == "percent" else (25 if sm in ("fixed", "length") else 1)}
        an = {"slide": {"path": {"pc": {"position": [{"time": 0, "value": 0.0 if pm == "percent" else 0}, {"time": 2, "value": 0.4 if pm == "percent" else 60}]}}},
              "mixspace": {"path": {"pc": {"mix": [{"time": 0, "mixRotate": 1, "mixX": 1, "mixY": 1}, {"time": 1, "mixRotate": 0.4, "mixX": 0.6, "mixY": 1}],
                                           "spacing": [{"time": 0, "value": 0.2 if sm == "percent" else (25 if sm in ("fixed", "length") else 1)}, {"time": 1, "value": 0.3 if sm == "percent" else (40 if sm in ("fixed", "length") else 1.5)}]}}}}
        R["constraint_path_%s_%s_%s" % (pm, sm, rm)] = skeleton(bones, slots, att, an, extra={"path": [pc]})
    # physics: rest, driven by a moving parent
    bones = [{"name": "root"}, {"name": "carrier", "parent": "root", "x": 0, "y": -40}, {"name": "tail", "parent": "carrier", "length": 60, "x": 0, "y": 0, "rotation": 90}]
    slots = [{"name": "st", "bone": "tail", "attachment": "bar"}]
    att = {"st": {"bar": region("bar", 60, 10, 30, 0)}}
    ph = {"name": "ph", "bone": "tail", "rotate": 1, "x": 0, "y": 0, "inertia": 0.5, "strength": 80, "damping": 0.6, "mass": 1, "mix": 1, "fps": 60}
    an = {"shake": {"bones": {"carrier": {"translate": [{"time": 0, "x": -40, "y": 0}, {"time": 0.5, "x": 40, "y": 0}, {"time": 1, "x": -40, "y": 0}, {"time": 1.5, "x": 0, "y": 0}]}}},
          "rest": {"bones": {"carrier": {"rotate": [{"time": 0, "value": 0}]}}},
          "resetkey": {"physics": {"ph": {"reset": [{"time": 0.4}, {"time": 1.1}]}},
                       "bones": {"carrier": {"translate": [{"time": 0, "x": -40, "y": 0}, {"time": 0.6, "x": 40, "y": 0}, {"time": 1.5, "x": -40, "y": 0}]}}},
          "mixwind": {"physics": {"ph": {"mix": [{"time": 0, "value": 1}, {"time": 1, "value": 0.3}], "wind": [{"time": 0, "value": 0}, {"time": 1, "value": 20}],
                                         "inertia": [{"time": 0, "value": 0.5}, {"time": 1, "value": 0.9}]}},
                      "bones": {"carrier": {"translate": [{"time": 0, "x": -40, "y": 0}, {"time": 1, "x": 40, "y": 0}]}}}}
    R["constraint_physics"] = skeleton(bones, slots, att, an, extra={"physics": [ph]})
    # skins and skin-required bones
    bones = [{"name": "root"}, {"name": "extra", "parent": "root", "x": 40, "skin": True, "length": 20}]
    slots = [{"name": "s", "bone": "root", "attachment": "sq"}, {"name": "e", "bone": "extra", "attachment": "sq"}]
    skins = [{"name": "default", "attachments": {"s": {"sq": region("sq", 50, 50, -30)}, "e": {"sq": region("sq", 40, 40, 0)}}},
             {"name": "alt", "bones": ["extra"], "ik": ["skik"], "attachments": {"s": {"sq": region("ball", 50, 50, -30)}}}]
    bones.append({"name": "aim", "parent": "root", "x": 40, "y": 60})
    d = skeleton(bones, slots, {}, {"a": {"bones": {"extra": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 90}]}}},
                                  "tint": {"slots": {"e": {"rgba": [{"time": 0, "color": "ffffffff"}, {"time": 1, "color": "80c0ff80"}]}}}},
                 extra={"ik": [{"name": "skik", "bones": ["extra"], "target": "aim", "skin": True}]})
    d["skins"] = skins
    R["skins_skin_required_bone"] = d

    # ---- combinations the game uses: weighted mesh + ik + deform + two bone legs (creature-like) ----
    bones = [{"name": "root"}, {"name": "hip", "parent": "root", "y": 40}, {"name": "thigh", "parent": "hip", "length": 50, "x": 0, "rotation": -90}, {"name": "shin", "parent": "thigh", "length": 50, "x": 50},
             {"name": "foot_t", "parent": "root", "x": 0, "y": -40}]
    m, n = quad_mesh("sq", 40, 100, 1, 4, weighted=(2, 3))
    slots = [{"name": "leg", "bone": "root", "attachment": "mesh"}]
    ik = [{"name": "legik", "bones": ["thigh", "shin"], "target": "foot_t", "bendPositive": False}]
    dv = [0.0] * (n * 2)
    for i in range(n):
        dv[i * 2 + 1] = 5.0 * i
    an = {"walk": {"bones": {"foot_t": {"translate": [{"time": 0, "x": -30, "y": 0}, {"time": 0.5, "x": 30, "y": 20}, {"time": 1, "x": -30, "y": 0}]},
                             "hip": {"translate": [{"time": 0, "x": 0, "y": 0}, {"time": 0.5, "x": 0, "y": 8}, {"time": 1, "x": 0, "y": 0}]}},
                    "attachments": {"default": {"leg": {"mesh": {"deform": [{"time": 0}, {"time": 0.5, "vertices": dv}, {"time": 1}]}}}}}}
    R["combo_weighted_mesh_ik_deform"] = skeleton(bones, slots, {"leg": {"mesh": m}}, an, extra={"ik": ik})
    # weighted mesh under clipping
    bones = [{"name": "root"}, {"name": "b0", "parent": "root", "length": 40, "x": -30}, {"name": "b1", "parent": "b0", "length": 40, "x": 40}]
    m, n = quad_mesh("sq", 100, 100, 2, 2, weighted=(1, 2))
    slots = [{"name": "clip", "bone": "root", "attachment": "c"}, {"name": "m", "bone": "root", "attachment": "mesh"}, {"name": "end", "bone": "root"}]
    att = {"clip": {"c": {"type": "clipping", "end": "end", "vertexCount": 4, "vertices": [-30.7, -50.7, 50.7, -50.7, 50.7, 30.7, -30.7, 30.7]}}, "m": {"mesh": m}}
    an = {"flex": {"bones": {"b1": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 60}, {"time": 2, "value": 0}]}}}}
    R["combo_clipping_weighted_mesh"] = skeleton(bones, slots, att, an)

    # ---- transitions: state one animation sets must not outlive it (issue #24) ----
    bones = [{"name": "root"}, {"name": "ext", "parent": "root", "length": 40, "x": 30, "y": 60, "rotation": 180}]
    m, n = quad_mesh("sq", 40, 40, 2, 2)
    slots = [{"name": "body", "bone": "root", "attachment": "sq"}, {"name": "extender", "bone": "ext"}, {"name": "hole", "bone": "root"}]
    att = {"body": {"sq": region("sq", 60, 60, 0, -20)}, "extender": {"bar": region("bar", 40, 10, 20, 0)}, "hole": {"ball": region("ball", 20, 20, -20, -30)}}
    dv = [0.0] * (n * 2)
    an = {"attack": {"slots": {"extender": {"attachment": [{"time": 0.1, "name": "bar"}]}, "hole": {"attachment": [{"time": 0.2, "name": "ball"}]}},
                     "bones": {"ext": {"rotate": [{"time": 0, "value": 0}, {"time": 0.5, "value": -90}, {"time": 0.9, "value": 0}]}},
                     "drawOrder": [{"time": 0.3, "offsets": [{"slot": "body", "offset": 2}]}]},
          "idle": {"bones": {"root": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 3}, {"time": 2, "value": 0}]}}},
          "other": {"slots": {"hole": {"attachment": [{"time": 0.1, "name": None}]}}, "bones": {"root": {"translate": [{"time": 0}, {"time": 1, "x": 10}]}}}}
    R["transition_attachment_draworder_leak"] = skeleton(bones, slots, att, an)
    # deform leak and sequence leak
    bones = [{"name": "root"}]
    m, n = quad_mesh("sq", 60, 60, 2, 2)
    dv = [0.0] * (n * 2)
    for i in range(n):
        dv[i * 2] = 15.0 * (1 if i % 2 else -1)
    slots = [{"name": "m", "bone": "root", "attachment": "mesh"}, {"name": "s", "bone": "root", "attachment": "seq"}]
    att = {"m": {"mesh": m}, "s": {"seq": {"name": "seq", "path": "seq", "x": 50, "width": 30, "height": 30, "sequence": {"count": 3, "start": 1, "digits": 2, "setupIndex": 0}}}}
    an = {"warp": {"attachments": {"default": {"m": {"mesh": {"deform": [{"time": 0}, {"time": 0.5, "vertices": dv}, {"time": 1, "vertices": dv}]}},
                                               "s": {"seq": {"sequence": [{"time": 0, "mode": "hold", "index": 2, "delay": 0}]}}}}},
          "calm": {"bones": {"root": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 2}]}}}}
    R["transition_deform_sequence_leak"] = skeleton(bones, slots, att, an)
    # ---- found by render-check against the game's runtime (docs/research/spine-standin-2.md) ----
    # a clipping attachment that names its own slot as the end slot clips to the last slot
    bones = [{"name": "root"}]
    slots = [{"name": "clip", "bone": "root", "attachment": "c"}, {"name": "big", "bone": "root", "attachment": "sq"}, {"name": "after", "bone": "root", "attachment": "ball"}]
    att = {"clip": {"c": {"type": "clipping", "end": "clip", "vertexCount": 3, "vertices": [-40, -40, 50, 0, -40, 50]}},
           "big": {"sq": region("sq", 140, 140)}, "after": {"ball": region("ball", 60, 60)}}
    an = {"turn": {"bones": {"root": {"rotate": [{"time": 0, "value": 0}, {"time": 2, "value": 90}]}}}}
    R["attachment_clipping_end_self"] = skeleton(bones, slots, att, an)
    # an alpha key whose bezier starts with a negative control x (evaluated at exactly the key time) and a colour overshoot
    bones = [{"name": "root"}]
    slots = [{"name": "s", "bone": "root", "attachment": "sq"}, {"name": "t", "bone": "root", "attachment": "ball", "color": "ffffff80"}]
    att = {"s": {"sq": region("sq", 60, 60)}, "t": {"ball": region("ball", 30, 30, 30, 0)}}
    an = {"steep": {"slots": {"s": {"alpha": [{"time": 0, "value": 0.1, "curve": [0.0307, 0.1009, -0.3778, 1.0]}, {"time": 0.0667, "value": 1.0}, {"time": 0.9, "value": 0.1}]}}},
          "clamp": {"slots": {"t": {"rgba": [{"time": 0, "color": "80808040", "curve": [0.3, 1.5, 0.7, 1.5] * 4}, {"time": 1, "color": "ffffffff"}]}}}}
    R["timeline_bezier_key_time_clamp"] = skeleton(bones, slots, att, an)
    # constraints apply by order, not data order: a transform constraint moves the IK target first
    bones = [{"name": "root"}, {"name": "u", "parent": "root", "length": 50, "x": -50, "y": -10}, {"name": "l", "parent": "u", "length": 50, "x": 50},
             {"name": "drv", "parent": "root", "x": 30, "y": 30}, {"name": "tgt", "parent": "root", "x": 0, "y": 0}]
    slots = [{"name": "su", "bone": "u", "attachment": "bar"}, {"name": "sl", "bone": "l", "attachment": "bar"}, {"name": "st", "bone": "tgt", "attachment": "ball"}]
    att = {"su": {"bar": region("bar", 50, 10, 25, 0)}, "sl": {"bar": region("bar", 50, 10, 25, 0)}, "st": {"ball": region("ball", 16, 16)}}
    tc = {"name": "tc", "order": 0, "bones": ["tgt"], "target": "drv", "local": False, "relative": False, "mixRotate": 0, "mixX": 1, "mixY": 1}
    ik = {"name": "ik", "order": 1, "bones": ["u", "l"], "target": "tgt"}
    an = {"go": {"bones": {"drv": {"translate": [{"time": 0, "x": 0, "y": 0}, {"time": 1, "x": 30, "y": 60}, {"time": 2, "x": -20, "y": -30}]}}}}
    R["constraint_order_transform_before_ik"] = skeleton(bones, slots, att, an, extra={"ik": [ik], "transform": [tc]})
    # two physics constraints on a parent and its child, the child's first: the child's bone is updated again after
    # the parent's constraint, from its applied values (a mirrored matrix for only-translation, a turned one for no-scale)
    for inh in ("onlyTranslation", "noScale"):
        bones = [{"name": "root"}, {"name": "carrier", "parent": "root", "x": 0, "y": -40},
                 {"name": "p1", "parent": "carrier", "length": 50, "x": 10, "rotation": 30}, {"name": "p2", "parent": "p1", "length": 40, "x": 50, "rotation": -40, "inherit": inh}]
        slots = [{"name": "s1", "bone": "p1", "attachment": "bar"}, {"name": "s2", "bone": "p2", "attachment": "bar"}]
        att = {"s1": {"bar": region("bar", 50, 10, 25, 0)}, "s2": {"bar": region("bar", 40, 10, 20, 0)}}
        ph = [{"name": "ph1", "order": 1, "bone": "p1", "rotate": 1, "inertia": 0.5, "strength": 80, "damping": 0.6, "mass": 1, "mix": 1, "fps": 60},
              {"name": "ph2", "order": 0, "bone": "p2", "rotate": 1, "inertia": 0.5, "strength": 80, "damping": 0.6, "mass": 1, "mix": 1, "fps": 60}]
        an = {"shake": {"bones": {"carrier": {"translate": [{"time": 0, "x": -40, "y": 0}, {"time": 0.5, "x": 40, "y": 0}, {"time": 1, "x": -40, "y": 0}, {"time": 1.5, "x": 0, "y": 0}],
                                             "rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 70}, {"time": 1.5, "value": -20}]}}}}
        R["constraint_physics_child_first_" + inh] = skeleton(bones, slots, att, an, extra={"physics": ph})
    # two path constraints over one 20-bone chain, percent spacing with chain scale (the queen's arm)
    n = 20
    bones = [{"name": "root"}] + [{"name": "c%d" % i, "parent": "root", "length": 14, "x": -100 + i * 14} for i in range(n)]
    slots = [{"name": "path1", "bone": "root", "attachment": "pth"}, {"name": "path2", "bone": "root", "attachment": "pth2"}] + [{"name": "s%d" % i, "bone": "c%d" % i, "attachment": "bar"} for i in range(n)]
    att = {"path1": {"pth": {"type": "path", "closed": False, "constantSpeed": True, "lengths": [120, 240], "vertexCount": 9,
                               "vertices": [-80, 0, -60, 40, -40, 60, -20, 20, 0, 0, 20, -40, 40, -50, 60, -30, 80, 0]}},
           "path2": {"pth2": {"type": "path", "closed": False, "constantSpeed": False, "lengths": [120, 240], "vertexCount": 9,
                                "vertices": [-80, 10, -60, 50, -40, 70, -20, 30, 0, 10, 20, -30, 40, -40, 60, -20, 80, 10]}},
           **{"s%d" % i: {"bar": region("bar", 14, 6, 7, 0)} for i in range(n)}}
    pcs = [{"name": "pc1", "order": 0, "bones": ["c%d" % i for i in range(n)], "target": "path1", "positionMode": "percent", "spacingMode": "percent", "rotateMode": "chainScale", "position": 0.0, "spacing": 0.05},
           {"name": "pc2", "order": 1, "bones": ["c%d" % i for i in range(n)], "target": "path2", "positionMode": "percent", "spacingMode": "percent", "rotateMode": "chainScale", "position": 0.0, "spacing": 0.05}]
    an = {"a": {"bones": {"root": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 20}]}}, "path": {"pc1": {"position": [{"time": 0, "value": 0.0}, {"time": 1, "value": 0.2}]}}}}
    R["constraint_path_two_chainscale_20"] = skeleton(bones, slots, att, an, extra={"path": pcs})
    return R


def main(out):
    os.makedirs(out, exist_ok=True)
    make_png(os.path.join(out, "synth.png"))
    R = build()
    with open(os.path.join(out, "list.tsv"), "w") as lst:
        for key, d in sorted(R.items()):
            json.dump(d, open(os.path.join(out, key + ".json"), "w"), indent=0, allow_nan=False)  # readable source
            open(os.path.join(out, key + ".skel"), "wb").write(skelbin.encode(d))
            open(os.path.join(out, key + ".atlas"), "w").write(ATLAS)
            lst.write("%s\tdir:%s\n" % (key, os.path.abspath(out)))
    print("wrote %d synthetic skeletons to %s" % (len(R), out))


if __name__ == "__main__":
    main(sys.argv[1])
