# pCloud Photo Frame (prototype)

An Android proof of concept for a Galaxy Tab A11 that loads a pCloud folder,
shuffles its photos and videos, and displays one item at a time. It does not
download the whole folder; each photo is fetched when displayed and videos are
streamed from pCloud's transcoded video links.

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
   access in the browser, return to the app, and tap **Start slideshow**. The
   client ID field masks its contents, and **Start slideshow** is highlighted
   as the primary action.

The access token is encrypted using an Android Keystore key. Photos are
downloaded to a temporary cache file only while decoding and then removed.
While a slide is displayed, the app preloads at most one upcoming photo as a
screen-sized bitmap in memory. The app stays in landscape regardless of the
system auto-rotate setting or physical tablet rotation. Photos honor their
EXIF orientation and videos honor their encoded orientation. Portrait media
rotates 90 degrees counterclockwise within its own view to use the landscape
display; the app controls stay in place and media is not cropped.
The app runs a foreground service so it can detect when the tablet screen times
out or the power button is pressed once even when another app is in focus.
It wakes the tablet and immediately starts the slideshow using the saved pCloud
session and folder. On Android 14+, allow **Full screen notifications** for the
app when Android opens the permission settings page.
The screen stays awake while the slideshow is running. Photos display for 12
seconds; videos advance when playback completes. If a media item fails to load
or play, the app displays a 5-second countdown before skipping it. Use **Next**
to skip an item immediately, or use the device Back button/gesture to exit to
the app's pCloud setup screen. Press and hold the displayed media to pause;
release to resume. Photo time remaining and the fixed progress bar are
preserved while paused, and video playback pauses in place.
While media loads or video buffering occurs, a centered progress indicator is
shown. Photo download percentages appear when pCloud provides the file size;
otherwise the indicator remains indeterminate. Video percentages show the
buffered portion reported by Media3.
A subtle fixed bar at the top of the app shrinks as each item approaches its
next transition; it follows the photo timer or the video's playback position
and stays fixed while media is rotated.

## Prototype limitations

- The first implementation expects the selected folder to return recursive
  contents from pCloud's `listfolder` endpoint.
- Videos use pCloud's transcoded FLV links and Android Media3, requesting a
  4 Mbps video bitrate while leaving adaptive streaming enabled. Portrait and
  landscape video is fitted and centered. Source-video support still depends
  on pCloud being able to transcode that file; test representative `.mov` and
  `.mpg` files on the tablet before leaving the frame unattended.
- This prototype has no automatic relaunch, retry/backoff, playlist refresh,
  video timeout, or long-term kiosk controls yet.
- Keep the tablet on reliable Wi-Fi. Each replay may transfer the media again.

This checkout environment has no Java runtime or Android SDK, so the project
could not be built or installed here.
