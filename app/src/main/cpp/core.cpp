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
    // Zero-mean difference, so lamp flicker and exposure steps do not read as movement.
    auto zsad = [&](int x, int y, int dx, int dy, int limit) {
        int x2 = x + dx, y2 = y + dy;
        if (x2 < 0 || y2 < 0 || x2 + T > w || y2 + T > h) return kFar;
        int m = 0;
        for (int j = 0; j < T; j++)
            for (int i = 0; i < T; i++) m += cur[(y + j) * w + x + i] - prev[(y2 + j) * w + x2 + i];
        m = int(std::lround(m / float(T * T)));
        int s = 0;
        for (int j = 0; j < T && s < limit; j++)
            for (int i = 0; i < T; i++) s += std::abs(cur[(y + j) * w + x + i] - prev[(y2 + j) * w + x2 + i] - m);
        return s;
    };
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
            int zero = zsad(x, y, 0, 0, kFar), cost = zero, bx = 0, by = 0;
            if (zero < T * T * 2) {
                speeds.push_back(0);
                continue;
            }
            for (int dy = -R; dy <= R; dy++)
                for (int dx = -R; dx <= R; dx++) {
                    int s = zsad(x, y, dx, dy, cost);
                    if (s < cost) cost = s, bx = dx, by = dy;
                }
            if (cost > zero * 7 / 10) {  // no convincing match
                speeds.push_back(0);
                continue;
            }
            // Parabola fit for sub-pixel speed.
            auto sub = [&](int dx, int dy) {
                int l = zsad(x, y, bx - dx, by - dy, kFar), r = zsad(x, y, bx + dx, by + dy, kFar);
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

float deflicker(std::vector<Image *> &f) {
    const int n = int(f.size());
    if (n < 3) return 0;
    const int w = f[0]->w, h = f[0]->h, B = 24, S = 4, rows = h / S;
    // Linear-light brightness of each group of rows, in B blocks across, so a moving child only spoils some.
    static const std::vector<float> lin = [] {
        std::vector<float> t(256);
        for (int i = 0; i < 256; i++) t[i] = std::pow(i / 255.f, 2.2f) + .002f;
        return t;
    }();
    std::vector<std::vector<float>> p(n, std::vector<float>(size_t(rows) * B));
    for (int k = 0; k < n; k++)
        parallelRows(rows, 32, [&](int a, int b) {
            for (int r = a; r < b; r++)
                for (int c = 0; c < B; c++) {
                    double s = 0;
                    int m = 0;
                    for (int j = 0; j < S; j += 2)
                        for (int x = c * w / B; x < (c + 1) * w / B; x += 3, m++) s += lin[f[k]->y()[size_t(r * S + j) * w + x]];
                    p[k][size_t(r) * B + c] = float(s / m);
                }
        });
    float worst = 0;
    std::vector<std::vector<float>> gain(n, std::vector<float>(rows));
    for (int k = 0; k < n; k++) {
        std::vector<float> raw(rows);
        for (int r = 0; r < rows; r++) {
            float v[24];
            for (int c = 0; c < B; c++) {
                float m = 0;
                for (int q = 0; q < n; q++) m += p[q][size_t(r) * B + c];
                v[c] = m / n / p[k][size_t(r) * B + c];
            }
            std::nth_element(v, v + B / 2, v + B);
            raw[r] = v[B / 2];
        }
        const int R = std::max(2, rows / 60);  // bands span hundreds of rows; anything finer is picture
        for (int r = 0; r < rows; r++) {
            float s = 0;
            int m = 0;
            for (int j = std::max(0, r - R); j <= std::min(rows - 1, r + R); j++) s += raw[j], m++;
            gain[k][r] = clampf(s / m, .5f, 2.f);
            worst = std::max(worst, std::fabs(gain[k][r] - 1));
        }
    }
    if (worst < .015f) return 0;
    for (int k = 0; k < n; k++)
        parallelRows(h / 2, 16, [&](int a, int b) {
            for (int y = a * 2; y < b * 2; y++) {
                float g = clampf((y + .5f) / S - .5f, 0, rows - 1.001f);
                int i = int(g);
                float q = std::pow(gain[k][i] + (gain[k][std::min(rows - 1, i + 1)] - gain[k][i]) * (g - i), 1 / 2.2f);
                uint8_t t[256];
                for (int v = 0; v < 256; v++) t[v] = u8(v * q);
                uint8_t *r = f[k]->y() + size_t(y) * w;
                for (int x = 0; x < w; x++) r[x] = t[r[x]];
                if (!(y & 1)) {
                    uint8_t *c = f[k]->vu() + size_t(y / 2) * w;
                    for (int x = 0; x < w; x++) c[x] = u8((c[x] - 128) * q + 128);
                }
            }
        });
    return worst;
}

namespace {

/** Standard deviation of grain in a float plane: most small blocks of a photo hold little real detail. */
float planeNoise(const std::vector<float> &p, int w, int h) {
    std::vector<float> v;
    const int B = 6, step = std::max(B, int(std::sqrt(double(w) * h / 40000.)));
    for (int y = 1; y + B + 1 < h; y += step)
        for (int x = 1; x + B + 1 < w; x += step) {
            float s = 0, m = 0;
            for (int j = 0; j < B; j++)
                for (int i = 0; i < B; i++) {
                    const float *q = &p[size_t(y + j) * w + x + i];
                    // Difference of two Laplacians: zero for flats, ramps and smooth curves.
                    float d = q[-w - 1] - 2 * q[-w] + q[-w + 1] - 2 * q[-1] + 4 * q[0] - 2 * q[1] + q[w - 1] - 2 * q[w] + q[w + 1];
                    s += d * d;
                    m += q[0];
                }
            m /= B * B;
            if (m > .03f && m < .95f) v.push_back(s / (B * B));
        }
    if (v.size() < 50) return 0;
    auto it = v.begin() + v.size() / 4;
    std::nth_element(v.begin(), it, v.end());
    return std::sqrt(*it) / 6.f * 1.1f;
}

struct Fp {
    int w, h;
    std::vector<float> d;
};
Fp halfF(const Fp &a) {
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
Fp twice(const Fp &a, int w, int h) {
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
 * units of its own grain.
 */
void nlm(std::vector<Fp *> planes, const std::vector<float> &scale, int search, float h2) {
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
                        if (dx || dy)
                            for (int x = 0; x < w + 2 * P; x++) col[x] = d0[x] + d1[x] + d2[x];
                        const int l = std::max(0, -dx), r = std::min(w, w - dx);
                        for (int x = l; x < r; x++) {
                            // Expected distance between two noisy copies of the same patch is 2 per plane.
                            float v = (dx || dy) ? (col[x] + col[x + 1] + col[x + 2]) / 9.f - 2.f * C : 0.f;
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
void shrink(Fp &detail, float sigma, float keepGrain) {
    std::vector<float> e(detail.d.size());
    for (size_t i = 0; i < e.size(); i++) e[i] = detail.d[i] * detail.d[i];
    boxBlur(e, detail.w, detail.h, 2);
    const float s2 = sigma * sigma;
    for (size_t i = 0; i < e.size(); i++) detail.d[i] *= std::max(keepGrain, clampf((e[i] - 1.3f * s2) / (e[i] + 1e-9f), 0, 1));
}

Fp lumaOf(const Image &img) {
    Fp y{img.w, img.h, std::vector<float>(size_t(img.w) * img.h)};
    for (size_t i = 0; i < y.d.size(); i++) y.d[i] = img.y()[i] / 255.f;
    return y;
}

}  // namespace

float noiseLevel(const Image &img) {
    Fp h = halfF(lumaOf(img));
    return 255 * planeNoise(h.d, h.w, h.h);
}

void denoise(Image &img, float strength) {
    const int w = img.w, h = img.h;
    Fp y0 = lumaOf(img), y1 = halfF(y0);
    Fp cr{w / 2, h / 2, std::vector<float>(size_t(w / 2) * (h / 2))}, cb = cr;
    for (size_t i = 0; i < cr.d.size(); i++) cr.d[i] = img.vu()[2 * i] / 255.f, cb.d[i] = img.vu()[2 * i + 1] / 255.f;
    const float s1 = planeNoise(y1.d, y1.w, y1.h) * strength;
    auto minus = [](Fp &a, const Fp &b) { for (size_t i = 0; i < a.d.size(); i++) a.d[i] -= b.d[i]; };
    auto plus = [](Fp &a, const Fp &b) { for (size_t i = 0; i < a.d.size(); i++) a.d[i] += b.d[i]; };
    Fp d0 = y0;
    minus(d0, twice(y1, w, h));
    const float sd = planeNoise(y0.d, w, h) * strength;
    if (s1 < .0016f && sd < .0025f) return;  // already clean

    // Luma: coarse grain by comparing patches at half size, fine grain by shrinking the detail layer.
    Fp y1n = y1;
    if (s1 >= .0016f) {
        Fp y2 = halfF(y1), e1 = y1;
        minus(e1, twice(y2, y1.w, y1.h));
        const float s2 = std::max(planeNoise(y2.d, y2.w, y2.h) * strength, s1 * .3f);
        nlm({&y2}, {1 / s2}, 3, .5f);
        nlm({&y1n}, {1 / s1}, 4, .45f);
        // Blotches larger than the search window come from the quarter-size version.
        Fp low = halfF(y1n);
        minus(low, y2);
        Fp up = twice(low, y1.w, y1.h);
        for (size_t i = 0; i < y1n.d.size(); i++) y1n.d[i] -= up.d[i] * .6f;
    }
    shrink(d0, sd * .75f, .12f);  // a trace of grain looks natural, none looks like plastic
    Fp yo = twice(y1n, w, h);
    plus(yo, d0);

    // Colour: grain here is ugly at any size and the eye forgives soft colour, so go three times as far.
    Fp r1 = halfF(cr), b1 = halfF(cb), y2g = halfF(y1n);
    Fp dr = cr, db = cb;
    minus(dr, twice(r1, cr.w, cr.h));
    minus(db, twice(b1, cb.w, cb.h));
    const float nr = std::max(.0015f, planeNoise(cr.d, cr.w, cr.h)), nb = std::max(.0015f, planeNoise(cb.d, cb.w, cb.h));
    const float mr = std::max(.002f, planeNoise(r1.d, r1.w, r1.h)), mb = std::max(.002f, planeNoise(b1.d, b1.w, b1.h));
    nlm({&r1, &b1, &y2g}, {.6f / mr, .6f / mb, .35f / std::max(.004f, s1)}, 6, .35f);
    Fp r2 = halfF(r1), b2 = halfF(b1), y3 = halfF(y2g);
    Fp er = r1, eb = b1;
    minus(er, twice(r2, r1.w, r1.h));
    minus(eb, twice(b2, b1.w, b1.h));
    nlm({&r2, &b2, &y3}, {.5f / mr, .5f / mb, .35f / std::max(.004f, s1)}, 5, .35f);
    r1 = twice(r2, r1.w, r1.h);
    b1 = twice(b2, b1.w, b1.h);
    shrink(er, mr * .8f, 0);
    shrink(eb, mb * .8f, 0);
    plus(r1, er);
    plus(b1, eb);
    shrink(dr, nr * 1.6f * strength, 0);
    shrink(db, nb * 1.6f * strength, 0);
    Fp ro = twice(r1, cr.w, cr.h), bo = twice(b1, cb.w, cb.h);
    plus(ro, dr);
    plus(bo, db);
    for (size_t i = 0; i < yo.d.size(); i++) img.y()[i] = u8(yo.d[i] * 255);
    for (size_t i = 0; i < ro.d.size(); i++) img.vu()[2 * i] = u8(ro.d[i] * 255), img.vu()[2 * i + 1] = u8(bo.d[i] * 255);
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
    float black = std::min(.05f, pct(.005f) * .8f), white = clampf(pct(.995f) * 1.03f, .92f, 1.f);

    // Colour cast: what the near-neutral mid and bright areas lean towards, removed in part so lamplight stays warm.
    const int cw = w / 2, ch = h / 2;
    float castR = 0, castB = 0;
    if (k.neutral > 0) {
        double sr = 0, sb = 0, sg = 0;
        for (int y = 0; y < ch; y += 8)
            for (int x = 0; x < cw; x += 8) {
                float Y = img.y()[size_t(2 * y) * w + 2 * x], r = img.vu()[size_t(y) * w + 2 * x] - 128.f, b = img.vu()[size_t(y) * w + 2 * x + 1] - 128.f;
                float g = smooth(70, 170, Y) * (1 - smooth(8, 24, std::sqrt(r * r + b * b))) * (Y < 250);
                sr += g * r / (Y + 10);
                sb += g * b / (Y + 10);
                sg += g;
            }
        if (sg > .02 * (cw / 8) * (ch / 8)) castR = float(sr / sg) * k.neutral, castB = float(sb / sg) * k.neutral;
    }

    // Brighten through a curve that holds the highlights, as a dodge would, instead of a plain gain.
    const float lift = clampf(k.brighten, 1, 1.8f);
    float tone[1024];
    for (int i = 0; i < 1024; i++) {
        float x = clampf((i / 1023.f - black) / (white - black), 0, 1);
        x = x * lift / (1 + (lift - 1) * x);
        float s = x * x * (3 - 2 * x);
        tone[i] = x + (s - x) * k.contrast;
    }

    // Shadow gain at 1/8 scale, following the edge-aware base so there are no halos.
    std::vector<float> gain(sm.size());
    for (size_t i = 0; i < sm.size(); i++) {
        float d = clampf(1 - base[i] / .55f, 0, 1);
        gain[i] = 1 + k.shadows * .9f * d * (1 - .5f * d);
    }

    // Sharpen only what stands clear of the grain that is left.
    const float grain = noiseLevel(img), floorY = 1 + 1.6f * grain, amount = k.sharpen / (1 + .25f * grain);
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
                float core = d > 0 ? std::max(0.f, d - floorY) : std::min(0.f, d + floorY);  // leave grain alone
                float s = in + clampf(core * amount, -14, 14);
                float t = clampf(s / 255.f * lerp2(g0, g1, sxY[x], sy.f), 0, 1);
                float v = tone[int(t * 1023)];
                o[x] = u8(v * 255);
                if (!(y & 1) && !(x & 1)) ratio[size_t(y / 2) * (w / 2) + x / 2] = clampf((v * 255 + 4) / (in + 4), .6f, 1.9f);
            }
        }
    });

    parallelRows(ch, 16, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < cw; x++) {
                float cr = img.vu()[size_t(y) * w + 2 * x], cb = img.vu()[size_t(y) * w + 2 * x + 1];
                float Y = src[size_t(2 * y) * w + 2 * x];
                cr -= 128 + castR * (Y + 10);
                cb -= 128 + castB * (Y + 10);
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
                img.vu()[size_t(y) * w + 2 * x] = u8(cr * g + 128);
                img.vu()[size_t(y) * w + 2 * x + 1] = u8(cb * g + 128);
            }
    });
}

