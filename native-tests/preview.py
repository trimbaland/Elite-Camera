"""Runs the app's real pipeline (mask, colour, blur) on photos and writes before/after sheets.
usage: preview.py libcore.so model.tflite out.png photo...   needs numpy, pillow, ai-edge-litert"""
import ctypes, sys
import numpy as np
from PIL import Image
from ai_edge_litert.interpreter import Interpreter

lib = ctypes.CDLL(sys.argv[1])
net = Interpreter(sys.argv[2]); net.allocate_tensors()
I, O = net.get_input_details()[0]['index'], net.get_output_details()[0]['index']
u8 = lambda a: a.ctypes.data_as(ctypes.POINTER(ctypes.c_uint8))
f32 = lambda a: a.ctypes.data_as(ctypes.POINTER(ctypes.c_float))

def to_nv21(im):
    y = np.asarray(im.convert('YCbCr'), np.uint8); h, w = y.shape[:2]
    c = y.reshape(h // 2, 2, w // 2, 2, 3).mean((1, 3)).round().astype(np.uint8)
    return np.concatenate([y[..., 0].ravel(), np.stack([c[..., 2], c[..., 1]], -1).ravel()])
def to_rgb(d, w, h):
    c = d[w * h:].reshape(h // 2, w // 2, 2).repeat(2, 0).repeat(2, 1)
    return Image.fromarray(np.stack([d[:w * h].reshape(h, w), c[..., 1], c[..., 0]], -1), 'YCbCr').convert('RGB')

rows = []
for f in sys.argv[4:]:
    im = Image.open(f).convert('RGB'); s = 2000 / max(im.size)
    w, h = [int(v * s) // 8 * 8 for v in im.size]; im = im.resize((w, h), Image.LANCZOS)
    net.set_tensor(I, np.asarray(im.resize((256, 256), Image.BILINEAR), np.float32)[None] / 255); net.invoke()
    o = net.get_tensor(O)[0]; e = np.exp(o - o.max(-1, keepdims=True)); m = 1 - (e / e.sum(-1, keepdims=True))[..., 0]
    m = np.ascontiguousarray(m, np.float32); d = to_nv21(im).copy()
    k = np.array([.3, .22, .4, .1, .6, .3], np.float32); lib.c_finish(u8(d), w, h, f32(k))
    b = np.zeros_like(d); lib.c_bokeh(u8(d), w, h, f32(m), 256, 256, ctypes.c_float(.65), 0, u8(b))
    row = np.concatenate([np.asarray(x) for x in (im, to_rgb(d, w, h), to_rgb(b, w, h))], 1)
    r = Image.fromarray(row); rows.append(np.asarray(r.resize((1500, int(1500 * r.height / r.width)), Image.LANCZOS)))
Image.fromarray(np.concatenate(rows)).save(sys.argv[3])
