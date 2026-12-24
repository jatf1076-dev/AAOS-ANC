# Hum Canceller for Bolt (Android Automotive OS)

A proof of concept that reduces the motor hum of a 2027 Chevrolet Bolt with
its own microphone and speakers. It is an app for Android Automotive OS
(AAOS) 10 and newer and does not install on phones or tablets. It isn't made
by or affiliated with Chevrolet.

The hum is a tone of about 2.61 Hz per mph, so near 200 Hz at 76 mph, with an
overtone at twice that. The overtone is strongest below about 20 kW. This was
measured in one car, on one drive, between 73 and 80 mph.

## How it works

- **`HumCanceller`** — finds the hum by listening, follows its pitch with a
  phase-locked loop, checks how the mic hears the speakers at each tone, and
  plays the opposite. Output may only build up gradually, so voices at the
  same pitch don't come back as an echo.
- **`PathCalibrator`** — measures the delay and response from speaker to mic
  with about three seconds of quiet noise at Start.
- **`CarSpeed` / `HumBand`** — use the car's speed to know where the hum
  should be. Without it, the app looks only between 185 and 216 Hz. Below
  45 mph it stays silent.
- **`AncAudioEngine`** — opens the mic and speaker and runs the loop. It goes
  silent if Android stops giving it sound from the mic.
- **`HumService`** — keeps this running while the car covers the screen.
  It stops after 20 minutes without a hum or movement.
- **`DriveLog`** — totals for the last drive, kept in memory only.
- **`mictest/`** — shows which microphone modes hear 200 and 400 Hz.

## Using it

1. Park somewhere quiet with the volume low. Press **Start** and wait for
   calibration.
2. To try it parked, play a 200 + 400 Hz tone from another device.
   **Pause** compares with and without.
3. **Sync** shifts the timing of each tone. The mic isn't at your ears, so
   the numbers on screen can get worse while it sounds better to you. A
   setting found with a phone may not suit the real hum, which comes from
   another place.
4. To try it on the road, start it while parked, then drive. Don't use the
   app while driving. Read the drive summary after parking.

## Results so far

- Parked in the car with a test tone from a phone (version 1.4), the app
  estimated 10–14 dB less low tone and 8–27 dB less overtone at the mic.
- In simulation with audio from one real drive and the speeds on its display,
  the low tone dropped 3–4 dB overall and 3–9 dB in a clean stretch, and the
  overtone 0–2 dB and 1–4 dB.
- Cancelling on the road has not been tested yet.

## What this can and can't do

- It cancels at the mic. Elsewhere, including at your ears, it can do less or
  make the hum louder, especially the overtone.
- The app's sound arrives a noticeable moment after what it heard, so it can
  only cancel steady tones, not wind, tire or other noise.
- Output is capped at 15% of full scale per tone. If audio keeps dropping
  out, the app stays silent.
- Factory systems use dedicated hardware wired to the mics and amplifier.

## Building it

Open the `car-anc-demo` folder in Android Studio, or in that folder, with JDK 17+ and the
Android SDK installed (`ANDROID_HOME` set) run `./gradlew assembleDebug`.
Tests: `./gradlew testDebugUnitTest`. One test uses a private recording and
is skipped unless `HUM_RECORDING` points to one.

### Release bundle for Google Play

Put `upload-keystore.jks` and `keystore.properties` in `car-anc-demo` (both are
ignored by Git), then run `./gradlew bundleRelease`. The bundle is written to
`app/build/outputs/bundle/release/`. Raise `versionCode` in
`app/build.gradle.kts` before each new upload.

## Further reading

- Kuo & Morgan, *Active Noise Control Systems* (Wiley, 1996).
