// Building blocks shared by the pipeline stages.
#pragma once
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <thread>
#include <vector>
#include "core.h"

namespace elite {

template <class F>
void parallelRows(int n, int grain, F f) {
    int workers = std::min(6u, std::max(1u, std::thread::hardware_concurrency()));
    std::atomic<int> next{0};
    auto run = [&] {
        for (int s; (s = next.fetch_add(grain)) < n;) f(s, std::min(n, s + grain));
    };
    std::vector<std::thread> pool;
    for (int i = 1; i < workers; i++) pool.emplace_back(run);
    run();
    for (auto &t : pool) t.join();
}

inline float clampf(float v, float a, float b) { return v < a ? a : v > b ? b : v; }
inline int clampi(int v, int a, int b) { return v < a ? a : v > b ? b : v; }
inline uint8_t u8(float v) { return uint8_t(clampf(v + .5f, 0, 255)); }
inline float smooth(float a, float b, float x) {
    x = clampf((x - a) / (b - a), 0, 1);
    return x * x * (3 - 2 * x);
}

struct Plane {
    int w = 0, h = 0;
    std::vector<uint8_t> d;
};
struct View {
    const uint8_t *d;
    int w, h;
};

inline Plane half(View s) {
    Plane o;
    o.w = s.w / 2;
    o.h = s.h / 2;
    o.d.resize(size_t(o.w) * o.h);
    parallelRows(o.h, 32, [&](int a, int b) {
        for (int y = a; y < b; y++) {
            const uint8_t *p = s.d + size_t(2 * y) * s.w, *q = p + s.w;
            uint8_t *r = &o.d[size_t(y) * o.w];
            for (int x = 0; x < o.w; x++)
                r[x] = uint8_t((p[2 * x] + p[2 * x + 1] + q[2 * x] + q[2 * x + 1] + 2) >> 2);
        }
    });
    return o;
}

constexpr int kFar = 1 << 28;

/** Sum of absolute differences of an n x n tile; a displaced tile must stay inside the frame. */
inline int sad(View a, View b, int x, int y, int dx, int dy, int n, int limit) {
    int x2 = x + dx, y2 = y + dy;
    if (x2 < 0 || y2 < 0 || x2 + n > b.w || y2 + n > b.h) return kFar;
    int s = 0;
    for (int j = 0; j < n; j++) {
        const uint8_t *p = a.d + size_t(y + j) * a.w + x, *q = b.d + size_t(y2 + j) * b.w + x2;
        int row = 0;
        for (int i = 0; i < n; i++) row += std::abs(int(p[i]) - int(q[i]));
        s += row;
        if (s >= limit) return s;
    }
    return s;
}

struct Vec { int x, y; };
struct Field {
    int cols = 0, rows = 0, step = 1;
    std::vector<Vec> v;
    Vec at(int px, int py) const {
        return v[size_t(clampi(py / step, 0, rows - 1)) * cols + clampi(px / step, 0, cols - 1)];
    }
};

/** One pyramid level: refine the parent's vectors, also trying the neighbours' and zero motion. */
inline Field alignLevel(View a, View b, const Field *parent, int tile, int radius) {
    Field f;
    f.step = tile;
    f.cols = std::max(1, (a.w + tile - 1) / tile);
    f.rows = std::max(1, (a.h + tile - 1) / tile);
    f.v.assign(size_t(f.cols) * f.rows, {0, 0});
    parallelRows(f.rows, 2, [&](int r0, int r1) {
        for (int r = r0; r < r1; r++)
            for (int c = 0; c < f.cols; c++) {
                int x = std::min(c * tile, a.w - tile), y = std::min(r * tile, a.h - tile);
                Vec best{0, 0};
                // Prefer zero motion on ties, so flat areas do not wander.
                int cost = sad(a, b, x, y, 0, 0, tile, kFar) - tile * tile / 4;
                auto test = [&](int dx, int dy) {
                    int s = sad(a, b, x, y, dx, dy, tile, cost);
                    if (s < cost) cost = s, best = {dx, dy};
                };
                if (parent) {
                    int px = (x + tile / 2) / 2, py = (y + tile / 2) / 2, st = parent->step;
                    const Vec cand[] = {parent->at(px, py), parent->at(px - st, py), parent->at(px + st, py),
                                        parent->at(px, py - st), parent->at(px, py + st)};
                    for (Vec q : cand) test(q.x * 2, q.y * 2);
                }
                Vec m = best;
                for (int dy = -radius; dy <= radius; dy++)
                    for (int dx = -radius; dx <= radius; dx++) test(m.x + dx, m.y + dy);
                f.v[size_t(r) * f.cols + c] = best;
            }
    });
    return f;
}

constexpr int kLevels = 5;  // full, 1/2, 1/4, 1/8, 1/16

struct Pyramid {
    Plane p[kLevels];
    View v[kLevels];
    explicit Pyramid(const Image &i) {
        v[0] = {i.y(), i.w, i.h};
        for (int l = 1; l < kLevels; l++) {
            p[l] = half(v[l - 1]);
            v[l] = {p[l].d.data(), p[l].w, p[l].h};
        }
    }
};

inline Field alignFrames(const Pyramid &a, const Pyramid &b) {
    Field f;
    bool first = true;
    for (int l = kLevels - 1; l >= 0; l--) {
        int tile = l == 0 ? 32 : 16;
        if (a.v[l].w < tile || a.v[l].h < tile) continue;
        f = alignLevel(a.v[l], b.v[l], first ? nullptr : &f, tile, first ? 10 : l == 0 ? 1 : 2);
        first = false;
    }
    return f;
}

inline void boxBlur(std::vector<float> &a, int w, int h, int r) {
    std::vector<float> t(a.size());
    parallelRows(h, 16, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) {
            const float *p = &a[size_t(y) * w];
            float *q = &t[size_t(y) * w];
            double s = 0;
            for (int x = -r; x <= r; x++) s += p[clampi(x, 0, w - 1)];
            for (int x = 0; x < w; x++) {
                q[x] = float(s / (2 * r + 1));
                s += p[std::min(w - 1, x + r + 1)] - p[std::max(0, x - r)];
            }
        }
    });
    parallelRows(w, 64, [&](int x0, int x1) {
        std::vector<double> s(size_t(x1 - x0), 0);
        for (int y = -r; y <= r; y++)
            for (int x = x0; x < x1; x++) s[x - x0] += t[size_t(clampi(y, 0, h - 1)) * w + x];
        for (int y = 0; y < h; y++) {
            const float *in = &t[size_t(std::min(h - 1, y + r + 1)) * w];
            const float *out = &t[size_t(std::max(0, y - r)) * w];
            for (int x = x0; x < x1; x++) {
                a[size_t(y) * w + x] = float(s[x - x0] / (2 * r + 1));
                s[x - x0] += in[x] - out[x];
            }
        }
    });
}

