"""Cute chibi cat walk cycle as Lottie JSON (hand-built, flat style).
48 frames = 2 strides at 24 fps; the app drives progress from the beat."""
import json, math, sys

W, H, N = 200, 160, 48
def hexc(h, a=1):
    h = h.lstrip('#'); return [int(h[i:i+2], 16) / 255 for i in (0, 2, 4)] + [a]
OUT = hexc('#5A3420'); FUR = hexc('#F5A65B'); FUR_FAR = hexc('#DB8C45'); CREAM = hexc('#FFE3BD')
STRIPE = hexc('#D97E35'); PINK = hexc('#FF9EB1'); EYE = hexc('#3A2418'); WHITE = hexc('#FFFFFF')

def static(v): return {"a": 0, "k": v}
def anim(fn, step=2):
    ks = []
    for f in range(0, N + 1, step):
        v = fn(f); v = v if isinstance(v, list) else [v]
        ks.append({"t": f, "s": v, "i": {"x": [1], "y": [1]}, "o": {"x": [0], "y": [0]}})
    return {"a": 1, "k": ks}
def tr(p=(0, 0), a=(0, 0), r=0, s=(100, 100), o=100):
    return {"ty": "tr", "p": p if isinstance(p, dict) else static(list(p)), "a": static(list(a)),
            "s": s if isinstance(s, dict) else static(list(s)), "r": r if isinstance(r, dict) else static(r),
            "o": static(o), "sk": static(0), "sa": static(0)}
def group(nm, items, t=None): return {"ty": "gr", "nm": nm, "it": items + [t or tr()]}
def ell(c, s): return {"ty": "el", "p": static(list(c)), "s": static(list(s)), "d": 1}
def rect(c, s, r): return {"ty": "rc", "p": static(list(c)), "s": static(list(s)), "r": static(r), "d": 1}
def path(pts, closed=True, smooth=0.0):
    """pts: list of (x,y); smooth>0 makes Catmull-Rom-ish tangents."""
    n = len(pts); ii, oo = [], []
    for k, (x, y) in enumerate(pts):
        if smooth and (closed or 0 < k < n - 1):
            px, py = pts[(k - 1) % n]; nx, ny = pts[(k + 1) % n]
            tx, ty = (nx - px) * smooth, (ny - py) * smooth
            ii.append([-tx, -ty]); oo.append([tx, ty])
        else:
            ii.append([0, 0]); oo.append([0, 0])
    return {"ty": "sh", "ks": static({"i": ii, "o": oo, "v": [list(p) for p in pts], "c": closed})}
def fill(c): return {"ty": "fl", "c": static(c), "o": static(100 * c[3]), "r": 1}
def stroke(c, w): return {"ty": "st", "c": static(c), "o": static(100), "w": static(w), "lc": 2, "lj": 2}

sinf = lambda f, per, ph=0: math.sin(2 * math.pi * f / per + ph)
STRIDE = 24
def leg(nm, x, color, phase):
    hip = (x, 114)
    return group(nm, [rect((x, 131), (17, 36), 8.5), stroke(OUT, 3.2), fill(color)],
                 tr(p=hip, a=hip, r=anim(lambda f: -22 * sinf(f, STRIDE, phase))))

tail = group("tail", [path([(48, 108), (30, 100), (22, 80), (30, 64)], closed=False, smooth=0.3),
                      stroke(FUR, 11)],
             tr(p=(50, 110), a=(50, 110), r=anim(lambda f: 12 * sinf(f, N))))
tail_out = group("tail outline", [path([(48, 108), (30, 100), (22, 80), (30, 64)], closed=False, smooth=0.3),
                                  stroke(OUT, 17.5)],
                 tr(p=(50, 110), a=(50, 110), r=anim(lambda f: 12 * sinf(f, N))))
body = group("body", [
    group("belly", [ell((94, 117), (62, 18)), fill(CREAM)]),
    group("back stripes", [path([(70, 86), (74, 94)], False), path([(84, 84), (86, 93)], False),
                           path([(98, 84), (98, 92)], False), stroke(STRIPE, 4)]),
    rect((90, 104), (100, 50), 25), stroke(OUT, 3.5), fill(FUR)])

eye_s = anim(lambda f: [100, 12 if 38 <= f <= 40 else (55 if f in (36, 42) else 100)], 1)
def eye(c):
    return group("eye", [group("hl", [ell((c[0] + 2.2, c[1] - 3), (4, 4)), fill(WHITE)]), ell(c, (10, 13)), fill(EYE)],
                 tr(p=c, a=c, s=eye_s))
face = [
    eye((128, 79)), eye((154, 79)),
    group("nose", [path([(138, 86), (144, 86), (141, 89.5)], smooth=0.15), fill(PINK)]),
    group("mouth", [path([(134.5, 91), (137.5, 94.5), (141, 91.5), (144.5, 94.5), (147.5, 91)], False, 0.25), stroke(OUT, 2)]),
    group("blush L", [ell((119, 89), (11, 6)), fill(hexc('#FF8FA8', 0.55))]),
    group("blush R", [ell((163, 89), (11, 6)), fill(hexc('#FF8FA8', 0.55))]),
    group("whiskers", [path([(108, 86), (98, 84)], False), path([(108, 91), (98, 93)], False),
                       path([(174, 86), (184, 84)], False), path([(174, 91), (184, 93)], False), stroke(OUT, 1.6)]),
    group("forehead", [path([(134, 50), (135, 58)], False), path([(141, 48), (141, 57)], False),
                       path([(148, 50), (147, 58)], False), stroke(STRIPE, 3.2)]),
]
head_circle = [ell((141, 77), (78, 70)), stroke(OUT, 3.5), fill(FUR)]
def ear(pts, inner):
    return group("ear", [group("inner", [path(inner, smooth=0.12), fill(PINK)]),
                         path(pts, smooth=0.12), stroke(OUT, 3.5), fill(FUR)])
ears = [ear([(108, 66), (112, 30), (138, 48)], [(115, 58), (117, 40), (131, 50)]),
        ear([(144, 48), (170, 30), (174, 66)], [(151, 50), (165, 40), (167, 58)])]
head = group("head", face + head_circle + ears,
             tr(p=(132, 104), a=(132, 104), r=anim(lambda f: 3 * sinf(f, STRIDE / 2, 0.6))))

cat = group("cat", [
    leg("near front", 120, FUR, 0), leg("near back", 62, FUR, math.pi),
    head, body,
    leg("far front", 108, FUR_FAR, math.pi), leg("far back", 50, FUR_FAR, 0),
    tail, tail_out,
], tr(p=anim(lambda f: [0, -2.4 * (1 - math.cos(4 * math.pi * f / STRIDE)) / 2])))
shadow = group("shadow", [ell((92, 151), (120, 9)), fill(hexc('#000000', 0.14))])

anim_json = {"v": "5.7.4", "fr": 24, "ip": 0, "op": N, "w": W, "h": H, "nm": "cat_walk", "ddd": 0, "assets": [],
             "layers": [{"ddd": 0, "ind": 1, "ty": 4, "nm": "cat", "sr": 1, "ao": 0, "ip": 0, "op": N, "st": 0, "bm": 0,
                         "ks": {"o": static(100), "r": static(0), "p": static([0, 0, 0]), "a": static([0, 0, 0]), "s": static([100, 100, 100])},
                         "shapes": [cat, shadow]}]}
json.dump(anim_json, open(sys.argv[1], "w"), separators=(",", ":"))
