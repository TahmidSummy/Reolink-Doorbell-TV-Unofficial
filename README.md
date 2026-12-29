# Front Door: Reolink doorbell on Android TV (unofficial)

A small Android TV / Google TV app for one Reolink video doorbell on your home network.

- **Opens by itself** when someone presses the doorbell, over whatever is on the TV. This is a switch in setup, so you can turn it off.
- **Live picture and sound** from the door, shown as soon as each frame arrives.
- **Hold OK to talk** through the doorbell, using the microphone in the TV remote.
- Nothing else: no recordings, no playback, no cloud, no account. It talks only to the doorbell, on your own network.

This is not made by, or affiliated with, Reolink.

| Door view | Setup |
|---|---|
| ![Door view with the "Hold OK to talk" hint](docs/live-view.png) | ![Setup screen with the quality list](docs/setup.png) |

## Known working hardware

| Device | Details | Result |
|---|---|---|
| Chromecast with Google TV (HD) | Android 14, stock voice remote | Works: picture, sound, talk, opens on a ring |
| Reolink Video Doorbell PoE (D340P) | Firmware v3.0.0.6460 | Works: 640x480 stream, talk, press detection |

Nothing else has been tested. Other Reolink doorbells that offer RTSP and ONVIF should behave the same way.
If you try it on other hardware, please open an issue and say how it went.

## What you need

- A Reolink doorbell that supports RTSP and ONVIF (the wired and PoE/Wi-Fi models; battery models do not).
- In the Reolink app, under the doorbell's **Settings > Network > Advanced > Port settings**, switch on **RTSP** and **ONVIF**.
  They are off by default. HTTP, HTTPS and RTMP are not needed.
- An Android TV or Google TV box (Android 8 or newer) on the same network as the doorbell.
- Give the doorbell a fixed address in your router, so it does not change later.

## Install

1. Download the latest `FrontDoor-tv` APK from the [Releases](../../releases) page.
2. Put it on the TV box, either way:
   - **USB stick or file manager:** copy the APK across and open it with a file manager app on the box, allowing
     that app to install unknown apps when asked.
   - **adb:** `adb install FrontDoor-tv-1.1.apk`
3. Open **Front Door** from the apps list.

## Setup

The first time it opens, the app shows its setup screen.

1. Enter the doorbell's address, username and password. Change the two ports only if you changed them on the doorbell.
2. Press **Connect**. The app asks the doorbell which streams it has and checks each against what your box can play.
3. Pick a **quality**. Streams your box cannot play are listed but cannot be chosen.
4. Press **Save and open the door view**.
5. Under **When the doorbell rings**, choose whether to **show the door over what you are watching**.
   - **On:** press the button below it and switch **Front Door** on in the list ("Display over other apps").
   - **Off:** the door only shows when you open the app yourself, and nothing runs in the background.

   The switch takes effect straight away and can be changed at any time.
6. The first time you hold OK to talk, allow the microphone when asked.

To get back to setup later, **hold BACK for 3 seconds** while the door is showing.

If your box has no settings screen for step 5, the same permission can be given from a computer:

```
adb shell appops set uk.family.doorbell SYSTEM_ALERT_WINDOW allow
```

## Using it

| Button | What it does |
|---|---|
| Hold **OK** | Talk. Wait for "Talking", speak into the remote, let go when done. The door hears you about two seconds later. |
| **BACK** | Close the door view. |
| Hold **BACK** for 3 seconds | Open setup. |

The door view closes by itself after two minutes without a button press.

## Limits

- **One doorbell only.** No multi-camera support.
- **Home network only.** There is no remote access.
- **Picture size depends on your box.** Many boxes cannot decode more than 1920x1080. This doorbell's large stream is
  2560x1920, so on a Chromecast HD only the 640x480 stream can be chosen.
- **H.265 is untested.** The player has H.265 support, but it has only been run against an H.264 doorbell.
- **The remote's mic button is not used.** Google TV sends that button and its sound to Google's voice search, and
  apps never see it. That is why talk is on OK.
- **It never wakes the TV.** If the box is asleep when the doorbell is pressed, the ring is ignored, so the TV does not
  switch itself on when nobody is home. If the box is awake but the TV is showing another input, the app opens on the
  box and the TV stays where it is.
- **The login is stored on the box** in the app's private storage, not encrypted.
- **Unencrypted on your network.** RTSP and ONVIF on these doorbells have no encrypted form. The password itself is
  sent as a digest, not in readable form.

## How it works

For anyone building something similar, these are the parts that were not obvious.

- **Press detection** uses ONVIF events: a PullPoint subscription and long-poll `PullMessages`, watching the
  `RuleEngine/MyRuleDetector/Visitor` topic. The doorbell does not list that topic in `GetEventProperties`, but sends it.
- The doorbell answers `PullMessages` with HTTP 400 unless the request carries WS-Addressing `Action` and `To` headers.
- Its ONVIF server drops HTTP requests whose headers and body arrive in separate pieces, which is how Android's
  `HttpURLConnection` sends them. The app writes each request to a raw socket in one piece.
- **Talk** is the ONVIF audio backchannel over RTSP: `Require: www.onvif.org/ver20/backchannel` on `DESCRIBE`, then the
  audio track marked `sendonly` (G.711 at 8 kHz), sent as interleaved RTP. The talk connection is open only while OK is
  held, because the doorbell stays in talk mode for as long as one exists.
- **The remote's microphone** opens for an app only when recording starts straight after a remote button press, and
  takes most of a second to deliver sound. The app starts recording the moment OK goes down.
- **The player is hand-written** (RTSP over TCP into `MediaCodec`). The doorbell's small stream leaves the `fmtp` line
  out of its description, and Media3's RTSP player refuses such streams.
- **Opening over other apps** uses the "Display over other apps" permission, which allows a background service to
  start an activity.

## Building

Needs JDK 17 and the Android SDK (platform 36). No other dependencies.

```
./gradlew assembleRelease
```

The APK is written to `app/build/outputs/apk/release/`. Release builds are signed with the build machine's debug key.

The `tools` folder holds the scripts used during development: a probe of the doorbell's streams and events, a talk
test, a press listener and an emulator stress test. They read the login from a `doorbell.properties` file
(see `doorbell.properties.example`), which is not committed.

## Licence

GPL 3.0. See [LICENSE](LICENSE). You may use, change and share this app, but if you share a changed version you must publish its source under the same licence.

Copyright (C) 2026 Tahmid Summy.

AI tools (Claude) were used in part to build this project.