/** Guided filter coefficients: output = a * guide + b. Leaves p unused afterwards. */
inline void guided(const std::vector<float> &I, std::vector<float> p, int w, int h, int r, float eps,
            std::vector<float> &a, std::vector<float> &b) {
    size_t n = I.size();
    std::vector<float> mI = I, II(n), Ip(n);
    for (size_t i = 0; i < n; i++) II[i] = I[i] * I[i], Ip[i] = I[i] * p[i];
    boxBlur(mI, w, h, r);
    boxBlur(p, w, h, r);
    boxBlur(II, w, h, r);
    boxBlur(Ip, w, h, r);
    a.resize(n);
    b.resize(n);
    for (size_t i = 0; i < n; i++) {
        a[i] = (Ip[i] - mI[i] * p[i]) / (II[i] - mI[i] * mI[i] + eps);
        b[i] = p[i] - a[i] * mI[i];
    }
    boxBlur(a, w, h, r);
    boxBlur(b, w, h, r);
}

/** Bilinear lookup of a grid whose cells are s x s full-resolution pixels. */
struct Sampler {
    int x0, x1;
    float f;
    Sampler(int x, int s, int n) {
        float g = (x + .5f) / s - .5f;
        int i = int(std::floor(g));
        f = g - i;
        x0 = clampi(i, 0, n - 1);
        x1 = clampi(i + 1, 0, n - 1);
    }
};
inline float lerp2(const float *r0, const float *r1, const Sampler &sx, float fy) {
    float a = r0[sx.x0] + (r0[sx.x1] - r0[sx.x0]) * sx.f;
    float b = r1[sx.x0] + (r1[sx.x1] - r1[sx.x0]) * sx.f;
    return a + (b - a) * fy;
}
inline std::vector<Sampler> samplers(int n, int s, int cells) {
    std::vector<Sampler> v;
    v.reserve(n);
    for (int i = 0; i < n; i++) v.emplace_back(i, s, cells);
    return v;
}