Image rotated(const Image &in, int deg) {
    if (deg == 0) return in;
    const bool turn = deg == 90 || deg == 270;
    Image o(turn ? in.h : in.w, turn ? in.w : in.h);
    auto go = [&](int w, int h, auto put) {
        parallelRows(h, 32, [&](int a, int b) {
            for (int y = a; y < b; y++)
                for (int x = 0; x < w; x++) {
                    int sx = deg == 90 ? y : deg == 180 ? w - 1 - x : h - 1 - y;
                    int sy = deg == 90 ? w - 1 - x : deg == 180 ? h - 1 - y : x;
                    put(size_t(y) * w + x, sx, sy);
                }
        });
    };
    go(o.w, o.h, [&](size_t i, int sx, int sy) { o.y()[i] = in.y()[size_t(sy) * in.w + sx]; });
    go(o.w / 2, o.h / 2, [&](size_t i, int sx, int sy) {
        const uint8_t *c = in.vu() + size_t(sy) * in.w + 2 * sx;
        o.vu()[2 * i] = c[0], o.vu()[2 * i + 1] = c[1];
    });
    return o;
}

namespace {
float bilinear(const float *d, int w, int h, float gx, float gy) {
    gx = clampf(gx - .5f, 0, w - 1.001f), gy = clampf(gy - .5f, 0, h - 1.001f);
    int x = int(gx), y = int(gy);
    float fx = gx - x, fy = gy - y;
    const float *p = d + size_t(y) * w + x;
    return (p[0] * (1 - fx) + p[1] * fx) * (1 - fy) + (p[w] * (1 - fx) + p[w + 1] * fx) * fy;
}
float at(const Patch &p, float x, float y) {
    float u = (x - p.l) / (p.r - p.l), v = (y - p.t) / (p.b - p.t);
    return u < 0 || v < 0 || u > 1 || v > 1 ? 0 : bilinear(p.d, p.n, p.n, u * p.n, v * p.n);
}

/** Without a depth map: assume the floor recedes from the feet. */
void floorGuess(Focus &f) {
    int head = -1, feet = -1;
    for (int y = 0; y < f.h; y++) {
        int n = 0;
        for (int x = 0; x < f.w; x++) n += f.mask[size_t(y) * f.w + x] > .6f;
        if (n > f.w / 200) {
            if (head < 0) head = y;
            feet = y;
        }
    }
    if (head < 0) return;
    const bool standing = feet < f.h * .96f && feet - head > f.h / 8;
    const float tall = std::max(1.f, float(feet - head));
    for (int y = 0; y < f.h; y++) {
        float d = standing ? std::abs(feet - y) / (tall * .8f) : .35f + .9f * (f.h - y) / float(f.h);
        std::fill_n(&f.defocus[size_t(y) * f.w], f.w, clampf(d, 0, 1));
    }
}
}  // namespace

