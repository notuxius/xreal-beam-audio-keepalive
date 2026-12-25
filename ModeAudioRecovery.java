package local.xreal.beamaudiokeepalive;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.IBinder;
import android.view.Display;

public final class ModeAudioRecovery extends Service {
    private static final String CHANNEL = "mode_audio_recovery";
    private static final String STOP = "stop";
    private static final String WATCHING = "Playback stays paused after an audio or display change.";
    private static boolean running;
    private AudioAdjustment adjustment;

    static boolean isRunning() {
        return running;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(2, notification(WATCHING));
        if (adjustment == null) adjustment = AudioAdjustment.listen(this);
        running = true;
        stopService(new Intent(this, SilencePlayback.class));
        return START_NOT_STICKY;
    }

    static int modeWidth(DisplayManager displays) {
        Display display = displays.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) return 0;
        Display.Mode mode = display.getMode();
        int width = mode.getPhysicalWidth();
        return mode.getPhysicalHeight() == 1080 && (width == 1920 || width == 3840) ? width : 0;
    }

    private Notification notification(String status) {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "2D/3D audio recovery", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, ModeAudioRecovery.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_audio_notification)
                .setContentTitle("2D/3D audio recovery is running")
                .setContentText(status)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        boolean wasRunning = running;
        running = false;
        if (adjustment != null) adjustment.close();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
        if (wasRunning) SilencePlayback.startIfEnabled(this);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
