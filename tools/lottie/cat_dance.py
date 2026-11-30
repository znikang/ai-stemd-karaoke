"""Chibi orange cat dancing, front view, as Lottie JSON.
96 frames = 4 beats (24 frames a beat): bounce on every beat, sway, arms up in turn,
happy ^ ^ eyes on beats 3-4. The app drives progress from the beat grid."""
import json, math, sys

W, H, N, BEAT = 200, 200, 96, 24
def hexc(h, a=1):
    h = h.lstrip('#'); return [int(h[i:i+2], 16) / 255 for i in (0, 2, 4)] + [a]
OUT = hexc('#5A3420'); FUR = hexc('#F5A65B'); CREAM = hexc('#FFE3BD'); STRIPE = hexc('#D97E35')
PINK = hexc('#FF9EB1'); EYE = hexc('#3A2418'); WHITE = hexc('#FFFFFF')

def static(v): return {"a": 0, "k": v}
def anim(fn, step=2, hold=False):
    ks = []
    for f in range(0, N + 1, step):
        v = fn(f); v = v if isinstance(v, list) else [v]
        k = {"t": f, "s": v, "i": {"x": [1], "y": [1]}, "o": {"x": [0], "y": [0]}}
        if hold: k["h"] = 1
        ks.append(k)
    return {"a": 1, "k": ks}
def tr(p=(0, 0), a=(0, 0), r=0, s=(100, 100), o=100):
    d = lambda v: v if isinstance(v, dict) else static(list(v) if isinstance(v, tuple) else v)
    return {"ty": "tr", "p": d(p), "a": static(list(a)), "s": d(s), "r": d(r), "o": d(o), "sk": static(0), "sa": static(0)}
def group(nm, items, t=None): return {"ty": "gr", "nm": nm, "it": items + [t or tr()]}
def ell(c, s): return {"ty": "el", "p": static(list(c)), "s": static(list(s)), "d": 1}
def rect(c, s, r): return {"ty": "rc", "p": static(list(c)), "s": static(list(s)), "r": static(r), "d": 1}
def path(pts, closed=True, smooth=0.0):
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

ph = lambda f: math.pi * f / BEAT                      # half a turn per beat
up_left = lambda f: (1 + math.cos(ph(f))) / 2          # 1 on beats 1, 3; 0 on beats 2, 4
happy = lambda f: 2 * BEAT <= f < 4 * BEAT             # ^ ^ on beats 3-4

def arm(nm, shoulder, side, raised):
    x, y = shoulder
    return group(nm, [rect((x, y + 15), (15, 32), 7.5), stroke(OUT, 3.2), fill(FUR)],
                 tr(p=shoulder, a=shoulder, r=anim(lambda f: side * (22 + 128 * raised(f)))))
def leg(nm, x, lift):
    return group(nm, [rect((x, 166), (19, 26), 9.5), stroke(OUT, 3.2), fill(FUR)],
                 tr(p=anim(lambda f: [0, -6 * lift(f)])))

tail_pts = [(118, 150), (140, 146), (152, 126), (146, 108)]
tail = [group("tail", [path(tail_pts, False, 0.3), stroke(FUR, 11)], tr(p=(116, 150), a=(116, 150), r=anim(lambda f: 14 * math.sin(ph(f))))),
        group("tail outline", [path(tail_pts, False, 0.3), stroke(OUT, 17.5)], tr(p=(116, 150), a=(116, 150), r=anim(lambda f: 14 * math.sin(ph(f)))))]
body = group("body", [group("belly", [ell((100, 142), (38, 34)), fill(CREAM)]),
                      rect((100, 138), (66, 58), 28), stroke(OUT, 3.5), fill(FUR)])

def eye_open(c):
    return group("eye", [group("hl", [ell((c[0] + 2.4, c[1] - 3.2), (4.2, 4.2)), fill(WHITE)]), ell(c, (11, 14)), fill(EYE)])
