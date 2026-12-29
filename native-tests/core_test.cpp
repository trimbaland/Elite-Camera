#include <chrono>
#include <cmath>
#include <cstdio>
#include <random>
#include "core.h"
using namespace elite;
static int fails = 0;
#define CHECK(c, ...) do { bool ok = (c); printf("%s  ", ok ? "ok  " : "FAIL"); printf(__VA_ARGS__); puts(""); fails += !ok; } while (0)

static float tex(float x, float y, float s) {
    return 40 * std::sin(x / 5 + s) * std::cos(y / 7) + 25 * std::sin((x + 2 * y) / 13 + s) + (int(x / 40) + int(y / 40)) % 2 * 25;
}
struct Box { int x, y, n; };
// A textured wall with a textured square ("the child") that moves between frames.
static Image scene(int w, int h, int shake, Box b, float noise, int seed, int blur = 0) {
    std::mt19937 g(seed); std::normal_distribution<float> N(0, noise > 0 ? noise : 1);
    Image i(w, h);
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
        bool in = x >= b.x && x < b.x + b.n && y >= b.y && y < b.y + b.n;
        float v = 0;
        for (int k = 0; k <= blur; k++) v += in ? 150 + tex(x - b.x + k, y - b.y, 2) * .8f : 105 + tex(x + shake + k, y, 0) * .8f;
        v = v / (blur + 1) + (noise > 0 ? N(g) : 0);
        i.y()[y * w + x] = uint8_t(std::min(255.f, std::max(0.f, v)));
    }
    for (int y = 0; y < h / 2; y++) for (int x = 0; x < w / 2; x++) {
        bool in = 2 * x >= b.x && 2 * x < b.x + b.n && 2 * y >= b.y && 2 * y < b.y + b.n;
        i.vu()[y * w + 2 * x] = in ? 170 : 120; i.vu()[y * w + 2 * x + 1] = in ? 100 : 140;
    }
    return i;
}
static double rms(const Image &a, const Image &b, Rect r) {
    double s = 0; long n = 0;
    for (int y = r.t; y < r.b; y++) for (int x = r.l; x < r.r; x++) { double d = double(a.y()[y * a.w + x]) - b.y()[y * a.w + x]; s += d * d; n++; }
    return std::sqrt(s / n);
}
int main() {
    const int w = 1024, h = 768;
    {   // merging: phone shake of 3px a frame, child crossing at 40px a frame
        std::vector<Image> f; std::vector<const Image *> p;
        for (int i = 0; i < 5; i++) f.push_back(scene(w, h, 3 * i, {200 + 40 * i, 300, 200}, 9, i + 1));
        for (auto &x : f) p.push_back(&x);
        Image clean = scene(w, h, 6, {280, 300, 200}, 0, 0), out;
        merge(p, 2, out);
        Rect wall{60, 40, 960, 260}, child{296, 316, 464, 484}, edge{270, 290, 490, 510}, trail{490, 300, 600, 500};
        CHECK(rms(out, clean, wall) < .6 * rms(f[2], clean, wall), "wall noise %.1f -> %.1f", rms(f[2], clean, wall), rms(out, clean, wall));
        CHECK(rms(out, clean, child) < .7 * rms(f[2], clean, child), "moving child noise %.1f -> %.1f", rms(f[2], clean, child), rms(out, clean, child));
        CHECK(rms(out, clean, edge) < rms(f[2], clean, edge), "child outline error %.1f -> %.1f (no ghost)", rms(f[2], clean, edge), rms(out, clean, edge));
        CHECK(rms(out, clean, trail) < rms(f[2], clean, trail), "path of the child error %.1f -> %.1f (no ghost)", rms(f[2], clean, trail), rms(out, clean, trail));
    }
    {   // an unrelated frame must be rejected, not averaged in
        Image a = scene(w, h, 0, {200, 200, 200}, 3, 1), b(w, h), out;
        std::mt19937 g(5); for (auto &v : b.d) v = g() & 255;
        std::vector<const Image *> p{&a, &b}; merge(p, 0, out);
        CHECK(rms(out, a, {0, 0, w, h}) < 1.0, "unrelated frame leaves the picture alone (%.2f)", rms(out, a, {0, 0, w, h}));
    }
    {   // the sharp frame wins under noise
        Rect r{300, 300, 500, 500};
        Image s = scene(w, h, 0, {300, 300, 200}, 7, 1), b = scene(w, h, 0, {300, 300, 200}, 7, 2, 12);
        float x = sharpness(s.y(), w, w, h, r), y = sharpness(b.y(), w, w, h, r);
        CHECK(x > 1.3f * y, "sharp %.0f beats blurred %.0f", x, y);
    }
    {   // motion speed
        Image a = scene(w, h, 0, {200, 200, 400}, 2, 1), b = scene(w, h, 0, {232, 200, 400}, 2, 2);
        uint8_t p[160 * 120], c[160 * 120];
        smallLuma(a.y(), w, w, h, p, 160, 120); smallLuma(b.y(), w, w, h, c, 160, 120);
        float v = motion(p, c, 160, 120, {42, 36, 92, 92}), z = motion(p, p, 160, 120, {42, 36, 92, 92});
        CHECK(std::fabs(v - 5) < 1, "speed %.2f, expected 5", v); CHECK(z == 0, "still scene speed %.2f", z);
    }
    {   // greys stay grey, skin moves less than foliage
        Image i(256, 256); for (int k = 0; k < 256 * 256; k++) i.y()[k] = 60 + (k % 256) / 2;
        auto put = [&](int x, int cr, int cb) { for (int y = 0; y < 128; y++) for (int c = x; c < x + 40; c++) i.vu()[y * 256 + 2 * c] = cr, i.vu()[y * 256 + 2 * c + 1] = cb; };
        put(0, 128, 128); put(40, 152, 112); put(80, 112, 106); finish(i, {.3f, .25f, .45f, .5f, 0, 1});
        auto mag = [&](int x) { float r = i.vu()[64 * 256 + 2 * x] - 128.f, b = i.vu()[64 * 256 + 2 * x + 1] - 128.f; return std::sqrt(r * r + b * b); };
        float skin = mag(60) / 28.8f, leaf = mag(100) / 27.2f;
        CHECK(mag(20) == 0, "grey stays neutral"); CHECK(leaf > skin * 1.1f && skin < 1.35f, "chroma gain: leaf %.2f, skin %.2f", leaf, skin);
    }
    {   // blur: subject untouched, background smoothed, a far thing the matte kept by mistake is let go
        Image a = scene(w, h, 0, {350, 200, 300}, 0, 1), o; const int n = 64;
        std::vector<float> m(n * n, 0), k(n * n, 0), z(n * n, 1);
        for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
            float px = (x + .5f) * w / n, py = (y + .5f) * h / n; bool in = px > 350 && px < 650 && py > 200 && py < 500, wrong = px > 700 && px < 900 && py > 200 && py < 400;
            m[y * n + x] = in; k[y * n + x] = in || wrong; z[y * n + x] = in ? 5 : 1; }
        Rect in{420, 270, 580, 430}, bg{40, 40, 250, 120}, extra{740, 240, 860, 360};
        Patch pm{m.data(), n, 0, 0, 1, 1}, pk{k.data(), n, 0, 0, 1, 1};
        bokeh(a, focusMap(a, pm, pk, z.data(), n, n), .02f, o);
        CHECK(rms(o, a, in) < 1.5, "subject change %.2f", rms(o, a, in));
        CHECK(sharpness(o.y(), w, w, h, bg) < .2f * sharpness(a.y(), w, w, h, bg), "background is blurred");
        CHECK(sharpness(o.y(), w, w, h, extra) < .3f * sharpness(a.y(), w, w, h, extra), "far object wrongly in the matte is blurred");
        bokeh(a, focusMap(a, pm, pm, nullptr, 0, 0), .02f, o);
        CHECK(rms(o, a, in) < 1.5 && sharpness(o.y(), w, w, h, bg) < .3f * sharpness(a.y(), w, w, h, bg), "works without a depth map");
        std::vector<float> flat(n * n, 1); bokeh(a, focusMap(a, pm, pm, flat.data(), n, n), .02f, o);
        CHECK(rms(o, a, {0, 0, w, h}) < 1, "no depth difference, no blur (%.2f)", rms(o, a, {0, 0, w, h}));
        Image q = rotated(a, 90);
        CHECK(rotated(q, 270).d == a.d && rotated(rotated(a, 180), 180).d == a.d && q.w == h, "rotation round trip");
        CHECK(q.y()[h - 1] == a.y()[0], "clockwise: top left goes to top right");
    }
    {   // mains bands: three phases of a 100 Hz lamp at 30 fps, child moving
        std::vector<Image> f; Image clean = scene(w, h, 0, {240, 300, 200}, 0, 0);
        for (int k = 0; k < 3; k++) {
            f.push_back(scene(w, h, 0, {200 + 40 * k, 300, 200}, 2, k + 1));
            for (int y = 0; y < h; y++) { float g = std::pow(1 + .35f * std::sin(6.2832f * (y / 330.f + k / 3.f)), 1 / 2.2f);
                for (int x = 0; x < w; x++) f[k].y()[y * w + x] = uint8_t(std::min(255.f, f[k].y()[y * w + x] * g)); }
        }
        Rect all{0, 0, w, h}; double before = rms(f[1], clean, all);
        std::vector<Image *> p{&f[0], &f[1], &f[2]}; float g = deflicker(p);
        CHECK(g > .2f && rms(f[1], clean, all) < .4 * before, "lamp bands %.1f -> %.1f", before, rms(f[1], clean, all));
    }
    {   // denoise: closer to the clean picture, colour speckle gone, clean picture untouched
        std::mt19937 g(3); std::normal_distribution<float> N(0, 1);
        Image clean = scene(w, h, 0, {350, 200, 300}, 0, 1), i = clean, c = clean;
        for (int k = 0; k < w * h; k++) i.y()[k] = uint8_t(std::min(255.f, std::max(0.f, i.y()[k] + 8 * N(g))));
        for (size_t k = size_t(w) * h; k < i.d.size(); k++) i.d[k] = uint8_t(i.d[k] + 8 * N(g));
        auto chroma = [&](const Image &a) { double s = 0; for (size_t k = size_t(w) * h; k < a.d.size(); k++) { double d = double(a.d[k]) - clean.d[k]; s += d * d; } return std::sqrt(s / (a.d.size() / 3)); };
        double y0 = rms(i, clean, {0, 0, w, h}), c0 = chroma(i); printf("      measured grain %.1f\n", noiseLevel(i)); denoise(i, 1);
        CHECK(rms(i, clean, {0, 0, w, h}) < .75 * y0, "luma grain %.1f -> %.1f", y0, rms(i, clean, {0, 0, w, h}));
        CHECK(chroma(i) < .3 * c0, "colour speckle %.1f -> %.1f", c0, chroma(i));
        denoise(c, 1); CHECK(rms(c, clean, {0, 0, w, h}) < 2, "clean picture changes by %.2f", rms(c, clean, {0, 0, w, h}));
    }
    {   // full-size timing
        std::vector<Image> f; std::vector<const Image *> p;
        for (int i = 0; i < 4; i++) f.push_back(scene(4080, 3060, 3 * i, {900 + 60 * i, 900, 900}, 8, i + 1));
        for (auto &x : f) p.push_back(&x);
        auto now = [] { return std::chrono::duration<double>(std::chrono::steady_clock::now().time_since_epoch()).count(); };
        Image o, z; double t0 = now(); merge(p, 1, o); double t1 = now(); denoise(o, 1); double t15 = now(); finish(o, {.3f, .25f, .4f, .6f, .6f, 1.1f}); double t2 = now();
std::vector<float> m(64 * 64, 0), d(64 * 64, 1); for (int y = 18; y < 38; y++) for (int x = 15; x < 29; x++) m[y * 64 + x] = 1, d[y * 64 + x] = 4;
        bokeh(o, focusMap(o, {m.data(), 64, 0, 0, 1, 1}, {m.data(), 64, 0, 0, 1, 1}, d.data(), 64, 64), .014f, z); double t3 = now();
        printf("12MP here: merge 4 frames %.2fs, denoise %.2fs, finish %.2fs, blur %.2fs\n", t1 - t0, t15 - t1, t2 - t15, t3 - t2);
    }
    printf("%d failures\n", fails);
    return fails != 0;
}
