// Image pipeline for Elite Camera. Plain C++ with no Android dependency, so it is tested on the host.
#pragma once
#include <cstdint>
#include <vector>

namespace elite {

/** Tightly packed NV21: w*h luma bytes, then interleaved V,U at half resolution. w and h are even. */
struct Image {
    int w = 0, h = 0;
    std::vector<uint8_t> d;
    Image() = default;
    Image(int w_, int h_) : w(w_), h(h_), d(size_t(w_) * h_ * 3 / 2) {}
    uint8_t *y() { return d.data(); }
    const uint8_t *y() const { return d.data(); }
    uint8_t *vu() { return d.data() + size_t(w) * h; }
    const uint8_t *vu() const { return d.data() + size_t(w) * h; }
};

struct Rect { int l, t, r, b; };

/** Copies a camera frame with arbitrary strides into a packed image. */
void packYuv(const uint8_t *y, int yStride, const uint8_t *u, const uint8_t *v, int uvStride,
             int uvPixelStride, Image &out);

/** Detail score inside a region. Comparable only between frames of the same scene and exposure. */
float sharpness(const uint8_t *y, int stride, int w, int h, Rect roi);

/** Box-samples luma down to sw x sh. */
void smallLuma(const uint8_t *y, int stride, int w, int h, uint8_t *out, int sw, int sh);

/** Speed of the fastest textured part of a region, in small-image pixels per frame. */
float motion(const uint8_t *prev, const uint8_t *cur, int w, int h, Rect roi);

/** Aligns the other frames to frames[ref] and averages them, rejecting anything that does not match. */
void merge(const std::vector<const Image *> &frames, int ref, Image &out);

struct Look {
    float shadows;   // 0..1 local shadow lift
    float contrast;  // 0..1
    float vibrance;  // 0..1, skin tones receive a fraction
    float warmth;    // -1..1
    float sharpen;   // 0..1.5
    float chromaNr;  // 0..1
};
void finish(Image &img, const Look &look);

/** Refines a coarse person mask (row-major floats) against image edges. Returns w/4 x h/4 floats. */
std::vector<float> refineMask(const Image &img, const float *mask, int mw, int mh);

/**
 * Lens-style background blur. down says which image side is the ground: 0 bottom, 90 right,
 * 180 top, 270 left. strength 0..1.
 */
void bokeh(const Image &in, const std::vector<float> &mask4, float strength, int down, Image &out);

}  // namespace elite
