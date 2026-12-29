"""Runs the app's real pipeline (noise, colour, outline, depth, blur) on photos and writes before/after sheets.
usage: preview.py libcore.so assets-folder out.png photo...   needs numpy, pillow, ai-edge-litert"""
import ctypes, sys
import numpy as np
from PIL import Image, ImageOps
from ai_edge_litert.interpreter import Interpreter

lib = ctypes.CDLL(sys.argv[1])
u8 = lambda a: a.ctypes.data_as(ctypes.POINTER(ctypes.c_uint8))
f32 = lambda a: a.ctypes.data_as(ctypes.POINTER(ctypes.c_float))

def load(name):
    n = Interpreter(f'{sys.argv[2]}/{name}.tflite', num_threads=4); n.allocate_tensors(); return n
def run(net, im, w, h, mean, std, planar):
    a = np.asarray(im.resize((w, h), Image.BOX if im.width > 2 * w else Image.BILINEAR), np.float32) / 255
    a = ((a - mean) / std).astype(np.float32)
    net.set_tensor(net.get_input_details()[0]['index'], (a.transpose(2, 0, 1) if planar else a)[None]); net.invoke()
    return net.get_tensor(net.get_output_details()[0]['index'])
people, matting, depth = [load(n) for n in ('selfie_multiclass_256x256', 'modnet', 'depth_anything_v2_small')]

def to_nv21(im):
    y = np.asarray(im.convert('YCbCr'), np.uint8); h, w = y.shape[:2]
    c = y.reshape(h // 2, 2, w // 2, 2, 3).mean((1, 3)).round().astype(np.uint8)
    return np.concatenate([y[..., 0].ravel(), np.stack([c[..., 2], c[..., 1]], -1).ravel()])
def to_rgb(d, w, h):
    c = d[w * h:].reshape(h // 2, w // 2, 2).repeat(2, 0).repeat(2, 1)
    return Image.fromarray(np.stack([d[:w * h].reshape(h, w), c[..., 1], c[..., 0]], -1), 'YCbCr').convert('RGB')

rows = []
for f in sys.argv[4:]:
    im = ImageOps.exif_transpose(Image.open(f)).convert('RGB'); s = min(1, 4000 / max(im.size))
    w, h = [int(v * s) // 8 * 8 for v in im.size]; im = im.resize((w, h), Image.LANCZOS)
    o = run(people, im, 256, 256, 0, 1, False)[0]; e = np.exp(o - o.max(-1, keepdims=True))
    m = np.ascontiguousarray(1 - (e / e.sum(-1, keepdims=True))[..., 0], np.float32)
    d = to_nv21(im).copy(); lib.c_denoise(u8(d), w, h, ctypes.c_float(1))
    k = np.array([.25, .22, .45, .6, .5, 1.12], np.float32); lib.c_finish(u8(d), w, h, f32(k))
    b = d
    ys, xs = np.where(m > .5)
    if len(ys):
        l, t, r, q = xs.min() / 256, ys.min() / 256, (xs.max() + 1) / 256, (ys.max() + 1) / 256
        px, py = (r - l) * .12, (q - t) * .08
        c = np.array([max(0, l - px), max(0, t - py), min(1, r + px), min(1, q + py)], np.float32)
        cut = im.crop([int(v) for v in c * [w, h, w, h]])
        a = np.ascontiguousarray(run(matting, cut, 512, 512, .5, .5, True)[0, 0])
        z = np.ascontiguousarray(run(depth, im, 686, 518, [.485, .456, .406], [.229, .224, .225], True)[0])
        b = np.zeros_like(d); lib.c_bokeh(u8(d), w, h, f32(m), f32(a), f32(c), f32(z), 686, 518, ctypes.c_float(.013), u8(b), None)
    row = np.concatenate([np.asarray(x) for x in (im, to_rgb(d, w, h), to_rgb(b, w, h))], 1)
    r = Image.fromarray(row); rows.append(np.asarray(r.resize((1500, int(1500 * r.height / r.width)), Image.LANCZOS)))
Image.fromarray(np.concatenate(rows)).save(sys.argv[3])
