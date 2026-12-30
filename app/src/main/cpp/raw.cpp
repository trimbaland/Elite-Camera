#include "raw.h"

#include "kit.h"

namespace elite {
namespace {

using Fl = std::vector<float>;

/** One frame after interpolation: green at every pixel, red and blue as differences from it at half size. */
struct Planes {
    Fp g, dr, db;
};

struct Reader {
    const RawFormat &f;
    int rx, ry;  // where red sits in the 2x2 pattern; blue is opposite
    explicit Reader(const RawFormat &f_) : f(f_), rx(f.cfa == 1 || f.cfa == 3), ry(f.cfa >= 2) {}

    /** Black level, lens shading and white balance. 1 is where the first colour clips. */
    Fp linear(const uint16_t *raw, const Fl &rowGain) const {
        const int w = f.w, h = f.h;
        Fp o{w, h, Fl(size_t(w) * h)};
        parallelRows(h, 32, [&](int a, int b) {
            Fl s[2];
            for (int y = a; y < b; y++) {
                const uint16_t *p = raw + size_t(y) * w;
                float *q = &o.d[size_t(y) * w];
                float k[2];
                int ch[2];
                for (int i = 0; i < 2; i++) {
                    const bool redRow = (y & 1) == ry, redCol = i == rx;
                    ch[i] = redRow ? (redCol ? 0 : 1) : (redCol ? 2 : 3);
                    k[i] = f.gain[ch[i]] / (f.white - f.black[(y & 1) * 2 + i]) * (rowGain.empty() ? 1 : rowGain[y]);
                }
                if (!f.shade.empty()) {
                    const float gy = clampf((y + .5f) / h * (f.sh - 1), 0, f.sh - 1.001f);
                    const int y0 = int(gy);
                    for (int i = 0; i < 2; i++) {
                        s[i].resize(f.sw + 1);
                        for (int c = 0; c < f.sw; c++) {
                            const float *m = &f.shade[(size_t(y0) * f.sw + c) * 4 + ch[i]];
                            s[i][c] = m[0] + (m[f.sw * 4] - m[0]) * (gy - y0);
                        }
                        s[i][f.sw] = s[i][f.sw - 1];
                    }
                }
                const float bl[2] = {f.black[(y & 1) * 2], f.black[(y & 1) * 2 + 1]}, step = (f.sw - 1) / float(w);
                for (int x = 0; x < w; x++) {
                    float v = (p[x] - bl[x & 1]) * k[x & 1];
                    if (!f.shade.empty()) {
                        const float gx = (x + .5f) * step;
                        const int c = int(gx);
                        const Fl &t = s[x & 1];
                        v *= t[c] + (t[c + 1] - t[c]) * (gx - c);
                    }
                    q[x] = v < 1 ? v : 1;
                }
            }
        });
        return o;
    }

