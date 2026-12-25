package local.xreal.beamaudiokeepalive;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;

final class PreparedSwitch implements DisplayManager.DisplayListener {
    private static final String TAG = "BeamPreparedSwitch";
    private static final long POLL_MS = 500;
    private static final long ARM_MS = 40000;
    private static final long RETURN_MS = 30000;
    // shortcut: OS 384 stops task switches for five seconds after EVA returns; revisit for another OS.
    private static final long EVA_SWITCH_DELAY_MS = 5200;
    // Wait for the player to reopen its media session after the task comes forward.
    private static final long APP_REOPEN_MS = 2500;
    private static final long PLAYER_READY_MS = 5500;
    private static final long HOME_HANDOFF_MS = 20000;
    private static final long PAUSE_CHECK_MS = 200;
    private static final long USB_ENUMERATION_MS = 2000;
    private static final long DP_HANDOFF_POLL_MS = 350;
    private final PlaybackProtection service;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread thread = new HandlerThread("Beam switch checks");
    private final Handler reader;
    private final AudioManager audio;
    private final AudioAdjustment adjustment;
    private final DisplayManager displays;
    private final ForegroundTasks tasks = new ForegroundTasks();
    private Process activityLog;
    private Process usbLog;
    private Thread logThread;
    private Thread usbLogThread;
    private volatile boolean closed;
    private int generation;
    private long deadline;
    private int stableOutput;
    private boolean armed;
    private boolean manualHold;
    private boolean paused;
    private boolean awaitingTap;
    private boolean finishing;
    private int resumeSequence = -1;
    private int expectedUsb = -1;
    private int expectedWidth;
    private int lastWidth;
    private ForegroundTasks.Task savedApp;
    private SwitchReadiness readiness;
    private boolean waitForPlayer;
    private SwitchPlayer switchPlayer;
    private boolean dpHandoffAvailable;
    private long homeHandoffStartedAt;
    private boolean usbUnconfirmed;
    private final Runnable manualPauseCheck = this::holdManualPause;
    private final Runnable endUnconfirmedUsb = () -> {
        if (!usbUnconfirmed) return;
        usbUnconfirmed = false;
        finish("USB audio did not connect.");
    };

    PreparedSwitch(PlaybackProtection service) {
        this.service = service;
        this.audio = service.getSystemService(AudioManager.class);
        this.displays = service.getSystemService(DisplayManager.class);
        adjustment = AudioAdjustment.listen(service);
        lastWidth = ModeAudioRecovery.modeWidth(displays);
        displays.registerDisplayListener(this, main);
        thread.start();
        reader = new Handler(thread.getLooper());
        startLogMonitor();
        reader.post(this::watchDpHandoff);
    }

    boolean armed() { return armed; }
    boolean paused() { return paused; }
    boolean automaticSwitch() { return expectedUsb != -1 || expectedWidth != 0; }
    boolean awaitingTap() { return awaitingTap; }
    boolean awaitingResume() { return manualHold && awaitingTap; }

    private void prepareEarlyUsb(ForegroundTasks.Task target) {
        if (armed || closed || target == null || target != tasks.current()
                || !service.getSystemService(PowerManager.class).isInteractive()
                || !SilencePlayback.GLASSES_PORT_PARTNER.exists()) return;
        if (!hasPlayer(target)) return;
        expectedUsb = 1;
        usbUnconfirmed = true;
        Log.i(TAG, "Preparing the player while USB enumerates");
        beginSwitch(target, new SwitchReadiness(0), ++generation);
        main.postDelayed(endUnconfirmedUsb, USB_ENUMERATION_MS);
    }

    @Override public void onDisplayAdded(int id) {}
    @Override public void onDisplayRemoved(int id) {}

    private boolean handlesModeSwitch() {
        return !closed && (armed || (tasks.current() != null
                && service.getSystemService(PowerManager.class).isInteractive()
                && SilencePlayback.GLASSES_PORT_PARTNER.exists()));
    }

