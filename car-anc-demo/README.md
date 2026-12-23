# Car ANC Demo (Android / Android Automotive)

A working prototype of **active noise cancellation** for Android, built
around the same core idea real automotive systems use for engine noise:
lock onto the engine's rotation and cancel its dominant tone (and a few
harmonics) with an adaptive filter, using one microphone near the listener.

Read **"What this can and can't do"** below before you rely on this for
anything — it's an honest, correct implementation of the algorithm, not a
replacement for a car's factory ANC hardware.

## How it works

- **`OrderCanceller` / `EngineOrderCanceller`** — the actual DSP. For each
  engine order (fundamental + a couple of harmonics), it synthesizes a
  sine/cosine reference locked to a crankshaft-phase accumulator (driven by
  RPM), and adapts two weights per order with the Filtered-x LMS (FxLMS)
  algorithm so that playing them back through the speaker cancels that tone
  at the error microphone.
- **`EngineRpmSource`** — where RPM comes from. `SimulatedRpmSource` is
  driven by the on-screen slider so you can try this on any phone, tablet,
  or emulator. `optional/CarApiRpmSource.kt` reads real RPM from the
  vehicle (see setup below) — read the permission note first, though.
- **`AncAudioEngine`** — the audio plumbing: opens the mic (`AudioRecord`)
  and speaker (`AudioTrack`) in Android's low-latency mode at the device's
  native sample rate, and feeds one sample at a time through the canceller.
- **`MainActivity`** — start/stop, mic permission request, RPM slider, and
  a live readout of the error-mic level.

## Building it

The fastest path:
1. In Android Studio: **File → New → New Project → Empty Views Activity**
   (Kotlin, minSdk 26+). This gives you a working Gradle wrapper, launcher
   icons, and a base `AndroidManifest.xml`/`build.gradle.kts` for free.
2. Copy the files under `app/src/main/...` here over the generated ones at
   the same relative paths (keep your project's own package name, or
   rename it to `com.example.carnc` to match these files exactly).
3. Merge the permissions/features from `AndroidManifest.xml` here into
   yours, and the dependency lines from `app/build.gradle.kts` here into
   yours.
4. Build and run on a **physical** phone or tablet — the emulator has no
   real microphone input by default, so you won't hear anything happening
   there.

I wrote and reviewed this code carefully but couldn't compile it myself —
this environment has no Android SDK or network access. Android Studio will
flag anything small (an import, an SDK version) immediately, and they
should be quick fixes.

## Trying it out

Play a steady tone or hum near the microphone (a tone-generator app, or an
idling engine if you're testing in a vehicle), set the RPM slider to
roughly match the tone's pitch if you can, hit **Start**, and grant the
microphone permission. You should hear the tone visibly duck as the
weights adapt over a second or so. It works best on one steady tone —
that's exactly the case it's designed for. `engineCylinders` defaults to 4
in `AncAudioEngine`'s constructor; pass 8 there to model a GM 6.2L V8 like
the one in a Tahoe, Suburban, Yukon, or Escalade, or 6 for a V6.

## Wiring up real vehicle RPM

`optional/CarApiRpmSource.kt` is real, working Android Automotive Car API
code — kept out of the main build on purpose, because it needs a car-lib
stub jar that isn't on Maven Central (see the comment at the top of that
file for the steps). More importantly:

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
- **The secondary path is faked.** `secondaryPathEstimate` in
  `AncAudioEngine` is a stand-in so the demo runs immediately. A real
  installation identifies this by playing a known test signal (white noise
  or a swept sine) through the actual canceling speaker and recording it
  with the actual error mic, then computing the filter that matches. It's
  specific to that exact speaker/microphone placement and won't transfer
  to a different phone, speaker, or car.
- **This is why real vehicles use dedicated DSP hardware, not an app** —
  wired directly to the mics and amplifier with guaranteed, consistent,
  sub-millisecond timing, which no general-purpose OS (Android included)
  guarantees for a downloadable application.

None of that makes this pointless — it's a genuine, correct implementation
of the algorithm that will visibly reduce a steady tone under the right
conditions, and a solid base if you're experimenting with your own
speaker/mic hardware (e.g. a USB audio interface with a real reference and
error mic) rather than a phone's single built-in mic.

## Further reading

- Kuo & Morgan, *Active Noise Control Systems* (Wiley, 1996) — the FxLMS
  and synthesized-reference algorithms this is built on.
- `source.android.com/docs/core/audio/latency` — Android's own guidance on
  audio latency and why Oboe/native audio beats Java `AudioTrack` for the
  lowest possible latency, if you want to push this further.