    /** Green follows whichever direction changes least. */
    Planes interpolate(const Fp &v, float noise) const {
        const int w = v.w, h = v.h;
        Planes o{{w, h, Fl(size_t(w) * h)}, {w / 2, h / 2, Fl(size_t(w / 2) * (h / 2))}, {w / 2, h / 2, Fl(size_t(w / 2) * (h / 2))}};
        const float floor2 = 4 * noise * noise + 1e-6f;
        parallelRows(h, 32, [&](int a, int b) {
            for (int y = a; y < b; y++) {
                const int ym1 = y > 0 ? y - 1 : 1, yp1 = y < h - 1 ? y + 1 : h - 2, ym2 = y > 1 ? y - 2 : y, yp2 = y < h - 2 ? y + 2 : y;
                const float *p = &v.d[size_t(y) * w], *u1 = &v.d[size_t(ym1) * w], *d1 = &v.d[size_t(yp1) * w], *u2 = &v.d[size_t(ym2) * w],
                            *d2 = &v.d[size_t(yp2) * w];
                float *g = &o.g.d[size_t(y) * w];
                const bool redRow = (y & 1) == ry;
                const int cx = redRow ? rx : 1 - rx;  // column of the red or blue pixel in this row
                for (int x = 1 - cx; x < w; x += 2) g[x] = p[x];
                float *dif = &(redRow ? o.dr : o.db).d[size_t(y / 2) * (w / 2)];
                for (int x = cx; x < w; x += 2) {
                    const int l1 = x > 0 ? x - 1 : 1, r1 = x < w - 1 ? x + 1 : w - 2, l2 = x > 1 ? x - 2 : x, r2 = x < w - 2 ? x + 2 : x;
                    const float cc = p[x], hl = 2 * cc - p[l2] - p[r2], vl = 2 * cc - u2[x] - d2[x];
                    // Neighbouring greens and same-colour pixels vote on direction together with the closest pair.
                    const float gh = std::fabs(p[l1] - p[r1]) + std::fabs(hl) + .5f * (std::fabs(u1[l1] - u1[r1]) + std::fabs(d1[l1] - d1[r1]));
                    const float gv = std::fabs(u1[x] - d1[x]) + std::fabs(vl) + .5f * (std::fabs(u1[l1] - d1[l1]) + std::fabs(u1[r1] - d1[r1]));
                    const float a2 = gh * gh + floor2, b2 = gv * gv + floor2, wh = b2 * b2, wv = a2 * a2;
                    const float eh = .5f * (p[l1] + p[r1]) + .25f * hl, ev = .5f * (u1[x] + d1[x]) + .25f * vl;
                    float e = (eh * wh + ev * wv) / (wh + wv);
                    const float lo = std::min({p[l1], p[r1], u1[x], d1[x]}), hi = std::max({p[l1], p[r1], u1[x], d1[x]}), m = .5f * (hi - lo) + 2 * noise;
                    e = clampf(e, lo - m, hi + m);
                    g[x] = e;
                    dif[x / 2] = cc - e;
                }
            }
        });
        return o;
    }
};

/** Grain as variance = s * brightness + o, for one sensor pixel after white balance (green). */
struct Noise {
    float s, o;
    float at(float x) const { return s * std::max(0.f, x) + o; }
};

/** Stuck pixels: far outside the range of their four nearest neighbours of the same colour. */
void mend(Fp &v, Noise n) {
    const int w = v.w, h = v.h;
    const Fl s = v.d;
    parallelRows(h - 4, 32, [&](int a, int b) {
        for (int y = a + 2; y < b + 2; y++)
            for (int x = 2; x < w - 2; x++) {
                const float *p = &s[size_t(y) * w + x], c = p[0], l = p[-2], r = p[2], u = p[-2 * w], d = p[2 * w];
                const float lo = std::min(std::min(l, r), std::min(u, d)), hi = std::max(std::max(l, r), std::max(u, d));
                if (c > hi && c - hi > .25f * hi && (c - hi) * (c - hi) > 30 * n.at(hi)) v.d[size_t(y) * w + x] = hi;
                else if (c < lo && lo - c > .25f * lo && (lo - c) * (lo - c) > 30 * n.at(lo)) v.d[size_t(y) * w + x] = lo;
            }
    });
}

/** Mean brightness of each 2x2 group. */
Fp quads(const Fp &v) { return halfF(v); }

Plane view8(const Fp &q, float k) {
    Plane o;
    o.w = q.w, o.h = q.h;
    o.d.resize(q.d.size());
    parallelRows(q.h, 64, [&](int a, int b) {
        for (size_t i = size_t(a) * q.w; i < size_t(b) * q.w; i++) o.d[i] = u8(255 * std::sqrt(std::max(0.f, q.d[i] * k)));
    });
    return o;
}

/** Tile displacements with fractions, in half-size pixels. */
struct Flow {
    int cols, rows, step;
    Fl x, y;
};

struct Pyr {
    Plane p[kLevels];
    View v[kLevels];
    explicit Pyr(Plane base) {
        p[0] = std::move(base);
        for (int l = 0; l < kLevels; l++) {
            if (l) p[l] = half(v[l - 1]);
            v[l] = {p[l].d.data(), p[l].w, p[l].h};
        }
    }
};

Flow align(const Pyr &a, const Pyr &b, float noise8) {
    Field f;
    bool first = true;
    for (int l = kLevels - 1; l >= 0; l--) {
        const int tile = 16;
        if (a.v[l].w < tile || a.v[l].h < tile) continue;
        f = alignLevel(a.v[l], b.v[l], first ? nullptr : &f, tile, first ? 8 : l == 0 ? 1 : 2);
        first = false;
    }
    Flow o{f.cols, f.rows, f.step, Fl(f.v.size()), Fl(f.v.size())};
    const View A = a.v[0], B = b.v[0];
    constexpr int R = 14;  // half the window
    // Whole-pixel matches leave up to half a pixel of blur. Least squares on the slopes finds the rest.
    parallelRows(f.rows, 2, [&](int r0, int r1) {
        for (int r = r0; r < r1; r++)
            for (int c = 0; c < f.cols; c++) {
                const size_t i = size_t(r) * f.cols + c;
                const int cx = std::min(c * f.step, A.w - f.step) + f.step / 2, cy = std::min(r * f.step, A.h - f.step) + f.step / 2;
                float u = float(f.v[i].x), v = float(f.v[i].y);
                const float u0 = u, v0 = v;
                const int x0 = std::max(2, cx - R), x1 = std::min(A.w - 2, cx + R), y0 = std::max(2, cy - R), y1 = std::min(A.h - 2, cy + R);
                for (int it = 0; it < 3; it++) {
                    const int iu = int(std::floor(u)), iv = int(std::floor(v));
                    const float fu = u - iu, fv = v - iv;
                    if (x0 + iu < 1 || y0 + iv < 1 || x1 + iu + 1 >= B.w || y1 + iv + 1 >= B.h) break;
                    double xx = 0, xy = 0, yy = 0, xt = 0, yt = 0;
                    int n = 0;
                    for (int y = y0; y < y1; y++) {
                        const uint8_t *p = A.d + size_t(y) * A.w, *q = B.d + size_t(y + iv) * B.w + iu, *q2 = q + B.w;
                        for (int x = x0; x < x1; x++) {
                            // Slopes over a 3-wide, 5-long area hold up in grain.
                            float gx = (2 * (p[x + 1] - p[x - 1]) + p[x + 1 - A.w] - p[x - 1 - A.w] + p[x + 1 + A.w] - p[x - 1 + A.w]) * .125f;
                            float gy = (2 * (p[x + A.w] - p[x - A.w]) + p[x + 1 + A.w] - p[x + 1 - A.w] + p[x - 1 + A.w] - p[x - 1 - A.w]) * .125f;
                            float t = p[x] - ((q[x] * (1 - fu) + q[x + 1] * fu) * (1 - fv) + (q2[x] * (1 - fu) + q2[x + 1] * fu) * fv);
                            const float cap = 4 * noise8 + 8;
                            t = clampf(t, -cap, cap);
                            xx += gx * gx, xy += gx * gy, yy += gy * gy, xt += gx * t, yt += gy * t;
                            n++;
                        }
                    }
                    const double reg = n * (.2 + .3 * noise8 * noise8);
                    xx += reg, yy += reg;
                    const double det = xx * yy - xy * xy;
                    float du = float((yy * xt - xy * yt) / det), dv = float((xx * yt - xy * xt) / det);
                    u = clampf(u + du, u0 - 1, u0 + 1);
                    v = clampf(v + dv, v0 - 1, v0 + 1);
                    if (std::fabs(du) + std::fabs(dv) < .02f) break;
                }
                o.x[i] = u, o.y[i] = v;
            }
    });
    return o;
}

/** Displacement at one half-size row, blended between tiles unless they disagree. */
void flowRow(const Flow &f, int y, int w, Fl &ox, Fl &oy) {
    const float gy = clampf((y + .5f) / f.step - .5f, 0, f.rows - 1.001f);
    const int r = int(gy);
    const float fy = gy - r;
    for (int x = 0; x < w; x++) {
        const float gx = clampf((x + .5f) / f.step - .5f, 0, f.cols - 1.001f);
        const int c = int(gx);
        const float fx = gx - c;
        const size_t i = size_t(r) * f.cols + c, id[4] = {i, i + 1, i + f.cols, i + f.cols + 1};
        float lox = 1e9f, hix = -1e9f, loy = 1e9f, hiy = -1e9f;
        for (size_t k : id) lox = std::min(lox, f.x[k]), hix = std::max(hix, f.x[k]), loy = std::min(loy, f.y[k]), hiy = std::max(hiy, f.y[k]);
        if (hix - lox + hiy - loy < 1.5f) {
            auto mix = [&](const Fl &v) { return (v[id[0]] * (1 - fx) + v[id[1]] * fx) * (1 - fy) + (v[id[2]] * (1 - fx) + v[id[3]] * fx) * fy; };
            ox[x] = mix(f.x), oy[x] = mix(f.y);
        } else {
            const size_t k = id[(fy > .5f) * 2 + (fx > .5f)];
            ox[x] = f.x[k], oy[x] = f.y[k];
        }
    }
}

constexpr int kPhases = 64;
struct Cubic {
    float k[kPhases + 1][4];
    Cubic() {
        for (int i = 0; i <= kPhases; i++) {
            const float t = i / float(kPhases), t2 = t * t, t3 = t2 * t;
            k[i][0] = -.5f * t + t2 - .5f * t3;
            k[i][1] = 1 - 2.5f * t2 + 1.5f * t3;
            k[i][2] = .5f * t + 2 * t2 - 1.5f * t3;
            k[i][3] = -.5f * t2 + .5f * t3;
        }
    }
};

Planes warp(const Planes &p, const Flow &f) {
    static const Cubic cubic;
    const int w = p.g.w, h = p.g.h, hw = w / 2, hh = h / 2;
    Planes o{{w, h, Fl(size_t(w) * h)}, {hw, hh, Fl(size_t(hw) * hh)}, {hw, hh, Fl(size_t(hw) * hh)}};
    parallelRows(hh, 8, [&](int a, int b) {
        Fl fx(hw), fy(hw);
        for (int y = a; y < b; y++) {
            flowRow(f, y, hw, fx, fy);
            for (int x = 0; x < hw; x++) {
                const float sx = clampf(x + fx[x], 0, hw - 1.001f), sy = clampf(y + fy[x], 0, hh - 1.001f);
                const int ix = int(sx), iy = int(sy);
                const float ax = sx - ix, ay = sy - iy;
                auto lin = [&](const Fp &q) {
                    const float *d = &q.d[size_t(iy) * hw + ix];
                    return (d[0] * (1 - ax) + d[1] * ax) * (1 - ay) + (d[hw] * (1 - ax) + d[hw + 1] * ax) * ay;
                };
                const size_t i = size_t(y) * hw + x;
                o.dr.d[i] = lin(p.dr), o.db.d[i] = lin(p.db);
                const float gx = 2 * fx[x], gy = 2 * fy[x];
                const int jx = int(std::floor(gx)), jy = int(std::floor(gy));
                const float *kx = cubic.k[int((gx - jx) * kPhases + .5f)], *ky = cubic.k[int((gy - jy) * kPhases + .5f)];
                for (int s = 0; s < 4; s++) {
                    const int X = 2 * x + (s & 1), Y = 2 * y + (s >> 1), qx = X + jx - 1, qy = Y + jy - 1;
                    float v = 0;
                    if (qx >= 0 && qy >= 0 && qx + 3 < w && qy + 3 < h) {
                        const float *d = &p.g.d[size_t(qy) * w + qx];
                        for (int j = 0; j < 4; j++, d += w) v += ky[j] * (d[0] * kx[0] + d[1] * kx[1] + d[2] * kx[2] + d[3] * kx[3]);
                    } else
                        v = p.g.d[size_t(clampi(Y + jy, 0, h - 1)) * w + clampi(X + jx, 0, w - 1)];
                    o.g.d[size_t(Y) * w + X] = v;
                }
            }
        }
    });
    return o;
}

/** Reads the grain off the picture: most small areas of a scene hold no detail finer than it. */
Noise measure(const Fp &v, const Reader &rd) {
    constexpr int NB = 12;
    Fl bin[NB];
    const int w = v.w, h = v.h, step = std::max(8, int(std::sqrt(double(w) * h / 60000)) & ~1);
    const int gx = 1 - rd.rx;  // green on red rows
    for (int y = 8 + rd.ry; y + 16 < h; y += step)
        for (int x = 8 + gx; x + 16 < w; x += step) {
            float e = 0, m = 0;
            for (int j = 0; j < 8; j += 2)
                for (int i = 0; i < 8; i += 2) {
                    const float *q = &v.d[size_t(y + j) * w + x + i];
                    const int u = 2 * w;
                    float d = q[-u - 2] - 2 * q[-u] + q[-u + 2] - 2 * q[-2] + 4 * q[0] - 2 * q[2] + q[u - 2] - 2 * q[u] + q[u + 2];
                    e += d * d, m += q[0];
                }
            m /= 16;
            if (m < .8f) bin[clampi(int(std::sqrt(std::max(0.f, m)) * NB), 0, NB - 1)].push_back(e / 16 / 36);
        }
    // Least squares line through the bins, weighted towards relative error.
    double sw = 0, sx = 0, sy = 0, sxx = 0, sxy = 0;
    for (int b = 0; b < NB; b++) {
        if (bin[b].size() < 60) continue;
        auto it = bin[b].begin() + bin[b].size() / 5;
        std::nth_element(bin[b].begin(), it, bin[b].end());
        const double y = *it * 1.35, c = (b + .5) / NB, x = c * c, k = 1 / (y * y + 1e-14);
        sw += k, sx += k * x, sy += k * y, sxx += k * x * x, sxy += k * x * y;
    }
    if (sw == 0) return {1e-3f, 1e-5f};
    const double det = sw * sxx - sx * sx;
    double s = det > 0 ? (sw * sxy - sx * sy) / det : 0, o = (sy - s * sx) / sw;
    if (s < 0) s = 0, o = sy / sw;
    if (o < 0) o = 1e-7, s = sxy / std::max(sxx, 1e-12);
    return {float(std::max(s, 2e-5)), float(std::max(o, 1e-7))};
}

/** Lamp bands: gains per row that bring a frame to the average of all of them. */
std::vector<Fl> rowGains(const std::vector<Fp> &q) {
    const int n = int(q.size()), w = q[0].w, h = q[0].h, B = 24, S = 4, rows = h / S;
    std::vector<Fl> out(n), p(n, Fl(size_t(rows) * B));
    if (n < 3) return out;
    for (int k = 0; k < n; k++)
        parallelRows(rows, 16, [&](int a, int b) {
            for (int r = a; r < b; r++)
                for (int c = 0; c < B; c++) {
                    double s = 0;
                    int m = 0;
                    for (int j = 0; j < S; j++)
                        for (int x = c * w / B; x < (c + 1) * w / B; x += 2, m++) s += q[k].d[size_t(r * S + j) * w + x];
                    p[k][size_t(r) * B + c] = float(s / m) + .002f;
                }
        });
    float worst = 0;
    for (int k = 0; k < n; k++) {
        Fl raw(rows);
        for (int r = 0; r < rows; r++) {
            float v[B];
            for (int c = 0; c < B; c++) {
                float m = 0;
                for (int t = 0; t < n; t++) m += p[t][size_t(r) * B + c];
                v[c] = m / n / p[k][size_t(r) * B + c];
            }
            std::nth_element(v, v + B / 2, v + B);
            raw[r] = v[B / 2];
        }
        const int R = std::max(2, rows / 60);
        Fl sm(rows);
        for (int r = 0; r < rows; r++) {
            float s = 0;
            int m = 0;
            for (int j = std::max(0, r - R); j <= std::min(rows - 1, r + R); j++) s += raw[j], m++;
            sm[r] = clampf(s / m, .5f, 2.f);
            worst = std::max(worst, std::fabs(sm[r] - 1));
        }
        out[k].resize(size_t(h) * 2);
        for (int y = 0; y < h * 2; y++) {
            const float g = clampf((y / 2 + .5f) / S - .5f, 0, rows - 1.001f);
            const int i = int(g);
            out[k][y] = sm[i] + (sm[i + 1] - sm[i]) * (g - i);
        }
    }
    if (worst < .012f) for (auto &g : out) g.clear();
    return out;
}

void box3(Fl &a, int w, int h, int r) { boxBlur(a, w, h, r); }

/** 0..1 per half-size pixel: does the aligned frame show the same thing as the reference? */
Fl agreement(const Planes &R, const Planes &A, const Fp &refQuad, const Fl &meanQ, const Fl &tolerance, Noise nz, float kr, float kb) {
    const int w = refQuad.w, h = refQuad.h, W = R.g.w;
    Fl d(refQuad.d.size()), e(d.size()), cr(d.size()), cb(d.size());
    parallelRows(h, 32, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                const size_t i = size_t(y) * w + x;
                const float *p = &R.g.d[size_t(2 * y) * W + 2 * x], *q = &A.g.d[size_t(2 * y) * W + 2 * x];
                const float g = .25f * (p[0] - q[0] + p[1] - q[1] + p[W] - q[W] + p[W + 1] - q[W + 1]);
                cr[i] = g + R.dr.d[i] - A.dr.d[i], cb[i] = g + R.db.d[i] - A.db.d[i];
                d[i] = g;
                e[i] = g * g;
            }
    });
    box3(d, w, h, 2), box3(e, w, h, 1), box3(cr, w, h, 3), box3(cb, w, h, 3);
    Fl o(d.size());
    parallelRows(h, 32, [&](int a, int b) {
        for (size_t i = size_t(a) * w; i < size_t(b) * w; i++) {
            const float m = meanQ[i], v = nz.at(m) * .5f, tol = tolerance[i];  // two greens per group
            const float vr = 2 * (kr * nz.s * m + kr * kr * nz.o), vb = 2 * (kb * nz.s * m + kb * kb * nz.o);
            const float q1 = d[i] * d[i] / (2 * v * .12f + .25f * tol + 2e-7f);
            const float q2 = e[i] / (2 * v + tol + 5e-7f);
            const float q3 = cr[i] * cr[i] / (vr * .08f + tol * .5f + 1e-6f), q4 = cb[i] * cb[i] / (vb * .08f + tol * .5f + 1e-6f);
            o[i] = (1 - smooth(4.f, 10.f, std::max({q1, q3, q4}))) * (1 - smooth(1.8f, 3.5f, q2));
        }
    });
    // One doubtful spot casts doubt on its surroundings.
    Fl m(o.size());
    parallelRows(h, 32, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                float v = 1;
                for (int j = -1; j <= 1; j++)
                    for (int i = -1; i <= 1; i++) v = std::min(v, o[size_t(clampi(y + j, 0, h - 1)) * w + clampi(x + i, 0, w - 1)]);
                m[size_t(y) * w + x] = v;
            }
    });
    box3(m, w, h, 2);
    return m;
}

