package io.github.akane599.umbra.server;

import android.annotation.SuppressLint;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Privileged helper process. Launched by the app via {@code app_process} through Shizuku
 * (shell/root) or su; reads commands from stdin and writes replies/events to stdout, one
 * per line.
 *
 * <pre>
 * args     : [client-pid]  (if given, the panel is restored and the server exits when the client dies)
 * commands : ping | off [auto|surface|dm] | on | release | hold SEC | keys | collapse | wake | sleep
 *            | system on|off|quiet|off quiet | inject GESTURE | grant PACKAGE | diag | exit
 * replies  : "ok COMMAND detail" | "err COMMAND message"
 * events   : "evt combo" (vol+ and vol- together) | "evt power" (power key)
 * </pre>
 *
 * The panel is turned off by sending "power mode OFF" directly to SurfaceFlinger (scrcpy's
 * --turn-screen-off approach). The system still thinks the screen is on, so apps keep running
 * and drawing. If stdin closes or the client process dies, the panel is turned back on.
 * (Shizuku does not close its end of stdin when the client dies, hence the pid watchdog.)
 *
 * Note: this class runs inside app_process as shell/root, not in the app process, so the
 * app's targetSdk-dependent hidden API restrictions do not apply.
 */
@SuppressLint({"PrivateApi", "BlockedPrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi",
        "DefaultUncaughtExceptionDelegation"})
public final class PanelServer {

    private static final int POWER_MODE_OFF = 0;
    private static final int POWER_MODE_NORMAL = 2;

    private static final int EV_KEY = 1;
    private static final int KEY_VOLUMEDOWN = 114;
    private static final int KEY_VOLUMEUP = 115;
    private static final int KEY_POWER = 116;

    private static final Object OUT_LOCK = new Object();
    private static final Object POWER_LOCK = new Object();
    private static final Object PM_LOCK = new Object();

    private static volatile boolean panelOff;
    private static volatile String offMethod = "";

    /** Package-private so unit tests can supply fake panels. */
    static List<IBinder> cachedTokens;
    private static Method tokenMethod;
    /** Panels we actually turned off this session; "on" and the holder only touch these. */
    private static volatile List<IBinder> offTokens;
    private static Class<?> displayControlClass;
    private static Throwable displayControlError;

    private static Method setPowerModeMethod;

    /** SurfaceControl.setDisplayPowerMode for one panel; a field so unit tests can stand in for SurfaceFlinger. */
    interface PowerModeSetter {
        void set(IBinder token, int mode) throws Exception;
    }

    static PowerModeSetter powerModeSetter = PanelServer::setDisplayPowerMode;

    /** Set by {@link #restoreAndExit()}; from then on nothing may turn the panel off. Guarded by POWER_LOCK. */
    private static boolean exiting;

    /** Ends the process at once; a field so unit tests can run the exit path without dying. */
    static Runnable exitProcess = () -> Runtime.getRuntime().halt(0);
    private static Object powerManager;
    private static Method interactiveMethod;
    private static boolean interactiveNeedsDisplayId;

    private static Thread holder;
    /** In {@link SystemClock#elapsedRealtime()} time; unaffected by wall-clock jumps. */
    private static volatile long holdSuspendedUntil;
    private static volatile int holdIntervalSec = 3;

