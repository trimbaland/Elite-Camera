# Elite Camera

An Android camera for photographing small children who will not stay still. Built around the Galaxy S24.

## How it differs from a stock camera

1. **Exposure is chosen for the moment.** The app measures how fast the subject crosses the picture. Movement gets
   the shutter speed that freezes it. A still subject indoors gets a longer exposure matched to the pulse of mains
   lighting, which means far less grain and no flicker bands.
2. **No shutter delay.** Ten full-size frames are always in memory. The shutter picks the sharpest one around the
   moment that was on screen when the finger moved.
3. **Grain is removed by merging, not smearing.** Neighbouring frames have lamp flicker evened out, are aligned and
   averaged. Areas that moved differently are left out, so there are no ghosts.
4. **Night mode turns itself on.** In low light the app gathers up to 12 frames around the press. The moon in the top
   bar shows when it is on, and a tap turns it off.
5. **Photos start from the raw sensor where the phone allows it.** Raw frames are aligned, merged and developed by
   the app itself. If the phone offers no raw, or the result does not match the ordinary picture, the ordinary
   frames are used instead.
6. **Depth of field from real depth.** On-device models find people, trace their outline down to the hair, and
   estimate how far away everything is. Blur grows with distance as in a lens, and bright points bloom into discs.
7. **Nothing to review.** Photos are finished in the background and go straight to the gallery. The untouched
   original is kept, so blur and colour can still be changed.

The app has no internet permission. The last 60 originals stay in app storage. Finished photos go to
`DCIM/Elite Camera`.

## Code

| Where | What |
|---|---|
| `app/src/main/cpp/core.cpp` | Sharpness, motion, flicker, frame merge, noise, colour, focus map, blur. No Android code. |
| `app/src/main/cpp/raw.cpp` | Raw frames to a finished picture: align, merge, noise, colour, local tone |
| `app/src/main/cpp/kit.h` | Helpers shared by the two |
| `Exposure.kt` | Shutter and ISO choice, night mode, light meter, frame choice. Pure logic. |
| `CameraEngine.kt` | Camera2 session, frame ring, focus on faces, presses and bursts |
| `Vision.kt` | The three on-device models |
| `Photos.kt` | Finishing, gallery, stored originals |
| `CameraScreen.kt`, `MainActivity.kt` | Screens |

## Build and test

Needs JDK 17 or newer, Android SDK 36, NDK 28.2.13676358 and CMake 3.31.6.

```
./gradlew :app:testDebugUnitTest :app:assembleDebug
cmake -S native-tests -B /tmp/nt && cmake --build /tmp/nt && /tmp/nt/core_test
```

`native-tests/preview.py` runs the real pipeline on any photo from a desktop. Screenshots of each screen are
written to `app/build/screens`; set `SAMPLE_PHOTO` to fill the viewfinder. For signed releases, put
`storeFile`, `storePassword`, `keyAlias` and `keyPassword` in `signing.properties` (never committed).

## Credits

All models run on the phone and are under the Apache License 2.0.

- People: MediaPipe SelfieMulticlass (256x256) by Google
- Outline: MODNet by Zhanghan Ke and others
- Depth: Depth Anything V2 Small by Lihe Yang and others
