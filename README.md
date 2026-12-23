<p align="center"><img src="app/src/main/res/drawable-xxxhdpi/ic_fg_img.png" width="200" alt="OsmoBridge icon: a phone on a gimbal"></p>

# OsmoBridge

Use the zoom wheel and buttons of the **DJI Osmo Mobile 7P** in the **built-in Honor camera app**, on the **Honor Magic 8 Pro**.

Without it, the wheel zooms in rough jumps in the Honor camera, and some buttons do nothing. With it, the zoom follows the wheel: turn slowly and it creeps, turn quickly and it moves fast. DJI Mimo is not needed while filming.

## What each control does

These work while the Honor camera is on screen. In other apps, the gimbal behaves as usual.

| Control | Action |
| --- | --- |
| Turn the wheel up / down | Zoom in / out |
| Press the wheel once | Next zoom step (0.5, 1, 2, 3.7, 7.4, 10, 14.8) |
| Press the wheel twice | Previous zoom step |
| Record button, once | Take a photo, or start / stop recording |
| Record button, twice while recording | Take a photo and keep recording |
| Record button, held in Photo mode | Burst photos |
| Camera switch button, once | Front / rear camera |
| Camera switch button, three times | Photo / Video mode |

The camera switch button pressed twice still recenters the gimbal; the gimbal does that by itself.

## What you need

- Honor Magic 8 Pro. Tested only on model BKQ-N49 with MagicOS 11 (Android 17).
- DJI Osmo Mobile 7P, already activated once in DJI Mimo.
- Phone language set to English or Romanian. The app finds some camera buttons by their name, so other languages may break the zoom steps and the photo / video switch. It has been used day to day in Romanian; English was checked only against the camera's own English texts.
- A computer with a USB cable, once, for step 5 (recommended).

Other Honor phones and other gimbals are untested and may not work. A MagicOS, camera or gimbal update can also break it.

## Setup

1. **Close DJI Mimo completely.** Settings > Apps > DJI Mimo > Force stop. If Mimo runs, it keeps the gimbal for itself. Do this again whenever you have used Mimo.
2. **Pair the gimbal.** Turn it on, then open Settings > Bluetooth on the phone and connect to the device whose name starts with `OM7P`.
3. **Install the app.** Download `OsmoBridge-1.0.apk` from the [latest release](../../releases/latest) and open it. Allow installing from this source if the phone asks.
4. **Open OsmoBridge and give it access:**
   - Allow *Nearby devices* (to find the gimbal) and *Notifications*.
   - Tap **Open the permission** on the card about protection, and allow display over other apps. Without this, MagicOS often closes the app when the camera starts.
   - In Settings > Accessibility, turn on **OsmoBridge – gimbal wheel**. If the switch is greyed out, open the app's page in Settings > Apps, tap the three-dot menu, choose *Allow restricted settings*, and try again.
   - In Settings > Apps > App launch, set OsmoBridge to *Manage manually* and allow everything there.
5. **Let it start by itself (recommended, once, from a computer).** This lets OsmoBridge switch on when the gimbal connects, switch off about 10 seconds after it disconnects, and restart if MagicOS closes it.
   - Turn on Developer options (tap the build number seven times in Settings > About phone), then turn on *USB debugging*.
   - Install [Android platform tools](https://developer.android.com/tools/releases/platform-tools), connect the phone, and run:

     ```
     adb shell pm grant ro.claude.osmobridge android.permission.WRITE_SECURE_SETTINGS
     ```

   - You can turn USB debugging off afterwards. If you uninstall the app, you need to repeat this step.

   If you skip this, the app still works, but you have to turn it on in Accessibility yourself whenever it stops.
6. **Try it.** Unlock the phone, open the Honor camera and turn the wheel. OsmoBridge should say *Ready to film*.

## Settings

- **Smooth zoom when turning:** off gives you back the phone's normal behaviour.
- **Zoom speed:** 4 to 200. The default, 16, is gentle. If you want to turn the wheel less, go up; the author uses 90.
- **Start delay:** only matters when the gimbal falls back to its simple remote mode.
- **Jump between zoom steps:** turns the wheel press on or off.

## If something does not work

- **Nothing happens:** force stop DJI Mimo, then turn the gimbal off and on.
- **"The service is off":** turn it on in Accessibility, and do step 5 so that it stays on.
- **It stops when the camera opens:** check display over other apps and App launch (step 4). Unlock the phone before opening the camera.
- **A small jump at some zoom levels:** the phone is changing lenses. The app cannot remove that.
- **Two presses take no photo:** they only do so while recording.

Still stuck? [Open an issue](../../issues) with your phone model, MagicOS version, phone language and what you pressed.

## Privacy

The app has no internet permission, so it cannot send anything anywhere. It needs accessibility access to receive the wheel's keys, to read and press the Honor camera's buttons, and to make the zoom gesture on the screen. The accessibility permission is broad, so check the code if you want to be sure. A small technical log stays inside the app's own storage.

## Build it yourself

You need JDK 17 and the Android SDK (platform 36).

```
./gradlew assembleDebug
```

The code comments are in Romanian.

## Credits

- The gimbal's message format was worked out with help from [om-research](https://github.com/alkersan/om-research) by alkersan and [osmo-remote](https://github.com/shaun-xenon/osmo-remote) by shaun-xenon, both MIT licensed.
- Written with [Claude Code](https://claude.com/claude-code).

This is an unofficial hobby project. It is not made, approved or supported by DJI or Honor. Their names are used only to say what it works with. Use it at your own risk.

License: [MIT](LICENSE)
