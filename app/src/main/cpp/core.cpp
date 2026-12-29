#include "core.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <thread>

namespace elite {
namespace {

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

Plane half(View s) {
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
int sad(View a, View b, int x, int y, int dx, int dy, int n, int limit) {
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
Field alignLevel(View a, View b, const Field *parent, int tile, int radius) {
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

Field alignFrames(const Pyramid &a, const Pyramid &b) {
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

void boxBlur(std::vector<float> &a, int w, int h, int r) {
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
void guided(const std::vector<float> &I, std::vector<float> p, int w, int h, int r, float eps,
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
std::vector<Sampler> samplers(int n, int s, int cells) {
    std::vector<Sampler> v;
    v.reserve(n);
    for (int i = 0; i < n; i++) v.emplace_back(i, s, cells);
    return v;
}

std::vector<float> shrinkLuma(const Image &img, int s, int &w, int &h) {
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

}  // namespace

void packYuv(const uint8_t *y, int yStride, const uint8_t *u, const uint8_t *v, int uvStride,
             int uvPixelStride, Image &out) {
    for (int r = 0; r < out.h; r++) std::memcpy(out.y() + size_t(r) * out.w, y + size_t(r) * yStride, out.w);
    for (int r = 0; r < out.h / 2; r++) {
        uint8_t *q = out.vu() + size_t(r) * out.w;
        const uint8_t *pu = u + size_t(r) * uvStride, *pv = v + size_t(r) * uvStride;
        for (int c = 0; c < out.w / 2; c++) {
            q[2 * c] = pv[c * uvPixelStride];
            q[2 * c + 1] = pu[c * uvPixelStride];
        }
    }
}

float sharpness(const uint8_t *y, int stride, int w, int h, Rect q) {
    q.l = clampi(q.l, 4, w - 8) & ~1;
    q.t = clampi(q.t, 4, h - 8) & ~1;
    q.r = clampi(q.r, q.l + 2, w - 5);
    q.b = clampi(q.b, q.t + 2, h - 5);
    // Work on 2x2 means, which removes most pixel noise but keeps the detail that motion blur destroys.
    int step = std::max(2, 2 * int(std::sqrt(double(q.r - q.l) * (q.b - q.t) / 200000.)));
    auto m = [&](int x, int r) {
        const uint8_t *p = y + size_t(r) * stride + x;
        return int(p[0]) + p[1] + p[stride] + p[stride + 1];
    };
    double s = 0;
    long n = 0;
    for (int r = q.t; r < q.b; r += step)
        for (int x = q.l; x < q.r; x += step) {
            int gx = m(x + 2, r) - m(x - 2, r), gy = m(x, r + 2) - m(x, r - 2);
            s += double(gx) * gx + double(gy) * gy;
            n++;
        }
    return n ? float(s / n / 16.) : 0;
}

void smallLuma(const uint8_t *y, int stride, int w, int h, uint8_t *out, int sw, int sh) {
    for (int r = 0; r < sh; r++)
        for (int c = 0; c < sw; c++) {
            int x0 = c * w / sw, x1 = (c + 1) * w / sw, y0 = r * h / sh, y1 = (r + 1) * h / sh, s = 0, n = 0;
            for (int j = y0; j < y1; j += 4)
                for (int i = x0; i < x1; i += 4) s += y[size_t(j) * stride + i], n++;
            out[r * sw + c] = uint8_t(n ? s / n : 0);
        }
}

float motion(const uint8_t *prev, const uint8_t *cur, int w, int h, Rect q) {
    constexpr int T = 12, R = 9;
    View a{cur, w, h}, b{prev, w, h};
    std::vector<float> speeds;
    q.l = clampi(q.l, 0, w - T);
    q.t = clampi(q.t, 0, h - T);
    q.r = clampi(q.r, q.l + T, w);
    q.b = clampi(q.b, q.t + T, h);
    for (int y = q.t; y + T <= q.b; y += T / 2)
        for (int x = q.l; x + T <= q.r; x += T / 2) {
            int texture = 0;
            for (int j = 0; j < T - 1; j++)
                for (int i = 0; i < T - 1; i++) {
                    const uint8_t *p = cur + (y + j) * w + x + i;
                    texture += std::abs(p[0] - p[1]) + std::abs(p[0] - p[w]);
                }
            if (texture < T * T * 5) continue;  // flat tiles give meaningless matches
            int zero = sad(a, b, x, y, 0, 0, T, kFar), cost = zero, bx = 0, by = 0;
            if (zero < T * T * 2) {
                speeds.push_back(0);
                continue;
            }
            for (int dy = -R; dy <= R; dy++)
                for (int dx = -R; dx <= R; dx++) {
                    int s = sad(a, b, x, y, dx, dy, T, cost);
                    if (s < cost) cost = s, bx = dx, by = dy;
                }
            if (cost > zero * 7 / 10) {  // no convincing match
                speeds.push_back(0);
                continue;
            }
            // Parabola fit for sub-pixel speed.
            auto sub = [&](int dx, int dy) {
                int l = sad(a, b, x, y, bx - dx, by - dy, T, kFar), r = sad(a, b, x, y, bx + dx, by + dy, T, kFar);
                if (l == kFar || r == kFar || l + r - 2 * cost <= 0) return 0.f;
                return clampf(.5f * (l - r) / float(l + r - 2 * cost), -.5f, .5f);
            };
            float fx = bx + sub(1, 0), fy = by + sub(0, 1);
            speeds.push_back(std::sqrt(fx * fx + fy * fy));
        }
    if (speeds.size() < 3) return 0;
    // 80th percentile: limbs move faster than the torso, and one bad match must not win.
    auto it = speeds.begin() + (speeds.size() * 8) / 10;
    std::nth_element(speeds.begin(), it, speeds.end());
    return *it;
}

void merge(const std::vector<const Image *> &frames, int ref, Image &out) {
    const Image &R = *frames[ref];
    out = R;
    int n = int(frames.size());
    if (n < 2 || R.w < 64 || R.h < 64) return;
    const int w = R.w, h = R.h;
    constexpr int W = 32, S = 16, B = 8, Q = W / B;

    std::vector<const Image *> alt;
    std::vector<Field> field;
    {
        Pyramid pr(R);
        for (int i = 0; i < n; i++) {
            if (i == ref || frames[i]->w != w || frames[i]->h != h) continue;
            Pyramid pa(*frames[i]);
            field.push_back(alignFrames(pr, pa));
            alt.push_back(frames[i]);
        }
    }
    if (alt.empty()) return;
    View rv{R.y(), w, h};

    // Noise per brightness level, measured from the aligned differences themselves. A low percentile
    // looks at tiles that aligned well, so moving content does not inflate the estimate.
    constexpr int NB = 8;
    float expected[NB];
    {
        std::vector<float> bin[NB];
        for (size_t k = 0; k < alt.size(); k++) {
            View av{alt[k]->y(), w, h};
            for (int y = 0; y + W <= h; y += W)
                for (int x = 0; x + W <= w; x += W * 2) {
                    Vec v = field[k].at(x + W / 2, y + W / 2);
                    int s = sad(rv, av, x, y, v.x, v.y, W, kFar);
                    if (s >= kFar) continue;
                    int m = 0;
                    for (int j = 0; j < W; j += 4)
                        for (int i = 0; i < W; i += 4) m += R.y()[size_t(y + j) * w + x + i];
                    m /= (W / 4) * (W / 4);
                    if (m > 3 && m < 252) bin[m * NB / 256].push_back(s / float(W * W));
                }
        }
        std::vector<float> all;
        auto low = [](std::vector<float> &v) {
            auto it = v.begin() + v.size() * 3 / 10;
            std::nth_element(v.begin(), it, v.end());
            return *it;
        };
        for (auto &b : bin) all.insert(all.end(), b.begin(), b.end());
        float g = all.empty() ? 1.5f : low(all);
        for (int i = 0; i < NB; i++)
            expected[i] = clampf(bin[i].size() > 30 ? std::min(low(bin[i]), g * 2) : g, .8f, 14.f);
    }

    float win[W];
    for (int i = 0; i < W; i++) win[i] = .5f - .5f * std::cos(2 * float(M_PI) * (i + .5f) / W);

    // Tiles overlap by half; two passes over alternating rows keep the accumulators free of races.
    std::vector<float> accY(size_t(w) * h, 0.f), wY(size_t(w) * h, 0.f);
    std::vector<float> accC(size_t(w) * (h / 2), 0.f), wC(size_t(w / 2) * (h / 2), 0.f);
    int rows = (h - W + S - 1) / S + 3, cols = (w - W + S - 1) / S + 3;
    for (int pass = 0; pass < 2; pass++) {
        parallelRows((rows + 1) / 2, 1, [&](int a, int b) {
            for (int rr = a; rr < b; rr++) {
                int r = rr * 2 + pass;
                if (r >= rows) continue;
                int ty = (r - 1) * S;
                for (int c = 0; c < cols; c++) {
                    int tx = (c - 1) * S;
                    float sum[W * W], ws[W * W], cs[W * W / 2], cw[W * W / 4];
                    int j0 = std::max(0, -ty), j1 = std::min(W, h - ty), i0 = std::max(0, -tx), i1 = std::min(W, w - tx);
                    if (j0 >= j1 || i0 >= i1) continue;
                    for (int j = j0; j < j1; j++)
                        for (int i = i0; i < i1; i++)
                            sum[j * W + i] = R.y()[size_t(ty + j) * w + tx + i], ws[j * W + i] = 1;
                    for (int j = j0 / 2; j < j1 / 2; j++)
                        for (int i = i0 / 2; i < i1 / 2; i++) {
                            const uint8_t *p = R.vu() + size_t(ty / 2 + j) * w + tx + 2 * i;
                            cs[j * W + 2 * i] = p[0];
                            cs[j * W + 2 * i + 1] = p[1];
                            cw[j * W / 2 + i] = 1;
                        }
                    for (size_t k = 0; k < alt.size(); k++) {
                        const Image &A = *alt[k];
                        View av{A.y(), w, h};
                        int sx = clampi(tx, 0, w - W), sy = clampi(ty, 0, h - W);
                        Vec v = field[k].at(tx + W / 2, ty + W / 2);
                        int cost = sad(rv, av, sx, sy, v.x, v.y, W, kFar);
                        const Vec near[] = {field[k].at(tx, ty), field[k].at(tx + W - 1, ty + W - 1), {0, 0}};
                        for (Vec q : near) {
                            int s = sad(rv, av, sx, sy, q.x, q.y, W, cost);
                            if (s < cost) cost = s, v = q;
                        }
                        if (cost >= kFar) continue;
                        auto alty = [&](int j, int i) {
                            return A.y()[size_t(clampi(ty + j + v.y, 0, h - 1)) * w + clampi(tx + i + v.x, 0, w - 1)];
                        };
                        float bw[Q][Q];
                        bool any = false;
                        for (int bj = 0; bj < Q; bj++)
                            for (int bi = 0; bi < Q; bi++) {
                                int sa = 0, sd = 0, sm = 0, cnt = 0;
                                for (int j = std::max(j0, bj * B); j < std::min(j1, bj * B + B); j++)
                                    for (int i = std::max(i0, bi * B); i < std::min(i1, bi * B + B); i++) {
                                        int p = R.y()[size_t(ty + j) * w + tx + i], d = p - alty(j, i);
                                        sa += std::abs(d);
                                        sd += d;
                                        sm += p;
                                        cnt++;
                                    }
                                if (!cnt) {
                                    bw[bj][bi] = 0;
                                    continue;
                                }
                                float e = expected[clampi(sm / cnt * NB / 256, 0, NB - 1)];
                                // Mean shift is a far more sensitive sign of changed content than noise is.
                                float q = std::max(sa / (cnt * e), 2.2f * std::abs(sd) / (cnt * e));
                                bw[bj][bi] = 1 - smooth(1.25f, 2.1f, q);
                                any |= bw[bj][bi] > 0;
                            }
                        if (!any) continue;
                        for (int j = j0; j < j1; j++) {
                            float gy = clampf((j + .5f) / B - .5f, 0, Q - 1.001f);
                            int y0 = int(gy);
                            float fy = gy - y0;
                            for (int i = i0; i < i1; i++) {
                                float gx = clampf((i + .5f) / B - .5f, 0, Q - 1.001f);
                                int x0 = int(gx);
                                float fx = gx - x0;
                                float q = (bw[y0][x0] * (1 - fx) + bw[y0][x0 + 1] * fx) * (1 - fy) +
                                          (bw[y0 + 1][x0] * (1 - fx) + bw[y0 + 1][x0 + 1] * fx) * fy;
                                sum[j * W + i] += q * alty(j, i);
                                ws[j * W + i] += q;
                                if (!(j & 1) && !(i & 1)) {
                                    int cy = clampi((ty + j + v.y) >> 1, 0, h / 2 - 1);
                                    int cx = clampi((tx + i + v.x) >> 1, 0, w / 2 - 1);
                                    const uint8_t *p = A.vu() + size_t(cy) * w + 2 * cx;
                                    cs[j / 2 * W + i] += q * p[0];
                                    cs[j / 2 * W + i + 1] += q * p[1];
                                    cw[j / 2 * W / 2 + i / 2] += q;
                                }
                            }
                        }
                    }
                    for (int j = j0; j < j1; j++)
                        for (int i = i0; i < i1; i++) {
                            size_t o = size_t(ty + j) * w + tx + i;
                            float g = win[j] * win[i];
                            accY[o] += g * sum[j * W + i] / ws[j * W + i];
                            wY[o] += g;
                        }
                    for (int j = j0 / 2; j < j1 / 2; j++)
                        for (int i = i0 / 2; i < i1 / 2; i++) {
                            size_t o = size_t(ty / 2 + j) * w + tx + 2 * i;
                            float g = win[2 * j] * win[2 * i], t = g / cw[j * W / 2 + i];
                            accC[o] += t * cs[j * W + 2 * i];
                            accC[o + 1] += t * cs[j * W + 2 * i + 1];
                            wC[o / 2] += g;
                        }
                }
            }
        });
    }
    parallelRows(h, 32, [&](int a, int b) {
        for (size_t i = size_t(a) * w; i < size_t(b) * w; i++)
            if (wY[i] > 1e-6f) out.y()[i] = u8(accY[i] / wY[i]);
    });
    for (size_t i = 0; i < wC.size(); i++)
        if (wC[i] > 1e-6f) {
            out.vu()[2 * i] = u8(accC[2 * i] / wC[i]);
            out.vu()[2 * i + 1] = u8(accC[2 * i + 1] / wC[i]);
        }
}

void finish(Image &img, const Look &k) {
    const int w = img.w, h = img.h;
    int sw, sh;
    std::vector<float> sm = shrinkLuma(img, 8, sw, sh), ga, gb;
    guided(sm, sm, sw, sh, std::max(4, sw / 40), .01f, ga, gb);
    std::vector<float> base(sm.size());
    for (size_t i = 0; i < sm.size(); i++) base[i] = clampf(ga[i] * sm[i] + gb[i], 0, 1);

    // Gentle auto levels from the histogram. Limited, so a deliberately dark scene stays dark.
    int hist[256] = {0};
    for (float v : sm) hist[clampi(int(v * 255), 0, 255)]++;
    auto pct = [&](float p) {
        long t = long(sm.size() * p), s = 0;
        for (int i = 0; i < 256; i++)
            if ((s += hist[i]) > t) return i / 255.f;
        return 1.f;
    };
    float black = std::min(.05f, pct(.005f) * .8f), white = clampf(pct(.995f) * 1.03f, .85f, 1.f);

    float tone[1024];
    for (int i = 0; i < 1024; i++) {
        float x = clampf((i / 1023.f - black) / (white - black), 0, 1);
        float s = x * x * (3 - 2 * x);
        tone[i] = x + (s - x) * k.contrast;
    }

    // Shadow gain at 1/8 scale, following the edge-aware base so there are no halos.
    std::vector<float> gain(sm.size());
    for (size_t i = 0; i < sm.size(); i++) {
        float d = clampf(1 - base[i] / .55f, 0, 1);
        gain[i] = 1 + k.shadows * .9f * d * (1 - .5f * d);
    }

    auto sxY = samplers(w, 8, sw);
    std::vector<uint8_t> src(img.y(), img.y() + size_t(w) * h);
    std::vector<float> ratio(size_t(w / 2) * (h / 2));
    parallelRows(h / 2, 16, [&](int a, int b) {
        std::vector<float> blur(w), tmp(w);
        for (int y = a * 2; y < b * 2; y++) {
            // 5-tap Gaussian for the unsharp mask.
            const uint8_t *p[5];
            for (int i = 0; i < 5; i++) p[i] = &src[size_t(clampi(y + i - 2, 0, h - 1)) * w];
            for (int x = 0; x < w; x++) tmp[x] = (p[0][x] + p[4][x] + 4 * (p[1][x] + p[3][x]) + 6 * p[2][x]) / 16.f;
            for (int x = 0; x < w; x++) {
                auto t = [&](int i) { return tmp[clampi(x + i, 0, w - 1)]; };
                blur[x] = (t(-2) + t(2) + 4 * (t(-1) + t(1)) + 6 * t(0)) / 16.f;
            }
            Sampler sy(y, 8, sh);
            const float *g0 = &gain[size_t(sy.x0) * sw], *g1 = &gain[size_t(sy.x1) * sw];
            uint8_t *o = img.y() + size_t(y) * w;
            for (int x = 0; x < w; x++) {
                float in = p[2][x], d = in - blur[x];
                float core = d > 0 ? std::max(0.f, d - 1.f) : std::min(0.f, d + 1.f);  // leave grain alone
                float s = in + clampf(core * k.sharpen, -18, 18);
                float t = clampf(s / 255.f * lerp2(g0, g1, sxY[x], sy.f), 0, 1);
                float v = tone[int(t * 1023)];
                o[x] = u8(v * 255);
                if (!(y & 1) && !(x & 1)) ratio[size_t(y / 2) * (w / 2) + x / 2] = clampf((v * 255 + 4) / (in + 4), .6f, 1.9f);
            }
        }
    });

    std::vector<uint8_t> c0(img.vu(), img.vu() + size_t(w) * (h / 2));
    const int cw = w / 2, ch = h / 2;
    parallelRows(ch, 16, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < cw; x++) {
                const uint8_t *q = &c0[size_t(y) * w + 2 * x];
                float cr = q[0], cb = q[1];
                if (k.chromaNr > 0) {  // bilateral on chroma: colour blotches go, colour edges stay
                    float sr = 0, sb = 0, sg = 0;
                    for (int j = -4; j <= 4; j += 2)
                        for (int i = -4; i <= 4; i += 2) {
                            const uint8_t *e = &c0[size_t(clampi(y + j, 0, ch - 1)) * w + 2 * clampi(x + i, 0, cw - 1)];
                            float dr = e[0] - cr, db = e[1] - cb, g = std::max(0.f, 1 - (dr * dr + db * db) / 260.f);
                            sr += g * e[0];
                            sb += g * e[1];
                            sg += g;
                        }
                    cr += (sr / sg - cr) * k.chromaNr;
                    cb += (sb / sg - cb) * k.chromaNr;
                }
                cr -= 128;
                cb -= 128;
                float m = std::sqrt(cr * cr + cb * cb);
                float g = 1 + (ratio[size_t(y) * cw + x] - 1) * .8f;
                if (m > .5f) {
                    // Skin sits near this axis in CbCr whatever its depth; protect it from the boost.
                    float skin = smooth(.86f, .97f, (cb * -.55f + cr * .835f) / m);
                    float muted = 1 - clampf(m / 95.f, 0, 1);
                    float onset = smooth(1, 8, m);  // do not tint neutral greys
                    g *= 1 + k.vibrance * (.25f + .75f * muted) * onset * (1 - .75f * skin);
                    float t = m * g;
                    if (t > 80) t = 80 + (t - 80) / (1 + (t - 80) / 45.f);  // soft limit, no colour clipping
                    g = std::max(t, std::min(m, m * g)) / m;
                }
                img.vu()[size_t(y) * w + 2 * x] = u8(cr * g + 128 + 5 * k.warmth);
                img.vu()[size_t(y) * w + 2 * x + 1] = u8(cb * g + 128 - 6 * k.warmth);
            }
    });
}

std::vector<float> refineMask(const Image &img, const float *mask, int mw, int mh) {
    int w, h;
    std::vector<float> I = shrinkLuma(img, 4, w, h), p(I.size()), a, b;
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
            float gx = (x + .5f) * mw / w - .5f, gy = (y + .5f) * mh / h - .5f;
            int x0 = int(std::floor(gx)), y0 = int(std::floor(gy));
            auto m = [&](int i, int j) { return mask[clampi(j, 0, mh - 1) * mw + clampi(i, 0, mw - 1)]; };
            float fx = gx - x0, fy = gy - y0;
            p[size_t(y) * w + x] = (m(x0, y0) * (1 - fx) + m(x0 + 1, y0) * fx) * (1 - fy) +
                                   (m(x0, y0 + 1) * (1 - fx) + m(x0 + 1, y0 + 1) * fx) * fy;
        }
    for (float &v : p) v = smooth(.2f, .8f, v);
    std::vector<float> coarse = p;
    guided(I, p, w, h, std::max(3, w / 160), 2e-4f, a, b);
    for (size_t i = 0; i < I.size(); i++) {
        float v = smooth(.12f, .88f, a[i] * I[i] + b[i]);
        // Trust the network well inside the person and far outside; only the border follows edges.
        if (coarse[i] > .995f) v = std::max(v, .97f);
        p[i] = v;
    }
    return p;
}

void bokeh(const Image &in, const std::vector<float> &mask, float strength, int down, Image &out) {
    out = in;
    if (strength <= .01f) return;
    const int w = in.w, h = in.h, qw = w / 4, qh = h / 4;
    const bool vertical = down == 0 || down == 180;
    const int len = vertical ? qh : qw, across = vertical ? qw : qh;
    // u runs from the top of the scene (0) to the ground (len-1), however the phone was held.
    auto rowOf = [&](int x, int y) { return down == 0 ? y : down == 180 ? qh - 1 - y : down == 90 ? x : qw - 1 - x; };

    std::vector<int> count(len, 0);
    for (int y = 0; y < qh; y++)
        for (int x = 0; x < qw; x++)
            if (mask[size_t(y) * qw + x] > .6f) count[rowOf(x, y)]++;
    int head = -1, feet = -1;
    for (int u = 0; u < len; u++)
        if (count[u] > across / 200) {
            if (head < 0) head = u;
            feet = u;
        }
    if (head < 0) return;

    // When the feet are in shot, the floor they stand on is at the subject's distance, so it stays in
    // focus and blur grows away from it. A cut-out with an evenly blurred floor looks pasted on.
    const float maxR = strength * .021f * std::max(qw, qh);
    const bool standing = feet < len * .96f && feet - head > len / 8;
    std::vector<float> radius(len, maxR);
    if (standing) {
        float tall = float(feet - head);
        for (int u = 0; u < len; u++) {
            float d = u <= feet ? (feet - u) / (tall * .45f) : (u - feet) / (tall * .5f);
            radius[u] = maxR * (.06f + .94f * smooth(.03f, 1.f, d));
        }
    }

    // Linear light, with highlights expanded, so bright points bloom into discs as they do in a lens.
    float lin[256];
    for (int i = 0; i < 256; i++) {
        float v = std::pow(i / 255.f, 2.2f);
        lin[i] = v * (1 + 2.5f * smooth(.82f, 1.f, i / 255.f));
    }
    auto unlin = [](float v) {
        // Inverse of the curve above through a table.
        static const std::vector<float> t = [] {
            std::vector<float> r(4097);
            int j = 0;
            auto f = [](float g) { return std::pow(g, 2.2f) * (1 + 2.5f * smooth(.82f, 1.f, g)); };
            for (int i = 0; i <= 4096; i++) {
                float want = 3.5f * (i / 4096.f) * (i / 4096.f);
                while (j < 8192 && f(j / 8192.f) < want) j++;
                r[i] = j / 8192.f * 255;
            }
            return r;
        }();
        float g = std::sqrt(clampf(v / 3.5f, 0, 1)) * 4096;
        int i = std::min(4095, int(g));
        return t[i] + (t[i + 1] - t[i]) * (g - i);
    };

    // Prefix sums along rows of premultiplied background R,G,B and weight.
    std::vector<float> pre(size_t(qw + 1) * qh * 4);
    parallelRows(qh, 16, [&](int a, int b) {
        for (int y = a; y < b; y++) {
            float *p = &pre[size_t(y) * (qw + 1) * 4];
            double s[4] = {0, 0, 0, 0};
            p[0] = p[1] = p[2] = p[3] = 0;
            for (int x = 0; x < qw; x++) {
                int Y = 0, V = 0, U = 0;
                for (int j = 0; j < 4; j++)
                    for (int i = 0; i < 4; i++) Y += in.y()[size_t(4 * y + j) * w + 4 * x + i];
                for (int j = 0; j < 2; j++)
                    for (int i = 0; i < 2; i++) {
                        const uint8_t *c = in.vu() + size_t(2 * y + j) * w + 4 * x + 2 * i;
                        V += c[0];
                        U += c[1];
                    }
                float yy = Y / 16.f, cr = V / 4.f - 128, cb = U / 4.f - 128;
                // The weight keeps the person's colours out of the background, which avoids a halo.
                float m = mask[size_t(y) * qw + x], g = (1 - m) * (1 - m) * (1 - m) + 1e-4f;
                s[0] += g * lin[u8(yy + 1.402f * cr)];
                s[1] += g * lin[u8(yy - .344f * cb - .714f * cr)];
                s[2] += g * lin[u8(yy + 1.772f * cb)];
                s[3] += g;
                for (int k = 0; k < 4; k++) p[4 * (x + 1) + k] = float(s[k]);
            }
        }
    });

    std::vector<float> bl(size_t(qw) * qh * 3);  // blurred background as Y, Cr, Cb
    parallelRows(qh, 4, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < qw; x++) {
                float r = radius[rowOf(x, y)] + .5f, s[4] = {0, 0, 0, 0};
                int ir = int(r);
                for (int j = -ir; j <= ir; j++) {
                    int yy = y + j;
                    if (yy < 0 || yy >= qh) continue;
                    int hw = int(std::sqrt(r * r - j * j));
                    const float *p = &pre[size_t(yy) * (qw + 1) * 4];
                    const float *e = p + 4 * std::min(qw, x + hw + 1), *f = p + 4 * std::max(0, x - hw);
                    for (int k = 0; k < 4; k++) s[k] += e[k] - f[k];
                }
                float R = unlin(s[0] / s[3]), G = unlin(s[1] / s[3]), B = unlin(s[2] / s[3]);
                float Y = .299f * R + .587f * G + .114f * B;
                float *o = &bl[(size_t(y) * qw + x) * 3];
                o[0] = Y;
                o[1] = (R - Y) * .713f;
                o[2] = (B - Y) * .564f;
            }
    });

    auto sx = samplers(w, 4, qw);
    parallelRows(h / 2, 8, [&](int a, int b) {
        for (int y = a * 2; y < b * 2; y++) {
            Sampler sy(y, 4, qh);
            const float *m0 = &mask[size_t(sy.x0) * qw], *m1 = &mask[size_t(sy.x1) * qw];
            const float *b0 = &bl[size_t(sy.x0) * qw * 3], *b1 = &bl[size_t(sy.x1) * qw * 3];
            for (int x = 0; x < w; x++) {
                const Sampler &q = sx[x];
                auto bg = [&](int k) {
                    float t0 = b0[3 * q.x0 + k] + (b0[3 * q.x1 + k] - b0[3 * q.x0 + k]) * q.f;
                    float t1 = b1[3 * q.x0 + k] + (b1[3 * q.x1 + k] - b1[3 * q.x0 + k]) * q.f;
                    return t0 + (t1 - t0) * sy.f;
                };
                float keep = lerp2(m0, m1, q, sy.f);
                float r = radius[rowOf(q.x0, sy.x0)];
                // Below about one small pixel of blur the full-resolution original is the better picture.
                keep = std::max(keep, 1 - smooth(.3f, 1.6f, r));
                size_t i = size_t(y) * w + x;
                out.y()[i] = u8(in.y()[i] * keep + bg(0) * (1 - keep));
                if (!(y & 1) && !(x & 1)) {
                    size_t c = size_t(y / 2) * w + x;
                    out.vu()[c] = u8(in.vu()[c] * keep + (bg(1) + 128) * (1 - keep));
                    out.vu()[c + 1] = u8(in.vu()[c + 1] * keep + (bg(2) + 128) * (1 - keep));
                }
            }
        }
    });
}

}  // namespace elite
