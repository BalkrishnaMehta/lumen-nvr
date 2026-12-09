# Lumen NVR for Android and Android TV

A native Kotlin version of the Lumen NVR desktop viewer, built with Jetpack Compose and Media3 (ExoPlayer RTSP). The same APK runs on phones, tablets, and Android TV / Google TV. The app runs in landscape on every device. On a TV it appears in the home-screen launcher with its own banner, and every screen works with the remote.

## What it does

- **Devices**: ONVIF WS-Discovery scan, plus Dahua LAN/IP (serial and channel count over CGI with HTTP digest), ONVIF (profiles and stream URIs, with HTTP digest or WS-UsernameToken), and Direct RTSP. Passwords are encrypted with a key in the Android Keystore.
- **Live**: 1, 2, 4, 6, or 8 cameras per page, edge to edge, with controls that float over the video and fade out (tap or press any remote key to bring them back). Only the feeds you can see are open. Full-screen view, per-camera audio, PNG snapshots, MP4 recording, and Dahua HD/SD switch. Long-press a tile and drag it onto another to reorder (on a TV, use the move buttons).
- **Playback**: Dahua archive with a day picker and a 24 h / 1 h / 10 min timeline built from `mediaFileFind.cgi`. One speed button steps through 0.5×, 1×, 2×, 4×, and 8× for both archive and local recordings, and the archive has an HD/SD switch. Drag on the timeline to scrub; the cursor grows and turns green while your finger is down.

Snapshots go to `Pictures/Lumen NVR` and recordings to `Movies/Lumen NVR`. Recording copies the camera's H.264/H.265 stream into the MP4 without re-encoding. Unmute a camera before pressing Record to include its AAC audio.

## Remote control

| Button | Live | Playback |
|---|---|---|
| D-pad | Move between cameras (across pages, like the desktop arrow keys); past the top or bottom row it moves into the controls | Move the timeline cursor; Up/Down reach the buttons |
| OK / Enter | Full screen / back to grid | Play from the cursor |
| Back | Leave full screen, then exit | Return to Live |
| Channel ▲▼ / Page ▲▼ / ⏮ ⏭ | Previous / next page (previous / next camera in full screen) | Next / previous day |
| 1–9 | Select that camera on the page | — |
| ⏯ Play/Pause | Full screen toggle | Pause / resume |
| ⏪ ⏩ | Open Playback | Step back / forward by the zoom step (10 s for local clips) |
| ⏺ Record / Red | Start / stop recording | Record the archive |
| Green / Camera | Snapshot | Snapshot |
| Yellow | HD ↔ SD | Change speed |
| Blue / Guide / DVR | Playback | Back to Live |
| Mute | Camera audio on/off | Playback audio on/off |
| Settings | Devices | Devices |

Keyboard shortcuts on Live and Playback: `F` full screen, `M` mute, `S` snapshot, `R` record, `Q` quality, `P` playback, `Space`/`K` pause, `J`/`L` step back/forward. Phones also support swiping between pages, double-tapping for full screen, swiping between cameras in full screen, and tap or drag on the timeline.

## Build

You need JDK 17 or newer and the Android SDK (platform 36). Gradle is fetched by the wrapper.

```powershell
cd android
.\gradlew.bat assembleDebug          # app\build\outputs\apk\debug\app-debug.apk
.\gradlew.bat testDebugUnitTest      # JVM tests: digest auth, ONVIF/Dahua parsing, grid navigation
```

The release build (`assembleRelease`) is signed with the debug key so it installs for testing. Set up your own signing config before distributing it.

## Install on an Android TV

Turn on **Developer options → Network debugging** (or USB debugging) on the TV, then:

```powershell
adb connect <tv-ip>:5555
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

## Known limits

- Archive speeds above 1× send the RTSP `Scale` header, as the desktop app does. Recorders that ignore it play at normal speed. At 0.5× the recorder streams in real time and the app plays it slower.
- ONVIF archive playback, P2P, light control, and two-way talk are not supported yet, the same as on desktop.
- Recording keeps running while the app is open; it stops if Android closes the app in the background.
- G.711 camera audio plays back live but is not stored in MP4 recordings, which only take AAC.
- Many TV boxes have only 4 to 8 hardware decoders. For 6- or 8-camera pages use substreams (SD). The app falls back to software decoders when it runs out.
- Video is stretched to fill each tile, so a 4:3 camera in a 16:9 tile looks slightly wider.
