# Orbit

Orbit is a custom interface for the outer display of the Sonim XP3plus 5G (X320). It lets you check notifications, control music, change quick settings and access more of your phone without opening it.

Orbit is an Xposed-compatible module that hooks into Sonim's existing SystemUI. It is not a custom ROM and does not replace Android. The original cover-display locking methods remain controlled by the phone's firmware.

**[Try Orbit in your browser](https://nomi242495.github.io/Orbit/)** · **[Download Orbit.apk](https://github.com/Nomi242495/Orbit/releases/latest/download/Orbit.apk)** · **[Releases](https://github.com/Nomi242495/Orbit/releases)**

Current stable version: **1.0 (build 1008)**

## Features

- Two interface styles: Eclipse and Classic
- Six clock faces, light and dark themes, and eight accent colors
- List and grid menus with customizable order and visibility
- Notification previews, app icons, detailed messages, privacy options and dismissal
- Music playback controls, quick settings, contacts and recent calls
- Weather and home-screen widgets
- Custom unlock prompts for both native unlock methods, including the long-press countdown
- Softkey calibration and configurable display behavior
- Companion app for changing settings, backing up and restoring Orbit preferences

## Browser simulator

The [Orbit website](https://nomi242495.github.io/Orbit/) includes an interactive simulator based on the 1.0 interface. You can try both styles, change clock faces and colors, navigate menus and test the unlock sequence before installing the module.

Use the on-screen softkeys and the volume-down button on the left side of the virtual phone. You can also use your keyboard: `Q` for the left softkey, `E` for the right softkey, `V` for volume down, `Enter` to select and `Esc` to go back.

The simulator runs locally in your browser. Calls, notifications, music and weather are simulated; it does not emulate Android or connect to your actual phone.

## Requirements

| Requirement | Details |
| --- | --- |
| Phone | Sonim XP3plus 5G (X320) |
| Root | A working root setup |
| Zygisk | Enabled and working |
| Hooking framework | Vector, installed and active |
| Module scope | System UI (`com.android.systemui`) |

Other Sonim models and firmware versions have not been verified. Orbit depends on the X320's native SystemUI implementation, so firmware updates may affect compatibility.

> [!IMPORTANT]
> Back up your phone and keep a copy of your working APK before installing or updating Orbit. Modifying SystemUI can cause instability. Make sure you know how to disable modules or recover your device if something goes wrong. This guide assumes your phone is already rooted; it does not provide a rooting method.

## Installation

### 1. Prepare your phone

Confirm that your model is X320 under **Settings > About phone**. Make sure root and Zygisk are working, install a compatible version of Vector following its own instructions, and reboot if required. Open Vector Manager to confirm that the framework is active.

### 2. Download Orbit

Download `Orbit.apk` from the [latest release](https://github.com/Nomi242495/Orbit/releases/latest). If the direct download is unavailable, check the [Releases page](https://github.com/Nomi242495/Orbit/releases) for the APK asset or build the project from source.

### 3. Install the APK

Enable USB debugging in Developer options. If Developer options are hidden, tap Build number in About phone seven times. Connect the phone to your computer with a data-capable USB cable and accept the USB debugging prompt.

**Using ADB:** Install [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools), open a terminal in the folder containing the APK and run:

```sh
adb devices
adb install -r Orbit.apk
```

The phone should appear as `device` in the first command. If it says `unauthorized`, accept the debugging prompt on your phone.

**Using WebADB:** Upload `Orbit.apk` to `/sdcard/Download/`, then run the following in its interactive shell:

```sh
cp /sdcard/Download/Orbit.apk /data/local/tmp/Orbit.apk
pm install -r /data/local/tmp/Orbit.apk
```

Wait for `Success` before proceeding. If upgrading an existing installation, the APK must use a compatible signing key. Do not uninstall just to bypass a signature mismatch.

### 4. Enable the module

Open Vector Manager, find Orbit in the module list and enable it. Set the module's scope to **System UI (`com.android.systemui`)**. Orbit does not need to be enabled for every app.

### 5. Restart SystemUI

Reboot the phone, or use the following command from an interactive ADB or WebADB device shell:

```sh
su -c 'kill -TERM $(pidof com.android.systemui)'
```

For desktop ADB, enter the device shell first with `adb shell`. The display may briefly go blank while SystemUI restarts.

### 6. Set up Orbit

Close the phone and wake the outer display once. Open the phone, launch the Orbit companion app and use **Refresh connection** if needed. Choose your settings and select **Apply** to save them. Close the phone again to see the changes.

The companion app's connection status confirms a response from the settings bridge, not that every feature is working. Test the cover display, unlocking, calls, alarms and notifications before relying on it.

## Using the outer display

| Control | Action |
| --- | --- |
| Left softkey | Open the menu when unlocked, or go back |
| Right softkey | Browse items or open alerts, depending on the screen |
| Hold right softkey | Select the highlighted item |
| Right softkey, then volume down | Unlock when Android is set to the two-key method |
| Hold right softkey for three seconds | Unlock when Android is set to the long-press method |

The unlock method is selected in Android's external-display lock settings, not in Orbit. Follow the softkey labels on the display; actions vary depending on the current screen. If needed, use Orbit's softkey calibration.

## Building from source

The project is written in Java and can be opened in Android Studio or built from the command line.

Build requirements:

- JDK 17
- Android SDK Platform 35 (configure your SDK location locally)
- Gradle 8.9 and Android Gradle Plugin 8.7.3
- Internet access for the initial Gradle and dependency downloads

Open a terminal in the project folder containing `settings.gradle`.

**Windows (PowerShell)**

```powershell
.\gradlew.bat clean :app:assembleDebug
```

**Linux / macOS**

```sh
chmod +x gradlew
./gradlew clean :app:assembleDebug
```

The generated debug APK will be at:

```text
app/build/outputs/apk/debug/app-debug.apk
```

The included Gradle launchers download Gradle 8.9 and verify its checksum. They are bootstrap scripts rather than the official Gradle wrapper; the wrapper JAR and Android SDK are not included. On Linux/macOS, the scripts also require `curl`, `unzip` and a SHA-256 checksum utility.

Application ID: `com.x320.coverscreen`.

## Troubleshooting

**Orbit does not appear on the outer display:** Check that root, Zygisk and Vector are active, Orbit is enabled, and System UI is selected in its scope. Restart SystemUI or reboot the phone.

**The companion app cannot connect:** Wake the outer display once, then open the app and refresh the connection. Verify Vector's scope if it still cannot connect.

**Settings do not appear to save:** Select Apply and refresh to verify the saved values. A timeout does not necessarily mean the settings were not saved.

To collect module logs, run this from an interactive device shell:

```sh
su -c 'logcat -b all -d -s X320Cover'
```

Look for `Orbit companion bridge registered` if you are diagnosing a connection issue. Review logs before sharing them, as they may contain private notification information.

### Removing Orbit

Disable Orbit in Vector, then reboot or restart SystemUI. Confirm that the original cover interface is working before uninstalling the Orbit APK. If SystemUI becomes unstable, use the module-disable or recovery method supported by your root setup.

## Reporting issues

If you find a bug, please [open an issue](https://github.com/Nomi242495/Orbit/issues) and include your phone model, firmware version, Orbit version, what you were doing, and what happened. Screenshots or relevant, redacted logs are helpful.

Feature suggestions are welcome, too.

## Credits

Orbit is an independent project by Noah ([@Nomi242495](https://github.com/Nomi242495)). It is not affiliated with or endorsed by Sonim Technologies.

## License

Copyright (C) 2026 Noah Kamerman

Orbit is licensed under the GNU General Public License v3.0 (GPL-3.0-only). See the [LICENSE](LICENSE) file for the full license text.