Focus focusMap(const Image &img, Patch people, Patch matte, const float *nearness, int nw, int nh) {
    Focus f;
    std::vector<float> I = shrinkLuma(img, 4, f.w, f.h);
    const int w = f.w, h = f.h;
    const size_t N = I.size();
    f.mask.assign(N, 0);
    f.defocus.assign(N, 0);
    std::vector<float> sure(N);
    parallelRows(h, 16, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                size_t i = size_t(y) * w + x;
                float u = (x + .5f) / w, v = (y + .5f) / h;
                f.mask[i] = smooth(.04f, .96f, at(matte, u, v));
                sure[i] = smooth(.75f, .95f, at(people, u, v));
            }
    });
    // The matte follows one main person. Anyone else the finder is certain of joins in.
    for (size_t i = 0; i < N; i++) f.mask[i] = std::max(f.mask[i], sure[i]);
    if (!nearness) {
        floorGuess(f);
        return f;
    }

    std::vector<float> d(N), subject, all;
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) d[size_t(y) * w + x] = bilinear(nearness, nw, nh, (x + .5f) * nw / w, (y + .5f) * nh / h);
    for (size_t i = 0; i < N; i += 7) {
        all.push_back(d[i]);
        if (f.mask[i] > .9f && sure[i] > .5f) subject.push_back(d[i]);
    }
    if (subject.size() < 50) {
        std::fill(f.mask.begin(), f.mask.end(), 1.f);
        return f;
    }
    auto pct = [](std::vector<float> &v, float q) {
        auto it = v.begin() + long((v.size() - 1) * q);
        std::nth_element(v.begin(), it, v.end());
        return *it;
    };
    const float lo = pct(subject, .08f), mid = pct(subject, .5f), hi = pct(subject, .96f), far = pct(all, .02f), top = pct(all, .995f);
    // Blur follows the difference in nearness. A shallow scene must not be stretched into a deep one.
    const float span = std::max({mid - far, .3f * (top - far), 1e-4f}), slack = .05f * span;
    std::vector<float> a, b;
    guided(I, d, w, h, std::max(2, w / 300), 5e-4f, a, b);
    for (size_t i = 0; i < N; i++) {
        float v = a[i] * I[i] + b[i], back = (lo - slack - v) / span, front = .7f * (v - hi - slack) / span;
        f.defocus[i] = clampf(std::max(back, front), 0, 1);
        // Kept by the matte but clearly further away: a chair leg or cushion, not the person.
        float behind = clampf((lo - slack - d[i]) / span, 0, 1);
        f.mask[i] *= 1 - smooth(.12f, .3f, behind) * (1 - .8f * sure[i]);
    }
    // Depth is soft at outlines, which would leave a sharper rim around the person. Fill the rim from beyond it.
    std::vector<float> rim = f.mask;
    boxBlur(rim, w, h, std::max(3, w / 130));
    std::vector<float> g(N), gd(N);
    for (size_t i = 0; i < N; i++) g[i] = rim[i] < .01f ? 1.f : 1e-4f, gd[i] = g[i] * f.defocus[i];
    boxBlur(g, w, h, std::max(6, w / 45));
    boxBlur(gd, w, h, std::max(6, w / 45));
    for (size_t i = 0; i < N; i++) {
        float t = smooth(.01f, .06f, rim[i]) * smooth(.01f, .08f, g[i]);
        f.defocus[i] += t * (gd[i] / g[i] - f.defocus[i]);
    }
    return f;
}