inline float encode(float x) {  // sRGB
    static const Fl t = [] {
        Fl v(4097);
        for (int i = 0; i <= 4096; i++) {
            const float a = i / 4096.f, l = a * a;  // finer steps in the dark
            v[i] = 255 * (l <= .0031308f ? 12.92f * l : 1.055f * std::pow(l, 1 / 2.4f) - .055f);
        }
        return v;
    }();
    if (!(x > 0)) return 0;
    const float g = std::sqrt(x < 1 ? x : 1) * 4096;
    const int i = std::min(4095, int(g));
    return t[i] + (t[i + 1] - t[i]) * (g - i);
}

/** Straight up to a point, then an ever gentler approach to white. */
inline float shoulder(float x) {
    constexpr float K = .62f;
    if (x <= K) return x;
    const float t = (x - K) / (1 - K);
    return K + (1 - K) * t / (1 + t) * 1.0f;
}

/** Brightness, local light balance and final colour. */
void render(const Fp &y, const Fp &cr, const Fp &cb, const RawFormat &f, bool night, float (*back)(float, Noise), Noise nz, float unit, Developed &out) {
    const int w = y.w, h = y.h, S = 8, lw = w / S, lh = h / S;
    // Small linear brightness map.
    Fp small{lw, lh, Fl(size_t(lw) * lh)};
    parallelRows(lh, 8, [&](int a, int b) {
        for (int r = a; r < b; r++)
            for (int c = 0; c < lw; c++) {
                float s = 0;
                for (int j = 0; j < S; j += 2)
                    for (int i = 0; i < S; i += 2) s += back(y.d[size_t(r * S + j) * w + c * S + i] * unit, nz);
                small.d[size_t(r) * lw + c] = std::max(0.f, s / (S * S / 4));
            }
    });
    // Same goal as the light meter, solved with highlights capped as the eye sees them.
    float g = 1;
    for (int it = 0; it < 24; it++) {
        double s = 0, n = 0;
        for (int r = 0; r < lh; r++)
            for (int c = 0; c < lw; c++) {
                const float dx = (c + .5f) / lw - .5f, dy = (r + .5f) / lh - .5f, k = 1 + 2 * (dx * dx + dy * dy < .09f);
                const float v = small.d[size_t(r) * lw + c] * g;
                s += k * v / (1 + v * .6f), n += k;
            }
        const float want = .16f / float(std::max(s / n, 1e-6));
        g = clampf(g * std::pow(want, .8f), 1.f, 200);  // below 1, burnt-out areas would turn grey
        if (std::fabs(want - 1) < .01f) break;
    }
    // Lift the dark, but leave an evening looking like one.
    const float knee = night ? 5.5f : 4.f;
    if (g > knee) g = knee * std::pow(g / knee, night ? .55f : .45f);
    out.gain = g;

    const float mid = .18f;
    Fl lg(small.d.size()), A, B;
    for (size_t i = 0; i < lg.size(); i++) lg[i] = std::log2(small.d[i] * g / mid + .004f);
    guided(lg, lg, lw, lh, std::max(4, lw / 24), .2f, A, B);
    // How far the brightest areas sit above middle grey, and how far they may.
    Fl sorted = lg;
    auto hi = sorted.begin() + long(sorted.size() * .98);
    std::nth_element(sorted.begin(), hi, sorted.end());
    const float top = std::max(.5f, *hi), room = 1.9f, c = top > room ? (top / room - 1) / top : 0;
    const float open = .05f;
    auto bend = [&](float b) { return b > 0 ? b / (1 + b * c) : b < -6 ? b + 6 * open : b * (1 - open); };

    const float *M = f.ccm;
    parallelRows(h / 2, 16, [&](int r0, int r1) {
        const int hw = w / 2;
        for (int r = r0; r < r1; r++) {
            const float gy = clampf((2 * r + 1.f) / S - .5f, 0, lh - 1.001f);
            const int ly = int(gy);
            const float fy = gy - ly;
            for (int c2 = 0; c2 < hw; c2++) {
                const float gx = clampf((2 * c2 + 1.f) / S - .5f, 0, lw - 1.001f);
                const int lx = int(gx);
                const float fx = gx - lx;
                const size_t li = size_t(ly) * lw + lx;
                auto mix = [&](const Fl &v) { return (v[li] * (1 - fx) + v[li + 1] * fx) * (1 - fy) + (v[li + lw] * (1 - fx) + v[li + lw + 1] * fx) * fy; };
                const float ma = mix(A), mb = mix(B);
                float sr = 0, sg = 0, sb = 0;
                // Colour differences sit at the centre of each group, so neighbours are blended for the four pixels.
                for (int s = 0; s < 4; s++) {
                    const int X = 2 * c2 + (s & 1), Y = 2 * r + (s >> 1);
                    const int nx = clampi(c2 + ((s & 1) ? 1 : -1), 0, hw - 1), ny = clampi(r + ((s >> 1) ? 1 : -1), 0, h / 2 - 1);
                    auto up = [&](const Fp &p) {
                        const float *q = p.d.data();
                        return .5625f * q[size_t(r) * hw + c2] + .1875f * (q[size_t(r) * hw + nx] + q[size_t(ny) * hw + c2]) + .0625f * q[size_t(ny) * hw + nx];
                    };
                    const float t = y.d[size_t(Y) * w + X], lum = std::max(0.f, back(t * unit, nz));
                    float R = std::max(0.f, back((t + up(cr) - .5f) * unit, nz)), Bl = std::max(0.f, back((t + up(cb) - .5f) * unit, nz));
                    float G = std::max(0.f, 2 * lum - .5f * (R + Bl));
                    // Where the sensor is full, colour is guesswork: fade it to white.
                    const float full = smooth(.92f, .995f, std::max({R, G, Bl}));
                    const float white = std::max({R, G, Bl});
                    R += (white - R) * full, G += (white - G) * full, Bl += (white - Bl) * full;
                    const float l = std::log2(lum * g / mid + .004f), base = ma * l + mb;
                    const float k = g * std::exp2(bend(base) - base);
                    float r3 = (M[0] * R + M[1] * G + M[2] * Bl) * k, g3 = (M[3] * R + M[4] * G + M[5] * Bl) * k, b3 = (M[6] * R + M[7] * G + M[8] * Bl) * k;
                    // What burnt out on the sensor is shown as white, not as the grey that evening out the light would make it.
                    r3 += (std::max(r3, 1.6f) - r3) * full, g3 += (std::max(g3, 1.6f) - g3) * full, b3 += (std::max(b3, 1.6f) - b3) * full;
                    // Out-of-range colours lose saturation instead of a channel.
                    const float lo = std::min({r3, g3, b3});
                    if (lo < 0) {
                        const float L = std::max(1e-6f, .2126f * r3 + .7152f * g3 + .0722f * b3), q = L / (L - lo);
                        r3 = L + (r3 - L) * q, g3 = L + (g3 - L) * q, b3 = L + (b3 - L) * q;
                    }
                    // Rolling off each colour alone turns bright skin yellow, all together looks flat: go halfway.
                    const float hi3 = std::max({r3, g3, b3, 1e-6f}), q = .5f * shoulder(hi3) / hi3;
                    r3 = encode(.5f * shoulder(r3) + q * r3), g3 = encode(.5f * shoulder(g3) + q * g3), b3 = encode(.5f * shoulder(b3) + q * b3);
                    sr += r3, sg += g3, sb += b3;
                    if (X < out.image.w && Y < out.image.h) out.image.y()[size_t(Y) * out.image.w + X] = u8(.299f * r3 + .587f * g3 + .114f * b3);
                }
                if (2 * c2 < out.image.w && 2 * r < out.image.h) {
                    uint8_t *q = out.image.vu() + size_t(r) * out.image.w + 2 * c2;
                    q[0] = u8((.5f * sr - .4187f * sg - .0813f * sb) / 4 + 128);
                    q[1] = u8((-.1687f * sr - .3313f * sg + .5f * sb) / 4 + 128);
                }
            }
        }
    });
}