    /** One UI 9 / Android 17 Stealth Mode (Simulated Power-Off) state. */
    static volatile boolean stealthActive;
    private static final Object STEALTH_LOCK = new Object();
    private static final String STEALTH_BACKUP_PATH = "/data/local/tmp/umbra_stealth_backup.txt";
    private static final String[][] STEALTH_SETTINGS = {
            // Audio & haptics (zero lock/turn-off click, zero charging chime, zero buzz)
            {"system", "all_sound_off", "1"},
            {"system", "lockscreen_sounds_enabled", "0"},
            {"secure", "charging_sounds_enabled", "0"},
            {"global", "power_sounds_enabled", "0"},
            {"system", "haptic_feedback_enabled", "0"},
            // Side button double-press (blocks Camera / Quick Launch on double-press)
            {"global", "function_key_config_doublepress", "0"},
            {"global", "function_key_config_doublepress_type", "-1"},
            {"secure", "camera_double_tap_power_gesture_disabled", "1"},
            {"system", "double_tap_to_sleep", "0"},
            // Fingerprint & face lockscreen icons/wake
            {"secure", "fingerprint_screen_off_icon_aod", "0"},
            {"secure", "fingerprint_screen_on_icon_lock", "0"},
            {"secure", "fingerprint_always_on", "0"},
            {"secure", "fingerprint_on_screen_tips", "0"},
            {"secure", "face_brighten_screen", "0"},
            // AOD, tap-to-wake, lift-to-wake, edge lighting & charging glow
            {"system", "aod_mode", "0"},
            {"system", "aod_tap_to_show_mode", "0"},
            {"system", "aod_charging_mode", "0"},
            {"system", "aod_notifications", "0"},
            {"system", "charging_info_always", "0"},
            {"system", "double_tab_to_wake_up", "0"},
            {"secure", "double_tap_to_wake", "0"},
            {"system", "edge_lighting", "0"},
            {"system", "lift_to_wake", "0"},
            {"system", "auto_screen_on", "0"},
            {"secure", "wake_gesture_enabled", "0"},
            // v4.0 One UI 9 leak closures (USB buzz, Side-Button long-press, palm screenshot, Edge handle, tap audio, ring vibe)
            {"secure", "charging_vibration_enabled", "0"},
            {"global", "function_key_config_longpress_type", "0"},
            {"system", "surface_palm_swipe", "0"},
            {"system", "surface_palm_touch", "0"},
            {"secure", "edge_enable", "0"},
            {"system", "sound_effects_enabled", "0"},
            {"system", "vibrate_when_ringing", "0"},
            // v5.0 One UI 9 leak closures (AOSP Ambient Display, 3 Samsung SEM vibration motor registers, lockscreen alerts, dock/DTMF tones, multi-finger/one-handed gestures)
            {"global", "ambient_enabled", "0"},
            {"global", "ambient_tilt_to_wake", "0"},
            {"global", "ambient_touch_to_wake", "0"},
            {"system", "SEM_VIBRATION_NOTIFICATION_INTENSITY", "0"},
            {"system", "VIB_RECVCALL_MAGNITUDE", "0"},
            {"system", "SEM_VIBRATION_FORCE_TOUCH_INTENSITY", "0"},
            {"secure", "lock_screen_show_notifications", "0"},
            {"secure", "lock_screen_show_notifications_on_keyguard", "0"},
            {"global", "dock_sounds_enabled", "0"},
            {"system", "dtmf_tone", "0"},
            {"global", "four_finger_gesture", "0"},
            {"system", "any_screen_enabled", "0"},
            // v7.0 Zero-Drain radio scan killers (stops hidden 15-60s background Wi-Fi/BLE scan wakeups during Stealth)
            {"global", "wifi_scan_always_enabled", "0"},
            {"global", "ble_scan_always_enabled", "0"},
    };
    /** Opt-in Emergency SOS suppression (enabled only when user passes block-sos). */
    private static final String[][] STEALTH_SOS_SETTINGS = {
            {"secure", "emergency_gesture_enabled", "0"},
            {"system", "send_emergency_message", "0"},
    };
    static volatile boolean stealthGhostRun;
    static volatile long stealthBurstUntil;
    private static final ExecutorService REBLANK_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "stealth-reblank");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicInteger REBLANK_GEN = new AtomicInteger(0);
    private static final String[] ARMOR_DEFAULT_PACKAGES = {
            "io.github.akane599.umbra",
            "moe.shizuku.privileged.api",
            "com.termux",
            "com.termux.api",
            "com.termux.boot",
    };

    private static boolean keysStarted;
    private static int keyDeviceCount;
    private static final List<FileDescriptor> KEY_FDS = Collections.synchronizedList(new ArrayList<>());
    private static final int EVIOCGRAB = 0x40044590;
    private static volatile boolean keysGrabbed;
    private static volatile boolean nativeGrabLoaded;
    private static volatile String nativeGrabStatus = "uninit";

    private static native int nativeEvdevGrab(int fd, int grab);

    private static void initNativeGrab(String[] args) {
        List<String> candidates = new ArrayList<>();
        if (args != null && args.length >= 2 && args[1] != null && !args[1].trim().isEmpty()) {
            candidates.add(args[1].trim() + "/libumbra_evgrab.so");
        }
        String cp = System.getProperty("java.class.path");
        if (cp != null && !cp.isEmpty()) {
            File apkParent = new File(cp.split(":")[0]).getParentFile();
            if (apkParent != null) {
                candidates.add(new File(apkParent, "lib/arm64/libumbra_evgrab.so").getAbsolutePath());
                candidates.add(new File(apkParent, "lib/arm64-v8a/libumbra_evgrab.so").getAbsolutePath());
            }
        }
        for (String path : candidates) {
            try {
                File f = new File(path);
                if (f.exists() && f.isFile()) {
                    System.load(f.getAbsolutePath());
                    nativeGrabLoaded = true;
                    nativeGrabStatus = "loaded:" + f.getName();
                    return;
                }
            } catch (Throwable t) {
                nativeGrabStatus = "err:" + describe(t);
            }
        }
        try {
            System.loadLibrary("umbra_evgrab");
            nativeGrabLoaded = true;
            nativeGrabStatus = "loaded:sys";
        } catch (Throwable t) {
            nativeGrabLoaded = false;
            if ("uninit".equals(nativeGrabStatus)) nativeGrabStatus = "unavailable:" + describe(t);
        }
    }

    private static int extractRawFd(FileDescriptor fd) {
        if (fd == null || !fd.valid()) return -1;
        try {
            Method m = FileDescriptor.class.getDeclaredMethod("getInt$");
            m.setAccessible(true);
            return (Integer) m.invoke(fd);
        } catch (Throwable ignored) {
        }
        try {
            java.lang.reflect.Field f = FileDescriptor.class.getDeclaredField("descriptor");
            f.setAccessible(true);
            return f.getInt(fd);
        } catch (Throwable ignored) {
        }
        return -1;
    }

    /** Exclusive Linux kernel evdev grab (ioctl EVIOCGRAB): Android InputReader receives ZERO key events while active. */
    private static int setEvdevGrab(boolean grab) {
        int ok = 0;
        List<FileDescriptor> snap;
        synchronized (KEY_FDS) {
            snap = new ArrayList<>(KEY_FDS);
        }
        if (nativeGrabLoaded) {
            for (FileDescriptor fd : snap) {
                int rawFd = extractRawFd(fd);
                if (rawFd < 0) continue;
                try {
                    int rc = nativeEvdevGrab(rawFd, grab ? 1 : 0);
                    if (rc == 0) {
                        ok++;
                    } else {
                        emit("log eviocgrab-native fd=" + rawFd + " grab=" + grab + " rc=" + rc);
                    }
                } catch (Throwable t) {
                    emit("log eviocgrab-native-ex " + describe(t));
                }
            }
            keysGrabbed = grab && ok > 0;
            return ok;
        }
        try {
            Class<?> libcore = Class.forName("libcore.io.Libcore");
            Object os = libcore.getField("os").get(null);
            Method ioctlInt = null;
            for (Method m : os.getClass().getMethods()) {
                if ("ioctlInt".equals(m.getName()) && m.getParameterTypes().length == 3) {
                    ioctlInt = m;
                    break;
                }
            }
            if (ioctlInt == null) return 0;
            Class<?> argType = ioctlInt.getParameterTypes()[2];
            for (FileDescriptor fd : snap) {
                if (fd == null || !fd.valid()) continue;
                try {
                    if (argType == int.class) {
                        ioctlInt.invoke(os, fd, EVIOCGRAB, grab ? 1 : 0);
                    } else {
                        Object ref = argType.getConstructor(int.class).newInstance(grab ? 1 : 0);
                        ioctlInt.invoke(os, fd, EVIOCGRAB, ref);
                    }
                    ok++;
                } catch (Throwable t) {
                    emit("log eviocgrab-fd " + describe(t));
                }
            }
        } catch (Throwable t) {
            emit("log eviocgrab " + describe(t));
        }
        keysGrabbed = grab && ok > 0;
        return ok;
    }
    static boolean volUp, volDown, comboFired;
    /** Secret Stealth Mode exit: Vol+ -> Vol- -> Vol+ -> Vol- (4 alternating taps, zero Power button = zero Emergency SOS / Screenshot). */
    static volatile int[] stealthSeq = {KEY_VOLUMEUP, KEY_VOLUMEDOWN, KEY_VOLUMEUP, KEY_VOLUMEDOWN};
    static volatile int[] stealthSeqAlt = {KEY_VOLUMEDOWN, KEY_VOLUMEUP, KEY_VOLUMEDOWN, KEY_VOLUMEUP};
    private static final long STEALTH_SEQ_TIMEOUT_MS = 5000L;
    static final long STEALTH_DEBOUNCE_MS = 50L;
    static final long STEALTH_VOLUP_HOLD_FAILSAFE_MS = 6500L;
    static LongSupplier uptimeClock = SystemClock::elapsedRealtime;
    static int stealthSeqPos;
    static int stealthSeqAltPos;
    static long stealthSeqLastAt;
    static long stealthLastVolUpAt;
    static long stealthLastVolDownAt;
    static volatile long stealthVolUpDownAt;
    static volatile int stealthVolUpHoldGen;

    // StatusBarManager.DISABLE_* / DISABLE2_*: what "system off" (full lock) and "system quiet" (dimmed lock) turn
    // off while touch lock is on.
    private static final int DISABLE_EXPAND = 0x00010000;
    private static final int DISABLE_NOTIFICATION_ICONS = 0x00020000;
    private static final int DISABLE_NOTIFICATION_ALERTS = 0x00040000;
    private static final int DISABLE_SYSTEM_INFO = 0x00100000;
    private static final int DISABLE_HOME = 0x00200000;
    private static final int DISABLE_BACK = 0x00400000;
    private static final int DISABLE_CLOCK = 0x00800000;
    private static final int DISABLE_RECENT = 0x01000000;
    private static final int DISABLE_SEARCH = 0x02000000;
    private static final int DISABLE_ONGOING_CALL_CHIP = 0x04000000;
    private static final int DISABLE2_QUICK_SETTINGS = 1;
    private static final int DISABLE2_SYSTEM_ICONS = 1 << 1;
    private static final int DISABLE2_NOTIFICATION_SHADE = 1 << 2;
    private static final int LOCK_DISABLE = DISABLE_EXPAND | DISABLE_NOTIFICATION_ALERTS | DISABLE_HOME
            | DISABLE_BACK | DISABLE_RECENT | DISABLE_SEARCH;
    private static final int LOCK_DISABLE2 = DISABLE2_QUICK_SETTINGS | DISABLE2_NOTIFICATION_SHADE;
    /** Empties the status bar, which sits above any overlay and would stay bright over a dimmed lock. */
    private static final int QUIET_DISABLE = DISABLE_NOTIFICATION_ICONS | DISABLE_SYSTEM_INFO | DISABLE_CLOCK
            | DISABLE_ONGOING_CALL_CHIP;
    private static final int QUIET_DISABLE2 = DISABLE2_SYSTEM_ICONS;

    /**
     * Identifies our disable request to StatusBarManagerService, which links to its death: if this
     * process dies for any reason, the system drops the flags by itself.
     */
    private static final IBinder SYSTEM_TOKEN = new Binder();
    private static Object statusBar;
    private static volatile boolean systemOff;

    private PanelServer() {
    }

    public static void main(String[] args) {
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> emit("log uncaught " + t.getName() + " " + describe(e)));
        initNativeGrab(args);
        String watch = startClientWatchdog(args);
        emit("ready sdk=" + Build.VERSION.SDK_INT + " uid=" + android.os.Process.myUid() + " watch=" + watch + " evgrab=" + nativeGrabStatus);
        try {
            loop();
        } catch (Throwable t) {
            emit("log loop " + describe(t));
        } finally {
            restoreAndExit();
        }
    }

    // ------------------------------------------------------------------ command loop

    private static void loop() throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split("\\s+", 2);
            String cmd = parts[0];
            String arg = parts.length > 1 ? parts[1].trim() : "";
            try {
                switch (cmd) {
                    case "ping":
                        emit("ok ping pong");
                        break;
                    case "off":
                        emit("ok off " + setPower(false, arg));
                        break;
                    case "on":
                        emit("ok on " + turnOn());
                        break;
                    case "release":
                        // System went to sleep: DisplayPowerController owns the panel now, leave it alone.
                        synchronized (POWER_LOCK) {
                            panelOff = false;
                            offMethod = "";
                            offTokens = null;
                        }
                        emit("ok release");
                        break;
                    case "hold":
                        emit("ok hold " + startHolder(arg));
                        break;
                    case "keys":
                        emit("ok keys " + startKeyMonitor());
                        break;
                    case "collapse":
                        emit("ok collapse " + run("/system/bin/cmd", "statusbar", "collapse"));
                        break;
                    case "wake":
                        emit("ok wake " + run("/system/bin/input", "keyevent", "224"));
                        break;
                    case "sleep":
                        // KEYCODE_SLEEP: the system goes to sleep (and locks) as if the power key was pressed.
                        int rc = run("/system/bin/input", "keyevent", "223");
                        if (rc == 0) emit("ok sleep");
                        else emit("err sleep input exited " + rc);
                        break;
                    case "system":
                        emit("ok system " + systemUi(systemFlags(arg)));
                        break;
                    case "grant":
                        emit("ok grant " + grant(arg));
                        break;
                    case "stealth":
                        emit("ok stealth " + stealth(arg));
                        break;
                    case "armor":
                        emit("ok armor " + applyOneUiArmor(arg));
                        break;
                    case "inject":
                        emit("ok inject " + inject(arg));
                        break;
                    case "diag":
                        emit("ok diag " + diag());
                        break;
                    case "exit":
                        return;
                    default:
                        emit("err " + cmd + " unknown command");
                }
            } catch (Throwable t) {
                emit("err " + cmd + " " + describe(t));
            }
        }
    }

    private static final PrintStream OUT = utf8Stdout();

    private static PrintStream utf8Stdout() {
        try {
            return new PrintStream(new FileOutputStream(FileDescriptor.out), false, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return System.out;
        }
    }

    static void emit(String s) {
        synchronized (OUT_LOCK) {
            OUT.print(s.replace('\n', ' '));
            OUT.print('\n');
            OUT.flush();
        }
    }

    private static String describe(Throwable t) {
        while (t instanceof InvocationTargetException && t.getCause() != null) t = t.getCause();
        StringBuilder sb = new StringBuilder(t.getClass().getSimpleName());
        if (t.getMessage() != null) sb.append(": ").append(t.getMessage());
        Throwable c = t.getCause();
        if (c != null && c != t) sb.append(" <- ").append(c.getClass().getSimpleName()).append(c.getMessage() != null ? ": " + c.getMessage() : "");
        return sb.toString();
    }

    // ------------------------------------------------------------------ client watchdog

    /**
     * Restores the panel and exits if the client (app) process dies. If /proc/PID is not visible
     * (hidepid), the watchdog is disabled; relying on stdin EOF beats turning the panel on by mistake.
     * Comparing cmdline guards against pid reuse.
     */
    private static String startClientWatchdog(String[] args) {
        if (args == null || args.length == 0) return "none";
        final int pid;
        try {
            pid = Integer.parseInt(args[0].trim());
        } catch (NumberFormatException e) {
            return "bad-arg";
        }
        final String cmdline = readCmdline(pid);
        if (cmdline == null || cmdline.isEmpty()) return "unavailable";
        Thread t = new Thread(() -> {
            while (true) {
                SystemClock.sleep(1000);
                if (!cmdline.equals(readCmdline(pid))) {
                    // Restore the panel first; writing to stdout (broken pipe) may kill the process.
                    restoreAndExit();
                }
            }
        }, "client-watchdog");
        t.setDaemon(true);
        t.start();
        return Integer.toString(pid);
    }

    private static String readCmdline(int pid) {
        try {
            String s = readFully("/proc/" + pid + "/cmdline");
            int nul = s.indexOf('\0');
            return nul >= 0 ? s.substring(0, nul) : s;
        } catch (IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ panel power

    static String setPower(boolean on, String pref) throws Exception {
        synchronized (POWER_LOCK) {
            return setPowerLocked(on, pref);
        }
    }

    private static String setPowerLocked(boolean on, String pref) throws Exception {
        if (!on && exiting) throw new IllegalStateException("exiting");
        if (pref == null || pref.isEmpty()) pref = "auto";
        int mode = on ? POWER_MODE_NORMAL : POWER_MODE_OFF;
        Exception surfaceError = null;

        if (!"dm".equals(pref)) {
            try {
                // Turning off: only the default display's panel (leaves a foldable's outer screen alone).
                // Turning on: only the panels we turned off; never light a panel the system keeps off.
                List<IBinder> tokens = on && offTokens != null ? offTokens : targetTokens();
                int n = surfacePower(tokens, mode);
                panelOff = !on;
                offMethod = on ? "" : "surface";
                offTokens = on ? null : tokens;
                return "surface displays=" + n;
            } catch (Exception e) {
                surfaceError = e;
                if ("surface".equals(pref)) throw e;
            }
        }

        if (Build.VERSION.SDK_INT >= 35) {
            boolean ok;
            try {
                ok = displayManagerPower(on);
            } catch (Exception e) {
                throw new IllegalStateException("dm: " + describe(e)
                        + (surfaceError != null ? " | surface: " + describe(surfaceError) : ""));
            }
            if (ok) {
                panelOff = !on;
                offMethod = on ? "" : "dm";
                offTokens = null;
                return "dm" + (surfaceError != null ? " (surface: " + describe(surfaceError) + ")" : "");
            }
            throw new IllegalStateException("requestDisplayPower returned false"
                    + (surfaceError != null ? " | surface: " + describe(surfaceError) : ""));
        }
        throw surfaceError != null ? surfaceError : new IllegalStateException("no usable method");
    }

    private static String turnOn() throws Exception {
        Boolean interactive = isInteractive();
        synchronized (POWER_LOCK) {
            return turnOnLocked(interactive);
        }
    }

    private static String turnOnLocked(Boolean interactive) throws Exception {
        if (Boolean.FALSE.equals(interactive)) {
            // Device is asleep: turning the panel on now would light the screen while the system thinks it is off.
            // DisplayPowerController restores the panel to normal on wake anyway.
            panelOff = false;
            offMethod = "";
            offTokens = null;
            return "skipped-asleep";
        }
        String method = "dm".equals(offMethod) ? "dm" : "auto";
        return setPowerLocked(true, method);
    }

    /**
     * Some ROMs turn the panel back on by themselves (notification, rotation, brightness event, etc.).
     * The holder periodically reapplies the off power mode for as long as the session lasts. It backs
     * off if the device has gone to sleep or the power key was just pressed.
     */
    private static synchronized String startHolder(String arg) {
        int sec;
        try {
            sec = Math.max(1, Math.min(60, Integer.parseInt(arg.trim())));
        } catch (NumberFormatException e) {
            sec = 3;
        }
        holdIntervalSec = sec;
        if (holder != null) return "updated=" + sec + "s";
        holder = new Thread(() -> {
            boolean wasInteractive = true;
            long lastPeriodicOff = 0L;
            while (true) {
                try {
                    // Adaptive Stealth polling: 50ms burst for 3s after any Power/wake event,
                    // then 1000ms idle (cuts idle Binder IPC by ~95%).
                    long sleepMs;
                    if (stealthActive) {
                        sleepMs = (SystemClock.elapsedRealtime() < stealthBurstUntil) ? 50L : 1000L;
                    } else {
                        sleepMs = Math.max(1, holdIntervalSec) * 1000L;
                    }
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    return;
                }
                if (!panelOff || !"surface".equals(offMethod)) {
                    wasInteractive = true;
                    continue;
                }
                if (!stealthActive && SystemClock.elapsedRealtime() < holdSuspendedUntil) continue;
                Boolean interactive = isInteractive();
                boolean nowInteractive = !Boolean.FALSE.equals(interactive);
                long now = SystemClock.elapsedRealtime();
                synchronized (POWER_LOCK) {
                    if (!panelOff || !"surface".equals(offMethod)) continue;
                    if (!nowInteractive) {
                        wasInteractive = false;
                        if (!stealthActive) {
                            panelOff = false;
                            offMethod = "";
                            offTokens = null;
                        }
                        continue;
                    }
                    boolean justWoke = !wasInteractive;
                    wasInteractive = true;
                    if (stealthActive && !justWoke && (now - lastPeriodicOff) < Math.max(1, holdIntervalSec) * 1000L) {
                        continue;
                    }
                    List<IBinder> tokens = offTokens;
                    if (tokens == null) continue;
                    try {
                        surfacePower(tokens, POWER_MODE_OFF);
                        lastPeriodicOff = now;
                    } catch (Exception e) {
                        emit("log hold " + describe(e));
                    }
                    if (stealthActive && justWoke) {
                        stealthBurstUntil = SystemClock.elapsedRealtime() + 3000L;
                        // Dead Phone profile sends KEYCODE_SLEEP (<1ms) to kill lockscreen/fingerprint;
                        // Ghost Run profile keeps foreground apps running with panel OFF + black shield only.
                        if (!stealthGhostRun) {
                            injectKey(KeyEvent.KEYCODE_SLEEP);
                        }
                        scheduleStealthReblank();
                    }
                }
            }
        }, "holder");
        holder.setDaemon(true);
        holder.start();
        return sec + "s";
    }

    /** Coalesced generation-stamped re-blank worker (zero thread storms on rapid Power mashing). */
    private static void scheduleStealthReblank() {
        stealthBurstUntil = SystemClock.elapsedRealtime() + 3000L;
        final int gen = REBLANK_GEN.incrementAndGet();
        REBLANK_EXECUTOR.execute(() -> {
            long[] delays = {0L, 40L, 120L, 260L, 500L, 900L};
            for (long d : delays) {
                if (d > 0) SystemClock.sleep(d);
                if (gen != REBLANK_GEN.get() || !stealthActive || exiting) return;
                if (Boolean.FALSE.equals(isInteractive())) continue;
                synchronized (POWER_LOCK) {
                    if (gen != REBLANK_GEN.get() || !stealthActive || exiting || !panelOff || !"surface".equals(offMethod)) continue;
                    List<IBinder> tokens = offTokens;
                    if (tokens == null) continue;
                    try {
                        surfacePower(tokens, POWER_MODE_OFF);
                    } catch (Exception e) {
                        emit("log stealth-reblank " + describe(e));
                    }
                }
            }
        });
    }

    /**
     * The way out of the process (client died, stdin closed, "exit"). Holds POWER_LOCK from the check until the
     * process is gone, so an "off" that is still running finishes first and is undone here, and none can start after.
     */
    static void restoreAndExit() {
        synchronized (POWER_LOCK) {
            exiting = true;
            // Restore One UI stealth overrides (AOD, wake gestures, edge lighting, DND) before exiting.
            if (stealthActive || new File(STEALTH_BACKUP_PATH).exists()) {
                try {
                    stealth("off");
                } catch (Throwable t) {
                    emit("log restore-stealth " + describe(t));
                }
            }
            // Give the system UI back (the system would also do it once we die).
            if (systemOff) {
                try {
                    systemUi(new int[] {0, 0});
                } catch (Throwable t) {
                    emit("log restore-system " + describe(t));
                }
            }
            // Then turn the panel back on if we turned it off. PM_LOCK is a leaf, so reading the power state while
            // holding POWER_LOCK is safe, and it is current even if we waited for an "off" above.
            if (panelOff) {
                try {
                    turnOnLocked(isInteractive());
                } catch (Throwable t) {
                    emit("log restore " + describe(t));
                }
            }
            endInjection();
            exitProcess.run();
        }
    }

    private static int surfacePower(List<IBinder> tokens, int mode) throws Exception {
        for (IBinder token : tokens) {
            powerModeSetter.set(token, mode);
        }
        return tokens.size();
    }

    private static void setDisplayPowerMode(IBinder token, int mode) throws Exception {
        Method setMode = setPowerModeMethod;
        if (setMode == null) {
            setMode = Class.forName("android.view.SurfaceControl")
                    .getMethod("setDisplayPowerMode", IBinder.class, int.class);
            setPowerModeMethod = setMode;
        }
        setMode.invoke(null, token, mode);
    }

    /**
     * Panels to turn off: the physical panel logical display 0 is currently bound to, so that on
     * foldables we don't toggle the other panel the system keeps off. Falls back to all panels.
     */
    private static List<IBinder> targetTokens() throws Exception {
        List<IBinder> all = physicalTokens();
        if (all.size() <= 1) return all;
        Long id = defaultPhysicalId();
        if (id != null && tokenMethod != null) {
            try {
                Object t = tokenMethod.invoke(null, id);
                if (t instanceof IBinder) return Collections.singletonList((IBinder) t);
            } catch (Exception e) {
                emit("log default-token " + describe(e));
            }
        }
        return all;
    }

    /** DisplayManagerGlobal.getDisplayInfo(0).address → DisplayAddress.Physical#getPhysicalDisplayId. */
    private static Long defaultPhysicalId() {
        try {
            Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = dmgClass.getDeclaredMethod("getInstance").invoke(null);
            Object info = dmg.getClass().getMethod("getDisplayInfo", int.class).invoke(dmg, 0);
            if (info == null) return null;
            Object addr = info.getClass().getField("address").get(info);
            if (addr == null) return null;
            return (Long) addr.getClass().getMethod("getPhysicalDisplayId").invoke(addr);
        } catch (Throwable t) {
            return null;
        }
    }

    private static synchronized List<IBinder> physicalTokens() throws Exception {
        if (cachedTokens != null && !cachedTokens.isEmpty()) return cachedTokens;
        List<IBinder> list = new ArrayList<>();
        Class<?> sc = Class.forName("android.view.SurfaceControl");

        // Android 10-13: on SurfaceControl
        try {
            Method ids = sc.getMethod("getPhysicalDisplayIds");
            Method tok = sc.getMethod("getPhysicalDisplayToken", long.class);
            long[] arr = (long[]) ids.invoke(null);
            if (arr != null) for (long id : arr) addToken(list, tok.invoke(null, id));
            tokenMethod = tok;
        } catch (NoSuchMethodException ignored) {
            // Android 14+: moved to DisplayControl
        }

        if (list.isEmpty() && Build.VERSION.SDK_INT >= 34) {
            Class<?> dc = displayControl();
            if (dc != null) {
                Method ids = dc.getMethod("getPhysicalDisplayIds");
                Method tok = dc.getMethod("getPhysicalDisplayToken", long.class);
                long[] arr = (long[]) ids.invoke(null);
                if (arr != null) for (long id : arr) addToken(list, tok.invoke(null, id));
                tokenMethod = tok;
            }
        }

        if (list.isEmpty()) {
            try {
                addToken(list, sc.getMethod("getInternalDisplayToken").invoke(null));
            } catch (NoSuchMethodException ignored) {
            }
        }

        if (list.isEmpty()) {
            throw new IllegalStateException("no physical display token found"
                    + (displayControlError != null ? " (DisplayControl: " + describe(displayControlError) + ")" : ""));
        }
        cachedTokens = list;
        return list;
    }

    private static void addToken(List<IBinder> list, Object o) {
        if (o instanceof IBinder) list.add((IBinder) o);
    }

    private static synchronized Class<?> displayControl() {
        if (displayControlClass != null || displayControlError != null) return displayControlClass;
        try {
            String cp = System.getenv("SYSTEMSERVERCLASSPATH");
            if (cp == null || cp.isEmpty()) cp = "/system/framework/services.jar";
            Class<?> factory = Class.forName("com.android.internal.os.ClassLoaderFactory");
            Method create = factory.getDeclaredMethod("createClassLoader", String.class, String.class, String.class,
                    ClassLoader.class, int.class, boolean.class, String.class);
            ClassLoader loader = (ClassLoader) create.invoke(null, cp, null, null,
                    ClassLoader.getSystemClassLoader(), 0, true, null);
            Class<?> dc = loader.loadClass("com.android.server.display.DisplayControl");
            Method loadLibrary = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
            loadLibrary.setAccessible(true);
            loadLibrary.invoke(Runtime.getRuntime(), dc, "android_servers");
            displayControlClass = dc;
        } catch (Throwable t) {
            displayControlError = t;
        }
        return displayControlClass;
    }

    /** Official (hidden) API on Android 15+. Freezes screen content on some devices, so it's only a fallback. */
    private static boolean displayManagerPower(boolean on) throws Exception {
        Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object dmg = dmgClass.getDeclaredMethod("getInstance").invoke(null);
        try {
            Method m = dmg.getClass().getMethod("requestDisplayPower", int.class, boolean.class);
            return (Boolean) m.invoke(dmg, 0, on);
        } catch (NoSuchMethodException e) {
            // Possible newer signature: requestDisplayPower(displayId, state) — Display.STATE_ON=2, STATE_OFF=1
            Method m = dmg.getClass().getMethod("requestDisplayPower", int.class, int.class);
            Object r = m.invoke(dmg, 0, on ? 2 : 1);
            return !(r instanceof Boolean) || (Boolean) r;
        }
    }

    /** Called by the holder every few seconds; reflection lookups are done once and cached. */
    private static Boolean isInteractive() {
        synchronized (PM_LOCK) {
            return isInteractiveLocked();
        }
    }

    private static Boolean isInteractiveLocked() {
        try {
            if (interactiveMethod == null) {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, "power");
                Object pm = Class.forName("android.os.IPowerManager$Stub")
                        .getMethod("asInterface", IBinder.class).invoke(null, b);
                try {
                    interactiveMethod = pm.getClass().getMethod("isInteractive");
                    interactiveNeedsDisplayId = false;
                } catch (NoSuchMethodException e) {
                    interactiveMethod = pm.getClass().getMethod("isDisplayInteractive", int.class);
                    interactiveNeedsDisplayId = true;
                }
                powerManager = pm;
            }
            return interactiveNeedsDisplayId
                    ? (Boolean) interactiveMethod.invoke(powerManager, 0)
                    : (Boolean) interactiveMethod.invoke(powerManager);
        } catch (Throwable t) {
            interactiveMethod = null;
            powerManager = null;
            return null;
        }
    }

    // ------------------------------------------------------------------ key monitor

    private static synchronized String startKeyMonitor() {
        if (keysStarted) return "devices=" + keyDeviceCount;
        keysStarted = true;
        List<String> paths = findKeyDevices();
        StringBuilder failed = new StringBuilder();
        for (String path : paths) {
            try {
                final FileInputStream in = new FileInputStream(path);
                KEY_FDS.add(in.getFD());
                Thread t = new Thread(() -> readEvents(in), "keys:" + path);
                t.setDaemon(true);
                t.start();
                keyDeviceCount++;
            } catch (IOException | SecurityException e) {
                failed.append(' ').append(new File(path).getName());
            }
        }
        if (keyDeviceCount == 0) throw new IllegalStateException("could not open input devices:" + failed);
        return "devices=" + keyDeviceCount + (failed.length() > 0 ? " failed=" + failed.toString().trim() : "");
    }

    /** Picks the event devices in /proc/bus/input/devices that report volume or power keys. */
    static List<String> findKeyDevices() {
        List<String> result = new ArrayList<>();
        try {
            result.addAll(parseKeyDevices(readFully("/proc/bus/input/devices")));
        } catch (Throwable ignored) {
        }
        if (result.isEmpty()) {
            File[] all = new File("/dev/input").listFiles();
            if (all != null) for (File f : all) if (f.getName().startsWith("event")) result.add(f.getAbsolutePath());
        }
        return result;
    }

    static List<String> parseKeyDevices(String text) {
        List<String> result = new ArrayList<>();
        for (String block : text.split("\\n\\s*\\n")) {
            String handler = null;
            String keys = null;
            for (String l : block.split("\\n")) {
                l = l.trim();
                if (l.startsWith("H: Handlers=")) {
                    for (String h : l.substring("H: Handlers=".length()).trim().split("\\s+")) {
                        if (h.startsWith("event")) handler = h;
                    }
                } else if (l.startsWith("B: KEY=")) {
                    keys = l.substring("B: KEY=".length()).trim();
                }
            }
            if (handler != null && keys != null
                    && (hasBit(keys, KEY_VOLUMEUP) || hasBit(keys, KEY_VOLUMEDOWN) || hasBit(keys, KEY_POWER))) {
                result.add("/dev/input/" + handler);
            }
        }
        return result;
    }

    private static String readFully(String path) throws IOException {
        // /proc files report a size of 0; read until EOF.
        try (FileInputStream in = new FileInputStream(path)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) bos.write(b, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** Kernel bitmap: most significant word first; word size may be 64 or 32 bits, so both are tried. */
    static boolean hasBit(String bitmap, int bit) {
        String[] words = bitmap.trim().split("\\s+");
        for (int wordBits : new int[]{64, 32}) {
            int idx = bit / wordBits;
            int pos = bit % wordBits;
            int fromRight = words.length - 1 - idx;
            if (fromRight < 0) continue;
            try {
                long w = Long.parseUnsignedLong(words[fromRight], 16);
                if (((w >>> pos) & 1L) != 0) return true;
            } catch (NumberFormatException ignored) {
            }
        }
        return false;
    }

    private static void readEvents(InputStream in) {
        int size = android.os.Process.is64Bit() ? 24 : 16;
        byte[] buf = new byte[size * 64];
        ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.nativeOrder());
        int filled = 0;
        try {
            while (true) {
                int n = in.read(buf, filled, buf.length - filled);
                if (n < 0) break;
                filled += n;
                int off = 0;
                while (filled - off >= size) {
                    int type = bb.getShort(off + size - 8) & 0xffff;
                    int code = bb.getShort(off + size - 6) & 0xffff;
                    int value = bb.getInt(off + size - 4);
                    onInputEvent(type, code, value);
                    off += size;
                }
                if (off > 0) {
                    System.arraycopy(buf, off, buf, 0, filled - off);
                    filled -= off;
                }
            }
        } catch (IOException e) {
            emit("log keys " + describe(e));
        }
    }

    static synchronized void onInputEvent(int type, int code, int value) {
        if (type != EV_KEY) return;
        switch (code) {
            case KEY_VOLUMEUP:
                volUp = value != 0;
                break;
            case KEY_VOLUMEDOWN:
                volDown = value != 0;
                break;
            case KEY_POWER:
                if (value == 1) {
                    if (stealthActive) {
                        if (!stealthGhostRun) {
                            injectKey(KeyEvent.KEYCODE_SLEEP);
                        }
                        scheduleStealthReblank();
                    } else {
                        holdSuspendedUntil = SystemClock.elapsedRealtime() + 4000;
                    }
                    emit("evt power");
                }
                return;
            default:
                return;
        }
        if (!stealthActive) {
            if (volUp && volDown) {
                if (!comboFired) {
                    comboFired = true;
                    emit("evt combo");
                }
            } else if (!volUp && !volDown) {
                comboFired = false;
            }
        } else {
            // v6.0 Zero-Lockout Stealth Key Engine:
            // 1) Independent per-key 50ms debounce (many devices split Vol+ and Vol- across separate /dev/input/event* nodes).
            // 2) Accepts BOTH primary pattern (e.g. +-+-) AND mirror pattern (-+-+) so starting from either end works.
            // 3) Guaranteed Zero-Lockout Failsafe: holding Vol+ continuously for ~2.8s ALWAYS exits Stealth Mode.
            long now = uptimeClock.getAsLong();
            if (code == KEY_VOLUMEUP) {
                if (value == 0) {
                    stealthVolUpDownAt = 0L;
                    stealthVolUpHoldGen++;
                    return;
                }
                if (value == 1) {
                    stealthVolUpDownAt = now;
                    final int holdGen = ++stealthVolUpHoldGen;
                    Thread holdWatch = new Thread(() -> {
                        SystemClock.sleep(STEALTH_VOLUP_HOLD_FAILSAFE_MS);
                        synchronized (PanelServer.class) {
                            if (stealthActive && holdGen == stealthVolUpHoldGen && stealthVolUpDownAt > 0L) {
                                triggerStealthExit();
                            }
                        }
                    }, "stealth-volup-failsafe");
                    holdWatch.setDaemon(true);
                    holdWatch.start();
                } else if (value == 2) {
                    // Kernel auto-repeat while Vol+ is held down: check elapsed time cleanly even in unit tests.
                    if (stealthVolUpDownAt > 0L && (now - stealthVolUpDownAt) >= STEALTH_VOLUP_HOLD_FAILSAFE_MS) {
                        triggerStealthExit();
                    }
                    return;
                }
            }
            if (value != 1) return;

            if (code == KEY_VOLUMEUP) {
                if (stealthLastVolUpAt > 0 && (now - stealthLastVolUpAt) < STEALTH_DEBOUNCE_MS) return;
                stealthLastVolUpAt = now;
            } else if (code == KEY_VOLUMEDOWN) {
                if (stealthLastVolDownAt > 0 && (now - stealthLastVolDownAt) < STEALTH_DEBOUNCE_MS) return;
                stealthLastVolDownAt = now;
            }

            if ((stealthSeqPos > 0 || stealthSeqAltPos > 0) && (now - stealthSeqLastAt) > STEALTH_SEQ_TIMEOUT_MS) {
                stealthSeqPos = 0;
                stealthSeqAltPos = 0;
            }
            stealthSeqLastAt = now;

            int[] seq = stealthSeq;
            if (code == seq[stealthSeqPos]) {
                stealthSeqPos++;
                if (stealthSeqPos == seq.length) {
                    triggerStealthExit();
                    return;
                }
            } else {
                stealthSeqPos = (code == seq[0]) ? 1 : 0;
            }

            int[] alt = stealthSeqAlt;
            if (alt != null && alt.length > 0) {
                if (code == alt[stealthSeqAltPos]) {
                    stealthSeqAltPos++;
                    if (stealthSeqAltPos == alt.length) {
                        triggerStealthExit();
                        return;
                    }
                } else {
                    stealthSeqAltPos = (code == alt[0]) ? 1 : 0;
                }
            }
        }
    }

    /** Immediately cancels re-blank bursts, turns the OLED panel ON (<5ms), and notifies PanelService to restore all 43 keys. */
    private static void triggerStealthExit() {
        stealthSeqPos = 0;
        stealthSeqAltPos = 0;
        stealthVolUpDownAt = 0L;
        stealthVolUpHoldGen++;
        stealthActive = false;
        stealthGhostRun = false;
        setEvdevGrab(false);
        REBLANK_GEN.incrementAndGet();
        synchronized (POWER_LOCK) {
            if (panelOff && "surface".equals(offMethod) && offTokens != null) {
                try {
                    surfacePower(offTokens, POWER_MODE_NORMAL);
                    panelOff = false;
                } catch (Throwable t) {
                    emit("log stealth-instant-on " + describe(t));
                }
            }
        }
        emit("evt stealth_combo");
    }

    // ------------------------------------------------------------------ system UI (touch lock)

    /**
     * The disable flags for a "system" command: "on" clears them all; "off" (full lock) turns off the notification
     * shade, quick settings, heads-up alerts and the home / back / recents navigation (buttons and gestures), the
     * same flags kiosk and setup screens use; "quiet" (dimmed lock) hides the clock and the status bar icons. "off" and
     * "quiet" combine. Returns {disable, disable2}.
     */
    static int[] systemFlags(String arg) {
        String[] words = arg.trim().split(" +");
        if (words.length == 1 && "on".equals(words[0])) return new int[] {0, 0};
        int what = 0;
        int what2 = 0;
        for (String w : words) {
            if ("off".equals(w)) {
                what |= LOCK_DISABLE;
                what2 |= LOCK_DISABLE2;
            } else if ("quiet".equals(w)) {
                what |= QUIET_DISABLE;
                what2 |= QUIET_DISABLE2;
            } else {
                throw new IllegalArgumentException("expected on, or off and/or quiet");
            }
        }
        return new int[] {what, what2};
    }

    /**
     * Sets the status bar disable flags ({@link #systemFlags}). Touch keeps working, so the lock's own hold-to-unlock
     * still does; the power key is never affected. Needs STATUS_BAR, which shell (Shizuku) and root both hold.
     */
    private static synchronized String systemUi(int[] flags) throws Exception {
        boolean enable = flags[0] == 0 && flags[1] == 0;
        Object sb = statusBar();
        sb.getClass().getMethod("disable", int.class, IBinder.class, String.class)
                .invoke(sb, flags[0], SYSTEM_TOKEN, CALLER_TAG);
        // Flags may already be set even if disable2 fails below: make sure exit paths restore them.
        if (!enable) systemOff = true;
        String extra = "";
        try {
            sb.getClass().getMethod("disable2", int.class, IBinder.class, String.class)
                    .invoke(sb, flags[1], SYSTEM_TOKEN, CALLER_TAG);
        } catch (NoSuchMethodException e) {
            extra = " (no disable2)";
        }
        systemOff = !enable;
        return (enable ? "restored" : "blocked") + extra;
    }

    private static synchronized Object statusBar() throws Exception {
        if (statusBar == null) {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, "statusbar");
            if (b == null) throw new IllegalStateException("statusbar service not found");
            statusBar = Class.forName("com.android.internal.statusbar.IStatusBarService$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, b);
        }
        return statusBar;
    }

    private static final String CALLER_TAG = "io.github.akane599.umbra";

    // ------------------------------------------------------------------ touch relay (touch lock)

    private static final int INJECT_ASYNC = 0;
    private static final int SOURCE_CLASS_POINTER = 0x2;
    private static final int MAX_POINTERS = 16;
    private static final int MAX_POINTER_ID = 31;
    private static final int MAX_SAMPLES = 5000;
    private static final long MAX_GESTURE_MS = 60_000;

    /**
     * An injected gesture the touch lock caught, to replay underneath it once it has opened a hole there (the app's
     * TouchRelay). Replays run one at a time, in order, on their own thread so the command loop stays free.
     */
    static final class Gesture {
        final int source;
        final int[] actions;
        /** Milliseconds after the first sample. */
        final long[] times;
        final int[] buttons;
        final int[][] ids;
        final int[][] tools;
        /** x, y, pressure, size for each pointer. */
        final float[][] coords;

        private Gesture(int source, int n) {
            this.source = source;
            actions = new int[n];
            times = new long[n];
            buttons = new int[n];
            ids = new int[n][];
            tools = new int[n][];
            coords = new float[n][];
        }

        /**
         * "source sample sample…", a sample being "action,ms,buttons,pointer[,pointer…]" and a pointer
         * "id:tool:x:y:pressure:size". Only takes a whole, consistent touch, DOWN to UP with every finger that goes
         * down coming up: one left down would make the system refuse every injected touch after it, adb's included.
         */
        static Gesture parse(String arg) {
            String[] tok = arg.trim().split(" +");
            if (tok.length < 3) throw new IllegalArgumentException("expected a source and two samples or more");
            int n = tok.length - 1;
            if (n > MAX_SAMPLES) throw new IllegalArgumentException("too many samples");
            Gesture g = new Gesture(Integer.parseInt(tok[0]), n);
            if ((g.source & SOURCE_CLASS_POINTER) == 0) throw new IllegalArgumentException("not a pointer source");
            for (int i = 0; i < n; i++) {
                String[] f = tok[i + 1].split(",");
                int pointers = f.length - 3;
                if (pointers < 1 || pointers > MAX_POINTERS) {
                    throw new IllegalArgumentException("sample " + i + ": bad pointer count");
                }
                g.actions[i] = Integer.parseInt(f[0]);
                g.times[i] = Long.parseLong(f[1]);
                g.buttons[i] = Integer.parseInt(f[2]);
                if (g.times[i] < (i == 0 ? 0 : g.times[i - 1])) {
                    throw new IllegalArgumentException("sample " + i + ": time goes back");
                }
                g.ids[i] = new int[pointers];
                g.tools[i] = new int[pointers];
                g.coords[i] = new float[pointers * 4];
                for (int p = 0; p < pointers; p++) {
                    String[] q = f[3 + p].split(":");
                    if (q.length != 6) throw new IllegalArgumentException("sample " + i + ": bad pointer");
                    g.ids[i][p] = Integer.parseInt(q[0]);
                    g.tools[i][p] = Integer.parseInt(q[1]);
                    for (int k = 0; k < 4; k++) {
                        float v = Float.parseFloat(q[2 + k]);
                        if (Float.isNaN(v) || Float.isInfinite(v)) {
                            throw new IllegalArgumentException("sample " + i + ": bad number");
                        }
                        g.coords[i][p * 4 + k] = v;
                    }
                }
            }
            g.checkPointers();
            if (g.times[n - 1] > MAX_GESTURE_MS) throw new IllegalArgumentException("too long");
            return g;
        }

        /** Each sample lists exactly the fingers that are down, and each one goes down and comes up once. */
        private void checkPointers() {
            int n = actions.length;
            int down = 0; // bit per pointer id
            for (int i = 0; i < n; i++) {
                int listed = 0;
                for (int id : ids[i]) {
                    if (id < 0 || id > MAX_POINTER_ID || (listed & (1 << id)) != 0) {
                        throw new IllegalArgumentException("sample " + i + ": bad pointer id");
                    }
                    listed |= 1 << id;
                }
                int index = pointerIndex(actions[i]);
                if (index >= ids[i].length) throw new IllegalArgumentException("sample " + i + ": bad pointer index");
                int changed = 1 << ids[i][index];
                boolean ok;
                switch (actions[i] & MotionEvent.ACTION_MASK) {
                    case MotionEvent.ACTION_DOWN:
                        ok = i == 0 && actions[i] == MotionEvent.ACTION_DOWN && ids[i].length == 1;
                        down = listed;
                        break;
                    case MotionEvent.ACTION_POINTER_DOWN:
                        ok = i > 0 && (down & changed) == 0 && listed == (down | changed);
                        down = listed;
                        break;
                    case MotionEvent.ACTION_MOVE:
                        ok = i > 0 && actions[i] == MotionEvent.ACTION_MOVE && listed == down;
                        break;
                    case MotionEvent.ACTION_POINTER_UP:
                        ok = i > 0 && (down & changed) != 0 && listed == down;
                        down &= ~changed;
                        break;
                    case MotionEvent.ACTION_UP:
                        ok = i == n - 1 && i > 0 && actions[i] == MotionEvent.ACTION_UP && listed == down
                                && ids[i].length == 1;
                        down = 0;
                        break;
                    default:
                        ok = false;
                }
                if (!ok) throw new IllegalArgumentException("sample " + i + ": not a consistent touch from DOWN to UP");
            }
            if ((actions[n - 1] & MotionEvent.ACTION_MASK) != MotionEvent.ACTION_UP) {
                throw new IllegalArgumentException("must end with UP");
            }
        }

        private static int pointerIndex(int action) {
            return (action & MotionEvent.ACTION_POINTER_INDEX_MASK) >> MotionEvent.ACTION_POINTER_INDEX_SHIFT;
        }

        /** Which pointers of sample [i] (indices into it) are still down after it. */
        int[] downAfter(int i) {
            int n = ids[i].length;
            switch (actions[i] & MotionEvent.ACTION_MASK) {
                case MotionEvent.ACTION_UP:
                    return new int[0];
                case MotionEvent.ACTION_POINTER_UP: {
                    int lifted = pointerIndex(actions[i]);
                    int[] out = new int[n - 1];
                    for (int p = 0, k = 0; p < n; p++) if (p != lifted) out[k++] = p;
                    return out;
                }
                default: {
                    int[] out = new int[n];
                    for (int p = 0; p < n; p++) out[p] = p;
                    return out;
                }
            }
        }

        MotionEvent event(int i, long downTime) {
            int[] all = new int[ids[i].length];
            for (int p = 0; p < all.length; p++) all[p] = p;
            return obtain(i, all, actions[i], downTime, downTime + times[i]);
        }

        /** A CANCEL for the pointers still down after sample [i] ({@link #downAfter}). */
        MotionEvent cancel(int i, long downTime, long now) {
            return obtain(i, downAfter(i), MotionEvent.ACTION_CANCEL, downTime, Math.max(now, downTime + times[i]));
        }

        private MotionEvent obtain(int i, int[] which, int action, long downTime, long eventTime) {
            int n = which.length;
            MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[n];
            MotionEvent.PointerCoords[] pc = new MotionEvent.PointerCoords[n];
            for (int k = 0; k < n; k++) {
                int p = which[k];
                props[k] = new MotionEvent.PointerProperties();
                props[k].id = ids[i][p];
                props[k].toolType = tools[i][p];
                pc[k] = new MotionEvent.PointerCoords();
                pc[k].x = coords[i][p * 4];
                pc[k].y = coords[i][p * 4 + 1];
                pc[k].pressure = coords[i][p * 4 + 2];
                pc[k].size = coords[i][p * 4 + 3];
            }
            return MotionEvent.obtain(downTime, eventTime, action, n, props, pc, 0, buttons[i],
                    1f, 1f, 0, 0, source, 0);
        }
    }

    private static final ExecutorService INJECTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "inject");
        t.setDaemon(true);
        return t;
    });

    private static final Object INJECT_LOCK = new Object();
    /**
     * The replay under way, so it can be cancelled: its gesture, when it went down, and the last of its samples the
     * system took (-1: none yet). Guarded by INJECT_LOCK.
     */
    private static Gesture injecting;
    private static long injectingDown;
    private static int injectedIndex = -1;
    /** Set once the process is exiting; no replay starts or continues after it. Guarded by INJECT_LOCK. */
    private static boolean injectClosed;
    private static Object inputManager;
    private static Method injectMethod;

    private static String inject(String arg) {
        Gesture g = Gesture.parse(arg);
        INJECTOR.execute(() -> replay(g));
        return String.valueOf(g.actions.length);
    }

    private static void replay(Gesture g) {
        long down = SystemClock.uptimeMillis();
        int last = g.actions.length - 1;
        for (int i = 0; i <= last; i++) {
            long wait = down + g.times[i] - SystemClock.uptimeMillis();
            if (wait > 0) SystemClock.sleep(wait);
            synchronized (INJECT_LOCK) {
                if (injectClosed) return;
                if (i == 0) {
                    injecting = g;
                    injectingDown = down;
                    injectedIndex = -1;
                }
                MotionEvent ev = g.event(i, down);
                // Asynchronous: false then means the system refused the event outright (it checks the touch stream
                // before queueing it), never that it reached no window. A refused DOWN usually means another tool's
                // touch is down: sending the rest, or a cancel, could end that touch instead.
                boolean ok = injectEvent(ev, INJECT_ASYNC);
                ev.recycle();
                if (ok) {
                    injectedIndex = i;
                } else {
                    emit("log inject: the system refused sample " + i + (i == 0 ? "" : "; cancelling the touch"));
                    cancelInjection();
                    return;
                }
                if (i == last) {
                    injecting = null;
                    injectedIndex = -1;
                }
            }
        }
    }

    /** Ends a replay cut short by the exit, so the system takes injected touches again. */
    private static void endInjection() {
        synchronized (INJECT_LOCK) {
            injectClosed = true;
            cancelInjection();
        }
    }

    /**
     * Ends the replay under way with a CANCEL for the fingers it has down: one left down would make the system refuse
     * every injected touch after it, adb's included. Holds INJECT_LOCK.
     */
    private static void cancelInjection() {
        Gesture g = injecting;
        int i = injectedIndex;
        injecting = null;
        injectedIndex = -1;
        // Nothing taken yet: no finger of this replay is down.
        if (g == null || i < 0 || g.downAfter(i).length == 0) return;
        MotionEvent ev = g.cancel(i, injectingDown, SystemClock.uptimeMillis());
        if (!injectEvent(ev, INJECT_ASYNC)) emit("log inject: the system refused the cancel");
        ev.recycle();
    }

    /** Injects a single hardware key press/release (<1ms, no subprocess) via InputManagerGlobal. */
    private static void injectKey(int keyCode) {
        try {
            long now = SystemClock.uptimeMillis();
            injectInputEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0), INJECT_ASYNC);
            injectInputEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0), INJECT_ASYNC);
        } catch (Throwable t) {
            emit("log injectKey " + describe(t));
        }
    }

    private static boolean injectInputEvent(InputEvent ev, int mode) {
        try {
            if (injectMethod == null) {
                Class<?> c;
                try {
                    c = Class.forName("android.hardware.input.InputManagerGlobal"); // Android 14+
                } catch (ClassNotFoundException e) {
                    c = Class.forName("android.hardware.input.InputManager");
                }
                inputManager = c.getMethod("getInstance").invoke(null);
                injectMethod = c.getMethod("injectInputEvent", InputEvent.class, int.class);
            }
            return (Boolean) injectMethod.invoke(inputManager, ev, mode);
        } catch (Throwable t) {
            emit("log inject " + describe(t));
            return false;
        }
    }

    private static boolean injectEvent(MotionEvent ev, int mode) {
        return injectInputEvent(ev, mode);
    }


    // ------------------------------------------------------------------ helper commands

    private static String grant(String pkg) throws Exception {
        if (!pkg.matches("[A-Za-z0-9_.]+")) throw new IllegalArgumentException("invalid package");
        int ok = 0;
        int total = 0;
        if (Build.VERSION.SDK_INT >= 33) {
            total++;
            if (run("/system/bin/pm", "grant", pkg, "android.permission.POST_NOTIFICATIONS") == 0) ok++;
        }
        total++;
        if (run("/system/bin/appops", "set", pkg, "SYSTEM_ALERT_WINDOW", "allow") == 0) ok++;
        total++;
        if (run("/system/bin/cmd", "deviceidle", "whitelist", "+" + pkg) == 0) ok++;
        // "Modify system settings": lets the app raise the screen timeout during a session (ScreenTimeout).
        total++;
        if (run("/system/bin/appops", "set", pkg, "WRITE_SETTINGS", "allow") == 0) ok++;
        return ok + "/" + total;
    }

    private static final long RUN_TIMEOUT_MS = 8000;

    private static int run(String... argv) throws Exception {
        return run(RUN_TIMEOUT_MS, argv);
    }

    /** Runs a tool and returns its exit code, or -1 if it didn't finish within {@code timeoutMs}. */
    static int run(long timeoutMs, String... argv) throws Exception {
        // The output isn't used. Sending it to /dev/null rather than a pipe we'd have to drain means neither the tool
        // nor a child it leaves behind can hold us up, so the timeout really bounds the call.
        Process p = new ProcessBuilder(argv).redirectErrorStream(true)
                .redirectOutput(new File("/dev/null"))
                .start();
        p.getOutputStream().close();
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            p.destroyForcibly();
            return -1;
        }
        return p.exitValue();
    }

    // ------------------------------------------------------------------ One UI 9 stealth & background armor


    // Direct Binder IPC to Android SettingsProvider (zero subprocess forks, ~20ms for 41 keys).
    private static Object settingsProvider;
    private static Method settingsCallMethod;
    private static int settingsCallArity;

    private static synchronized Object getSettingsProvider() throws Exception {
        if (settingsProvider != null) return settingsProvider;
        Class<?> amClass = Class.forName("android.app.ActivityManager");
        Object am = amClass.getMethod("getService").invoke(null);
        Object holder = am.getClass().getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
                .invoke(am, "settings", 0, SYSTEM_TOKEN, CALLER_TAG);
        if (holder == null) throw new IllegalStateException("settings provider null");
        Object provider = holder.getClass().getField("provider").get(holder);
        if (provider == null) throw new IllegalStateException("IContentProvider null");
        // Android 12+ IContentProvider.call(AttributionSource, String authority, String method, String arg, Bundle extras)
        for (Method m : provider.getClass().getMethods()) {
            if ("call".equals(m.getName())) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 5 && pt[1] == String.class && pt[2] == String.class && pt[3] == String.class && pt[4] == Bundle.class) {
                    settingsCallMethod = m;
                    settingsCallArity = 5;
                    break;
                }
            }
        }
        if (settingsCallMethod == null) throw new NoSuchMethodException("IContentProvider.call(5) not found");
        settingsProvider = provider;
        return provider;
    }

    private static Object buildShellAttributionSource() throws Exception {
        Class<?> builderCls = Class.forName("android.content.AttributionSource$Builder");
        Object b = builderCls.getConstructor(int.class).newInstance(android.os.Process.myUid());
        builderCls.getMethod("setPackageName", String.class).invoke(b, "com.android.shell");
        return builderCls.getMethod("build").invoke(b);
    }

    private static String binderSettingGet(String ns, String key) throws Exception {
        Object prov = getSettingsProvider();
        Object attr = buildShellAttributionSource();
        Bundle extras = new Bundle();
        extras.putInt("_user", 0);
        Bundle res = (Bundle) settingsCallMethod.invoke(prov, attr, "settings", "GET_" + ns, key, extras);
        if (res == null) return "null";
        String v = res.getString("value");
        return v == null ? "null" : v;
    }

    private static void binderSettingPut(String ns, String key, String val) throws Exception {
        Object prov = getSettingsProvider();
        Object attr = buildShellAttributionSource();
        Bundle extras = new Bundle();
        extras.putString("value", val);
        extras.putInt("_user", 0);
        settingsCallMethod.invoke(prov, attr, "settings", "PUT_" + ns, key, extras);
    }

    private static void binderSettingDelete(String ns, String key) throws Exception {
        Object prov = getSettingsProvider();
        Object attr = buildShellAttributionSource();
        Bundle extras = new Bundle();
        extras.putInt("_user", 0);
        settingsCallMethod.invoke(prov, attr, "settings", "DELETE_" + ns, key, extras);
    }

    static int[] parseStealthPattern(String pat) {
        if (pat == null) return new int[] {KEY_VOLUMEUP, KEY_VOLUMEDOWN, KEY_VOLUMEUP, KEY_VOLUMEDOWN};
        String p = pat.trim();
        if (p.length() < 3 || p.length() > 8) return new int[] {KEY_VOLUMEUP, KEY_VOLUMEDOWN, KEY_VOLUMEUP, KEY_VOLUMEDOWN};
        int[] out = new int[p.length()];
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c == '+') out[i] = KEY_VOLUMEUP;
            else if (c == '-') out[i] = KEY_VOLUMEDOWN;
            else return new int[] {KEY_VOLUMEUP, KEY_VOLUMEDOWN, KEY_VOLUMEUP, KEY_VOLUMEDOWN};
        }
        return out;
    }

    static int[] invertStealthPattern(int[] seq) {
        if (seq == null) return null;
        int[] inv = new int[seq.length];
        for (int i = 0; i < seq.length; i++) {
            inv[i] = (seq[i] == KEY_VOLUMEUP) ? KEY_VOLUMEDOWN : KEY_VOLUMEUP;
        }
        return inv;
    }

    private static String shQuote(String v) {
        return "'" + v.replace("'", "'\\''") + "'";
    }

    static String stealth(String arg) throws Exception {
        String trimmed = arg == null ? "" : arg.trim();
        if (trimmed.startsWith("on")) {
            boolean silence = !trimmed.contains("no-dnd");
            boolean ghost = trimmed.contains("ghost");
            boolean blockSos = trimmed.contains("block-sos");
            boolean radioBlackout = trimmed.contains("radio-blackout");
            boolean sensorKill = trimmed.contains("sensor-kill");
            String pattern = "+-+-";
            for (String tok : trimmed.split("\\s+")) {
                if (tok.startsWith("pattern=")) pattern = tok.substring("pattern=".length());
            }
            stealthSeq = parseStealthPattern(pattern);
            stealthSeqAlt = invertStealthPattern(stealthSeq);
            stealthGhostRun = ghost;
            List<String[]> targetKeys = new ArrayList<>();
            Collections.addAll(targetKeys, STEALTH_SETTINGS);
            if (blockSos) Collections.addAll(targetKeys, STEALTH_SOS_SETTINGS);

            synchronized (STEALTH_LOCK) {
                long t0 = uptimeClock.getAsLong();
                File backup = new File(STEALTH_BACKUP_PATH);
                String transport = "binder";
                int rc = 0;
                try {
                    if (!backup.exists()) {
                        StringBuilder sb = new StringBuilder();
                        for (String[] item : targetKeys) {
                            sb.append(item[0]).append(' ').append(item[1]).append('=').append(binderSettingGet(item[0], item[1])).append('\n');
                        }
                        sb.append("global zen_mode=").append(binderSettingGet("global", "zen_mode")).append('\n');
                        sb.append("global airplane_mode_on=").append(binderSettingGet("global", "airplane_mode_on")).append('\n');
                        sb.append("global airplane_mode_radios=").append(binderSettingGet("global", "airplane_mode_radios")).append('\n');
                        try (FileOutputStream fos = new FileOutputStream(backup)) {
                            fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                        }
                    }
                    for (String[] item : targetKeys) {
                        binderSettingPut(item[0], item[1], item[2]);
                    }
                    if (silence) {
                        rc = run(4000, "/system/bin/cmd", "notification", "set_dnd", "on");
                    }
                    run(3000, "/system/bin/cmd", "power", "suppress-ambient-display", "umbra_stealth", "all");
                    // Never invoke persistent cmd sensor_privacy enable on One UI 9 (causes Samsung Camera HAL lockout).
                    // Hardware input isolation is handled crash-safely in RAM via EVIOCGRAB.
                    if (radioBlackout) {
                        // Cell-only blackout: callers hear "switched off" while Wi-Fi & Bluetooth stay 100% alive!
                        binderSettingPut("global", "airplane_mode_radios", "cell,nfc");
                        run(3000, "/system/bin/cmd", "connectivity", "airplane-mode", "enable");
                    }
                } catch (Throwable binderErr) {
                    transport = "sh-fallback";
                    emit("log stealth-binder-fallback " + describe(binderErr));
                    StringBuilder script = new StringBuilder();
                    if (!backup.exists()) {
                        script.append("( ");
                        for (String[] item : targetKeys) {
                            script.append("v=$(settings get ").append(item[0]).append(' ').append(item[1])
                                    .append(" 2>/dev/null); echo ").append(item[0]).append(' ').append(item[1])
                                    .append("=${v:-null}; ");
                        }
                        script.append("v=$(settings get global zen_mode 2>/dev/null); echo global zen_mode=${v:-0}; ")
                                .append("v=$(settings get global airplane_mode_on 2>/dev/null); echo global airplane_mode_on=${v:-0}; ")
                                .append("v=$(settings get global airplane_mode_radios 2>/dev/null); echo global airplane_mode_radios=${v:-null}; ")
                                .append(") > ").append(STEALTH_BACKUP_PATH).append("\n");
                    }
                    for (String[] item : targetKeys) {
                        script.append("settings put ").append(item[0]).append(' ').append(item[1])
                                .append(' ').append(shQuote(item[2])).append("\n");
                    }
                    if (silence) {
                        script.append("cmd notification set_dnd on >/dev/null 2>&1\n");
                    }
                    script.append("cmd power suppress-ambient-display umbra_stealth all >/dev/null 2>&1\n");
                    // Never invoke persistent cmd sensor_privacy enable on One UI 9.
                    if (radioBlackout) {
                        script.append("settings put global airplane_mode_radios cell,nfc >/dev/null 2>&1\n");
                        script.append("cmd connectivity airplane-mode enable >/dev/null 2>&1\n");
                    }
                    rc = run(10000, "/system/bin/sh", "-c", script.toString());
                }
                long elapsed = uptimeClock.getAsLong() - t0;
                stealthSeqPos = 0;
                stealthSeqAltPos = 0;
                stealthSeqLastAt = 0L;
                stealthLastVolUpAt = 0L;
                stealthLastVolDownAt = 0L;
                stealthVolUpDownAt = 0L;
                stealthVolUpHoldGen++;
                stealthBurstUntil = uptimeClock.getAsLong() + 3000L;
                int grabbed = setEvdevGrab(true);
                stealthActive = true;
                return "on applied=" + targetKeys.size() + " profile=" + (ghost ? "ghost" : "dead")
                        + " grab=" + grabbed + "/" + KEY_FDS.size()
                        + " cell_blackout=" + (radioBlackout ? "on" : "off")
                        + " cam_mic=safe"
                        + " sos=" + (blockSos ? "blocked" : "kept")
                        + " dnd=" + (silence ? "on" : "skipped")
                        + " via=" + transport + " ms=" + elapsed + " rc=" + rc;
            }
        } else if ("off".equals(trimmed) || "recover".equals(trimmed)) {
            synchronized (STEALTH_LOCK) {
                stealthActive = false;
                stealthGhostRun = false;
                REBLANK_GEN.incrementAndGet();
                setEvdevGrab(false);
                run(3000, "/system/bin/cmd", "deviceidle", "unforce");
                run(3000, "/system/bin/cmd", "power", "suppress-ambient-display", "umbra_stealth", "none");
                run(3000, "/system/bin/cmd", "sensor_privacy", "disable", "0", "camera");
                run(3000, "/system/bin/cmd", "sensor_privacy", "disable", "0", "microphone");
                File backup = new File(STEALTH_BACKUP_PATH);
                if (!backup.exists()) {
                    return "recover".equals(trimmed) ? "clean" : "off (no-backup)";
                }
                long t0 = uptimeClock.getAsLong();
                int restored = 0;
                String savedZen = null;
                String savedAirplane = null;
                String savedRadios = null;
                String content = readFully(backup.getAbsolutePath());
                List<String[]> rows = new ArrayList<>();
                for (String line : content.split("\n")) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    int eq = line.indexOf('=');
                    int sp = line.indexOf(' ');
                    if (sp <= 0 || eq <= sp) continue;
                    String ns = line.substring(0, sp);
                    String key = line.substring(sp + 1, eq);
                    String val = line.substring(eq + 1);
                    if (!ns.matches("[a-z]+") || !key.matches("[A-Za-z0-9_.-]+")) continue;
                    if ("global".equals(ns) && "zen_mode".equals(key)) {
                        savedZen = val;
                        continue;
                    }
                    if ("global".equals(ns) && "airplane_mode_on".equals(key)) {
                        savedAirplane = val;
                        continue;
                    }
                    if ("global".equals(ns) && "airplane_mode_radios".equals(key)) {
                        savedRadios = val;
                        continue;
                    }
                    rows.add(new String[] {ns, key, val});
                }
                String transport = "binder";
                int rc = 0;
                try {
                    for (String[] row : rows) {
                        if ("null".equals(row[2])) binderSettingDelete(row[0], row[1]);
                        else binderSettingPut(row[0], row[1], row[2]);
                        restored++;
                    }
                    if (savedZen != null) {
                        String dndMode = ("0".equals(savedZen) || "null".equals(savedZen)) ? "off"
                                : "1".equals(savedZen) ? "priority" : "3".equals(savedZen) ? "alarms" : "on";
                        rc = run(4000, "/system/bin/cmd", "notification", "set_dnd", dndMode);
                    }
                    if (savedAirplane != null && !"1".equals(savedAirplane)) {
                        run(3000, "/system/bin/cmd", "connectivity", "airplane-mode", "disable");
                    }
                    if (savedRadios != null && !"null".equals(savedRadios)) {
                        binderSettingPut("global", "airplane_mode_radios", savedRadios);
                    }
                } catch (Throwable binderErr) {
                    transport = "sh-fallback";
                    restored = 0;
                    StringBuilder script = new StringBuilder();
                    for (String[] row : rows) {
                        if ("null".equals(row[2])) {
                            script.append("settings delete ").append(row[0]).append(' ').append(row[1]).append("\n");
                        } else {
                            script.append("settings put ").append(row[0]).append(' ').append(row[1]).append(' ')
                                    .append(shQuote(row[2])).append("\n");
                        }
                        restored++;
                    }
                    if (savedZen != null) {
                        String dndMode = ("0".equals(savedZen) || "null".equals(savedZen)) ? "off"
                                : "1".equals(savedZen) ? "priority" : "3".equals(savedZen) ? "alarms" : "on";
                        script.append("cmd notification set_dnd ").append(dndMode).append(" >/dev/null 2>&1\n");
                    }
                    if (savedAirplane != null && !"1".equals(savedAirplane)) {
                        script.append("cmd connectivity airplane-mode disable >/dev/null 2>&1\n");
                    }
                    if (savedRadios != null && !"null".equals(savedRadios)) {
                        script.append("settings put global airplane_mode_radios ").append(shQuote(savedRadios)).append(" >/dev/null 2>&1\n");
                    }
                    rc = run(10000, "/system/bin/sh", "-c", script.toString());
                }
                //noinspection ResultOfMethodCallIgnored
                backup.delete();
                long elapsed = uptimeClock.getAsLong() - t0;
                return trimmed + " restored=" + restored + " via=" + transport + " ms=" + elapsed + " rc=" + rc;
            }
        } else if ("audit".equals(trimmed)) {
            int total = STEALTH_SETTINGS.length;
            int leaks = 0;
            String transport = "binder";
            try {
                for (String[] item : STEALTH_SETTINGS) {
                    String cur = binderSettingGet(item[0], item[1]);
                    if (!item[2].equals(cur) && !"null".equals(cur) && !"0".equals(cur)) {
                        leaks++;
                    }
                }
            } catch (Throwable binderErr) {
                transport = "sh-fallback";
                StringBuilder script = new StringBuilder();
                for (String[] item : STEALTH_SETTINGS) {
                    script.append("v=$(settings get ").append(item[0]).append(' ').append(item[1])
                            .append(" 2>/dev/null); echo ").append(item[2]).append('|').append("${v:-null}; ");
                }
                String out = runRead(5000, "/system/bin/sh", "-c", script.toString());
                for (String ln : out.split("\n")) {
                    int bar = ln.indexOf('|');
                    if (bar <= 0) continue;
                    String want = ln.substring(0, bar).trim();
                    String cur = ln.substring(bar + 1).trim();
                    if (!want.equals(cur) && !"null".equals(cur) && !"0".equals(cur)) leaks++;
                }
            }
            boolean hasBackup = new File(STEALTH_BACKUP_PATH).exists();
            return "keys=" + total + " leaks=" + leaks + " stealth_active=" + stealthActive
                    + " profile=" + (stealthGhostRun ? "ghost" : "dead") + " via=" + transport
                    + " backup=" + (hasBackup ? "present" : "none");
        }
        throw new IllegalArgumentException("expected on [ghost] [block-sos] [no-dnd] [pattern=...], off, recover, or audit");
    }

    private static String readSetting(String ns, String key) {
        try {
            String out = runRead(3000, "/system/bin/settings", "get", ns, key);
            return out.isEmpty() ? "null" : out;
        } catch (Throwable t) {
            return "null";
        }
    }

    /**
     * Hardens Samsung One UI 9 / Android 17 against aggressive background killing (Freecess/Mars/Phantom procs)
     * for Umbra, Shizuku, and Termux packages.
     */
    private static String applyOneUiArmor(String arg) throws Exception {
        List<String> pkgs = new ArrayList<>();
        if (arg != null && !arg.trim().isEmpty()) {
            for (String token : arg.trim().split("\s+")) {
                if (token.matches("[A-Za-z0-9_.]+")) pkgs.add(token);
            }
        } else {
            for (String p : ARMOR_DEFAULT_PACKAGES) {
                String path = runRead(3000, "/system/bin/pm", "path", p);
                if (!path.isEmpty()) pkgs.add(p);
            }
        }
        int armored = 0;
        for (String pkg : pkgs) {
            int ok = 0;
            if (run("/system/bin/cmd", "deviceidle", "whitelist", "+" + pkg) == 0) ok++;
            if (run("/system/bin/appops", "set", pkg, "RUN_IN_BACKGROUND", "allow") == 0) ok++;
            if (run("/system/bin/appops", "set", pkg, "RUN_ANY_IN_BACKGROUND", "allow") == 0) ok++;
            run("/system/bin/appops", "set", pkg, "WAKE_LOCK", "allow");
            run("/system/bin/appops", "set", pkg, "START_FOREGROUND", "allow");
            if (run("/system/bin/am", "set-standby-bucket", pkg, "active") == 0) ok++;
            if (ok >= 2) armored++;
        }
        boolean phantomOk = true;
        run("/system/bin/device_config", "set_sync_disabled_for_tests", "persistent");
        if (run("/system/bin/device_config", "put", "activity_manager", "max_phantom_processes", "2147483647") != 0) {
            phantomOk = false;
        }
        run("/system/bin/device_config", "put", "activity_manager", "bg_current_drain_auto_restrict_abusive_apps_enabled", "false");
        run("/system/bin/device_config", "put", "activity_manager", "bg_prompt_fgs_on_long_running", "false");
        run("/system/bin/device_config", "put", "activity_manager", "max_cached_processes", "256");
        run("/system/bin/settings", "put", "global", "settings_enable_monitor_phantom_procs", "false");
        run("/system/bin/settings", "put", "global", "cached_apps_freezer", "disabled");
        return "pkgs=" + armored + "/" + pkgs.size() + " phantom=" + (phantomOk ? "ok" : "warn") + " freezer=disabled";
    }

    static String runRead(long timeoutMs, String... argv) throws Exception {
        Process p = new ProcessBuilder(argv).redirectErrorStream(true).start();
        p.getOutputStream().close();
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        Thread reader = new Thread(() -> {
            try (InputStream is = p.getInputStream()) {
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            } catch (IOException ignored) {
            }
        }, "run-read");
        reader.setDaemon(true);
        reader.start();
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            p.destroyForcibly();
            return "";
        }
        reader.join(500);
        return new String(bos.toByteArray(), StandardCharsets.UTF_8).trim();
    }

    private static String diag() {
        StringBuilder sb = new StringBuilder();
        sb.append("sdk=").append(Build.VERSION.SDK_INT)
                .append(" uid=").append(android.os.Process.myUid())
                .append(" 64bit=").append(android.os.Process.is64Bit())
                .append(" interactive=").append(isInteractive());
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            boolean scIds;
            try {
                sc.getMethod("getPhysicalDisplayIds");
                scIds = true;
            } catch (NoSuchMethodException e) {
                scIds = false;
            }
            sb.append(" sc_ids=").append(scIds);
        } catch (Throwable t) {
            sb.append(" sc=").append(describe(t));
        }
        try {
            int n = physicalTokens().size();
            sb.append(" tokens=").append(n);
            sb.append(" default_phys=").append(defaultPhysicalId());
            sb.append(" targets=").append(targetTokens().size());
        } catch (Throwable t) {
            sb.append(" tokens_err=").append(describe(t));
        }
        if (Build.VERSION.SDK_INT >= 34) {
            sb.append(" displaycontrol=").append(displayControl() != null ? "ok" : describe(displayControlError));
        }
        boolean dm = false;
        try {
            Class<?> c = Class.forName("android.hardware.display.DisplayManagerGlobal");
            for (Method m : c.getMethods()) if (m.getName().equals("requestDisplayPower")) dm = true;
        } catch (Throwable ignored) {
        }
        sb.append(" dm_api=").append(dm);
        List<String> devs = findKeyDevices();
        sb.append(" keydevs=");
        for (int i = 0; i < devs.size(); i++) {
            if (i > 0) sb.append(',');
            String name = new File(devs.get(i)).getName();
            sb.append(name).append(new File(devs.get(i)).canRead() ? "" : "(no-read)");
        }
        try {
            Object bar = statusBar();
            bar.getClass().getMethod("disable", int.class, IBinder.class, String.class);
            sb.append(" statusbar_api=ok");
        } catch (Throwable t) {
            sb.append(" statusbar_api=").append(describe(t));
        }
        sb.append(" panel_off=").append(panelOff);
        sb.append(" system_off=").append(systemOff);
        sb.append(" stealth=").append(stealthActive).append(" evgrab_native=").append(nativeGrabLoaded).append(" keys_grabbed=").append(keysGrabbed);
        try {
            String oneui = runRead(2000, "/system/bin/getprop", "ro.build.version.oneui");
            if (!oneui.isEmpty()) sb.append(" oneui=").append(oneui);
            sb.append(" aod=").append(readSetting("system", "aod_mode"));
            sb.append(" zen=").append(readSetting("global", "zen_mode"));
            String phantom = runRead(2000, "/system/bin/device_config", "get", "activity_manager", "max_phantom_processes");
            if (!phantom.isEmpty()) sb.append(" phantom=").append(phantom);
            sb.append(" stealth_backup=").append(new File(STEALTH_BACKUP_PATH).exists() ? "present" : "none");
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }
}
