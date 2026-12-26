#!/usr/bin/env python3
"""Banco de pruebas de SIFG.

    host/run.sh && ./bench.py                 escenas sintéticas
    ./bench.py --clip carpeta_con_frames      clip real a 60 fps: usa uno de cada dos
"""
import argparse, glob, os, subprocess, sys, tempfile
import numpy as np
from PIL import Image, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
W, H = 960, 432


class Runner:
    def __init__(self):
        self.tmp = tempfile.mkdtemp()
        os.environ['SIFG_DUMP'] = self.tmp
        self.p = subprocess.Popen(['java', '-Djava.library.path=' + HERE + '/out', '-cp', HERE + '/out',
                                   'com.lexus.m.i.r.a.g.e.Bench'], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)

    def vectors(self):
        """Movimiento (píxeles de origen) que usó el último cuadro generado."""
        f = glob.glob(self.tmp + '/motion_*')[0]
        w, h = map(int, f.rsplit('_', 1)[1].split('x'))
        return np.fromfile(f, '<f4').reshape(h, w, 4)[..., :2]

    def __call__(self, model, frames, t=0.5):
        h, w = frames[0].shape[:2]
        src, dst = self.tmp + '/in', self.tmp + '/out'
        with open(src, 'wb') as f:
            for im in frames:
                f.write(np.dstack([im, np.full((h, w), 255, np.uint8)]).astype(np.uint8).tobytes())
        self.p.stdin.write(f'{model} {w} {h} {t} {src} {dst}\n')
        self.p.stdin.flush()
        if self.p.stdout.readline().strip() != 'ok':
            sys.exit('el banco en Java falló')
        return np.fromfile(dst, np.uint8).reshape(h, w, 4)[..., :3]


# ------------------------------------------------------------------ escenas

