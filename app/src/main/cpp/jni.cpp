#include <android/bitmap.h>
#include <jni.h>
#include <algorithm>
#include <cstring>
#include "core.h"
#include "raw.h"

using namespace elite;
static Image *img(jlong h) { return reinterpret_cast<Image *>(h); }
static jlong handle(Image *i) { return reinterpret_cast<jlong>(i); }
template <class T = uint8_t> static T *buf(JNIEnv *e, jobject b) { return static_cast<T *>(e->GetDirectBufferAddress(b)); }
#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_trimbaland_elitecamera_Native_##name

FN(jlong, pack)(JNIEnv *e, jobject, jobject y, jint ys, jobject u, jobject v, jint cs, jint ps, jint w, jint h) {
    auto *o = new Image(w & ~7, h & ~7);
    packYuv(buf(e, y), ys, buf(e, u), buf(e, v), cs, ps, *o);
    return handle(o);
}
FN(void, free)(JNIEnv *, jobject, jlong h) { delete img(h); }
FN(jint, width)(JNIEnv *, jobject, jlong h) { return img(h)->w; }
FN(jint, height)(JNIEnv *, jobject, jlong h) { return img(h)->h; }

FN(jfloat, sharpness)(JNIEnv *e, jobject, jobject y, jint s, jint w, jint h, jint l, jint t, jint r, jint b) {
    return sharpness(buf(e, y), s, w, h, {l, t, r, b});
}
FN(void, smallLuma)(JNIEnv *e, jobject, jobject y, jint s, jint w, jint h, jobject out, jint sw, jint sh) {
    smallLuma(buf(e, y), s, w, h, buf(e, out), sw, sh);
}
FN(jfloat, motion)(JNIEnv *e, jobject, jobject a, jobject b, jint w, jint h, jint l, jint t, jint r, jint bt) {
    return motion(buf(e, a), buf(e, b), w, h, {l, t, r, bt});
}
FN(jlong, merge)(JNIEnv *e, jobject, jlongArray hs, jint ref) {
    jsize n = e->GetArrayLength(hs);
    std::vector<jlong> h(n);
    e->GetLongArrayRegion(hs, 0, n, h.data());
    std::vector<const Image *> f;
    for (jlong x : h) f.push_back(img(x));
    auto *o = new Image();
    merge(f, ref, *o);
    return handle(o);
}
FN(void, finish)(JNIEnv *, jobject, jlong h, jfloat sh, jfloat co, jfloat vi, jfloat se, jfloat ne, jfloat br) {
    finish(*img(h), {sh, co, vi, se, ne, br});
}
FN(void, denoise)(JNIEnv *, jobject, jlong h, jfloat s) { denoise(*img(h), s); }
FN(jfloat, deflicker)(JNIEnv *e, jobject, jlongArray hs) {
    std::vector<jlong> h(e->GetArrayLength(hs));
    e->GetLongArrayRegion(hs, 0, jsize(h.size()), h.data());
    std::vector<Image *> f;
    for (jlong x : h) f.push_back(img(x));
    return deflicker(f);
}
struct RawFrame { int w, h; std::vector<uint16_t> d; };
FN(jlong, packRaw)(JNIEnv *e, jobject, jobject b, jint stride, jint w, jint h) {
    w &= ~1, h &= ~1;
    if (e->GetDirectBufferCapacity(b) < jlong(stride) * (h - 1) + w * 2) return 0;
    auto *o = new RawFrame{w, h, std::vector<uint16_t>(size_t(w) * h)};
    const uint8_t *p = buf(e, b);
    for (int y = 0; y < h; y++) std::memcpy(&o->d[size_t(y) * w], p + size_t(y) * stride, size_t(w) * 2);
    return reinterpret_cast<jlong>(o);
}
FN(void, freeRaw)(JNIEnv *, jobject, jlong h) { delete reinterpret_cast<RawFrame *>(h); }
/** k: pattern, black x4, white, white balance x4, colour matrix x9, night. info receives gain, frames merged and grain. */
FN(jlong, develop)(JNIEnv *e, jobject, jlongArray hs, jfloatArray k, jfloatArray shade, jint sw, jint sh, jfloatArray info) {
    std::vector<jlong> h(e->GetArrayLength(hs));
    e->GetLongArrayRegion(hs, 0, jsize(h.size()), h.data());
    std::vector<const uint16_t *> p;
    RawFormat f;
    f.w = reinterpret_cast<RawFrame *>(h[0])->w, f.h = reinterpret_cast<RawFrame *>(h[0])->h;
    for (jlong x : h) {
        auto *r = reinterpret_cast<RawFrame *>(x);
        if (r->w == f.w && r->h == f.h) p.push_back(r->d.data());
    }
    float v[20];
    e->GetFloatArrayRegion(k, 0, 20, v);
    f.cfa = int(v[0]), f.white = v[5];
    std::copy(v + 1, v + 5, f.black);
    std::copy(v + 6, v + 10, f.gain);
    std::copy(v + 10, v + 19, f.ccm);
    if (shade && sw > 1 && sh > 1 && e->GetArrayLength(shade) == sw * sh * 4) {
        f.sw = sw, f.sh = sh;
        f.shade.resize(size_t(sw) * sh * 4);
        e->GetFloatArrayRegion(shade, 0, jsize(f.shade.size()), f.shade.data());
    }
    Developed d = develop(p, 0, f, v[19] > 0);
    const float r[3] = {d.gain, d.merged, d.noise};
    e->SetFloatArrayRegion(info, 0, 3, r);
    return handle(new Image(std::move(d.image)));
}
FN(jfloat, mismatch)(JNIEnv *, jobject, jlong a, jlong b) { return mismatch(*img(a), *img(b)); }
/** Fills an RGBA_8888 bitmap with a quick, plain copy of a camera frame. */
FN(void, quick)(JNIEnv *e, jobject, jobject yb, jint ys, jobject ub, jobject vb, jint cs, jint ps, jint w, jint h, jobject bmp) {
    AndroidBitmapInfo f;
    void *p;
    if (AndroidBitmap_getInfo(e, bmp, &f) || f.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || AndroidBitmap_lockPixels(e, bmp, &p)) return;
    const uint8_t *Y = buf(e, yb), *U = buf(e, ub), *V = buf(e, vb);
    auto c = [](float v) { return uint8_t(std::clamp(v + .5f, 0.f, 255.f)); };
    for (int y = 0; y < int(f.height); y++) {
        const int sy = int((y + .5f) * h / f.height);
        uint8_t *o = static_cast<uint8_t *>(p) + size_t(y) * f.stride;
        for (int x = 0; x < int(f.width); x++, o += 4) {
            const int sx = int((x + .5f) * w / f.width);
            const size_t i = size_t(sy / 2) * cs + size_t(sx / 2) * ps;
            const float l = Y[size_t(sy) * ys + sx], v = V[i] - 128.f, u = U[i] - 128.f;
            o[0] = c(l + 1.402f * v), o[1] = c(l - .344f * u - .714f * v), o[2] = c(l + 1.772f * u), o[3] = 255;
        }
    }
    AndroidBitmap_unlockPixels(e, bmp);
}
FN(jlong, rotate)(JNIEnv *, jobject, jlong h, jint degrees) { return handle(new Image(rotated(*img(h), degrees))); }

