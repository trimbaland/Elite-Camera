# Elite Camera

An Android camera for photographing small children who will not stay still. Built around the Galaxy S24.

## How it differs from a stock camera

1. **Shutter speed comes first.** The app sets exposure itself. It measures how fast the subject crosses the
   picture and picks the shutter speed that freezes it, usually 1/500 to 1/2000 s. ISO follows.
2. **No shutter delay.** Ten full-size frames (a third of a second) are always in memory. The shutter picks the
   sharpest one around the moment that was on screen when the finger moved.
3. **Noise is removed by merging, not smearing.** Up to six neighbouring frames are aligned and averaged.
   Areas that moved differently are left out, so there are no ghosts.
4. **Depth of field that follows the floor.** People are cut out by an on-device model. Blur grows with distance
   from the subject's feet, and bright points bloom into discs. The untouched original is kept, so blur and
   colour can be changed after the shot.

The app has no internet permission. The last 60 originals stay in app storage. Finished photos go to
`DCIM/Elite Camera`.

## Code

| Where | What |
|---|---|
| `app/src/main/cpp/core.cpp` | Sharpness, motion, frame merge, colour, mask refinement, blur. No Android code. |
| `Exposure.kt` | Shutter and ISO choice, light meter, frame choice. Pure logic. |
| `CameraEngine.kt` | Camera2 session, frame ring, focus on faces, presses and bursts |
| `Photos.kt` | Person mask, rendering, gallery, stored originals |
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

Person model: MediaPipe SelfieMulticlass (256x256) by Google.
