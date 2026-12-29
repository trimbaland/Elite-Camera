// C entry points so the pipeline can be run on real pictures from Python (see preview.py).
#include <cstring>
#include "core.h"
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
void c_bokeh(const uint8_t *d, int w, int h, const float *mask, int mw, int mh, float s, int down, uint8_t *out) {
    Image i = wrap(d, w, h), o; bokeh(i, refineMask(i, mask, mw, mh), s, down, o); std::memcpy(out, o.d.data(), o.d.size());
}
}