    @Override
    public void onDisplayChanged(int id) {
        if (id != Display.DEFAULT_DISPLAY) return;
        int width = ModeAudioRecovery.modeWidth(displays);
        if (width == 0 || width == lastWidth) return;
        int previous = lastWidth;
        lastWidth = width;
        if (previous == 0 || !handlesModeSwitch() || homeHandoffStartedAt != 0) return;
        if (manualHold) return;
        ForegroundTasks.Task target = armed ? savedApp : tasks.current();
        int route = audioRoute();
        if (target == null || !tasks.canReturnTo(target)
                || (!armed && (route < 0 || !hasPlayer(target)))) return;
        expectedWidth = width;
        Log.i(TAG, "Detected display mode change from " + previous + " to " + width);
        int initial = expectedUsb == -1 ? previous | Math.max(route, 0) : 0;
        beginSwitch(target, new SwitchReadiness(initial), ++generation);
    }

    private void onAudioSwitch(int route, ForegroundTasks.Task atChange, boolean wasHome) {
        if (closed || !service.getSystemService(PowerManager.class).isInteractive()
                || !SilencePlayback.GLASSES_PORT_PARTNER.exists()) return;
        if (manualHold) return;
        if (homeHandoffStartedAt != 0) {
            if (route == 1) finish("USB audio returned.");
            return;
        }
        if (armed && savedApp != null && (automaticSwitch() || finishing)) {
            if (route == expectedUsb) {
                if (usbUnconfirmed) confirmUsb();
                return;
            }
            usbUnconfirmed = false;
            main.removeCallbacks(endUnconfirmedUsb);
            expectedUsb = route;
            beginSwitch(savedApp, new SwitchReadiness(0), ++generation);
            return;
        }
        if (armed) return;
        if (route == 0 && wasHome) {
            beginHomeHandoff();
            return;
        }
        if (atChange == null || !tasks.canReturnTo(atChange)) return;
        expectedUsb = route;
        Log.i(TAG, "Detected " + (route == 1 ? "USB" : "DP") + " audio switch in " + atChange.packageName);
        beginSwitch(atChange, new SwitchReadiness(0), ++generation);
    }

    private void watchDpHandoff() {
        if (closed) return;
        ForegroundTasks.Task player = tasks.current();
        boolean home = tasks.evaForegroundAt() >= 0;
        if (service.getSystemService(PowerManager.class).isInteractive()
                && (home || (player != null && hasPlayer(player)))) {
            Long token = GlassesCover.pendingDp(service, !home);
            if (token != null) {
                if (!dpHandoffAvailable) Log.i(TAG, "Glasses report pending DP audio switches");
                if (token >= 0) main.post(() -> onDpHandoff(player, home));
            }
            dpHandoffAvailable = token != null;
        } else {
            dpHandoffAvailable = false;
        }
        if (!closed) reader.postDelayed(this::watchDpHandoff, DP_HANDOFF_POLL_MS);
    }

    private void onDpHandoff(ForegroundTasks.Task player, boolean home) {
        if (closed || armed || player != tasks.current() || !checkDisplay()) return;
        if (home) {
            if (tasks.evaForegroundAt() >= 0) beginHomeHandoff();
        } else if (player != null) {
            expectedUsb = 0;
            Log.i(TAG, "Glasses requested DP audio before dropping USB in " + player.packageName);
            beginSwitch(player, new SwitchReadiness(0), ++generation);
        }
    }

    private void beginHomeHandoff() {
        int request = ++generation;
        armed = true;
        homeHandoffStartedAt = System.currentTimeMillis();
        expectedUsb = 0;
        readiness = new SwitchReadiness(0);
        Log.i(TAG, "Waiting for stock Beam Home during the DP switch");
        waitForSwitch(request);
    }

    private void waitForHome(int request) {
        if (request != generation || !checkDisplay()) return;
        if (tasks.evaDrawnSince(homeHandoffStartedAt)) {
            complete("Beam Home is ready.", true);
        } else if (SystemClock.elapsedRealtime() >= deadline) {
            complete("Timed out waiting for Beam Home.", true);
        } else {
            main.postDelayed(() -> waitForHome(request), PAUSE_CHECK_MS);
        }
    }

