// Develops the sensor's own data instead of the phone's finished frames.
#pragma once
#include "core.h"

namespace elite {

/** How to read a sensor frame and turn it into colour. Everything comes from the camera with each shot. */
struct RawFormat {
    int w = 0, h = 0;
    int cfa = 0;             // 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR
    float black[4] = {};     // in the order of the 2x2 pattern
    float white = 1023;
    float gain[4] = {1, 1, 1, 1};  // white balance: red, green on red rows, green on blue rows, blue
    float ccm[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    std::vector<float> shade;  // lens shading gains, 4 per cell in the order of gain; empty for none
    int sw = 0, sh = 0;
};

struct Developed {
    Image image;
    float gain = 1;     // brightness added, beyond white balance
    float merged = 1;   // average number of frames behind each pixel
    float noise = 0;    // grain in a mid grey of one frame, 0..1
};

/**
 * Aligns and merges tightly packed Bayer frames around frames[ref], removes the remaining grain and renders
 * the result. night allows a longer lift of dark scenes.
 */
Developed develop(const std::vector<const uint16_t *> &frames, int ref, const RawFormat &f, bool night);

}  // namespace elite
