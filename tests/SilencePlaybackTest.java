package local.xreal.beamaudiokeepalive;

public final class SilencePlaybackTest {
    public static void main(String[] args) {
        assert SilencePlayback.parseDpLink(null) == null;
        assert SilencePlayback.parseDpLink("") == null;
        assert SilencePlayback.parseDpLink("eDP-1:0:connected");
        assert !SilencePlayback.parseDpLink("eDP-1:0:disconnected");
        assert !SilencePlayback.parseDpLink("HDMI-1:0:connected");

        SilencePlayback.TrackProgress progress = new SilencePlayback.TrackProgress(100);
        assert !progress.needsConfirmation(0, 4099);
        assert progress.needsConfirmation(0, 4100);
        assert !progress.needsConfirmation(0, 4101);
        assert !progress.needsConfirmation(12000, 8000);
        assert !progress.needsConfirmation(12000, 11999);
        assert progress.needsConfirmation(12000, 12000);
        // A wrap at the end of a loop or of the frame counter is still progress.
        assert !progress.needsConfirmation(0, 16000);
        assert !progress.needsConfirmation(Integer.MAX_VALUE, 20000);
        assert !progress.needsConfirmation(Integer.MIN_VALUE, 24000);

        assert SilencePlayback.linkPollDelay(4499, 4500, -1, false) == 500;
        assert SilencePlayback.linkPollDelay(4500, 4500, -1, false) == 2000;
        assert SilencePlayback.linkPollDelay(4999, 0, 500, false) == 500;
        assert SilencePlayback.linkPollDelay(5000, 0, 500, false) == 2000;
        assert SilencePlayback.linkPollDelay(9000, 4500, 500, true) == 500;
        assert SilencePlayback.linkPollDelay(9000, 4500, 500, false) == 2000;

        String firstBridge = "/dev/bus/usb/001/002";
        String reconnectedBridge = "/dev/bus/usb/001/003";
        assert SilencePlayback.isDisplayBridge(0x06cb, 0x7100);
        assert !SilencePlayback.isDisplayBridge(0x06cb, 0x7101);
        assert !SilencePlayback.isDisplayBridge(0x3318, 0x0432);
        assert !SilencePlayback.displayPortOutputChanged(1, 1, firstBridge, firstBridge);
        assert !SilencePlayback.displayPortOutputChanged(1, 0, firstBridge, firstBridge);
        assert SilencePlayback.displayPortOutputChanged(1, 2, null, null);
        assert SilencePlayback.displayPortOutputChanged(1, 1, firstBridge, null);
        assert SilencePlayback.displayPortOutputChanged(1, 1, null, reconnectedBridge);
        boolean adapterReconnected = SilencePlayback.displayPortOutputChanged(1, 1, firstBridge, reconnectedBridge);
        assert adapterReconnected;

        long settledSince = SilencePlayback.linkSettleStart(30000, 500, true, adapterReconnected);
        assert settledSince == 30000;
        assert SilencePlayback.linkSettleStart(31000, settledSince, true, false) == settledSince;
        assert SilencePlayback.linkSettleStart(32000, settledSince, false, false) == -1;
        assert SilencePlayback.linkPollDelay(34499, 0, settledSince, false) == 500;
        assert SilencePlayback.linkPollDelay(34500, 0, settledSince, false) == 2000;

        // The first snapshot is a baseline, even when playback is already active.
        assert !SilencePlayback.linkChanged(false, false, true, false);
        assert !SilencePlayback.linkChanged(true, true, true, false);
        assert SilencePlayback.linkChanged(true, true, true, adapterReconnected);
        assert SilencePlayback.linkChanged(true, true, false, false);
        assert SilencePlayback.linkChanged(true, false, true, false);

        AudioAdjustment.Pending pending = new AudioAdjustment.Pending();
        int before = pending.resumeRequest();
        assert pending.canResume(before);
        assert pending.start("device");
        assert !pending.start("device");
        assert !pending.start("track");
        assert !pending.start("switch");
        int during = pending.resumeRequest();
        assert !pending.canResume(during);
        assert !pending.finish("device");
        assert !pending.finish("switch");
        assert !pending.finish("device");
        assert pending.adjusting();
        assert pending.finish("track");
        assert !pending.adjusting();
        assert !pending.canResume(before);
        assert !pending.canResume(during);
        assert !pending.canResume(-1);
        assert pending.canResume(pending.resumeRequest());

        // The player can return before the DP track starts, even after the pause limit.
        assert pending.start("switch");
        pending.awaitTrack("switch");
        assert pending.finish("switch");
        assert !pending.adjusting() && pending.noticeNeeded();
        assert pending.start("track");
        pending.awaitTrack("track");
        assert pending.finish("track");
        assert pending.noticeNeeded();
        assert pending.finishTrackWait();
        assert !pending.noticeNeeded();

        // A new device change keeps the notice even when the previous track is ready.
        assert pending.start("track");
        pending.awaitTrack("track");
        assert pending.finish("track");
        assert pending.start("device");
        assert !pending.finishTrackWait();
        assert pending.noticeNeeded();
        assert pending.finish("device");
        assert !pending.noticeNeeded();
        pending.awaitTrack("switch");
        assert !pending.noticeNeeded();
    }
}
