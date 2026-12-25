<picture>
  <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/partofcosmos-site/umbra-stealth/main/.github/banner-dark.svg?v=2">
  <source media="(prefers-color-scheme: light)" srcset="https://raw.githubusercontent.com/partofcosmos-site/umbra-stealth/main/.github/banner-light.svg?v=2">
  <img alt="umbra-stealth: Hardware AMOLED panel-off tool via Shizuku while apps keep running." src="https://raw.githubusercontent.com/partofcosmos-site/umbra-stealth/main/.github/banner-light.svg?v=2" width="100%">
</picture>

# Umbra Stealth Edition (v8.2.0)

Umbra Stealth Edition turns off your Android AMOLED panel at the hardware level while keeping your phone awake and running in the background. It is built on top of [akane599/umbra](https://github.com/akane599/umbra) and extended for Android 14 through Android 17 (including Samsung One UI 9) without needing root access.

Normal screen-off apps either put a black overlay over an active display (which still drains battery and leaks touch events) or lock the device so your background apps get frozen. Umbra talks directly to `SurfaceControl` through Shizuku (UID 2000) to power down the physical OLED panel, then grabs your hardware input devices at the Linux kernel layer so accidental button presses and screen touches never wake the phone.

## What this build adds

- **Kernel-level input isolation (`EVIOCGRAB`)**: Ships a 2.2 KB, 16 KB page-aligned ARM64 JNI shim (`app/src/main/jni/umbra_evgrab.c`) that calls Linux ARM64 `ioctl` (`__NR_ioctl`, `EVIOCGRAB`) directly on `/dev/input/event*`. While Stealth Mode is active, Android's `InputReader` sees zero Power, Volume, or touchscreen events. No screen wake flashes, no volume HUD, no accidental screenshots, and no camera launches. If the helper process ever dies, the Linux kernel closes the file descriptors and drops the grab automatically, so your buttons cannot stay locked out.
- **Zero-conflict volume exit**: Exit Stealth Mode using `Vol+ -> Vol- -> Vol+ -> Vol-` (works starting from either end of the rocker, with custom 4-tap and 5-tap patterns in settings) or by holding `Vol+` continuously for 6.5 seconds. Independent 50 ms per-key debounce handles devices that split `Vol+` and `Vol-` across separate `/dev/input/event*` nodes.
- **Two stealth profiles (zero CPU throttling)**:
  - **Dead Phone**: Turns off the panel, blocks wake triggers and lockscreen glyphs via 46 direct Binder IPC settings keys, silences notifications, and resumes right where you left off in under a second. Battery Saver and forced Deep Doze are not engaged, so nothing gets throttled.
  - **Ghost Run**: Keeps `SCREEN_BRIGHT_WAKE_LOCK`, `PARTIAL_WAKE_LOCK`, and low-latency `WifiLock` active with zero `KEYCODE_SLEEP`. Your foreground app stays at `oom_adj = 0` so Android's background freezer does not kill it while the OLED panel is off.
- **Opt-in Cell-only Radio Blackout**: Scopes `airplane_mode_radios` to `cell,nfc` during Stealth Mode so incoming callers hear that the phone is switched off while Wi-Fi, Bluetooth, ADB, and running apps stay online. Everything restores atomically on exit.
- **Camera-safe by design**: Never triggers Android's persistent `sensor_privacy` camera lockout or restricts `SensorService`. Hardware button blocking stays purely in RAM via `EVIOCGRAB`, and all settings restore atomically on exit, reboot, or app launch.
- **Decoupled Quick Settings tiles**: Separate `Screen off` and `Stealth off` tiles that work cleanly under Android 17 background activity launch rules.

## Download and install

1. Download the prebuilt APK (`umbra-stealth-v8.2.0.apk`) from the [Releases](../../releases) page.
2. Install [Shizuku](https://shizuku.rikka.app/) and start it via Wireless Debugging (or root if you have it).
3. Install the Umbra APK, open it, and grant Shizuku permission plus Display over other apps.
4. Add the **Stealth off** tile to your Quick Settings panel, or trigger it from inside the app.

## Building from source

Requirements: JDK 17, Android SDK (compileSdk 36), and `clang` + `lld` if you want to recompile the ARM64 JNI shim (a prebuilt `libumbra_evgrab.so` is already checked in under `app/src/main/jniLibs/arm64-v8a/`).

```bash
# Optional: rebuild the 2.2 KB 16KB-aligned ARM64 EVIOCGRAB shim
clang --target=aarch64-linux-android29 -O2 -ffreestanding -fPIC -fvisibility=hidden \
  -nostdlib -shared -fuse-ld=lld \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
  -Wl,--build-id=sha1 -Wl,-soname,libumbra_evgrab.so \
  -o app/src/main/jniLibs/arm64-v8a/libumbra_evgrab.so \
  app/src/main/jni/umbra_evgrab.c

# Run stealth unit tests and build the debug APK
./gradlew testDebugUnitTest --tests "io.github.akane599.umbra.server.StealthServerTest" assembleDebug
```

The built APK lands at `app/build/outputs/apk/debug/app-debug.apk`.

## Emergency recovery

If your device ever reboots or loses power mid-session, Umbra runs automatic recovery on boot (`BootReceiver`) and on app launch (`MainActivity`). You can also force a restore over ADB at any time:

```bash
adb shell am broadcast -a io.github.akane599.umbra.ON -n io.github.akane599.umbra/.CommandReceiver
```

## Credits

Forked and heavily extended from [akane599/umbra](https://github.com/akane599/umbra). All upstream credit belongs to the original author.