inline std::vector<float> shrinkLuma(const Image &img, int s, int &w, int &h) {
    w = img.w / s;
    h = img.h / s;
    std::vector<float> o(size_t(w) * h);
    parallelRows(h, 16, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                int t = 0;
                for (int j = 0; j < s; j++)
                    for (int i = 0; i < s; i++) t += img.y()[size_t(y * s + j) * img.w + x * s + i];
                o[size_t(y) * w + x] = t / (255.f * s * s);
            }
    });
    return o;
}

struct Fp {
    int w, h;
    std::vector<float> d;
};
inline Fp halfF(const Fp &a) {
    Fp o{a.w / 2, a.h / 2, std::vector<float>(size_t(a.w / 2) * (a.h / 2))};
    parallelRows(o.h, 32, [&](int s, int e) {
        for (int y = s; y < e; y++)
            for (int x = 0; x < o.w; x++) {
                const float *p = &a.d[size_t(2 * y) * a.w + 2 * x], *q = p + a.w;
                o.d[size_t(y) * o.w + x] = (p[0] + p[1] + q[0] + q[1]) * .25f;
            }
    });
    return o;
}
/** Bilinear enlargement by two, matching halfF. */
inline Fp twice(const Fp &a, int w, int h) {
    Fp o{w, h, std::vector<float>(size_t(w) * h)};
    parallelRows(h, 32, [&](int s, int e) {
        for (int y = s; y < e; y++) {
            int y0 = clampi((y - 1) >> 1, 0, a.h - 1), y1 = clampi(y0 + ((y == 0) ? 0 : 1), 0, a.h - 1);
            float fy = (y & 1) ? .25f : .75f;
            const float *p = &a.d[size_t(y0) * a.w], *q = &a.d[size_t(y1) * a.w];
            for (int x = 0; x < w; x++) {
                int x0 = clampi((x - 1) >> 1, 0, a.w - 1), x1 = clampi(x0 + ((x == 0) ? 0 : 1), 0, a.w - 1);
                float fx = (x & 1) ? .25f : .75f;
                float t = p[x0] + (p[x1] - p[x0]) * fx, b = q[x0] + (q[x1] - q[x0]) * fx;
                o.d[size_t(y) * w + x] = t + (b - t) * fy;
            }
        }
    });
    return o;
}

/**
 * Non-local means over several planes sharing one set of weights. Averages places that look alike,
 * which keeps hair and fabric where a plain blur would smear them. scale[i] converts plane i to
 * units of its own grain. rel, if given, is how certain each pixel is compared with the best ones (0..1).
 */
