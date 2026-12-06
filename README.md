# Glass Keys

A full-screen RGB glass keyboard for Android that works as a real Bluetooth keyboard for any computer (Windows, Mac, Linux, Chromebook). The computer needs no extra software.

## Install
1. On your Android phone, open the **Releases** page of this repo and download `GlassKeys.apk`.
2. Open it and allow "Install unknown apps" for your browser when asked.

## Connect to a computer
1. Open Glass Keys, allow **Nearby devices**, tap **Pair a new computer**.
2. On the computer: Bluetooth settings → Add device → pick your phone.
3. Accept the pairing on both. After that it reconnects by itself, or tap **Connect** next to the computer.

Press **Fn** to open lighting, sound and connection settings.

Needs Android 9 or newer. A few phone makers disable the Bluetooth keyboard (HID device) feature; the app tells you if yours does.

## Build
GitHub Actions builds the APK on every push to `main` (`.github/workflows/build.yml`).
