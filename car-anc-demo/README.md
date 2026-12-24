# Hum Canceller for Bolt (Android Automotive OS)

A prototype of **active noise cancellation** for Android Automotive OS (AAOS)
10 and newer. It does not install on phones or tablets. It is built
around the same core idea real automotive systems use for engine noise:
lock onto the engine's rotation and cancel its dominant tone (and a few
harmonics) with an adaptive filter, using one microphone near the listener.

Read **"What this can and can't do"** below before you rely on this for
anything — it's an honest, correct implementation of the algorithm, not a
replacement for a car's factory ANC hardware.

## How it works

- **`HumCanceller`** — the default mode. Finds a hum of 185–216 Hz and its
  overtone by listening, follows the pitch with a phase-locked loop, checks
  how the mic hears the speakers at each tone, and plays the opposite. In
  simulation with audio from one real drive, it lowered the low tone by 2–6 dB
  and the overtone by 2–6 dB in a clean stretch, and less with other sounds
  present. Parked in a 2027 Chevrolet Bolt, with a test tone from a phone, the
  app estimated 10–14 dB less low tone and 8–27 dB less overtone at the mic.
  Cancelling is only for the mic's position; elsewhere it may differ.
- **`OrderCanceller` / `EngineOrderCanceller`** — the actual DSP. For each
  engine order (fundamental + a couple of harmonics), it synthesizes a
  sine/cosine reference locked to a crankshaft-phase accumulator (driven by
  RPM), and adapts two weights per order with the Filtered-x LMS (FxLMS)
  algorithm so that playing them back through the speaker cancels that tone
  at the error microphone.
- **`EngineRpmSource`** — where RPM comes from. `CarApiRpmSource` reads it
  from the vehicle when it is allowed to, and otherwise uses
  `SimulatedRpmSource`, the on-screen slider. See the permission note below.
- **`AncAudioEngine`** — the audio plumbing: opens the mic (`AudioRecord`)
  and speaker (`AudioTrack`) in Android's low-latency mode at the device's
  native sample rate, and feeds one sample at a time through the canceller.
- **`MainActivity`** — start/stop, mic permission request, RPM slider, and
  a live readout of the error-mic level.

## Building it

1. In Android Studio: **File → Open**, and choose this `car-anc-demo`
   folder (not the repository root).
2. Let Gradle sync, and install Android SDK 35 if it offers to.
3. In **Device Manager**, create an **Automotive** virtual device and run
   the app on it, or use AAOS hardware that you have developer access to.
   To give the emulator a microphone, turn on host audio input under
   **Extended controls → Microphone**.

Or from a terminal, with JDK 17+ and the Android SDK installed
(`ANDROID_HOME` set): `./gradlew assembleDebug`. The APK is written to
`app/build/outputs/apk/debug/`.

The debug build has been checked to compile; it has not been tested on a
device.

### Release bundle for Google Play

Put `upload-keystore.jks` and `keystore.properties` in this folder (both are
ignored by Git), then run `./gradlew bundleRelease`. The bundle is written to
`app/build/outputs/bundle/release/`. Raise `versionCode` in
`app/build.gradle.kts` before each new upload.

## Trying it out

For the hum: press **Start** in a quiet, parked car, wait for calibration,
then play a 200 + 400 Hz tone from another device. **Pause** compares with
and without.

For engine RPM, turn on **Use engine RPM**. Start with the volume low. With the room quiet, press **Start**, grant the
microphone permission, and wait for calibration to finish. Then play a
steady tone from a *different* device and set the RPM slider to match: with
the default 4 cylinders, frequency in Hz is RPM / 30, so 6000 RPM is
200 Hz. The match has to be within a few RPM. Small speakers can't reproduce very
low tones, so 200 Hz is a better first test than an 800 RPM idle (27 Hz).

The algorithm is covered by simulation tests (`./gradlew
testDebugUnitTest`).

`engineCylinders` defaults to 4
in `AncAudioEngine`'s constructor; pass 8 there to model a GM 6.2L V8 like
the one in a Tahoe, Suburban, Yukon, or Escalade, or 6 for a V6.

While the car is moving, AAOS covers apps like this one that aren't
approved for use while driving. The app stops cancelling when that happens.

## Real vehicle RPM

`CarApiRpmSource` uses the car library that ships with the Android SDK, so
there is nothing extra to install. Electric vehicles have no engine speed to
report. On other vehicles:

**`VehiclePropertyIds.ENGINE_RPM` requires the *signature* permission
`android.car.permission.CAR_ENGINE_DETAILED`.** Android only grants
signature permissions to apps signed with the vehicle platform's own
certificate, or preinstalled as a privileged system app. A regular app
installed by a driver cannot get this permission on a real, production
car — only an OEM, or you, on hardware/an emulator you control the signing
for. That's not a bug in the code; it's Android Automotive deliberately
keeping powertrain data away from third-party apps.

## What this can and can't do

Being upfront about this matters more than the code does:

- **The microphones are usually not reachable at all.** On most production
  vehicles, the cabin microphones used for ANC are wired directly into the
  amplifier/DSP hardware — not exposed through Android's audio APIs to any
  app, privileged or not. So on someone else's car, this app likely has no
  microphone to read from in the first place, regardless of permissions.
- **Latency.** Real feedforward ANC needs the anti-noise to reach the
  error microphone within a fraction of a millisecond of the real noise,
  so the two cancel in phase. Android's audio stack, even in low-latency
  mode, typically has several to some tens of milliseconds of round-trip
  latency on ordinary hardware. That's workable for a slow-moving engine
  tone (why this demo targets exactly that), but generally isn't fast
  enough for broadband road and wind noise — which is why there's no
  wideband/road-noise mode here.
- **The secondary path is measured once, at Start.** The app plays about
  three seconds of quiet noise and works out the delay and response from
  speaker to mic, then keeps the same audio streams open. Moving the device
  or changing the audio route afterwards makes that measurement wrong, so
  stop and start again. If calibration fails, or audio keeps dropping out,
  the app stays silent. Output is capped at 30% of full scale.
- **This is why real vehicles use dedicated DSP hardware, not an app** —
  wired directly to the mics and amplifier with guaranteed, consistent,
  sub-millisecond timing, which no general-purpose OS (Android included)
  guarantees for a downloadable application.

None of that makes this pointless — it's an implementation of the
algorithm that cancels a steady tone in simulation, and a solid base if you're experimenting with your own
speaker/mic hardware (e.g. a USB audio interface with a real reference and
error mic) rather than a phone's single built-in mic.

## Further reading

- Kuo & Morgan, *Active Noise Control Systems* (Wiley, 1996) — the FxLMS
  and synthesized-reference algorithms this is built on.
- `source.android.com/docs/core/audio/latency` — Android's own guidance on
  audio latency and why Oboe/native audio beats Java `AudioTrack` for the
  lowest possible latency, if you want to push this further.