inline void nlm(std::vector<Fp *> planes, const std::vector<float> &scale, int search, float h2, const Fp *rel = nullptr) {
    const int w = planes[0]->w, h = planes[0]->h, P = 1, C = int(planes.size());
    std::vector<std::vector<float>> out(C, std::vector<float>(size_t(w) * h));
    parallelRows((h + 31) / 32, 1, [&](int a, int b) {
        for (int t = a; t < b; t++) {
            const int y0 = t * 32, y1 = std::min(h, y0 + 32), H = y1 - y0;
            const int eh = H + 2 * P;
            std::vector<float> diff(size_t(w + 2 * P) * eh), sum(size_t(w) * H * C, 0.f), ws(size_t(w) * H, 0.f), col(w + 2 * P);
            for (int dy = -search; dy <= search; dy++)
                for (int dx = -search; dx <= search; dx++) {
                    if (dx * dx + dy * dy > search * search + 1) continue;
                    if (dx || dy) {
                        for (int j = 0; j < eh; j++) {
                            int yy = clampi(y0 + j - P, 0, h - 1), y2 = clampi(yy + dy, 0, h - 1);
                            float *o = &diff[size_t(j) * (w + 2 * P)];
                            std::fill(o, o + w + 2 * P, 0.f);
                            for (int c = 0; c < C; c++) {
                                const float *p = &planes[c]->d[size_t(yy) * w], *q = &planes[c]->d[size_t(y2) * w];
                                const float k = scale[c] * scale[c];
                                const int l = std::max(0, -dx), r = std::min(w, w - dx);
                                for (int x = l; x < r; x++) {
                                    float d = p[x] - q[x + dx];
                                    o[x + P] += d * d * k;
                                }
                                for (int x = 0; x < l; x++) o[x + P] += 1e3f;
                                for (int x = r; x < w; x++) o[x + P] += 1e3f;
                            }
                        }
                    }
                    for (int j = 0; j < H; j++) {
                        int y2 = clampi(y0 + j + dy, 0, h - 1);
                        const float *d0 = &diff[size_t(j) * (w + 2 * P)], *d1 = d0 + w + 2 * P, *d2 = d1 + w + 2 * P;
                        float *W = &ws[size_t(j) * w];
                        const float *R = rel ? &rel->d[size_t(y0 + j) * w] : nullptr;
                        if (dx || dy)
                            for (int x = 0; x < w + 2 * P; x++) col[x] = d0[x] + d1[x] + d2[x];
                        const int l = std::max(0, -dx), r = std::min(w, w - dx);
                        for (int x = l; x < r; x++) {
                            // Expected distance between two noisy copies of the same patch is 2 per plane.
                            float v = (dx || dy) ? (col[x] + col[x + 1] + col[x + 2]) / 9.f * (R ? R[x] : 1.f) - 2.f * C : 0.f;
                            v = v > 0 ? v * h2 : 0.f;
                            float g = v >= 4 ? 0.f : (1 - v * .25f) * (1 - v * .25f);
                            g *= g;
                            W[x] += g;
                            for (int c = 0; c < C; c++) sum[(size_t(j) + size_t(c) * H) * w + x] += g * planes[c]->d[size_t(y2) * w + x + dx];
                        }
                    }
                }
            for (int c = 0; c < C; c++)
                for (int j = 0; j < H; j++)
                    for (int x = 0; x < w; x++)
                        out[c][size_t(y0 + j) * w + x] = sum[(size_t(j) + size_t(c) * H) * w + x] / ws[size_t(j) * w + x];
        }
    });
    for (int c = 0; c < C; c++) planes[c]->d.swap(out[c]);
}

/** Keeps the part of a detail layer that stands above the grain. */
inline void shrink(Fp &detail, float sigma, float keepGrain, const Fp *rel = nullptr) {
    std::vector<float> e(detail.d.size());
    for (size_t i = 0; i < e.size(); i++) e[i] = detail.d[i] * detail.d[i];
    boxBlur(e, detail.w, detail.h, 2);
    const float s2 = sigma * sigma;
    for (size_t i = 0; i < e.size(); i++) {
        const float v = rel ? s2 / rel->d[i] : s2;
        detail.d[i] *= std::max(keepGrain, clampf((e[i] - 1.3f * v) / (e[i] + 1e-9f), 0, 1));
    }
}

/** Denoises brightness (w x h) and two colour planes (half size) whose grain is about even across the picture. */
void denoisePlanes(Fp &y, Fp &cr, Fp &cb, float strength, const Fp *rel = nullptr);

}  // namespace elite