/** Result: grid width and height as 32-bit numbers, then sharpness mask and defocus as bytes. */
FN(jbyteArray, focus)(JNIEnv *e, jobject, jlong h, jobject people, jint pn, jobject matte, jint mn, jfloatArray crop, jobject depth, jint dw, jint dh) {
    float c[4];
    e->GetFloatArrayRegion(crop, 0, 4, c);
    Patch all{buf<float>(e, people), pn, 0, 0, 1, 1}, fine{buf<float>(e, matte), mn, c[0], c[1], c[2], c[3]};
    Focus f = focusMap(*img(h), all, fine, depth ? buf<float>(e, depth) : nullptr, dw, dh);
    const size_t N = f.mask.size();
    std::vector<uint8_t> o(8 + 2 * N);
    std::memcpy(o.data(), &f.w, 4), std::memcpy(o.data() + 4, &f.h, 4);
    for (size_t i = 0; i < N; i++) {
        o[8 + i] = uint8_t(f.mask[i] * 255 + .5f);
        o[8 + N + i] = uint8_t(f.defocus[i] * 255 + .5f);
    }
    auto r = e->NewByteArray(jsize(o.size()));
    if (r) e->SetByteArrayRegion(r, 0, jsize(o.size()), reinterpret_cast<const jbyte *>(o.data()));
    return r;
}
/** Returns 0 if the focus data is damaged. */
FN(jlong, bokeh)(JNIEnv *e, jobject, jlong h, jbyteArray focus, jfloat radius) {
    std::vector<uint8_t> d(e->GetArrayLength(focus));
    e->GetByteArrayRegion(focus, 0, jsize(d.size()), reinterpret_cast<jbyte *>(d.data()));
    Focus f;
    if (d.size() < 8) return 0;
    std::memcpy(&f.w, d.data(), 4), std::memcpy(&f.h, d.data() + 4, 4);
    if (f.w < 2 || f.h < 2 || f.w > 20000 || f.h > 20000 || d.size() != 8 + 2 * size_t(f.w) * f.h) return 0;
    const size_t N = size_t(f.w) * f.h;
    f.mask.resize(N), f.defocus.resize(N);
    for (size_t i = 0; i < N; i++) f.mask[i] = d[8 + i] / 255.f, f.defocus[i] = d[8 + N + i] / 255.f;
    auto *o = new Image();
    bokeh(*img(h), f, radius, *o);
    return handle(o);
}
FN(void, toNv21)(JNIEnv *e, jobject, jlong h, jbyteArray out) {
    e->SetByteArrayRegion(out, 0, jsize(img(h)->d.size()), reinterpret_cast<const jbyte *>(img(h)->d.data()));
}