void bokeh(const Image &in, const Focus &focus, float radius, Image &out) {
    out = in;
    const int w = in.w, h = in.h, qw = w / 4, qh = h / 4;
    const size_t N = size_t(qw) * qh;
    std::vector<float> mask = focus.mask, defocus = focus.defocus;
    if (focus.w != qw || focus.h != qh) {  // a smaller rendering for the screen
        mask.resize(N), defocus.resize(N);
        for (int y = 0; y < qh; y++)
            for (int x = 0; x < qw; x++) {
                float gx = (x + .5f) * focus.w / qw, gy = (y + .5f) * focus.h / qh;
                mask[size_t(y) * qw + x] = bilinear(focus.mask.data(), focus.w, focus.h, gx, gy);
                defocus[size_t(y) * qw + x] = bilinear(focus.defocus.data(), focus.w, focus.h, gx, gy);
            }
    }
    const float maxR = radius * std::max(qw, qh);
    if (maxR < .3f) return;

    float lin[256];
    for (int i = 0; i < 256; i++) {
        float v = std::pow(i / 255.f, 2.2f);
        lin[i] = v * (1 + 2.f * smooth(.86f, 1.f, i / 255.f));  // bright points bloom, as in a lens
    }
    static const std::vector<float> inv = [] {
        std::vector<float> r(4097);
        int j = 0;
        auto f = [](float g) { return std::pow(g, 2.2f) * (1 + 2.f * smooth(.86f, 1.f, g)); };
        for (int i = 0; i <= 4096; i++) {
            float want = 3.f * (i / 4096.f) * (i / 4096.f);
            while (j < 8192 && f(j / 8192.f) < want) j++;
            r[i] = j / 8192.f * 255;
        }
        return r;
    }();
    auto unlin = [](float v) {
        float g = std::sqrt(clampf(v / 3.f, 0, 1)) * 4096;
        int i = std::min(4095, int(g));
        return inv[i] + (inv[i + 1] - inv[i]) * (g - i);
    };

    std::vector<float> rgb(N * 3);
    parallelRows(qh, 16, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < qw; x++) {
                int Y = 0, V = 0, U = 0;
                for (int j = 0; j < 4; j++)
                    for (int i = 0; i < 4; i++) Y += in.y()[size_t(4 * y + j) * w + 4 * x + i];
                for (int j = 0; j < 2; j++)
                    for (int i = 0; i < 2; i++) {
                        const uint8_t *c = in.vu() + size_t(2 * y + j) * w + 4 * x + 2 * i;
                        V += c[0], U += c[1];
                    }
                float yy = Y / 16.f, cr = V / 4.f - 128, cb = U / 4.f - 128, *o = &rgb[(size_t(y) * qw + x) * 3];
                o[0] = lin[u8(yy + 1.402f * cr)], o[1] = lin[u8(yy - .344f * cb - .714f * cr)], o[2] = lin[u8(yy + 1.772f * cb)];
            }
    });

    // Layer k is centred on blur radius R[k]; neighbours overlap, so depth stays continuous.
    constexpr int K = 6;
    float R[K];
    for (int k = 0; k < K; k++) R[k] = maxR * std::pow(k / float(K - 1), 1.25f);
    auto share = [&](float d, int k) {
        float r = maxR * clampf(d, 0, 1);
        if (k > 0 && r < R[k]) return clampf((r - R[k - 1]) / (R[k] - R[k - 1]), 0, 1);
        if (k < K - 1 && r >= R[k]) return clampf((R[k + 1] - r) / (R[k + 1] - R[k]), 0, 1);
        return 1.f;
    };
    std::vector<float> acc(N * 3, 0.f), cover(N, 0.f);  // premultiplied, built from the back forwards
    std::vector<float> pre(size_t(qw + 1) * qh * 4);
    for (int k = K - 1; k >= 0; k--) {
        parallelRows(qh, 16, [&](int a, int b) {
            for (int y = a; y < b; y++) {
                float *p = &pre[size_t(y) * (qw + 1) * 4];
                double s[4] = {0, 0, 0, 0};
                p[0] = p[1] = p[2] = p[3] = 0;
                for (int x = 0; x < qw; x++) {
                    size_t i = size_t(y) * qw + x;
                    float bg = 1 - mask[i];
                    float g = share(defocus[i], k) * bg * bg * bg;  // keeps the subject's colours out
                    for (int c = 0; c < 3; c++) s[c] += g * rgb[i * 3 + c];
                    s[3] += g;
                    for (int c = 0; c < 4; c++) p[4 * (x + 1) + c] = float(s[c]);
                }
            }
        });
        parallelRows(qh, 4, [&](int a, int b) {
            for (int y = a; y < b; y++)
                for (int x = 0; x < qw; x++) {
                    float r = R[k] + .5f, s[4] = {0, 0, 0, 0}, area = 0;
                    int ir = int(r);
                    for (int j = -ir; j <= ir; j++) {
                        int yy = y + j;
                        if (yy < 0 || yy >= qh) continue;
                        int hw = int(std::sqrt(std::max(0.f, r * r - j * j)));
                        int x1 = std::min(qw, x + hw + 1), x0 = std::max(0, x - hw);
                        const float *p = &pre[size_t(yy) * (qw + 1) * 4], *e = p + 4 * x1, *f = p + 4 * x0;
                        for (int c = 0; c < 4; c++) s[c] += e[c] - f[c];
                        area += x1 - x0;
                    }
                    float al = clampf(s[3] / area, 0, 1);
                    size_t i = size_t(y) * qw + x;
                    for (int c = 0; c < 3; c++) acc[i * 3 + c] = acc[i * 3 + c] * (1 - al) + s[c] / area;
                    cover[i] = cover[i] * (1 - al) + al;
                }
        });
    }
    // Areas hidden by the subject have no coverage: borrow from around them for the soft edge.
    {
        std::vector<float> f(N), c = cover;
        const int r = std::max(4, int(maxR));
        boxBlur(c, qw, qh, r);
        for (int ch = 0; ch < 3; ch++) {
            for (size_t i = 0; i < N; i++) f[i] = acc[i * 3 + ch];
            boxBlur(f, qw, qh, r);
            for (size_t i = 0; i < N; i++) {
                float t = smooth(.02f, .25f, cover[i]);
                acc[i * 3 + ch] = t * acc[i * 3 + ch] / std::max(cover[i], 1e-4f) + (1 - t) * f[i] / std::max(c[i], 1e-4f);
            }
        }
    }
    std::vector<float> bl(N * 3);
    for (size_t i = 0; i < N; i++) {
        float r = unlin(acc[i * 3]), g = unlin(acc[i * 3 + 1]), b = unlin(acc[i * 3 + 2]), Y = .299f * r + .587f * g + .114f * b;
        bl[i * 3] = Y, bl[i * 3 + 1] = (r - Y) * .713f, bl[i * 3 + 2] = (b - Y) * .564f;
    }

    // A real lens leaves the sensor's grain in the blurred areas. Without it they look painted.
    const float grain = std::min(3.f, .8f * noiseLevel(in) + .35f);
    auto sx = samplers(w, 4, qw);
    parallelRows(h / 2, 8, [&](int a, int b) {
        for (int y = a * 2; y < b * 2; y++) {
            Sampler sy(y, 4, qh);
            const float *m0 = &mask[size_t(sy.x0) * qw], *m1 = &mask[size_t(sy.x1) * qw];
            const float *e0 = &defocus[size_t(sy.x0) * qw], *e1 = &defocus[size_t(sy.x1) * qw];
            const float *b0 = &bl[size_t(sy.x0) * qw * 3], *b1 = &bl[size_t(sy.x1) * qw * 3];
            uint32_t seed = uint32_t(y) * 2654435761u + 12345u;
            for (int x = 0; x < w; x++) {
                const Sampler &q = sx[x];
                auto bg = [&](int k) {
                    float t0 = b0[3 * q.x0 + k] + (b0[3 * q.x1 + k] - b0[3 * q.x0 + k]) * q.f;
                    float t1 = b1[3 * q.x0 + k] + (b1[3 * q.x1 + k] - b1[3 * q.x0 + k]) * q.f;
                    return t0 + (t1 - t0) * sy.f;
                };
                float r = maxR * lerp2(e0, e1, q, sy.f);
                float keep = std::max(lerp2(m0, m1, q, sy.f), 1 - smooth(.25f, 1.3f, r));
                seed ^= seed << 13, seed ^= seed >> 17, seed ^= seed << 5;
                float n = (int(seed & 255) + int(seed >> 8 & 255) + int(seed >> 16 & 255) - 382) / 128.f * grain;
                size_t i = size_t(y) * w + x;
                out.y()[i] = u8(in.y()[i] * keep + (bg(0) + n) * (1 - keep));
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
