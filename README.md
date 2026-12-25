# MyVideoRecorder

Android screen recorder built with Kotlin and Jetpack Compose.

## Planned features

- Screen capture using Android MediaProjection.
- User-confirmed recording sessions.
- Foreground service with a persistent notification.
- Optional microphone audio.
- System audio when supported by the Android version and device.
- MP4 output saved to the device media library.
- A simple recordings gallery.

## Project setup

- Android Gradle Plugin: 8.13.2
- Kotlin: 2.2.21
- JDK: 17
- Minimum Android version: Android 8.0 (API 26)
- Compile SDK: 36

Open the repository in a recent Android Studio version and allow Gradle sync to finish.

## Development status

The initial Android project structure and Compose home screen are in place. Actual screen capture is the next implementation step.

**Privacy and platform behavior:** Android's system MediaProjection consent flow must remain visible to the user. The app will not attempt to bypass it.
