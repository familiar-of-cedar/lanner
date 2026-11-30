"""Write a Spine 4.2 binary skeleton (.skel) from the JSON-shaped dicts gen_synth.py builds.

Layout follows what the game's own files use (and what skel_binary.cpp reads): header, bones, slots, ik, transform,
path, physics, skins, events, animations. The game ships binary only, so synthetic rigs must be binary to exercise the
loader the phone really runs; the reference runtime (the game's libspine_godot) reads the same bytes, which is also what
validates this writer. Only the features gen_synth.py uses are written.
"""
import struct

INHERIT = {"normal": 0, "onlyTranslation": 1, "noRotationOrReflection": 2, "noScale": 3, "noScaleOrReflection": 4}
BLEND = {"normal": 0, "additive": 1, "multiply": 2, "screen": 3}
POS = {"fixed": 0, "percent": 1}
SPACING = {"length": 0, "fixed": 1, "percent": 2, "proportional": 3}
ROTATE = {"tangent": 0, "chain": 1, "chainScale": 2}
SEQ_MODE = {"hold": 0, "once": 1, "loop": 2, "pingpong": 3, "onceReverse": 4, "loopReverse": 5, "pingpongReverse": 6}
BONE_TL = {"rotate": 0, "translate": 1, "translatex": 2, "translatey": 3, "scale": 4, "scalex": 5, "scaley": 6, "shear": 7, "shearx": 8, "sheary": 9}
BONE_CH = {"rotate": ["value"], "translate": ["x", "y"], "translatex": ["value"], "translatey": ["value"], "scale": ["x", "y"], "scalex": ["value"], "scaley": ["value"],
           "shear": ["x", "y"], "shearx": ["value"], "sheary": ["value"]}
BONE_DEFAULT = {"scale": 1.0}


class W:
    def __init__(self):
        self.b = bytearray()

    def byte(self, v): self.b.append(v & 0xFF)
    def boolean(self, v): self.byte(1 if v else 0)
    def u32(self, v): self.b += struct.pack(">I", v & 0xFFFFFFFF)
    def i32(self, v): self.b += struct.pack(">i", v)
    def f32(self, v): self.b += struct.pack(">f", float(v))

    def varint(self, v):
        v &= 0xFFFFFFFF
        while True:
            c = v & 0x7F
            v >>= 7
            if v:
                self.byte(c | 0x80)
            else:
                self.byte(c)
                break

    def zigzag(self, v): self.varint(((v << 1) ^ (v >> 31)) & 0xFFFFFFFF)

    def string(self, s):
        if s is None or s == "":
            self.varint(0)
            return
        e = s.encode("utf-8")
        self.varint(len(e) + 1)
        self.b += e


def rgba_u32(h):
    h = h or "ffffffff"
    if len(h) == 6:
        h += "ff"
    return int(h, 16)


def rgb_bytes(h):
    return [int(h[i:i + 2], 16) for i in (0, 2, 4)]


