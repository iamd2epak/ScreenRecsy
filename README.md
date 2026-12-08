# ScreenRecsy

A lightweight Android screen recorder with floating red markup tools — built for recording lectures, tutorials and walkthroughs on the phone.

## Features

**Recording**
- Records at the phone's full native resolution (H.264, 30 fps, hardware encoder)
- System sound, microphone, or both mixed (AAC 48 kHz stereo)
- Pause / resume / stop from the floating panel or the notification
- Long sessions: files roll over automatically before 4 GB (`_part2`, `_part3`, …)
- Optional Do Not Disturb while recording (restored when you stop)
- Saved to `Movies/ScreenRecsy`

**Markup tools**
- Small, low-opacity tab docked to the right edge — drag it, swipe it away, tap to open
- Pen, Arrow, Pointer, Rectangle, Circle, Undo and Clear all
- Fixed red stroke tuned to look clean on video
- Panel shrinks after 3 seconds or when you touch outside it; the active tool stays on

**Markup only mode**
- Use the floating tools without recording — pair them with your phone's built-in recorder

## Download

Get the latest APK from [Releases](../../releases).

Requires Android 10 or newer.

The app checks this repository's latest release once a day and offers the new APK when one is out (or tap **?** → **Check for updates**). Updates install over the existing app because every release is signed with the same key.

## Permissions

| Permission | Why |
|---|---|
| Screen capture | Recording the screen (asked every time by Android) |
| Display over other apps | The floating tab and drawing layer |
| Microphone | Mic audio, and Android also requires it to capture system sound |
| Internet | Only to check GitHub for a newer release |
| Notifications | Recording controls in the notification |
| Do Not Disturb access | Only if “Silence notifications” is on |

## Building

The project builds without Gradle using the Android SDK command-line tools.

Requirements: JDK 17+, Android SDK with `platforms;android-36` and `build-tools`.

```bash
export ANDROID_HOME=$HOME/Android/Sdk
./build.sh            # -> build/ScreenRecsy.apk
```

On first build a local signing key and `keystore.properties` are created. Both are git-ignored — keep them safe, the same key is needed for future updates.

## Project structure

```
AndroidManifest.xml
res/                      icons, strings, theme
src/com/screenrecsy/
  MainActivity.java       home screen and permission flow
  RecorderService.java    foreground service: capture, notification, files
  CaptureEngine.java      video/audio encoding, mixing, muxing, pause, file rollover
  EncoderConfig.java      picks resolution / bitrate the hardware encoder supports
  OverlayController.java  floating tab, tools panel, clear button
  DrawView.java           drawing layer (pen, arrow, shapes, pointer)
  ToolsService.java       “Markup only” mode
  UpdateChecker.java      checks GitHub Releases for a newer version
  Prefs.java, App.java    settings and crash reporting
```

## Releasing a new version

1. Bump `VERSION_CODE` and `VERSION_NAME` in `build.sh`
2. `./build.sh` with the release keystore in `keystore.properties`
3. Create a GitHub release with tag `vX.Y.Z` (same as `VERSION_NAME`) and attach the APK

## License

[MIT](LICENSE)
