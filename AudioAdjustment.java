package local.xreal.beamaudiokeepalive;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// The three services share one main-thread listener and one temporary notice.
final class AudioAdjustment extends AudioDeviceCallback implements DisplayManager.DisplayListener {
    private static final String CHANNEL = "audio_adjustment";
    private static final int NOTICE = 4;
    private static AudioAdjustment shared;
    private int listeners;
    private final Context context;
    private final AudioManager audio;
    private final DisplayManager displays;
    private final NotificationManager notifications;
    private final Handler main = new Handler(Looper.getMainLooper());
    final Pending pending = new Pending();
    private final Runnable settled = () -> finish(this);
    private final Runnable pause = this::pausePlayback;
    private final Runnable fallback = this::pauseUnresponsivePlayer;
    private AudioFocusRequest focus;
    private TextView overlay;
    private Toast toast;
    private int[] devices;
    private int width;

    // Device callbacks, the foreground player and the DP track can settle in any order.
    static final class Pending {
        private final Set<Object> owners = new HashSet<>();
        private boolean waitingForTrack;
        private int sequence;

        boolean start(Object owner) {
            sequence++;
            return owners.add(owner) && owners.size() == 1;
        }

        boolean finish(Object owner) {
            return owners.remove(owner) && owners.isEmpty();
        }

        // The notice can outlast the pause request while Auto Keepalive opens the output.
        void awaitTrack(Object owner) {
            if (owners.contains(owner)) waitingForTrack = true;
        }

        boolean finishTrackWait() {
            if (!waitingForTrack) return false;
            waitingForTrack = false;
            return !adjusting();
        }

        boolean noticeNeeded() { return waitingForTrack || adjusting(); }
        boolean adjusting() { return !owners.isEmpty(); }
        int resumeRequest() { return adjusting() ? -1 : sequence; }
        boolean canResume(int request) { return request >= 0 && request == sequence && !adjusting(); }
    }

    static AudioAdjustment listen(Context service) {
        if (shared == null) shared = new AudioAdjustment(service.getApplicationContext());
        shared.listeners++;
        return shared;
    }

    private AudioAdjustment(Context context) {
        this.context = context;
        audio = context.getSystemService(AudioManager.class);
        displays = context.getSystemService(DisplayManager.class);
        notifications = context.getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Sound adjustment", NotificationManager.IMPORTANCE_LOW));
        notifications.cancel(NOTICE);
        devices = deviceIds();
        width = ModeAudioRecovery.modeWidth(displays);
        audio.registerAudioDeviceCallback(this, main);
        displays.registerDisplayListener(this, main);
    }

    private int[] deviceIds() {
        AudioDeviceInfo[] all = audio.getDevices(AudioManager.GET_DEVICES_ALL);
        int[] ids = new int[all.length];
        for (int i = 0; i < all.length; i++) ids[i] = all[i].getId();
        Arrays.sort(ids);
        return ids;
    }

    @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { devicesChanged(); }
    @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { devicesChanged(); }

    private void devicesChanged() {
        // Registration reports all existing devices. A service restart isn't a switch.
        int[] current = deviceIds();
        if (Arrays.equals(devices, current)) return;
        devices = current;
        changed();
    }

    @Override public void onDisplayAdded(int id) {}
    @Override public void onDisplayRemoved(int id) {}

    @Override public void onDisplayChanged(int id) {
        if (id != Display.DEFAULT_DISPLAY) return;
        int current = ModeAudioRecovery.modeWidth(displays);
        if (current == 0 || current == width) return;
        if (width != 0) changed();
        width = current;
    }

    private final AudioManager.AudioPlaybackCallback playback = new AudioManager.AudioPlaybackCallback() {
        @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
            // Some players start a new track while the old output is still closing.
            if (!pending.adjusting()) return;
            main.removeCallbacks(pause);
            main.postDelayed(pause, 50);
        }
    };

    private void pausePlayback() {
        PlayerAccess.pauseActive(context, audio);
        main.removeCallbacks(fallback);
        main.postDelayed(fallback, 350);
    }

    private void pauseUnresponsivePlayer() {
        if (focus != null || audio.getMode() != AudioManager.MODE_NORMAL
                || !SilencePlayback.otherMusicActive(audio)) return;
        if (PlayerControls.pauseVisibleVideo()) return;
        // A transient loss invites automatic playback on release. Only use a full loss
        // when the player ignored Pause, so responsive players keep their paused frame.
        AudioFocusRequest request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setOnAudioFocusChangeListener(change -> {
                    if (change < 0) releaseFocus();
                }, main).build();
        if (audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focus = request;
    }

    private void releaseFocus() {
        if (focus == null) return;
        audio.abandonAudioFocusRequest(focus);
        focus = null;
    }

    void changed() {
        start(this);
        main.removeCallbacks(settled);
        main.postDelayed(settled, SwitchReadiness.SETTLE_MS);
    }

    void start(Object owner) {
        if (listeners == 0) return;
        boolean visible = pending.noticeNeeded();
        boolean first = pending.start(owner);
        pausePlayback();
        if (!first) return;
        audio.registerAudioPlaybackCallback(playback, main);
        if (visible) return;
        String title = context.getString(R.string.adjusting_sound);
        String detail = context.getString(R.string.picture_will_return);
        notifications.notify(NOTICE, new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_audio_notification)
                .setContentTitle(title).setContentText(detail)
                .setStyle(new Notification.BigTextStyle().bigText(detail))
                .setOngoing(true).setOnlyAlertOnce(true).build());
        String message = title + "\n" + detail;
        if (Settings.canDrawOverlays(context)) {
            try {
                showOverlay(message);
                return;
            } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException | SecurityException error) {
                Log.w("BeamAudioKeepalive", "Could not display the sound notice over the player", error);
            }
        }
        toast = Toast.makeText(context, message, Toast.LENGTH_LONG);
        toast.show();
    }

    private void showOverlay(String message) {
        TextView view = new TextView(context);
        view.setText(message);
        view.setGravity(Gravity.CENTER);
        view.setTextSize(16);
        view.setTextColor(Color.WHITE);
        int padding = Math.round(12 * context.getResources().getDisplayMetrics().density);
        view.setPadding(2 * padding, padding, 2 * padding, padding);
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xe6222222);
        background.setCornerRadius(2 * padding);
        view.setBackground(background);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        params.y = 6 * padding;
        params.setTitle("Beam sound adjustment");
        context.getSystemService(WindowManager.class).addView(view, params);
        overlay = view;
    }

    void finish(Object owner) {
        if (!pending.finish(owner)) return;
        audio.unregisterAudioPlaybackCallback(playback);
        main.removeCallbacks(pause);
        main.removeCallbacks(fallback);
        releaseFocus();
        if (!pending.noticeNeeded()) hideNotice();
    }

    void finishTrackWait() {
        if (pending.finishTrackWait()) hideNotice();
    }

    private void hideNotice() {
        if (overlay != null) {
            context.getSystemService(WindowManager.class).removeViewImmediate(overlay);
            overlay = null;
        }
        if (toast != null) {
            toast.cancel();
            toast = null;
        }
        notifications.cancel(NOTICE);
    }

    void close() {
        if (--listeners != 0) return;
        audio.unregisterAudioDeviceCallback(this);
        displays.unregisterDisplayListener(this);
        main.removeCallbacksAndMessages(null);
        finish(this);
        finishTrackWait();
        shared = null;
    }
}
