# XREAL Beam Audio Keepalive

Android app for the original XREAL Beam. Auto Keepalive keeps the DisplayPort audio output open while the glasses are connected. Optional boot video recovery briefly sleeps and wakes the Beam after a DisplayPort clock timeout or a persistent VITURE hub startup at 1024 × 768. Version 1.13 was tested on Beam OS 384 with Air 2 Pro glasses.

To make the Air 2 Pro switch to DisplayPort audio automatically at power-up, see the experimental firmware in [XREAL Firmware Tools](https://github.com/notuxius/xreal-firmware-tools).

## Install

Download the APK from [Releases](../../releases/latest) and save it as `xreal-beam-audio-keepalive.apk`. Install it on the Beam with ADB.

```sh
adb install -r xreal-beam-audio-keepalive.apk
```

Open the app once, enable **Auto Keepalive**, and use **Done** to close settings. The app starts Auto Keepalive after reboot while the setting is enabled. If you deliberately force-stop the app, open it again to let Android resume delivering its boot event.

Auto Keepalive checks that its silent audio loop is still playing. If the loop stops or stalls, Keepalive waits for the output to become idle before restarting it. This retry does not ask your player to pause. If the Beam temporarily cannot report the DisplayPort connection, Keepalive checks again before treating it as a disconnect.

### When the sound changes

While Auto Keepalive, 2D/3D audio recovery or Playback Protection is running, Keepalive requests Pause when Android reports an audio input or output connecting or disconnecting, or when the Beam switches between 2D and 3D. Auto Keepalive also detects DisplayPort link changes and Synaptics VMM7100 adapter reconnects, even if the Beam still reports a connected display.

While the audio route settles, Keepalive shows this notice.

> Keepalive is adjusting the sound. The picture will go black briefly, then return.

If Auto Keepalive needs to reopen DisplayPort audio, the notice stays until the silent track starts. Another change extends the same notice. Playback stays paused. Press Play in the player when ready.

For a continuous notice over full-screen video, open **Show troubleshooting → Allow display over other apps** and grant Keepalive access. The notice leaves player controls usable. Without this permission, Keepalive shows a brief message and keeps the notification in the notification panel until adjustment ends.

## 2D/3D recovery with audio standby

To let the audio output enter standby between plays, turn off **Auto Keepalive**, then open **Show troubleshooting → Start 2D/3D audio recovery**. Recovery requests Pause so the Beam can reopen the output after a mode change. The standby click may return. Start recovery again after reboot.

To compare battery use on Beam OS 384, use Wi-Fi ADB with the Beam on battery. Compare the previous build with Auto Keepalive, the updated build with Auto Keepalive, and the updated build with only 2D/3D recovery. Keep the same glasses, DP mode, brightness, foreground app, playback state, and Playback Protection setting across runs. After the output settles, take repeated readings from `/sys/class/power_supply/battery/current_now` and `voltage_now` on the Beam. The readings are in microamps and microvolts. Repeat the runs to check how much the averages vary. Separately verify audio after standby, cable reconnect, screen wake, and switches in both directions.

## Optional Playback Protection

On the original Beam running OS 384, open **Show troubleshooting → Turn on Playback Protection**. This setting is off by default, persists across reboots, and works with or without Auto Keepalive and 2D/3D audio recovery.

Protection keeps a private virtual display open so Beam OS leaves other apps running when EVA returns to the foreground. EVA can still appear during an audio switch. Stop playback before turning protection off because releasing the last virtual display can return the Beam to EVA and close a running player. If the standalone Beam Playback Protection app is installed, enable protection here first, then turn it off in the standalone app while on EVA.

In a Beam OS 384 hardware trial with version 1.15, the USB-to-DisplayPort switch brought EVA to the foreground and stopped playback. VLC's process and movie activity survived. Bringing the same task back to the foreground and pressing Play resumed the movie at its saved position. Automatic return to the movie is still unresolved.

The same behavior occurred when the Beam woke from standby. The glasses briefly appeared as a USB headset and then switched back to DisplayPort. EVA exited on the USB detach and took focus when it restarted. The saved VLC activity could be brought forward and resumed after the DP audio route reopened.

In a separate test, VLC was paused before switching from DisplayPort to USB and back. EVA still took focus on the return to DisplayPort. After the DP keepalive track started, the original VLC activity returned at the paused position and resumed in the same process.

### Pause and return to the foreground app

Playback Protection waits for the new display mode and audio route to stay stable for 4.5 seconds. If EVA takes focus, Keepalive brings the saved app back. If Android blocks the return, tap **Return to app** in the notification. Returning to the app leaves playback paused. Keepalive uses Beam log access to find the foreground player and verify that its original activity is still open.

Playback Protection handles Air 2 Pro USB/DisplayPort switches in 2D and 3D and 2D/3D switches on either audio route. Use **Show troubleshooting → Allow automatic pause** to grant Android Notification access so Keepalive can send Pause directly to the player's media session. It can also send a dedicated Pause key. If playback continues, Keepalive can request audio focus. Some players ignore these requests.

The same **Display over other apps** permission lets Keepalive return to the player automatically.

For players that ignore media keys, open **Show troubleshooting → Allow accessibility playback fallback** and enable **Beam Keepalive playback controls** in Android Accessibility. Keepalive can press a single visible button labeled Pause in video controls. Hidden or ambiguous controls are skipped.

### Manual preparation

Use **Prepare switch** in the notification for a manual pause, then tap **Resume** when ready. Only that explicit tap lets Keepalive request Play for the same media if it was playing before the pause. A video already paused stays paused. A new audio change cancels pending Play attempts.

For manual Resume, the optional accessibility fallback can use a visible Play or Resume button. MX Player 3.5.3 leaves its media session state empty, so Keepalive checks its playback logs before using the unlabeled Play/Pause button for that manual action.

## Optional boot video recovery

With both Air 2 Pro pairs attached to a VITURE hub, the Beam can start video at 1024 × 768 while both pictures stay black. At boot, Keepalive now checks the active display mode even when the driver reports a successful start. If the same Synaptics VMM7100 reports 1024 × 768 at 60 Hz twice, 4.5 seconds apart, and DisplayPort is connected, Keepalive tries one sleep and wake cycle. A switch to 1080p or a change of hub during that wait cancels the retry.

This experimental check runs only at boot. It cannot see individual hub outputs or detect a black pair when the Beam is already sending 1080p. The existing clock timeout recovery still works independently.

Boot video recovery is available on Beam OS 384. Grant kernel log access once over ADB, then open **Show troubleshooting → Enable boot video recovery** and approve the device administrator prompt. The device administrator declares only the lock policy, which the app uses to sleep the Beam during recovery. The app skips display recovery when the Beam has a secure lock screen.

```sh
adb shell pm grant local.xreal.beamaudiokeepalive android.permission.READ_LOGS
```

To disable it, open **Show troubleshooting → Disable boot video recovery**. To revoke log access too, run `adb shell pm revoke local.xreal.beamaudiokeepalive android.permission.READ_LOGS`.

## Build from source

On Windows, install JDK 17, Android SDK Platform 36, and Build Tools 36.0.0. Set `JAVA_HOME` and `ANDROID_HOME`, put the JDK on your PATH, and run these commands from the repository root in PowerShell. The result is an aligned, unsigned APK.

```powershell
$tools = Join-Path $env:ANDROID_HOME 'build-tools/36.0.0'
$platform = Join-Path $env:ANDROID_HOME 'platforms/android-36/android.jar'
New-Item -ItemType Directory -Force -Path build/classes,build/generated | Out-Null
& "$tools/aapt2.exe" compile --dir res -o build/resources.zip
& "$tools/aapt2.exe" link -I $platform --manifest AndroidManifest.xml --java build/generated -o build/unsigned.apk build/resources.zip
$sources = @((Get-ChildItem -Filter '*.java').FullName) + @((Get-ChildItem build/generated -Recurse -Filter '*.java').FullName)
javac --release 8 -classpath $platform -d build/classes @sources
jar cf build/keepalive.jar -C build/classes .
& "$tools/d8.bat" --lib $platform --min-api 26 --output build build/keepalive.jar
Push-Location build
try { & "$tools/aapt.exe" add unsigned.apk classes.dex } finally { Pop-Location }
& "$tools/aapt.exe" add build/unsigned.apk LICENSE
& "$tools/zipalign.exe" -f 4 build/unsigned.apk build/aligned.apk
```

Sign `build/aligned.apk` with your own Android signing key, passing `--out xreal-beam-audio-keepalive.apk` to `apksigner sign`. Use the release APK for in-place updates to an installation signed with the release key.