/**
 * Fills a network's input with an nw x nh RGB copy of part of the picture (crop: left, top, right, bottom in 0..1).
 * Colours are (value - mean) / std; planar puts all reds first, then greens, then blues.
 */
FN(void, netInput)(JNIEnv *e, jobject, jlong h, jobject out, jint nw, jint nh, jfloatArray crop, jfloatArray mean, jfloatArray std, jboolean planar) {
    const Image &i = *img(h);
    float *o = buf<float>(e, out), k[4], m[3], s[3];
    e->GetFloatArrayRegion(crop, 0, 4, k);
    e->GetFloatArrayRegion(mean, 0, 3, m);
    e->GetFloatArrayRegion(std, 0, 3, s);
    const int sw = int((k[2] - k[0]) * i.w / nw), sh = int((k[3] - k[1]) * i.h / nh);
    const size_t N = size_t(nw) * nh;
    for (int y = 0; y < nh; y++)
        for (int x = 0; x < nw; x++) {
            float sx = k[0] + (k[2] - k[0]) * (x + .5f) / nw, sy = k[1] + (k[3] - k[1]) * (y + .5f) / nh;
            int x0 = std::clamp(int(sx * i.w) - sw / 2, 0, i.w - sw - 1), y0 = std::clamp(int(sy * i.h) - sh / 2, 0, i.h - sh - 1);
            float Y = 0, V = 0, U = 0;
            int c = 0;
            for (int b = 0; b <= sh; b += 2)
                for (int a = 0; a <= sw; a += 2, c++) {
                    Y += i.y()[size_t(y0 + b) * i.w + x0 + a];
                    const uint8_t *q = i.vu() + size_t((y0 + b) / 2) * i.w + ((x0 + a) & ~1);
                    V += q[0];
                    U += q[1];
                }
            Y /= c, V = V / c - 128, U = U / c - 128;
            const float px[3] = {Y + 1.402f * V, Y - .344f * U - .714f * V, Y + 1.772f * U};
            const size_t at = size_t(y) * nw + x;
            for (int j = 0; j < 3; j++) o[planar ? j * N + at : 3 * at + j] = (std::clamp(px[j] / 255, 0.f, 1.f) - m[j]) / s[j];
        }
}

/** Reads an RGBA_8888 bitmap, cropping to multiples of 8. */
FN(jlong, fromBitmap)(JNIEnv *e, jobject, jobject bmp) {
    AndroidBitmapInfo f;
    void *p;
    if (AndroidBitmap_getInfo(e, bmp, &f) || f.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || AndroidBitmap_lockPixels(e, bmp, &p)) return 0;
    auto *o = new Image(int(f.width) & ~7, int(f.height) & ~7);
    auto c = [](float v) { return uint8_t(std::clamp(v + .5f, 0.f, 255.f)); };
    for (int y = 0; y < o->h; y += 2)
        for (int x = 0; x < o->w; x += 2) {
            float r = 0, g = 0, b = 0;
            for (int j = 0; j < 2; j++)
                for (int k = 0; k < 2; k++) {
                    const uint8_t *q = static_cast<uint8_t *>(p) + size_t(y + j) * f.stride + 4 * (x + k);
                    o->y()[size_t(y + j) * o->w + x + k] = c(.299f * q[0] + .587f * q[1] + .114f * q[2]);
                    r += q[0], g += q[1], b += q[2];
                }
            uint8_t *q = o->vu() + size_t(y / 2) * o->w + x;
            q[0] = c((.5f * r - .4187f * g - .0813f * b) / 4 + 128);
            q[1] = c((-.1687f * r - .3313f * g + .5f * b) / 4 + 128);
        }
    AndroidBitmap_unlockPixels(e, bmp);
    return handle(o);
}
FN(void, toBitmap)(JNIEnv *e, jobject, jlong h, jobject bmp) {
    const Image &i = *img(h);
    AndroidBitmapInfo f;
    void *p;
    if (AndroidBitmap_getInfo(e, bmp, &f) || int(f.width) != i.w || int(f.height) != i.h || AndroidBitmap_lockPixels(e, bmp, &p)) return;
    auto c = [](float v) { return uint8_t(std::clamp(v + .5f, 0.f, 255.f)); };
    for (int y = 0; y < i.h; y++) {
        uint8_t *o = static_cast<uint8_t *>(p) + size_t(y) * f.stride;
        for (int x = 0; x < i.w; x++, o += 4) {
            const uint8_t *q = i.vu() + size_t(y / 2) * i.w + (x & ~1);
            float Y = i.y()[size_t(y) * i.w + x], V = q[0] - 128.f, U = q[1] - 128.f;
            o[0] = c(Y + 1.402f * V), o[1] = c(Y - .344f * U - .714f * V), o[2] = c(Y + 1.772f * U), o[3] = 255;
        }
    }
    AndroidBitmap_unlockPixels(e, bmp);
}