def world(seed, n=2048):
    rng = np.random.default_rng(seed)
    out = np.zeros((n, n, 3))
    for cell, amp in ((256, 70), (64, 55), (16, 45), (5, 30)):
        small = rng.integers(0, 256, (n // cell + 1, n // cell + 1, 3), dtype=np.uint8)
        big = np.asarray(Image.fromarray(small).resize((n + cell, n + cell), Image.BICUBIC), float)[:n, :n]
        out += (big / 255 - 0.5) * amp * 1.6
    out += 125
    for _ in range(500):  # bordes duros, como geometría
        x, y = rng.integers(0, n - 80, 2)
        w, h = rng.integers(6, 70, 2)
        out[y:y + h, x:x + w] = 0.35 * out[y:y + h, x:x + w] + 0.65 * rng.integers(20, 236, 3)
    return np.clip(out, 0, 255)


def view(tex, cx, cy, zoom=1.0, angle=0.0):
    yy, xx = np.mgrid[0:H, 0:W].astype(float)
    dx, dy = (xx + 0.5 - W / 2) / zoom, (yy + 0.5 - H / 2) / zoom
    c, s = np.cos(angle), np.sin(angle)
    u = (cx + c * dx - s * dy - 0.5) % (tex.shape[1] - 1)
    v = (cy + s * dx + c * dy - 0.5) % (tex.shape[0] - 1)
    x0, y0 = u.astype(int), v.astype(int)
    fx, fy = (u - x0)[..., None], (v - y0)[..., None]
    return ((tex[y0, x0] * (1 - fx) + tex[y0, x0 + 1] * fx) * (1 - fy)
            + (tex[y0 + 1, x0] * (1 - fx) + tex[y0 + 1, x0 + 1] * fx) * fy)


def hud_masks():
    yy, xx = np.mgrid[0:H, 0:W]
    cx, cy = W // 2, H // 2
    cross = ((abs(xx - cx) < 2) & (abs(yy - cy) < 13) & (abs(yy - cy) > 3)) | \
            ((abs(yy - cy) < 2) & (abs(xx - cx) < 13) & (abs(xx - cx) > 3))
    buttons = np.zeros((H, W), bool)
    rims = np.zeros((H, W), bool)
    for bx, by, r in ((110, 320, 55), (850, 330, 40), (770, 250, 30)):
        d = np.hypot(xx - bx, yy - by)
        buttons |= d < r
        rims |= abs(d - r + 3) < 3
    text = np.zeros((H, W), bool)
    for i in range(14):
        x = 24 + i * 11
        text[20:36, x:x + 3] = True
        text[20:23, x:x + 8] = True
        text[27:30, x:x + 8] = i % 2 == 0
    return cross, buttons, rims, text


def hud(img):
    cross, buttons, rims, text = hud_masks()
    img = img.copy()
    img[buttons] = 0.75 * img[buttons] + 0.25 * 255
    img[rims] = 0.4 * img[rims] + 0.6 * 255
    img[cross] = (40, 255, 40)
    img[text] = (255, 255, 255)
    return img


def ball(img, x, y, r, tex):
    yy, xx = np.mgrid[0:H, 0:W]
    m = np.hypot(xx - x, yy - y) < r
    pattern = np.where((((xx - x) // 5 + (yy - y) // 5) % 2 == 0)[..., None], (250, 220, 30), (30, 40, 200))
    img = img.copy()
    img[m] = pattern[m]
    return img, m


PAN = []  # vector verdadero del último par de cada paneo, en orden


def u8(a):
    return np.clip(a + 0.5, 0, 255).astype(np.uint8)


def scenes():
    tex, other = world(1), world(2)
    PAN.clear()

    def pan(steps, gain_last=1.0, light=1.0, overlay=None):
        pos = np.concatenate([[0], np.cumsum(steps)])
        frames = [view(tex, 600 + p, 700 + p * 0.1) * light for p in pos]
        mid = view(tex, 600 + (pos[-2] + pos[-1]) / 2, 700 + (pos[-2] + pos[-1]) * 0.05) * light
        frames[-1] = frames[-1] * gain_last
        PAN.append((-steps[-1], -steps[-1] * 0.1))
        mid = mid * (1 + gain_last) / 2
        if overlay:
            frames, mid = [overlay(f) for f in frames], overlay(mid)
        return [u8(f) for f in frames], u8(mid)

    yield 'paneo 12 px', *pan([12] * 4), None
    yield 'paneo 60 px', *pan([60] * 4), None
    for pct in (10, 20, 30):
        yield f'giro de golpe {pct} %', *pan([8, 8, 8, W * pct // 100]), None
    for g in (1.05, 1.10, 1.15, 0.85):
        yield f'brillo {round((g - 1) * 100):+d} %', *pan([14] * 4, gain_last=g), None
    yield 'oscuro 15 %', *pan([14] * 4, light=0.15), None
    cross, buttons, rims, text = hud_masks()
    near = lambda m: np.asarray(Image.fromarray(m.astype(np.uint8) * 255).filter(ImageFilter.MaxFilter(21))) > 0
    for name, m in (('mira', cross), ('botones', rims), ('texto', text)):
        yield f'HUD: {name}', *pan([18] * 9, overlay=hud), near(m)

    for label, cam in (('objeto chico y rápido', 0), ('objeto chico + paneo', 10)):
        frames = []
        for k in (0, 1, 2, 3, 3.5, 4):
            img, m = ball(view(tex, 900 + cam * k, 500), 300 + 48 * k, 200, 10, tex)
            frames.append(u8(img))
            if k == 3.5:
                region = m
        mid = frames.pop(4)
        yield label, frames, mid, region

    z = [view(tex, 700, 700, zoom=1.15 ** k) for k in (0, 1, 1.5, 2)]
    yield 'zoom x1,15', [u8(z[0]), u8(z[1]), u8(z[3])], u8(z[2]), None
    r = [view(tex, 700, 700, angle=np.radians(9) * k) for k in (0, 1, 1.5, 2)]
    yield 'rotación 9°', [u8(r[0]), u8(r[1]), u8(r[3])], u8(r[2]), None
    a = [u8(view(tex, 600 + 8 * k, 700)) for k in range(4)]
    b = u8(view(other, 300, 300))
    # Detalle fino y duro (pasto, rejas): el caso más difícil para comparar a 1/4
    cells = np.random.default_rng(5).integers(0, 256, (342, 342, 1)).repeat(6, 0).repeat(6, 1).repeat(3, 2).astype(float)
    fine = [u8(view(cells, 600 + 14 * k, 700)) for k in (0, 1, 2, 3, 3.5, 4)]
    fine_mid = fine.pop(4)
    yield 'detalle fino + paneo', fine, fine_mid, None
    yield 'cambio de escena', a + [b], b, None
    yield 'fundido a negro', a + [u8(a[-1] * 0.6)], u8(a[-1] * 0.8), None


def score(out, truth, region):
    d = np.abs(out.astype(float) - truth.astype(float))
    if region is not None:
        d = d[region]
    mse = np.mean(d ** 2)
    return 10 * np.log10(255 ** 2 / max(mse, 1e-3)), 100 * np.mean(d.max(axis=-1) > 30)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--clip', help='carpeta con los frames de una grabación a 60 fps, en orden')
    ap.add_argument('--only', help='solo las escenas que contengan este texto')
    ap.add_argument('--save', help='carpeta donde guardar las imágenes')
    args = ap.parse_args()
    run = Runner()

    if args.clip:
        files = sorted(glob.glob(args.clip + '/*.png') + glob.glob(args.clip + '/*.jpg'))
        load = lambda f: np.asarray(Image.open(f).convert('RGB'))
        res = {'mezcla': [], '1.0': [], '1.1': []}
        for i in range(10, len(files), 2):  # pares i-2, i; verdad: i-1
            frames = [load(files[j]) for j in range(i - 10, i + 1, 2)]
            truth = load(files[i - 1])
            res['mezcla'].append(score(u8((frames[-2] + 0.0 + frames[-1]) / 2), truth, None))
            res['1.0'].append(score(run('10', frames), truth, None))
            res['1.1'].append(score(run('11', frames), truth, None))
        for k, v in res.items():
            p, bad = np.mean(v, axis=0)
            print(f'{k:8} {p:5.1f} dB   {bad:5.1f} % de píxeles mal   ({len(v)} cuadros)')
        return

    print(f'{"PSNR dB (% de píxeles mal)":26} {"mezcla":>14} {"SIFG 1.0":>14} {"SIFG 1.1":>14}')
    vec, pans = {}, 0
    for name, frames, truth, region in scenes():
        is_pan = len(PAN) > pans
        pans = len(PAN)
        if args.only and args.only not in name:
            continue
        outs = [u8((frames[-2] + 0.0 + frames[-1]) / 2)]
        for model in ('10', '11'):
            outs.append(run(model, frames))
            if is_pan and not name.startswith('HUD'):
                err = np.linalg.norm(run.vectors() - PAN[-1], axis=-1)
                vec.setdefault(name, []).append(100 * np.mean(err < 3))
        cells = ['{:5.1f} ({:4.1f})'.format(*score(o, truth, region)) for o in outs]
        print(f'{name:26} ' + ' '.join(f'{c:>14}' for c in cells), flush=True)
        if args.save:
            os.makedirs(args.save, exist_ok=True)
            Image.fromarray(np.vstack([truth, outs[1], outs[2]])).save(f'{args.save}/{name.replace(" ", "_")}.png')
    print(f'\n{"% de vectores a < 3 px":26} {"":>14} {"SIFG 1.0":>14} {"SIFG 1.1":>14}')
    for name, (a, c) in vec.items():
        print(f'{name:26} {"":>14} {a:14.0f} {c:14.0f}')


if __name__ == '__main__':
    main()