    void prepare() {
        if (armed) return;
        if (service.checkSelfPermission(Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) {
            service.showStatus("Preparing a switch requires Beam log access.", true);
            return;
        }
        armed = true;
        manualHold = true;
        int request = ++generation;
        service.showStatus("Checking the current app and audio route…", false);
        startLogMonitor();
        reader.post(() -> {
            ForegroundTasks.Task current = tasks.current();
            int initial = output();
            main.post(() -> {
                if (request != generation) return;
                if (current == null || current != tasks.current() || initial == 0) {
                    finish("Open an app with the glasses connected before preparing a switch.");
                    return;
                }
                beginSwitch(current, new SwitchReadiness(initial), request);
            });
        });
    }

    private void beginSwitch(ForegroundTasks.Task target, SwitchReadiness change, int request) {
        armed = true;
        paused = false;
        finishing = false;
        awaitingTap = false;
        stableOutput = 0;
        if (savedApp != target) {
            switchPlayer = new SwitchPlayer(service, audio, tasks, target);
            waitForPlayer = switchPlayer.recognized();
        }
        savedApp = target;
        readiness = change;
        service.stopService(new Intent(service, SilencePlayback.class));
        if (!manualHold) {
            waitForSwitch(request);
            return;
        }
        main.postDelayed(() -> {
            if (request != generation) return;
            if (target != tasks.current()) {
                finish("The foreground app changed. Prepare the switch again in that app.");
            } else if (!waitForPlayer && !switchPlayer.active()) {
                finish("Open a media player before preparing a switch.");
            } else {
                waitForPlayer = true;
                waitForPause(request, SystemClock.elapsedRealtime() + 2500);
            }
        }, 350);
    }

    private void waitForPause(int request, long pauseDeadline) {
        if (request != generation) return;
        if (savedApp != tasks.current()) {
            finish("The foreground app changed. Prepare the switch again in that app.");
        } else if (switchPlayer.paused() || (!switchPlayer.active() && !SilencePlayback.otherMusicActive(audio))) {
            paused = true;
            offerResume("Playback paused. Tap Resume when ready.");
        } else if (SystemClock.elapsedRealtime() >= pauseDeadline) {
            finish("Playback is still active. Pause it in the player before switching.");
        } else {
            switchPlayer.pause();
            main.postDelayed(() -> waitForPause(request, pauseDeadline), PAUSE_CHECK_MS);
        }
    }

    private void offerResume(String status) {
        awaitingTap = true;
        service.showStatus(status, true);
        main.removeCallbacks(manualPauseCheck);
        holdManualPause();
    }

    private void holdManualPause() {
        if (!awaitingResume()) return;
        if (!tasks.canReturnTo(savedApp)) {
            finish("The saved app changed.");
            return;
        }
        if (tasks.current() == savedApp) switchPlayer.pause();
        main.postDelayed(manualPauseCheck, POLL_MS);
    }

    private void waitForSwitch(int request) {
        paused = true;
        deadline = SystemClock.elapsedRealtime() + (homeHandoffStartedAt != 0 ? HOME_HANDOFF_MS : ARM_MS);
        adjustment.start(this);
        service.showStatus(PlaybackProtection.WATCHING, false);
        main.postDelayed(() -> poll(request), PAUSE_CHECK_MS);
    }

    private void poll(int request) {
        if (request != generation) return;
        if (!checkDisplay()) return;
        if (savedApp != null && !tasks.canReturnTo(savedApp)) {
            finish("The saved app changed.");
            return;
        }
        if (SystemClock.elapsedRealtime() >= deadline) {
            finish("Switch wait ended.");
            return;
        }
        boolean pausePending = pauseIfPlaying();
        reader.post(() -> {
            int currentOutput = output();
            main.post(() -> {
                if (request != generation) return;
                int candidate = (expectedUsb == -1 || (currentOutput & 1) == expectedUsb)
                        && (expectedWidth == 0 || (currentOutput & ~1) == expectedWidth) ? currentOutput : 0;
                if (usbUnconfirmed && candidate != 0) confirmUsb();
                if (readiness.ready(candidate, SystemClock.elapsedRealtime())) {
                    stableOutput = currentOutput;
                    // A player switch stops Auto Keepalive. Keep its notice through the DP restart.
                    if (savedApp == null || (stableOutput & 1) != 0 || !SilencePlayback.canRun(service)) {
                        adjustment.finish(this);
                    }
                    Log.i(TAG, "New display mode and audio route settled");
                    if (homeHandoffStartedAt != 0) waitForHome(request);
                    else if (tasks.current() == savedApp) finishSettled();
                    else returnToApp(null);
                } else {
                    main.postDelayed(() -> poll(request), pausePending ? PAUSE_CHECK_MS : POLL_MS);
                }
            });
        });
    }

    private boolean pauseIfPlaying() {
        if (switchPlayer == null || !switchPlayer.active()) return false;
        waitForPlayer = true;
        switchPlayer.pause();
        return true;
    }

    private void confirmUsb() {
        usbUnconfirmed = false;
        main.removeCallbacks(endUnconfirmedUsb);
    }

    void returnToApp(Activity activity) {
        if (!armed || finishing || (manualHold ? !awaitingResume() || activity == null
                : stableOutput == 0 || (activity != null && !awaitingTap))) {
            if (activity != null) activity.finish();
            return;
        }
        if (!checkDisplay()) {
            if (activity != null) activity.finish();
            return;
        }
        int request = generation;
        awaitingTap = false;
        main.removeCallbacks(manualPauseCheck);
        if (manualHold) {
            resumeSequence = adjustment.pending.resumeRequest();
            if (resumeSequence < 0) {
                offerResume("Tap Resume after the sound adjusts.");
                activity.finish();
                return;
            }
            service.showStatus("Checking the saved app…", false);
        }
        reader.post(() -> {
            int route = output();
            main.post(() -> {
                if (request != generation) {
                    if (activity != null) activity.finish();
                    return;
                }
                if (manualHold) {
                    if (route == 0) {
                        settleAgain(request);
                        activity.finish();
                        return;
                    }
                    stableOutput = route;
                }
                long evaAt = tasks.evaForegroundAt();
                long readyBy = SystemClock.elapsedRealtime() + PLAYER_READY_MS
                        + readiness.playerSettleMillis(stableOutput);
                if (!tasks.canReturnTo(savedApp)) {
                    finish("The saved app changed.");
                } else if (route != stableOutput) {
                    settleAgain(request);
                } else if (savedApp == tasks.current()) {
                    if (waitForPlayer) {
                        confirmReturn(request, activity, readyBy);
                        return;
                    }
                    finishSettled();
                } else if (activity != null || evaAt >= 0) {
                    if (activity == null) {
                        if (!Settings.canDrawOverlays(service)) {
                            offerReturn(request);
                            return;
                        }
                        long wait = EVA_SWITCH_DELAY_MS - (System.currentTimeMillis() - evaAt);
                        if (wait > 0 && wait <= EVA_SWITCH_DELAY_MS) {
                            if (SystemClock.elapsedRealtime() >= deadline) {
                                offerReturn(request);
                                return;
                            }
                            main.postDelayed(() -> {
                                if (request == generation) returnToApp(null);
                            }, Math.min(wait, POLL_MS));
                            return;
                        }
                    }
                    try {
                        service.getSystemService(ActivityManager.class).moveTaskToFront(savedApp.id, 0);
                    } catch (RuntimeException error) {
                        Log.w(TAG, "Android did not allow returning to the saved app", error);
                    }
                    main.postDelayed(() -> confirmReturn(request, activity, readyBy),
                            waitForPlayer ? PAUSE_CHECK_MS : APP_REOPEN_MS);
                    return;
                } else {
                    finish("Another app is open.");
                }
                if (activity != null) activity.finish();
            });
        });
    }

    private void confirmReturn(int request, Activity activity, long readyBy) {
        if (request != generation || !checkDisplay()) {
            if (activity != null) activity.finish();
            return;
        }
        reader.post(() -> {
            int route = output();
            main.post(() -> {
                if (request == generation) {
                    long now = SystemClock.elapsedRealtime();
                    long foregroundAt = tasks.foregroundSince(savedApp);
                    if (!tasks.canReturnTo(savedApp)) {
                        finish("The saved app changed.");
                    } else if (route != stableOutput) {
                        settleAgain(request);
                    } else if (waitForPlayer ? playerReady(foregroundAt, now) : foregroundAt >= 0) {
                        finishSettled();
                    } else if (waitForPlayer && now < readyBy) {
                        main.postDelayed(() -> confirmReturn(request, activity, readyBy), PAUSE_CHECK_MS);
                        return;
                    } else if (activity == null && tasks.evaForegroundAt() >= 0) {
                        offerReturn(request);
                    } else if (foregroundAt >= 0) {
                        complete("Could not confirm the player was paused.", (stableOutput & 1) == 0);
                    } else {
                        finish("Open the saved app when ready.");
                    }
                }
                if (activity != null) activity.finish();
            });
        });
    }

    private void settleAgain(int request) {
        finishing = false;
        stableOutput = 0;
        if (manualHold) {
            offerResume("Waiting for the display. Tap Resume once it is connected.");
            return;
        }
        readiness.ready(0, SystemClock.elapsedRealtime());
        adjustment.start(this);
        poll(request);
    }

    private void offerReturn(int request) {
        adjustment.finish(this);
        awaitingTap = true;
        main.postDelayed(() -> {
            if (request == generation && awaitingTap) finish("Open the saved app when ready.");
        }, RETURN_MS);
        service.showStatus("Switch settled. Tap Return to app.", false);
    }

    private void finishSettled() {
        Log.i(TAG, "Switch settled in " + savedApp.packageName);
        if (finishing || !checkDisplay()) return;
        finishing = true;
        int request = generation;
        reader.post(() -> {
            int route = output();
            main.post(() -> {
                if (request != generation || !checkDisplay()) return;
                if (stableOutput != route) {
                    settleAgain(request);
                    return;
                }
                // Only a successful, explicit Resume tap can send Play.
                int tap = resumeSequence;
                SwitchPlayer resume = manualHold && adjustment.pending.canResume(tap)
                        && tasks.current() == savedApp ? switchPlayer : null;
                complete("Switch settled.", (stableOutput & 1) == 0);
                if (resume != null) {
                    int completed = generation;
                    resume.resumeManually(main, () -> completed == generation
                            && adjustment.pending.canResume(tap) && checkDisplay());
                }
            });
        });
    }

    void cancel() {
        finish("Switch cancelled.");
    }

    private void finish(String status) {
        if (!armed) return;
        boolean manual = manualHold;
        complete(status, false);
        if (manual) service.showStatus(status, true);
    }

    private void complete(String status, boolean displayPortSettled) {
        generation++;
        resumeSequence = -1;
        main.removeCallbacks(endUnconfirmedUsb);
        main.removeCallbacks(manualPauseCheck);
        armed = false;
        manualHold = false;
        paused = false;
        finishing = false;
        awaitingTap = false;
        stableOutput = 0;
        homeHandoffStartedAt = 0;
        expectedUsb = -1;
        expectedWidth = 0;
        usbUnconfirmed = false;
        switchPlayer = null;
        savedApp = null;
        Log.i(TAG, status);
        service.showStatus(PlaybackProtection.WATCHING, false);
        if (SilencePlayback.startIfEnabled(service, displayPortSettled) && displayPortSettled) {
            adjustment.pending.awaitTrack(this);
        }
        adjustment.finish(this);
    }

    void close() {
        generation++;
        closed = true;
        displays.unregisterDisplayListener(this);
        main.removeCallbacksAndMessages(null);
        adjustment.finish(this);
        adjustment.close();
        reader.removeCallbacksAndMessages(null);
        thread.quitSafely();
        synchronized (tasks) {
            if (activityLog != null) activityLog.destroy();
            if (usbLog != null) usbLog.destroy();
        }
    }

    private boolean checkDisplay() {
        if (service.getSystemService(PowerManager.class).isInteractive()
                && SilencePlayback.GLASSES_PORT_PARTNER.exists()) return true;
        if (manualHold && paused) {
            if (!awaitingResume()) settleAgain(generation);
            return false;
        }
        finish("Display unavailable.");
        return false;
    }

    private boolean hasPlayer(ForegroundTasks.Task target) {
        return ForegroundTasks.VLC.equals(target.component)
                || (PlayerAccess.granted(service) && PlayerAccess.hasSession(service, target.packageName))
                || SilencePlayback.otherMusicActive(audio);
    }

    private boolean playerReady(long foregroundAt, long now) {
        pauseIfPlaying();
        boolean ready = foregroundAt >= 0 && System.currentTimeMillis() - foregroundAt >= APP_REOPEN_MS;
        return readiness.playerReady(stableOutput, ready && switchPlayer.paused(), now);
    }

    private int output() {
        int width = ModeAudioRecovery.modeWidth(displays);
        if (width == 0 || !SilencePlayback.GLASSES_PORT_PARTNER.exists()
                || !Boolean.TRUE.equals(SilencePlayback.readDpLink())) return 0;
        int route = audioRoute();
        return route < 0 ? 0 : width | route;
    }

    private int audioRoute() {
        boolean usb = false;
        boolean speaker = false;
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            switch (device.getType()) {
                case AudioDeviceInfo.TYPE_USB_DEVICE:
                case AudioDeviceInfo.TYPE_USB_HEADSET:
                    if (!device.getProductName().toString().contains("XREAL")) return -1;
                    usb = true;
                    break;
                case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                case AudioDeviceInfo.TYPE_HEARING_AID:
                case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                    return -1;
                case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
                    speaker = true;
                    break;
            }
        }
        return usb ? 1 : speaker ? 0 : -1;
    }