def eye_happy(c):
    x, y = c
    return group("happy", [path([(x - 6, y + 2), (x, y - 4), (x + 6, y + 2)], False, 0.2), stroke(OUT, 3)])
eyes = group("eyes", [
    group("open", [eye_open((86, 80)), eye_open((114, 80))], tr(o=anim(lambda f: 0 if happy(f) else 100, 1, hold=True))),
    group("closed", [eye_happy((86, 80)), eye_happy((114, 80))], tr(o=anim(lambda f: 100 if happy(f) else 0, 1, hold=True))),
])
face = [eyes,
        group("nose", [path([(97, 88), (103, 88), (100, 91.5)], smooth=0.15), fill(PINK)]),
        group("mouth", [path([(93, 93), (96.5, 97), (100, 93.5), (103.5, 97), (107, 93)], False, 0.25), stroke(OUT, 2)]),
        group("open mouth", [ell((100, 98), (8, 7)), fill(hexc('#E0607A'))], tr(o=anim(lambda f: 100 if happy(f) else 0, 1, hold=True))),
        group("blush", [ell((75, 91), (12, 6.5)), ell((125, 91), (12, 6.5)), fill(hexc('#FF8FA8', 0.55))]),
        group("whiskers", [path([(66, 86), (55, 83)], False), path([(66, 92), (55, 94)], False),
                           path([(134, 86), (145, 83)], False), path([(134, 92), (145, 94)], False), stroke(OUT, 1.6)]),
        group("forehead", [path([(93, 50), (94, 58)], False), path([(100, 48), (100, 57)], False),
                           path([(107, 50), (106, 58)], False), stroke(STRIPE, 3.2)])]
def ear(pts, inner):
    return group("ear", [group("inner", [path(inner, smooth=0.12), fill(PINK)]), path(pts, smooth=0.12), stroke(OUT, 3.5), fill(FUR)])
head = group("head", face + [ell((100, 78), (86, 74)), stroke(OUT, 3.5), fill(FUR),
                             ear([(62, 64), (66, 28), (94, 46)], [(69, 56), (71, 38), (87, 48)]),
                             ear([(106, 46), (134, 28), (138, 64)], [(113, 48), (129, 38), (131, 56)])],
             tr(p=(100, 112), a=(100, 112), r=anim(lambda f: -6 * math.sin(ph(f)))))

# Everything above the feet sways and bounces down on each beat.
upper = group("upper", [arm("arm R", (128, 120), -1, lambda f: 1 - up_left(f)), arm("arm L", (72, 120), 1, up_left),
                        head, body] + tail,
              tr(p=anim(lambda f: [0, 4 * abs(math.cos(ph(f)))]), a=(100, 170),
                 r=anim(lambda f: 7 * math.sin(ph(f)))))
cat = group("cat", [upper, leg("leg L", 88, lambda f: max(0, math.sin(ph(f)))), leg("leg R", 112, lambda f: max(0, -math.sin(ph(f))))])
# a(100,170) with p(0,y) would move it: give the sway group position = anchor + bounce
upper["it"][-1]["p"] = anim(lambda f: [100, 170 + 4 * abs(math.cos(ph(f)))])
shadow = group("shadow", [ell((100, 180), (96, 10)), fill(hexc('#000000', 0.14))])

doc = {"v": "5.7.4", "fr": 24, "ip": 0, "op": N, "w": W, "h": H, "nm": "cat_dance", "ddd": 0, "assets": [],
       "layers": [{"ddd": 0, "ind": 1, "ty": 4, "nm": "cat", "sr": 1, "ao": 0, "ip": 0, "op": N, "st": 0, "bm": 0,
                   "ks": {"o": static(100), "r": static(0), "p": static([0, 0, 0]), "a": static([0, 0, 0]), "s": static([100, 100, 100])},
                   "shapes": [cat, shadow]}]}
json.dump(doc, open(sys.argv[1], "w"), separators=(",", ":"))
