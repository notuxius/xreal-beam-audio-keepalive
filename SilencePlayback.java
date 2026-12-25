package local.xreal.beamaudiokeepalive;

import android.app.AppOpsManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.display.DisplayManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

public final class SilencePlayback extends Service implements DisplayManager.DisplayListener {
    private static final String TAG = "BeamAudioKeepalive";
    private static final String CHANNEL = "playback";
    private static final String STOP = "stop";
    private static final String AUTO = "auto";
    private static final String DP_SETTLED = "dp_settled";
    private static final int SAMPLE_RATE = 48000;
    private static final long POLL_MS = 500;
    private static final long STABLE_POLL_MS = 2000;
    // shortcut: this stock Beam's mixer enters standby 3 s after its last track stops.
    private static final long AUDIO_IDLE_MS = 4000;
    private static final long TRACK_STALL_MS = 4000;
    // The Air 2 Pro can drop and retrain its first link while selecting DP audio.
    private static final long ATTACH_SETTLE_MS = SwitchReadiness.SETTLE_MS;
    private static final long PAUSE_LIMIT_MS = 8000;
    static final String OS_384 =
            "XREAL/eva/eva:11/RQ3A.210705.001/EVA-202412091511-384:user/release-keys";
    private static final String BEAM_HOME = "ai.nreal.evalauncher";
    private static final String HOME_ACTIVITY = "ai.nreal.cast.UnityCastActivity";
    static final File GLASSES_PORT_PARTNER = new File("/sys/class/typec/port0-partner");
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable poll = this::pollLink;
    private final Runnable pauseTimeout = this::endRecoveryPause;
    private HandlerThread readerThread;
    private Handler reader;
    private AudioManager audio;
    private DisplayManager displays;
    private PowerManager power;
    private UsbManager usb;
    private AudioAdjustment adjustment;
    private boolean automatic;
    private boolean linkObserved;
    private boolean linkConnected;
    private int displayModeId;
    private String displayBridge;
    private boolean eligible;
    private boolean homeResetAttempted;
    private long linkSettlingSince = -1;
    private long quietSince = -1;
    private long fastPollUntil;
    private boolean linkCheckRunning;
    private boolean linkCheckRequested;
    private int generation;
    private String status;
    private AudioTrack track;
    private TrackProgress progress;
    // The glasses handoff monitor also checks for music on its reader thread.
    private static volatile boolean silencePlaying;

    static boolean otherMusicActive(AudioManager audio) {
        return audio.isMusicActive() && (!silencePlaying || audio.getActivePlaybackConfigurations().size() > 1);
    }

    static boolean autoEnabled(Context context) {
        return context.getSharedPreferences("keepalive", MODE_PRIVATE).getBoolean(AUTO, false);
    }

    static void setAutoEnabled(Context context, boolean enabled) {
        context.getSharedPreferences("keepalive", MODE_PRIVATE).edit().putBoolean(AUTO, enabled).apply();
    }

    static void startIfEnabled(Context context) {
        startIfEnabled(context, false);
    }

    static boolean canRun(Context context) {
        return autoEnabled(context) && !ModeAudioRecovery.isRunning();
    }

    static boolean startIfEnabled(Context context, boolean displayPortSettled) {
        if (!canRun(context) || PlaybackProtection.switchArmed()) return false;
        context.startForegroundService(new Intent(context, SilencePlayback.class).setAction(AUTO)
                .putExtra(DP_SETTLED, displayPortSettled));
        return true;
    }

