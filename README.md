# MyVideoRecorder

A native Android screen recorder and creator toolkit built with Kotlin and Jetpack Compose.

## Product direction

MyVideoRecorder combines a reliable screen recorder with creator-focused tools:
- A floating control bubble with pause, resume, stop, screenshot, microphone and voice controls.
- Voice Studio with real-time microphone effects and privacy-oriented voice presets.
- A recordings gallery and built-in editor.
- Optional facecam, screen annotation, soundboard and privacy editing tools.

The approved visual direction is a restrained charcoal interface with coral-to-violet accents. The app mark combines a recording ring with a play symbol.

## First implementation milestone

This commit establishes the Android project and the first Compose home screen. The recording button and feature tiles are currently UI placeholders; they do not start a recording yet.

## Planned technical stack

- Kotlin and Jetpack Compose
- Android MediaProjection for user-approved screen capture
- Foreground service for an active recording session
- MediaCodec / MediaMuxer for MP4 output
- MediaStore for saved recordings
- Audio processing pipeline for microphone effects
- Overlay controls using Android's supported overlay permission flow

## Platform and privacy requirements

- Every capture session must use Android's visible MediaProjection consent flow.
- Overlay access and microphone access must be requested transparently.
- Audio capture depends on Android version, device support and source-app capture policy.
- Voice effects are intended as creative effects and privacy assistance, not a guarantee of anonymity.

## Build setup

- Android Gradle Plugin: 8.13.2
- Kotlin: 2.2.21
- JDK: 17
- Minimum Android version: Android 8.0 (API 26)
- Compile SDK: 36
- Target SDK: 35

Open the project in Android Studio and allow Gradle sync to complete. A Gradle wrapper will be added with the first verified Android Studio build setup.
