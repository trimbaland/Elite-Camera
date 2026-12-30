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

/**
 * Removes the dark bands that mains lighting leaves in short exposures. Consecutive frames catch the
 * lamp at different points of its cycle, so their average is free of bands and serves as the target.
 * Returns the strongest correction made, 0 for none.
 */
float deflicker(std::vector<Image *> &frames);

/** Grain left in an image, as a standard deviation in luma steps. */
float noiseLevel(const Image &img);

/** Multi-scale denoise driven by the measured grain. strength 1 is the normal amount. */
void denoise(Image &img, float strength);

struct Look {
    float shadows;   // 0..1 local shadow lift
    float contrast;  // 0..1
    float vibrance;  // 0..1, skin tones receive a fraction
    float sharpen;   // 0..1.5
    float neutral;   // 0..1 how much of a colour cast to remove
    float brighten;  // multiplier wanted for the subject, 1 for none
};
void finish(Image &img, const Look &look);

/** What stays sharp and how far out of focus the rest is, both 0..1 on a w x h grid. */
struct Focus {
    int w = 0, h = 0;
    std::vector<float> mask, defocus;
};

/** Square n x n network output covering part of the picture; edges in 0..1. */
struct Patch {
    const float *d;
    int n;
    float l, t, r, b;
};

/**
 * Combines three opinions. people finds every person but coarsely; matte is precise down to strands of
 * hair but may keep something behind them; near (larger is closer, null if unknown) settles it, and sets how
 * blur grows with distance, as in a lens. Expects an upright picture.
 */
Focus focusMap(const Image &img, Patch people, Patch matte, const float *near, int nw, int nh);

/**
 * How differently two pictures of the same scene are lit and coloured, 0 for alike and 1 or more for unrelated.
 * Overall brightness does not count.
 */
float mismatch(const Image &a, const Image &b);

/** Turns the picture clockwise by 0, 90, 180 or 270 degrees. */
Image rotated(const Image &in, int degrees);

/**
 * Lens blur. The picture is split into depth layers that are blurred separately and stacked from the back,
 * so nearer things keep clean edges. radius is the largest blur, as a share of the long side.
 */
void bokeh(const Image &in, const Focus &focus, float radius, Image &out);

}  // namespace elite
