# PhoneCam

Use your Android phone as a **USB webcam for your Mac**: full resolution, low delay, and full control of the camera from either device.

**[Website](https://fouad1233.github.io/phone-as-mac-webcam/) · [Download](../../releases/latest)**

![PhoneCam on a Mac, with the same picture live on the phone](docs/img/hero.jpg)

- **USB-C only.** Video goes over the cable (through `adb`), not Wi-Fi.
- **Hardware all the way.** The camera feeds the phone's H.264/HEVC encoder directly, and the Mac decodes with VideoToolbox. On a Galaxy A21s the delay from the sensor to a decoded frame is about 80–95 ms. Most of that is the phone's own camera pipeline, measured below.
- **The phone shows the camera full screen**, like the Samsung camera app, while the Mac shows the same picture.
- **Every camera control, on both devices.** Changes apply instantly on both screens:
  - lens, resolution (up to 4K), frame rate, codec and bitrate
  - focus: continuous, tap-to-focus, or **manual (autofocus off)** with a distance slider
  - exposure compensation and AE lock; manual ISO and shutter on phones that support them, such as the Galaxy S series
  - white balance presets, Kelvin on capable phones, and AWB lock
  - zoom, torch, optical and digital stabilization, noise reduction, sharpening, anti-flicker and color effects

  The phone reports what its camera supports, so each phone gets exactly its own set of controls.
- **Small.** The APK is about 50 KB. The Mac app is about 1 MB, plus 7 MB if `adb` is bundled. No Electron, no React Native, no Gradle.

## Screenshots

| Viewfinder | Quick controls | All settings |
|:---:|:---:|:---:|
| <img src="docs/img/phone.jpg" width="240" alt="Phone viewfinder"> | <img src="docs/img/phone-focus.jpg" width="240" alt="Focus chips"> | <img src="docs/img/phone-settings.jpg" width="240" alt="Settings sheet"> |

![The Mac app](docs/img/mac.jpg)

## Install

1. Download `PhoneCam-mac.zip` from [Releases](../../releases) and unzip it into **Applications**.
   The app isn't notarized, so the first time, right-click → **Open**, or run `xattr -cr /Applications/PhoneCam.app`.
2. On the phone, enable **USB debugging**:
   - Settings → About phone → Software information → tap **Build number** 7 times.
   - Settings → Developer options → **USB debugging** on.
3. Open PhoneCam on the Mac and plug the phone in. Tap **Allow** on the "Allow USB debugging?" prompt and tick *Always allow from this computer*.

The Mac app installs and opens the phone app by itself, because the APK is bundled inside the Mac app. To install it by hand instead, run `adb install PhoneCam.apk`.

## Use it in Zoom, Meet, Teams, FaceTime…

Video apps can only see cameras that macOS knows about, so the picture also has to reach a virtual camera. PhoneCam supports two:

### Option A: OBS Virtual Camera (easiest, no system changes)

If [OBS](https://obsproject.com) is installed:
1. Open OBS once and click **Start Virtual Camera**.
2. Approve it under **System Settings → General → Login Items & Extensions → Camera Extensions**.

PhoneCam detects it and sends your phone's video into it. OBS doesn't have to be running after that. In your video app, choose **OBS Virtual Camera**.

### Option B: PhoneCam's own camera ("PhoneCam" in the camera list)

macOS only loads camera extensions that are signed by a paid Apple developer account.

- **With a developer account:** build with `SIGN_ID="Apple Development: …" TEAM_ID=XXXXXXXXXX mac/build.sh`, then click **Install PhoneCam camera** in the app.
- **Without one:** you can allow unsigned extensions on your own Mac. This lowers system security; turn it back on when you're done.
  1. Shut down. Hold the power button until *Loading startup options* appears, then choose **Options**.
  2. Open Utilities → Terminal, run `csrutil disable` and restart.
  3. In Terminal, run `systemextensionsctl developer on`.
  4. In PhoneCam, click **Install PhoneCam camera** and approve it in System Settings → Camera Extensions.
  5. If PhoneCam says macOS still refused it, also run `sudo nvram boot-args="amfi_get_out_of_my_way=1"`, restart, and try again.

  To undo all of it, run `sudo nvram -d boot-args`, run `systemextensionsctl developer off`, and run `csrutil enable` from Recovery.

When the phone isn't connected, the PhoneCam camera shows a *"Waiting for your phone"* card instead of a frozen picture.

## Use it in Python or Unity

Both see the virtual camera like any webcam. Keep PhoneCam open on the Mac.

**Python (OpenCV):** [examples/opencv_preview.py](examples/opencv_preview.py) shows the live picture. Copy its `find_camera()` into your code: OpenCV numbers cameras by their unique ID, not in the order macOS or ffmpeg lists them, so the index is easy to get wrong.

```python
index, name = find_camera()                      # e.g. (1, "OBS Virtual Camera")
cap = cv2.VideoCapture(index, cv2.CAP_AVFOUNDATION)
ok, frame = cap.read()                           # 1920x1080 BGR
```

**Unity:**

```csharp
var cam = new WebCamTexture("OBS Virtual Camera", 1920, 1080, 30);  // or "PhoneCam"
GetComponent<Renderer>().material.mainTexture = cam;
cam.Play();
```

The first time, macOS asks for camera permission for Terminal, your editor or Unity. Click Allow.

## Using the phone app

| | |
|---|---|
| Tap the picture | Focus and meter there and hold it, which switches Focus to *Tap to focus* (clicking the video on the Mac does the same). Pick *Continuous* to go back. |
| Flip button | Switch between the main back and front lenses. Other lenses, such as the ultra-wide, are in settings. Lenses marked *fixed focus* have no autofocus. |
| **AF / MF** button | Switch between autofocus and manual focus |
| Bottom chips | Focus, Exposure, WB and Zoom, Pro-mode style |
| Sliders button | All settings |
| Moon button | Dims the screen to save battery and heat, and keeps streaming. Tap to wake. |

**Orientation.** Hold the phone however you like, upright or sideways. The phone app rotates with it, and the Mac (and the virtual webcam) shows the picture the same way, vertical when the phone is vertical. Two settings, on both devices, cover any mount:
- **Follow phone orientation** turns this off, so the picture stays in the camera's native landscape.
- **Rotate picture** (0° / 90° / 180° / 270°) adds an extra turn. On the Mac, the ⟳ button over the video adds 90° per click.

Settings are remembered on the phone.

## How it works

```
 Phone (Java, Camera2)                         Mac (Swift)
 ┌───────────────┐  surface  ┌────────────┐     adb forward      ┌──────────────┐    ┌───────────────┐
 │ Camera sensor ├──────────►│ HW encoder ├──► TCP :27183 ──USB──►│ VideoToolbox ├──┬►│ PhoneCam      │
 └──────┬────────┘           └────────────┘   ▲                  └──────────────┘  │ │ window        │
        │ preview                             │ settings (JSON)                    │ └───────────────┘
        ▼                                     │                                    │ ┌───────────────┐
  full-screen UI ◄──── state (JSON) ──────────┴────────────────────────────────────┘►│ virtual camera│
                                                                                      └───────────────┘
```

- The phone owns the settings. Both UIs send small JSON edits, and the phone answers with the full state: settings plus a description of every control the current lens supports. Both UIs are built from that description.
- Packets are `[type:1][length:4][payload]`. See [Streamer.java](android/src/com/phonecam/Streamer.java).
- If the USB link falls behind, the phone drops frames up to the next keyframe instead of letting delay build up.

**Where the delay goes on the A21s (1080p30, dim room):** the camera pipeline takes about 70–80 ms, of which exposure is 33 ms and the rest is the ISP. The encoder takes about 10–15 ms, and USB plus decoding take a few ms. More light means a shorter exposure and less delay, and flagship phones have much faster pipelines. Digital stabilization adds delay, so it is off by default.

## Build it yourself

Everything builds from the command line in a few seconds.

```bash
# Android: needs only build-tools + one platform (~490 MB) and a JDK ≥ 11
brew install --cask android-commandlinetools
sdkmanager --sdk_root=/opt/homebrew/share/android-commandlinetools "build-tools;34.0.0" "platforms;android-34"
android/build.sh          # → android/build/PhoneCam.apk

# Mac: needs Xcode or the Command Line Tools
mac/build.sh              # → mac/build/PhoneCam.app (bundles the APK if built first)
```

Every push to `main` is also built on GitHub Actions. Pushing a tag such as `v1.1` publishes a release with both files.

## Project layout

```
android/   Java app, no Gradle: build.sh, AndroidManifest.xml, src/com/phonecam/
           CameraEngine  Camera2 + all controls      Encoder   MediaCodec H.264/HEVC
           Streamer      USB socket protocol          MainActivity, Ui   phone interface
mac/       Swift app, no Xcode project: build.sh
           App/          window, decoder, USB link, virtual-camera feeder
           Extension/    CoreMediaIO camera extension (the "PhoneCam" camera)
           Activator/    tiny helper that asks macOS to install the extension
```

## Troubleshooting

- **"Connect your phone with a USB cable" while it is plugged in:** use a data cable, not a charge-only one. On the phone, pick *File transfer* as the USB mode, and check that USB debugging is still on.
- **"Camera is busy in another app":** close the camera app on the phone.
- **The picture freezes when the phone screen turns off:** Android stops the camera for background apps. Keep PhoneCam open and use the moon button to dim the screen instead.

## License

[MIT](LICENSE). Free to use, change and share.
