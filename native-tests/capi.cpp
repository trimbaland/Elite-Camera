// C entry points so the pipeline can be run on real pictures from Python (see preview.py).
#include <cstring>
#include "core.h"
#include "raw.h"
using namespace elite;
static Image wrap(const uint8_t *d, int w, int h) { Image i(w, h); std::memcpy(i.d.data(), d, i.d.size()); return i; }
extern "C" {
void c_merge(const uint8_t *frames, int n, int ref, int w, int h, uint8_t *out) {
    std::vector<Image> f; std::vector<const Image *> p;
    for (int i = 0; i < n; i++) f.push_back(wrap(frames + size_t(i) * w * h * 3 / 2, w, h));
    for (auto &x : f) p.push_back(&x);
    Image o; merge(p, ref, o); std::memcpy(out, o.d.data(), o.d.size());
}
void c_finish(uint8_t *d, int w, int h, const float *k) {
    Image i = wrap(d, w, h); finish(i, {k[0], k[1], k[2], k[3], k[4], k[5]}); std::memcpy(d, i.d.data(), i.d.size());
}
void c_denoise(uint8_t *d, int w, int h, float s) { Image i = wrap(d, w, h); denoise(i, s); std::memcpy(d, i.d.data(), i.d.size()); }
float c_noise(const uint8_t *d, int w, int h) { return noiseLevel(wrap(d, w, h)); }
// people: 256x256, matte: 512x512 over crop (l,t,r,b), depth: nearness or null. maps, if given, receives mask then defocus.
void c_bokeh(const uint8_t *d, int w, int h, const float *people, const float *matte, const float *crop, const float *depth, int dw, int dh, float r,
             uint8_t *out, float *maps) {
    Image i = wrap(d, w, h), o;
    Focus f = focusMap(i, {people, 256, 0, 0, 1, 1}, {matte, 512, crop[0], crop[1], crop[2], crop[3]}, depth, dw, dh);
    if (maps) std::memcpy(maps, f.mask.data(), f.mask.size() * 4), std::memcpy(maps + f.mask.size(), f.defocus.data(), f.mask.size() * 4);
    bokeh(i, f, r, o);
    std::memcpy(out, o.d.data(), o.d.size());
}
// raw: n frames of w x h. k: cfa, black x4, white, gains x4, colour matrix x9, night. shade: sw x sh x 4 or null. info: gain, merged, noise.
void c_develop(const uint16_t *raw, int n, int ref, int w, int h, const float *k, const float *shade, int sw, int sh, uint8_t *out, float *info) {
    RawFormat f;
    f.w = w, f.h = h, f.cfa = int(k[0]), f.white = k[5];
    std::copy(k + 1, k + 5, f.black);
    std::copy(k + 6, k + 10, f.gain);
    std::copy(k + 10, k + 19, f.ccm);
    if (shade) f.shade.assign(shade, shade + size_t(sw) * sh * 4), f.sw = sw, f.sh = sh;
    std::vector<const uint16_t *> p;
    for (int i = 0; i < n; i++) p.push_back(raw + size_t(i) * w * h);
    Developed d = develop(p, ref, f, k[19] > 0);
    std::memcpy(out, d.image.d.data(), d.image.d.size());
    info[0] = d.gain, info[1] = d.merged, info[2] = d.noise;
}
}