def encode(d):
    strings, sidx = [], {}

    def S(name):  # string table reference (0 = none)
        if not name:
            return 0
        if name not in sidx:
            strings.append(name)
            sidx[name] = len(strings)
        return sidx[name]

    w = W()
    bones = d["bones"]
    bidx = {b["name"]: i for i, b in enumerate(bones)}
    slots = d["slots"]
    sli = {s["name"]: i for i, s in enumerate(slots)}
    ik = d.get("ik", [])
    tc = d.get("transform", [])
    pc = d.get("path", [])
    ph = d.get("physics", [])
    ikidx = {c["name"]: i for i, c in enumerate(ik)}
    tcidx = {c["name"]: i for i, c in enumerate(tc)}
    pcidx = {c["name"]: i for i, c in enumerate(pc)}
    phidx = {c["name"]: i for i, c in enumerate(ph)}
    skins = d["skins"]
    skidx = {s["name"]: i for i, s in enumerate(skins)}
    events = list(d.get("events", {}).keys())
    evidx = {n: i for i, n in enumerate(events)}

    # ---- bones
    w.varint(len(bones))
    for i, b in enumerate(bones):
        w.string(b["name"])
        if i > 0:
            w.varint(bidx[b["parent"]])
        w.f32(b.get("rotation", 0)); w.f32(b.get("x", 0)); w.f32(b.get("y", 0))
        w.f32(b.get("scaleX", 1)); w.f32(b.get("scaleY", 1)); w.f32(b.get("shearX", 0)); w.f32(b.get("shearY", 0))
        w.f32(b.get("length", 0))
        w.byte(INHERIT[b.get("inherit", "normal")])
        w.boolean(b.get("skin", False))
    # ---- slots
    w.varint(len(slots))
    for s in slots:
        w.string(s["name"])
        w.varint(bidx[s["bone"]])
        w.u32(rgba_u32(s.get("color")))
        if s.get("dark"):
            r, g, b_ = rgb_bytes(s["dark"])
            w.u32((r << 16) | (g << 8) | b_)  # official layout 0x00RRGGBB
        else:
            w.u32(0xFFFFFFFF)
        w.varint(S(s.get("attachment")))
        w.varint(BLEND[s.get("blend", "normal")])
    # ---- constraints
    w.varint(len(ik))
    for c in ik:
        w.string(c["name"]); w.varint(c.get("order", 0)); w.varint(len(c["bones"]))
        for b in c["bones"]:
            w.varint(bidx[b])
        w.varint(bidx[c["target"]])
        mix = c.get("mix", 1)
        f = 0
        f |= 1 if c.get("skin") else 0
        f |= 2 if c.get("bendPositive", True) else 0
        f |= 4 if c.get("compress") else 0
        f |= 8 if c.get("stretch") else 0
        f |= 16 if c.get("uniform") else 0
        if mix != 0:
            f |= 32
            if mix != 1:
                f |= 64
        if c.get("softness", 0) != 0:
            f |= 128
        w.byte(f)
        if (f & 32) and (f & 64):
            w.f32(mix)
        if f & 128:
            w.f32(c["softness"])
    w.varint(len(tc))
    for c in tc:
        w.string(c["name"]); w.varint(c.get("order", 0)); w.varint(len(c["bones"]))
        for b in c["bones"]:
            w.varint(bidx[b])
        w.varint(bidx[c["target"]])
        f = (1 if c.get("skin") else 0) | (2 if c.get("local") else 0) | (4 if c.get("relative") else 0)
        offs = [("rotation", 8), ("x", 16), ("y", 32), ("scaleX", 64), ("scaleY", 128)]
        for k, bit in offs:
            if c.get(k, 0) != 0:
                f |= bit
        w.byte(f)
        for k, bit in offs:
            if f & bit:
                w.f32(c[k])
        f2 = 0
        mixes = [("mixRotate", 2), ("mixX", 4), ("mixY", 8), ("mixScaleX", 16), ("mixScaleY", 32), ("mixShearY", 64)]
        if c.get("shearY", 0) != 0:
            f2 |= 1
        for k, bit in mixes:
            if c.get(k, 0) != 0:
                f2 |= bit
        w.byte(f2)
        if f2 & 1:
            w.f32(c["shearY"])
        for k, bit in mixes:
            if f2 & bit:
                w.f32(c[k])
    w.varint(len(pc))
    for c in pc:
        w.string(c["name"]); w.varint(c.get("order", 0)); w.byte(1 if c.get("skin") else 0); w.varint(len(c["bones"]))
        for b in c["bones"]:
            w.varint(bidx[b])
        w.varint(sli[c["target"]])
        f = POS[c["positionMode"]] | (SPACING[c["spacingMode"]] << 1) | (ROTATE[c["rotateMode"]] << 3)
        if c.get("rotation", 0) != 0:
            f |= 0x80
        w.byte(f)
        if f & 0x80:
            w.f32(c["rotation"])
        w.f32(c.get("position", 0)); w.f32(c.get("spacing", 0))
        w.f32(c.get("mixRotate", 1)); w.f32(c.get("mixX", 1)); w.f32(c.get("mixY", 1))
    w.varint(len(ph))
    for c in ph:
        w.string(c["name"]); w.varint(c.get("order", 0)); w.varint(bidx[c["bone"]])
        f = 1 if c.get("skin") else 0
        for k, bit in (("x", 2), ("y", 4), ("rotate", 8), ("scaleX", 16), ("shearX", 32), ("limit", 64)):
            if c.get(k, 0) != 0:
                f |= bit
        if c.get("mass", 1) != 1:
            f |= 128
        w.byte(f)
        for k, bit in (("x", 2), ("y", 4), ("rotate", 8), ("scaleX", 16), ("shearX", 32), ("limit", 64)):
            if f & bit:
                w.f32(c[k])
        w.byte(int(c.get("fps", 60)))
        w.f32(c.get("inertia", 1)); w.f32(c.get("strength", 100)); w.f32(c.get("damping", 1))
        if f & 128:
            w.f32(1.0 / c["mass"])
        w.f32(c.get("wind", 0)); w.f32(c.get("gravity", 0))
        gf = 0
        if c.get("mix", 1) != 1:
            gf |= 128
        w.byte(gf)
        if gf & 128:
            w.f32(c["mix"])

    # ---- skins
    def vertices(wr, verts, vc, weighted):
        if not weighted:
            for v in verts:
                wr.f32(v)
            return
        i = 0
        for _ in range(vc):
            n = int(verts[i]); i += 1
            wr.varint(n)
            for _ in range(n):
                wr.varint(int(verts[i])); wr.f32(verts[i + 1]); wr.f32(verts[i + 2]); wr.f32(verts[i + 3]); i += 4

    def is_weighted(att, vc):
        return len(att["vertices"]) != vc * 2

    def attachment(key, a, slot_name):
        t = a.get("type", "region")
        f = 0
        if t == "region":
            f = 0
            name = a.get("name", key)
            path = a.get("path", name)
            if name != key: f |= 8
            if path != name: f |= 16
            if a.get("color"): f |= 32
            if a.get("sequence"): f |= 64
            if a.get("rotation", 0) != 0: f |= 128
            w.byte(f)
            if f & 8: w.varint(S(name))
            if f & 16: w.varint(S(path))
            if f & 32: w.u32(rgba_u32(a["color"]))
            if f & 64:
                q = a["sequence"]
                w.varint(q["count"]); w.varint(q.get("start", 1)); w.varint(q.get("digits", 0)); w.varint(q.get("setupIndex", 0))
            if f & 128: w.f32(a["rotation"])
            w.f32(a.get("x", 0)); w.f32(a.get("y", 0)); w.f32(a.get("scaleX", 1)); w.f32(a.get("scaleY", 1))
            w.f32(a.get("width", 0)); w.f32(a.get("height", 0))
        elif t == "boundingbox":
            vc = a["vertexCount"]
            wt = is_weighted(a, vc)
            w.byte(1 | (16 if wt else 0)); w.varint(vc); vertices(w, a["vertices"], vc, wt)
        elif t == "mesh":
            vc = len(a["uvs"]) // 2
            wt = is_weighted(a, vc)
            name = key
            path = a.get("path", key)
            f = 2 | (8 if False else 0) | (16 if path != name else 0) | (32 if a.get("color") else 0) | (64 if a.get("sequence") else 0) | (128 if wt else 0)
            w.byte(f)
            if f & 16: w.varint(S(path))
            if f & 32: w.u32(rgba_u32(a["color"]))
            if f & 64:
                q = a["sequence"]
                w.varint(q["count"]); w.varint(q.get("start", 1)); w.varint(q.get("digits", 0)); w.varint(q.get("setupIndex", 0))
            w.varint(a["hull"]); w.varint(vc); vertices(w, a["vertices"], vc, wt)
            for u in a["uvs"]:
                w.f32(u)
            for t_ in a["triangles"]:
                w.varint(t_)
        elif t == "linkedmesh":
            path = a.get("path", key)
            f = 3 | (16 if path != key else 0) | (128 if a.get("timelines", True) else 0)
            w.byte(f)
            if f & 16: w.varint(S(path))
            w.varint(skidx.get(a.get("skin", "default"), 0)); w.varint(S(a["parent"]))
        elif t == "path":
            vc = a["vertexCount"]
            wt = is_weighted(a, vc)
            f = 4 | (16 if a.get("closed") else 0) | (32 if a.get("constantSpeed", True) else 0) | (64 if wt else 0)
            w.byte(f); w.varint(vc); vertices(w, a["vertices"], vc, wt)
            lengths = list(a["lengths"])
            while len(lengths) < vc // 3:
                lengths.append(lengths[-1] if lengths else 0)
            for l in lengths[:vc // 3]:
                w.f32(l)
        elif t == "point":
            w.byte(5); w.f32(a.get("rotation", 0)); w.f32(a.get("x", 0)); w.f32(a.get("y", 0))
        elif t == "clipping":
            vc = a["vertexCount"]
            wt = is_weighted(a, vc)
            w.byte(6 | (16 if wt else 0)); w.varint(sli[a["end"]]); w.varint(vc); vertices(w, a["vertices"], vc, wt)
        else:
            raise ValueError("attachment type " + t)

    def skin_atts(atts):
        w.varint(len(atts))
        for sname, m in atts.items():
            w.varint(sli[sname]); w.varint(len(m))
            for key, a in m.items():
                w.varint(S(key)); attachment(key, a, sname)

    skin_atts(skins[0]["attachments"])
    w.varint(len(skins) - 1)
    for sk in skins[1:]:
        w.string(sk["name"])
        w.varint(len(sk.get("bones", [])))
        for b in sk.get("bones", []):
            w.varint(bidx[b])
        for key in ("ik", "transform", "path", "physics"):
            lst = sk.get(key, [])
            w.varint(len(lst))
            for n in lst:
                w.varint({"ik": ikidx, "transform": tcidx, "path": pcidx, "physics": phidx}[key][n])
        skin_atts(sk["attachments"])

    # ---- events
    w.varint(len(events))
    for n in events:
        e = d["events"][n]
        w.string(n); w.zigzag(e.get("int", 0)); w.f32(e.get("float", 0)); w.string(e.get("string", "")); w.string(e.get("audio", ""))

    # ---- animations
    anims = d["animations"]
    w.varint(len(anims))
    for aname, a in anims.items():
        animation(w, aname, a, d, bidx, sli, ikidx, tcidx, pcidx, phidx, skidx, evidx, S)

    body = bytes(w.b)
    h = W()
    h.b += b"\x00" * 8
    h.string(d["skeleton"].get("spine", "4.2.43"))
    sk = d["skeleton"]
    h.f32(sk.get("x", 0)); h.f32(sk.get("y", 0)); h.f32(sk.get("width", 0)); h.f32(sk.get("height", 0))
    h.f32(100.0)
    h.boolean(False)
    h.varint(len(strings))
    for s in strings:
        h.string(s)
    return bytes(h.b) + body


def curve_bytes(w, c, channels):
    """Curve byte after a frame: 0 linear, 1 stepped, 2 bezier + 4 floats per channel."""
    if c is None:
        w.byte(0)
    elif c == "stepped":
        w.byte(1)
    else:
        w.byte(2)
        for v in c:
            w.f32(v)


def n_bezier(frames, channels):
    return sum(1 for f in frames[1:] if isinstance(f.get("curve"), list)) * channels


def float_timeline(w, frames, channels, keys, default=0.0):
    w.varint(len(frames))
    w.varint(n_bezier(frames, channels))
    for i, f in enumerate(frames):
        w.f32(f.get("time", 0))
        for k in keys:
            w.f32(f.get(k, default))
        if i > 0:
            curve_bytes(w, f.get("curve"), channels)


def animation(w, name, a, d, bidx, sli, ikidx, tcidx, pcidx, phidx, skidx, evidx, S):
    w.string(name)
    w.varint(0)
    # slots
    slots = a.get("slots", {})
    w.varint(len(slots))
    for sname, tls in slots.items():
        w.varint(sli[sname]); w.varint(len(tls))
        for kind, frames in tls.items():
            if kind == "attachment":
                w.byte(0); w.varint(len(frames))
                for f in frames:
                    w.f32(f["time"]); w.varint(S(f.get("name")))
                continue
            t = {"rgba": 1, "rgb": 2, "rgba2": 3, "rgb2": 4, "alpha": 5}[kind]
            ch = {1: 4, 2: 3, 3: 7, 4: 6, 5: 1}[t]
            w.byte(t); w.varint(len(frames)); w.varint(n_bezier(frames, ch))
            for i, f in enumerate(frames):
                w.f32(f["time"])
                if kind == "rgba":
                    w.u32(rgba_u32(f["color"]))
                elif kind == "rgb":
                    for b in rgb_bytes(f["color"]): w.byte(b)
                elif kind == "rgba2":
                    w.u32(rgba_u32(f["light"]))
                    for b in rgb_bytes(f["dark"]): w.byte(b)
                elif kind == "rgb2":
                    for b in rgb_bytes(f["light"]) + rgb_bytes(f["dark"]): w.byte(b)
                else:
                    w.byte(int(round(f["value"] * 255)))
                if i > 0:
                    curve_bytes(w, f.get("curve"), ch)
    # bones
    bones = a.get("bones", {})
    w.varint(len(bones))
    for bname, tls in bones.items():
        w.varint(bidx[bname]); w.varint(len(tls))
        for kind, frames in tls.items():
            if kind == "inherit":
                w.byte(10); w.varint(len(frames))
                for f in frames:
                    w.f32(f["time"]); w.byte(INHERIT[f["inherit"]])
                continue
            t = BONE_TL[kind]
            keys = BONE_CH[kind]
            w.byte(t)
            float_timeline(w, frames, len(keys), keys, BONE_DEFAULT.get(kind.rstrip("xy") if kind not in ("translatex", "translatey") else "", 0.0) if False else (1.0 if kind.startswith("scale") else 0.0))
    # ik
    iks = a.get("ik", {})
    w.varint(len(iks))
    for cname, frames in iks.items():
        w.varint(ikidx[cname]); w.varint(len(frames)); w.varint(sum(1 for f in frames[1:] if isinstance(f.get("curve"), list)) * 2)
        for i, f in enumerate(frames):
            mix = f.get("mix", 1)
            fl = 0
            if mix != 0:
                fl |= 1
                if mix != 1: fl |= 2
            if f.get("softness", 0) != 0: fl |= 4
            if f.get("bendPositive", True): fl |= 8
            if f.get("compress"): fl |= 16
            if f.get("stretch"): fl |= 32
            c = f.get("curve")
            if i > 0:
                if c == "stepped": fl |= 64
                elif isinstance(c, list): fl |= 128
            w.byte(fl); w.f32(f["time"])
            if (fl & 1) and (fl & 2): w.f32(mix)
            if fl & 4: w.f32(f["softness"])
            if i > 0 and isinstance(c, list):
                for v in c: w.f32(v)
    tcs = a.get("transform", {})
    w.varint(len(tcs))
    for cname, frames in tcs.items():
        w.varint(tcidx[cname])
        float_timeline(w, frames, 6, ["mixRotate", "mixX", "mixY", "mixScaleX", "mixScaleY", "mixShearY"], 0.0)
    pcs = a.get("path", {})
    w.varint(len(pcs))
    for cname, tls in pcs.items():
        w.varint(pcidx[cname]); w.varint(len(tls))
        for kind, frames in tls.items():
            t = {"position": 0, "spacing": 1, "mix": 2}[kind]
            w.byte(t)
            keys = ["value"] if t < 2 else ["mixRotate", "mixX", "mixY"]
            float_timeline(w, frames, len(keys), keys, 0.0)
    phs = a.get("physics", {})
    w.varint(len(phs))
    for cname, tls in phs.items():
        w.varint(0 if cname == "" else phidx[cname] + 1); w.varint(len(tls))
        for kind, frames in tls.items():
            t = {"inertia": 0, "strength": 1, "damping": 2, "mass": 4, "wind": 5, "gravity": 6, "mix": 7, "reset": 8}[kind]
            w.byte(t)
            if t == 8:
                w.varint(len(frames))
                for f in frames:
                    w.f32(f["time"])
                continue
            float_timeline(w, frames, 1, ["value"], 0.0)
    # attachment timelines (deform, sequence)
    atts = a.get("attachments", {})
    w.varint(len(atts))
    for skname, bys in atts.items():
        w.varint(skidx[skname]); w.varint(len(bys))
        for sname, ats in bys.items():
            w.varint(sli[sname]); w.varint(len(ats))
            for key, tls in ats.items():
                for kind, frames in tls.items():
                    w.varint(S(key))
                    if kind == "sequence":
                        w.byte(1); w.varint(len(frames))
                        for f in frames:
                            w.f32(f["time"]); w.i32((f.get("index", 0) << 4) | SEQ_MODE[f.get("mode", "hold")]); w.f32(f.get("delay", 0))
                    else:
                        w.byte(0); w.varint(len(frames)); w.varint(sum(1 for f in frames[1:] if isinstance(f.get("curve"), list)))
                        for i, f in enumerate(frames):
                            w.f32(f["time"])
                            if i > 0:
                                curve_bytes(w, f.get("curve"), 1)
                            verts = f.get("vertices")
                            if not verts:
                                w.varint(0)
                            else:
                                off = f.get("offset", 0)
                                w.varint(len(verts)); w.varint(off)
                                for v in verts: w.f32(v)
    # draw order
    dos = a.get("drawOrder", [])
    w.varint(len(dos))
    for f in dos:
        w.f32(f["time"])
        offs = f.get("offsets", [])
        w.varint(len(offs))
        for o in offs:
            w.varint(sli[o["slot"]]); w.varint(o["offset"] & 0xFFFFFFFF)
    evs = a.get("events", [])
    w.varint(len(evs))
    for e in evs:
        w.f32(e["time"]); w.varint(evidx[e["name"]]); w.zigzag(e.get("int", 0)); w.f32(e.get("float", 0)); w.boolean(False)