    public static final class BootReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                    || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
                startIfEnabled(context);
                PlaybackProtection.startIfEnabled(context);
            }
            if (Intent.ACTION_BOOT_COMPLETED.equals(action) && BootVideoRecovery.enabled(context)) {
                PendingResult result = goAsync();
                new Thread(() -> {
                    try {
                        BootVideoRecovery.recover(context);
                    } finally {
                        result.finish();
                    }
                }, "BeamBootVideo").start();
            }
        }
    }

    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            restartLinkCheck();
        }
    };

    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            onAudioDevicesChanged();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            onAudioDevicesChanged();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        // A switch may already be waiting for this service, even if the start is cancelled.
        adjustment = AudioAdjustment.listen(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            setAutoEnabled(this, false);
        }
        if (!canRun(this) || PlaybackProtection.switchArmed()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!automatic) {
            homeResetAttempted = intent != null && intent.getBooleanExtra(DP_SETTLED, false);
            startAutomatic();
        }
        return START_STICKY;
    }

    private void startAutomatic() {
        automatic = true;
        releaseTrack();
        showStatus("Waiting for DisplayPort audio");
        audio = getSystemService(AudioManager.class);
        displays = getSystemService(DisplayManager.class);
        power = getSystemService(PowerManager.class);
        usb = getSystemService(UsbManager.class);
        readerThread = new HandlerThread("Beam DP connection");
        readerThread.start();
        reader = new Handler(readerThread.getLooper());
        IntentFilter screenEvents = new IntentFilter(Intent.ACTION_SCREEN_ON);
        screenEvents.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screen, screenEvents);
        audio.registerAudioDeviceCallback(devices, main);
        displays.registerDisplayListener(this, main);
        restartLinkCheck();
    }

    private void onAudioDevicesChanged() {
        if (!automatic) return;
        updateAutomaticPlayback();
        requestLinkCheck();
    }

    @Override public void onDisplayAdded(int id) { onDisplayChanged(id); }

    @Override public void onDisplayRemoved(int id) { onDisplayChanged(id); }

    @Override public void onDisplayChanged(int id) {
        if (id == Display.DEFAULT_DISPLAY) requestLinkCheck();
    }

    private void restartLinkCheck() {
        if (!automatic) return;
        generation++;
        linkConnected = false;
        displayModeId = 0;
        displayBridge = null;
        linkSettlingSince = -1;
        quietSince = -1;
        updateAutomaticPlayback();
        requestLinkCheck();
    }

    private void requestLinkCheck() {
        main.removeCallbacks(poll);
        if (!automatic || !power.isInteractive()) return;
        fastPollUntil = SystemClock.elapsedRealtime() + ATTACH_SETTLE_MS;
        if (linkCheckRunning) linkCheckRequested = true;
        else main.post(poll);
    }

    private void pollLink() {
        if (!automatic || !power.isInteractive()) return;
        linkCheckRunning = true;
        int request = generation;
        reader.post(() -> {
            boolean plugged = GLASSES_PORT_PARTNER.exists();
            Boolean connected = plugged ? readDpLink() : Boolean.FALSE;
            String bridge = Boolean.TRUE.equals(connected) ? displayBridgeDeviceName(usb) : null;
            main.post(() -> finishLinkCheck(request, plugged, connected, bridge));
        });
    }

    static String displayBridgeDeviceName(UsbManager usb) {
        if (usb == null) return null;
        for (UsbDevice device : usb.getDeviceList().values()) {
            if (isDisplayBridge(device.getVendorId(), device.getProductId())) return device.getDeviceName();
        }
        return null;
    }

    static boolean isDisplayBridge(int vendorId, int productId) {
        return vendorId == 0x06cb && productId == 0x7100; // Synaptics VMM7100
    }

    private void finishLinkCheck(int request, boolean plugged, Boolean connected, String bridge) {
        linkCheckRunning = false;
        boolean recheck = linkCheckRequested || request != generation;
        linkCheckRequested = false;
        if (!automatic || !power.isInteractive()) return;
        long now = SystemClock.elapsedRealtime();
        if (request == generation && connected != null) {
            Display display = displays.getDisplay(Display.DEFAULT_DISPLAY);
            int modeId = display == null ? 0 : display.getMode().getModeId();
            boolean outputChanged = linkConnected && connected
                    && displayPortOutputChanged(displayModeId, modeId, displayBridge, bridge);
            linkSettlingSince = linkSettleStart(now, linkSettlingSince, plugged,
                    (connected && !linkConnected) || outputChanged);
            boolean changed = linkChanged(linkObserved, linkConnected, connected, outputChanged);
            if (changed) {
                Log.i(TAG, "DisplayPort output changed");
                adjustment.changed();
                if (eligible) resetOutput();
            }
            linkConnected = connected;
            displayBridge = bridge;
            if (!connected) displayModeId = 0;
            else if (modeId != 0) displayModeId = modeId;
            if (changed && eligible && usingDpOutput()) beginRecovery();
            updateAutomaticPlayback();
            linkObserved = true;
            if (!eligible) adjustment.finishTrackWait();
        }
        boolean recovering = eligible && track == null && (quietSince >= 0 || adjustment.pending.adjusting());
        main.postDelayed(poll, recheck ? 0 : linkPollDelay(now, fastPollUntil, linkSettlingSince, recovering));
    }

    static boolean displayPortOutputChanged(int previousMode, int mode, String previousBridge, String bridge) {
        // A bridge can get a new USB address while Android still reports the same display mode.
        return (previousMode != 0 && mode != 0 && previousMode != mode) || !Objects.equals(previousBridge, bridge);
    }

    static boolean linkChanged(boolean observed, boolean before, boolean connected, boolean outputChanged) {
        return observed && (before != connected || outputChanged);
    }

    static long linkSettleStart(long now, long previous, boolean plugged, boolean linkChanged) {
        if (!plugged) return -1;
        return previous < 0 || linkChanged ? now : previous;
    }

    static long linkPollDelay(long now, long fastUntil, long linkSettlingSince, boolean recovering) {
        boolean attaching = linkSettlingSince >= 0 && now - linkSettlingSince < ATTACH_SETTLE_MS;
        return now < fastUntil || attaching || recovering ? POLL_MS : STABLE_POLL_MS;
    }

    // An unavailable property is not a disconnect. Keep the last good snapshot and retry.
    static Boolean readDpLink() {
        Process getprop = null;
        try {
            getprop = new ProcessBuilder("/system/bin/getprop", "vendor.hwc.device.display-0").start();
            if (!getprop.waitFor(1, TimeUnit.SECONDS) || getprop.exitValue() != 0) return null;
            try (BufferedReader output = new BufferedReader(new InputStreamReader(getprop.getInputStream()))) {
                return parseDpLink(output.readLine());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException error) {
            Log.w(TAG, "Could not read the Beam display connection", error);
            return null;
        } finally {
            if (getprop != null) getprop.destroy();
        }
    }

    static Boolean parseDpLink(String value) {
        if (value == null || value.isEmpty()) return null;
        return value.startsWith("eDP-1:") && value.endsWith(":connected");
    }

    private boolean usingDpOutput() {
        if (!linkConnected || !power.isInteractive()) return false;
        boolean speaker = false;
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            switch (device.getType()) {
                case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
                    speaker = true;
                    break;
                case AudioDeviceInfo.TYPE_USB_DEVICE:
                case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                case AudioDeviceInfo.TYPE_USB_HEADSET:
                case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                case AudioDeviceInfo.TYPE_HEARING_AID:
                case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                    return false;
            }
        }
        return speaker;
    }

    private void beginRecovery() {
        adjustment.start(this);
        adjustment.pending.awaitTrack(this);
        main.removeCallbacks(pauseTimeout);
        main.postDelayed(pauseTimeout, PAUSE_LIMIT_MS);
    }

    private void endRecoveryPause() {
        main.removeCallbacks(pauseTimeout);
        adjustment.finish(this);
    }

    private void finishRecovery() {
        endRecoveryPause();
        adjustment.finishTrackWait();
    }

    private void updateAutomaticPlayback() {
        long now = SystemClock.elapsedRealtime();
        if (!usingDpOutput()) {
            if (eligible) {
                Log.i(TAG, "DP audio unavailable");
                resetOutput();
            }
            if (eligible || !power.isInteractive()) finishRecovery();
            eligible = false;
            showStatus("Waiting for DisplayPort audio");
            return;
        }
        if (!eligible) {
            eligible = true;
            // USB audio can disappear without the DP link or display mode changing.
            linkSettlingSince = now;
            Log.i(TAG, "DP audio connected");
            if (linkObserved) beginRecovery();
            showStatus("Preparing the DisplayPort audio output");
        }
        if (track != null && trackRunning(now)) return;
        boolean idle = observeIdleOutput(now);
        boolean settled = now - linkSettlingSince >= ATTACH_SETTLE_MS;
        if (!idle) {
            if (settled && reopenHomeOutput()) {
                if (usingDpOutput() && startTrack()) {
                    showStatus("Keeping DisplayPort audio open");
                }
                return;
            }
            if (settled) showStatus("Waiting for the audio output to become idle");
            return;
        }
        if (!settled || now - quietSince < AUDIO_IDLE_MS) return;
        if (startTrack()) {
            showStatus("Keeping DisplayPort audio open");
        } else {
            quietSince = now;
            showStatus("Retrying the DisplayPort audio output");
        }
    }

    private boolean reopenHomeOutput() {
        if (homeResetAttempted || !OS_384.equals(Build.FINGERPRINT)
                || audio.getMode() != AudioManager.MODE_NORMAL) return false;
        try {
            List<AudioPlaybackConfiguration> playing = audio.getActivePlaybackConfigurations();
            if (playing.size() != 1 || !audio.getActiveRecordingConfigurations().isEmpty()) return false;
            AudioAttributes playback = playing.get(0).getAudioAttributes();
            if (playback.getUsage() != AudioAttributes.USAGE_MEDIA
                    || playback.getContentType() != AudioAttributes.CONTENT_TYPE_MUSIC
                    || !isBeamHomeResumed()) return false;

            homeResetAttempted = true;
            // On this Beam, the mode transition reapplies the speaker route and reopens its PCM output.
            try {
                audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
                if (audio.getMode() != AudioManager.MODE_IN_COMMUNICATION) return false;
            } finally {
                audio.setMode(AudioManager.MODE_NORMAL);
            }
            Log.i(TAG, "Reapplied the DP audio route on the Beam home screen");
            return true;
        } catch (RuntimeException error) {
            homeResetAttempted = true;
            Log.w(TAG, "Could not reapply the Beam home audio route", error);
            return false;
        }
    }

    private boolean isBeamHomeResumed() {
        AppOpsManager appOps = getSystemService(AppOpsManager.class);
        if (appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), getPackageName()) != AppOpsManager.MODE_ALLOWED) return false;
        long now = System.currentTimeMillis();
        long sinceBoot = now - SystemClock.elapsedRealtime();
        UsageEvents events = getSystemService(UsageStatsManager.class).queryEvents(sinceBoot, now);
        if (events == null) return false;
        UsageEvents.Event event = new UsageEvents.Event();
        boolean home = false;
        while (events.getNextEvent(event)) {
            boolean launcher = BEAM_HOME.equals(event.getPackageName()) && HOME_ACTIVITY.equals(event.getClassName());
            if (event.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) {
                home = launcher;
            } else if (launcher && event.getEventType() == UsageEvents.Event.ACTIVITY_PAUSED) {
                home = false;
            }
        }
        return home;
    }

    private boolean observeIdleOutput(long now) {
        if (audio.isMusicActive()) {
            quietSince = -1;
            return false;
        }
        if (quietSince < 0) quietSince = now;
        return true;
    }

    private void resetOutput() {
        homeResetAttempted = false;
        quietSince = -1;
        releaseTrack();
    }

    private void stopAutomatic() {
        if (!automatic) return;
        automatic = false;
        generation++;
        main.removeCallbacks(poll);
        audio.unregisterAudioDeviceCallback(devices);
        displays.unregisterDisplayListener(this);
        unregisterReceiver(screen);
        readerThread.quitSafely();
        eligible = false;
        linkObserved = false;
        linkConnected = false;
        displayModeId = 0;
        displayBridge = null;
        linkSettlingSince = -1;
        resetOutput();
    }

    private boolean startTrack() {
        try {
            int frames = SAMPLE_RATE / 2;
            short[] silence = new short[frames * 2];
            track = new AudioTrack.Builder()
                    .setAudioAttributes(mediaAttributes())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(silence.length * Short.BYTES)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build();
            if (track.write(silence, 0, silence.length) != silence.length
                    || track.setLoopPoints(0, frames, -1) != AudioTrack.SUCCESS) {
                throw new IllegalStateException("Could not queue the silence loop");
            }
            track.play();
            progress = new TrackProgress(SystemClock.elapsedRealtime());
            silencePlaying = true;
            finishRecovery();
            Log.i(TAG, "DP keepalive track started");
            return true;
        } catch (RuntimeException error) {
            Log.e(TAG, "Could not start audio", error);
            releaseTrack();
            return false;
        }
    }

    static final class TrackProgress {
        private int position;
        private long since;

        TrackProgress(long now) { since = now; }

        boolean needsConfirmation(int head, long now) {
            if (head != position) {
                position = head;
                since = now;
            } else if (now - since >= TRACK_STALL_MS) {
                since = now;
                return true;
            }
            return false;
        }
    }

    private boolean trackRunning(long now) {
        if (track.getState() != AudioTrack.STATE_INITIALIZED
                || track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
            retryTrack();
            return false;
        }
        int position = track.getPlaybackHeadPosition();
        if (progress.needsConfirmation(position, now)) {
            // Both poll intervals are multiples of the 500 ms loop. Verify between polls.
            AudioTrack suspect = track;
            main.postDelayed(() -> {
                if (track == suspect && track.getPlaybackHeadPosition() == position) {
                    retryTrack();
                    requestLinkCheck();
                }
            }, 200);
        }
        return true;
    }

    private void retryTrack() {
        Log.w(TAG, "DP keepalive track stopped advancing");
        releaseTrack();
        // A stalled loop alone does not justify changing Android's audio mode.
        homeResetAttempted = true;
        quietSince = -1;
        showStatus("Retrying the DisplayPort audio output");
    }

    private static AudioAttributes mediaAttributes() {
        return new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build();
    }

    private void releaseTrack() {
        if (track != null) {
            track.release();
            silencePlaying = false;
            track = null;
        }
    }

    private void showStatus(String message) {
        if (message.equals(status)) return;
        status = message;
        startForeground(1, notification());
    }

    private Notification notification() {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Audio keepalive", NotificationManager.IMPORTANCE_LOW));
        PendingIntent controls = PendingIntent.getActivity(this, 0, new Intent(this, Controls.class),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 0, new Intent(this, SilencePlayback.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_audio_notification)
                .setContentTitle("Beam Auto Keepalive")
                .setContentText(status)
                .setContentIntent(controls)
                .addAction(new Notification.Action.Builder(null, "Turn off", stop).build())
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        stopAutomatic();
        finishRecovery();
        adjustment.close();
        releaseTrack();
        main.removeCallbacksAndMessages(null);
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
