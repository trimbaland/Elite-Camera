#include <android/bitmap.h>
#include <jni.h>
#include <algorithm>
#include <cstring>
#include "core.h"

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
FN(void, finish)(JNIEnv *, jobject, jlong h, jfloat sh, jfloat co, jfloat vi, jfloat wa, jfloat se, jfloat nr) {
    finish(*img(h), {sh, co, vi, wa, se, nr});
}
FN(jlong, bokeh)(JNIEnv *e, jobject, jlong h, jobject mask, jint mw, jint mh, jfloat strength, jint down) {
    auto *o = new Image();
    bokeh(*img(h), refineMask(*img(h), buf<float>(e, mask), mw, mh), strength, down, *o);
    return handle(o);
}
FN(void, toNv21)(JNIEnv *e, jobject, jlong h, jbyteArray out) {
    e->SetByteArrayRegion(out, 0, jsize(img(h)->d.size()), reinterpret_cast<const jbyte *>(img(h)->d.data()));
}

/** Upright n x n RGB floats 0..1 for the person finder. rot is the clockwise turn that makes the frame upright. */
FN(void, segInput)(JNIEnv *e, jobject, jlong h, jint rot, jobject out, jint n) {
    const Image &i = *img(h);
    float *o = buf<float>(e, out);
    const int sw = i.w / n, sh = i.h / n;
    for (int y = 0; y < n; y++)
        for (int x = 0; x < n; x++) {
            float ux = (x + .5f) / n, uy = (y + .5f) / n, sx = ux, sy = uy;
            if (rot == 90) sx = uy, sy = 1 - ux;
            if (rot == 180) sx = 1 - ux, sy = 1 - uy;
            if (rot == 270) sx = 1 - uy, sy = ux;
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
            *o++ = std::clamp((Y + 1.402f * V) / 255, 0.f, 1.f);
            *o++ = std::clamp((Y - .344f * U - .714f * V) / 255, 0.f, 1.f);
            *o++ = std::clamp((Y + 1.772f * U) / 255, 0.f, 1.f);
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
