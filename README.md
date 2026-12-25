# NSSC System

**Samsung Seamless Codec for eligible Android system playback — without root.**

NSSC System captures eligible playback from other Android apps using Android's Audio Playback Capture API, then feeds the captured PCM directly into the existing NSSC SSC encoder and external USB HCI / BTstack transmitter.

## What it does

- Captures eligible media and game playback from Android apps after the user grants the system screen-capture permission.
- Feeds captured PCM into NSSC's existing SSC encoder without an intermediate AAC/MP3/Opus encode.
- Transmits Samsung Seamless Codec over the external USB Bluetooth HCI adapter using the bundled BTstack host.
- Reuses the established SSC modes, bitrate settings, DSP and Bluetooth transport implementation.
- Keeps NSSC Player's local-file player available as a separate screen.

## Important limitations

This is **PCM capture, not bit-perfect system loopback**. Android may mix, resample, or otherwise process audio before capture. The capture path requests 32-bit float PCM to avoid an unnecessary 16-bit reduction, and falls back to PCM16 if the device cannot provide float playback capture. SSC itself remains a lossy codec. Playback capture duplicates eligible audio; it does not replace Android's normal output route, so the phone's existing speaker or Bluetooth output may continue playing at the same time.

Android only exposes eligible playback. Applications can opt out of capture, and protected content or some system sounds may not be captured. This is not a replacement for Android's native Bluetooth output for every possible sound.

System playback capture requires Android 10 (API 29) or newer, the Android audio-record permission, and user approval through the system capture prompt. The audio-record permission is an Android API prerequisite; NSSC captures eligible app playback, not microphone input. The app also requires the external USB Bluetooth HCI adapter supported by NSSC Player. Root and Shizuku are not required.

## Getting started

1. Connect the supported USB Bluetooth HCI adapter.
2. Open NSSC System and wait for BTstack to initialise.
3. Scan for headphones and connect to your Galaxy Buds.
4. Select an SSC output mode.
5. Press **Start system audio** and approve Android's screen-capture prompt.
6. Play audio in another app that allows playback capture.

The foreground notification indicates when capture is active. Press **Stop system audio** to end capture.

## Architecture

`AudioPlaybackCaptureConfiguration` → `AudioRecord` PCM → `SystemAudioPcmSource` → existing `BtstackBackend` → SSC encoder → USB HCI adapter → A2DP/SSC receiver.

The system capture source implements the same `A2dpSource.PcmSource` interface used by the local player, so the encoder and transport do not need a separate implementation.

## Build

The Android project is under `android/`. CI uses JDK 17, Gradle 8.13, Android SDK 36, NDK 27.2 and CMake 3.22.1.

## Credits and licensing

NSSC System reuses the NSSC Player codebase. See [LICENSE](LICENSE), [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md), and the individual third-party licence files for details.