/** Square-root scale on which grain is equally strong everywhere, and back. */
inline float even(float x, Noise n) { return 2 * std::sqrt(std::max(0.f, x + n.o / n.s) / n.s); }
float uneven(float t, Noise n) { return t > 0 ? n.s * t * t * .25f - n.o / n.s : -n.o / n.s; }

}  // namespace

Developed develop(const std::vector<const uint16_t *> &frames, int ref, const RawFormat &f, bool night) {
    Developed out;
    out.image = Image(f.w & ~7, f.h & ~7);
    const Reader rd(f);
    const int n = int(frames.size()), hw = f.w / 2, hh = f.h / 2;

    std::vector<Fl> rows(n);
    {
        std::vector<Fp> q(n);
        if (n > 2) {
            for (int i = 0; i < n; i++) q[i] = quads(rd.linear(frames[i], {}));
            rows = rowGains(q);
        }
    }
    Fp lin = rd.linear(frames[ref], rows[ref]);
    const Noise nz = measure(lin, rd);
    mend(lin, nz);
    out.noise = std::sqrt(nz.at(.18f));
    const float kr = std::max(1.f, f.gain[0]), kb = std::max(1.f, f.gain[3]);
    Planes R = rd.interpolate(lin, std::sqrt(nz.at(.1f)));
    Fp quad = quads(lin);
    Fl weight(quad.d.size(), 1.f);

    if (n > 1) {
        double mean = 0;
        for (size_t i = 0; i < quad.d.size(); i += 16) mean += clampf(quad.d[i], 0, 1);
        mean /= double(quad.d.size() / 16);
        const float k = clampf(float(.18 / std::max(mean, 1e-5)), .5f, 400);
        const Pyr pr(view8(quad, k));
        // Grain in the 8-bit search image at its middle tones.
        const float noise8 = 255 * .5f * std::sqrt(k * nz.at(.18f / k) / 4 / .18f);
        Fl meanQ = quad.d, tol(quad.d.size());
        {
            Fl sq(quad.d.size());
            for (size_t i = 0; i < sq.size(); i++) sq[i] = quad.d[i] * quad.d[i];
            boxBlur(meanQ, hw, hh, 1);
            boxBlur(sq, hw, hh, 1);
            // Strong edges may differ a little through leftover misalignment.
            for (size_t i = 0; i < sq.size(); i++) tol[i] = .06f * std::max(0.f, sq[i] - meanQ[i] * meanQ[i] - nz.at(meanQ[i]) * .25f);
            boxBlur(tol, hw, hh, 1);
        }
        Planes sum = R;
        for (int i = 0; i < n; i++) {
            if (i == ref) continue;
            Fp la = rd.linear(frames[i], rows[i]);
            mend(la, nz);
            const Flow flow = align(pr, Pyr(view8(quads(la), k)), noise8);
            const Planes a = warp(rd.interpolate(la, std::sqrt(nz.at(.1f))), flow);
            const Fl q = agreement(R, a, quad, meanQ, tol, nz, kr, kb);
            parallelRows(hh, 32, [&](int y0, int y1) {
                for (int y = y0; y < y1; y++)
                    for (int x = 0; x < hw; x++) {
                        const size_t j = size_t(y) * hw + x, g = size_t(2 * y) * f.w + 2 * x;
                        const float v = q[j];
                        if (v <= 0) continue;
                        weight[j] += v;
                        sum.dr.d[j] += v * a.dr.d[j], sum.db.d[j] += v * a.db.d[j];
                        for (size_t t : {g, g + 1, g + f.w, g + f.w + 1}) sum.g.d[t] += v * a.g.d[t];
                    }
            });
        }
        parallelRows(hh, 32, [&](int y0, int y1) {
            for (int y = y0; y < y1; y++)
                for (int x = 0; x < hw; x++) {
                    const size_t j = size_t(y) * hw + x, g = size_t(2 * y) * f.w + 2 * x;
                    const float v = 1 / weight[j];
                    sum.dr.d[j] *= v, sum.db.d[j] *= v;
                    for (size_t t : {g, g + 1, g + f.w, g + f.w + 1}) sum.g.d[t] *= v;
                }
        });
        R = std::move(sum);
    }
    double total = 0;
    size_t seen = 0;
    for (size_t i = 0; i < weight.size(); i += 7, seen++) total += weight[i];
    out.merged = float(total / seen);

    // Even out the grain, remove what is left of it, and render.
    const float unit = even(1.f, nz);
    Fp Y{f.w, f.h, Fl(size_t(f.w) * f.h)}, cr{hw, hh, Fl(weight.size())}, cb = cr, rel = cr;
    Fp ur = twice(R.dr, f.w, f.h), ub = twice(R.db, f.w, f.h);
    parallelRows(f.h, 32, [&](int a, int b) {
        for (size_t i = size_t(a) * f.w; i < size_t(b) * f.w; i++) Y.d[i] = even(R.g.d[i] + .25f * (ur.d[i] + ub.d[i]), nz) / unit;
    });
    parallelRows(hh, 32, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < hw; x++) {
                const size_t j = size_t(y) * hw + x;
                const float *p = &R.g.d[size_t(2 * y) * f.w + 2 * x], g = .25f * (p[0] + p[1] + p[f.w] + p[f.w + 1]), r = R.dr.d[j], b2 = R.db.d[j];
                const float t = even(g + .25f * (r + b2), nz);
                cr.d[j] = (even(g + r, nz) - t) / unit + .5f;  // centred, as the grain meter expects
                cb.d[j] = (even(g + b2, nz) - t) / unit + .5f;
                rel.d[j] = weight[j] / n;
            }
    });
    denoisePlanes(Y, cr, cb, 1.f, n > 1 ? &rel : nullptr);
    render(Y, cr, cb, f, night, uneven, nz, unit, out);
    return out;
}

}  // namespace elite
