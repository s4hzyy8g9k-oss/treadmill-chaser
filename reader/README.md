# FitPro Read — the telemetry reader

This is the companion app that feeds **Treadmill Chaser**. It runs *on the
treadmill console itself* (an Android tablet), reads the live **speed / incline /
mode** off the machine, and POSTs them to the dashboard's
`/api/treadmill/ingest` endpoint once or twice a second.

It's what turns the dashboard from a static page into a live readout and race.

## What it works on

Written for **ICON "FitPro 1" consoles** — developed on a **NordicTrack T 7.5 S**
(ICON MC1648DLS brainboard, USB `213C:0002`). It claims the console's internal
**USB‑HID** link to the control board and speaks the ICON "FitPro" protocol
(unlock handshake + field reads), ported from the open‑source **strideApp**
FitPro interoperability work (search GitHub for "strideApp FitPro").

If your treadmill isn't an ICON FitPro machine, you don't need this app — see the
generic reader options in the main [INSTALL.md](../INSTALL.md#step-2--read-the-treadmills-telemetry)
(any program that can POST `{ "kph", "incline", "mode" }` works).

## Safety — read this

- On the steady path the app is **passive**: it does **not** continuously drive
  the belt, so the treadmill's **physical buttons own it**.
- The only motion it ever commands is a brief **one‑shot start/stop pulse**, fired
  once when you tap the dashboard (or press the physical green START), then it
  hands control straight back to the physical buttons.
- The board **will not cold‑start from software** — a human must physically press
  START (a hardware interlock). An app‑side cap holds speed to **~6 mph**, and a
  **dead‑man timer** stops driving if the dashboard becomes unreachable.
- Build and run this **only on your own machine, standing at the treadmill, with
  the safety key within reach.** It is provided as‑is, with no warranty.

## Configure

Open `src/com/homelab/fitproread/MainActivity.java` and set your server:

```java
static final String SERVER_HOST = "192.168.1.100:8099";   // <-- your Treadmill Chaser host:port
```

## Build

No Gradle — a small manual `aapt2 → javac → d8 → zipalign → apksigner` script.
You need a **JDK 21** and the **Android SDK** (build‑tools 35.0.0, platform
android‑34):

```bash
export JAVA_HOME=/path/to/jdk-21
export ANDROID_SDK=/path/to/android-sdk
./build.sh            # -> build/fitproread.apk
```

Install on the console over ADB:

```bash
adb install -r build/fitproread.apk
```

## Run

Stop iFit so the USB link is free, launch **FitPro Read**, and tap **OK** on the
USB‑permission dialog. It unlocks the board and starts reading; when your
Treadmill Chaser server is reachable it begins POSTing telemetry and the
dashboard goes live. The app can run in the background behind your kiosk
dashboard.

> Reaching the console's developer/privileged screen, disabling iFit, and keeping
> the console off OTA updates are covered in the main
> [INSTALL.md](../INSTALL.md).