    private void startLogMonitor() {
        if (service.checkSelfPermission(Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) return;
        synchronized (tasks) {
            if (closed) return;
            if (logThread == null || !logThread.isAlive()) {
                logThread = new Thread(() -> monitorLog(false), "Beam foreground app log");
                logThread.start();
            }
            if (usbLogThread == null || !usbLogThread.isAlive()) {
                usbLogThread = new Thread(() -> monitorLog(true), "Beam USB enumeration log");
                usbLogThread.start();
            }
        }
    }

    private void monitorLog(boolean kernel) {
        Process log = null;
        try {
            log = kernel ? ForegroundTasks.openUsbLog() : ForegroundTasks.openLog();
            synchronized (tasks) {
                if (closed) return;
                if (kernel) usbLog = log;
                else activityLog = log;
            }
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(log.getInputStream()))) {
                for (String line; (line = lines.readLine()) != null; ) {
                    int route = tasks.accept(line);
                    if (route >= 0) {
                        long elapsed = System.currentTimeMillis() - ForegroundTasks.epochMillis(line);
                        if (elapsed < 0 || elapsed > 2000) continue;
                        ForegroundTasks.Task atChange = tasks.current();
                        boolean wasHome = tasks.evaForegroundAt() >= 0;
                        main.post(() -> {
                            if (route == ForegroundTasks.USB_ENUMERATING) prepareEarlyUsb(atChange);
                            else onAudioSwitch(route, atChange, wasHome);
                        });
                    }
                }
            }
        } catch (IOException error) {
            Log.w(TAG, kernel ? "Could not follow USB enumeration" : "Could not follow foreground app events", error);
        } finally {
            if (log != null) log.destroy();
            synchronized (tasks) {
                if (kernel) usbLog = null;
                else activityLog = null;
            }
        }
    }
}
