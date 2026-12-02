# pCloud Photo Frame (prototype)

An Android proof of concept for a Galaxy Tab A11 that loads a pCloud folder,
shuffles its photos and videos, and displays one item at a time. It does not
download the whole folder; each photo is fetched when displayed and videos are
played from their temporary pCloud file links.

## Setup

1. Install Android Studio with JDK 17, Android SDK 35, and Gradle 8.9.
2. From this directory, generate the Gradle wrapper with
   `gradle wrapper --gradle-version 8.9`.
3. Register a pCloud API app and set its redirect URI to exactly
   `pcloudframe://oauth`. The app uses pCloud's native-app token flow; do not
   add an app secret to this Android project.
4. Open this directory in Android Studio, allow Gradle sync, then run the
   `app` configuration on the tablet.
5. Enter the registered app's client ID and the pCloud folder path beginning
   with `/`, for example `/Family Photos`. Tap **Connect pCloud**, approve
   access in the browser, return to the app, and tap **Start slideshow**.

The access token is encrypted using an Android Keystore key. Photos are
downloaded to a temporary cache file only while decoding and then removed.
The screen stays awake while the slideshow is running. Photos display for 12
seconds; videos advance when playback completes. Use **Next** to skip an item.

## Prototype limitations

- The first implementation expects the selected folder to return recursive
  contents from pCloud's `listfolder` endpoint.
- Video seeking and startup performance depend on pCloud's file server and the
  tablet's supported video codecs. Test representative videos before leaving
  the frame unattended.
- This prototype has no automatic relaunch, retry/backoff, playlist refresh,
  video timeout, or long-term kiosk controls yet.
- Keep the tablet on reliable Wi-Fi. Each replay may transfer the media again.

This checkout environment has no Java runtime or Android SDK, so the project
could not be built or installed here.
