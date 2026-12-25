package local.xreal.beamaudiokeepalive;

import java.io.BufferedReader;
import java.io.StringReader;

public final class BootVideoRecoveryTest {
    public static void main(String[] args) throws Exception {
        String driver = "E/rockchip-dp fe0c0000.edp(    0): ";
        String failure = driver + "Timeout of slave video streamclk ok\n";
        String success = driver + "start video!!!\n";
        assert !needsRetry("");
        assert !needsRetry(success);
        assert needsRetry(failure);
        assert needsRetry(success + failure);
        assert !needsRetry(failure + success);
        assert !needsRetry(failure.replace("fe0c0000.edp", "fe000000.edp"));

        String hub = "/dev/bus/usb/001/002";
        assert BootVideoRecovery.isFallbackMode(1024, 768, 60.000004f);
        assert BootVideoRecovery.isFallbackMode(1024, 768, 59.94f);
        assert !BootVideoRecovery.isFallbackMode(1024, 768, 75);
        assert !BootVideoRecovery.isFallbackMode(1024, 768, Float.NaN);
        assert !BootVideoRecovery.isFallbackMode(1024, 600, 60);
        assert !BootVideoRecovery.isFallbackMode(1366, 768, 60);
        assert !BootVideoRecovery.isFallbackMode(1920, 1080, 60);
        assert !BootVideoRecovery.isFallbackMode(3840, 1080, 60);
        assert BootVideoRecovery.sameConnectedHub(hub, hub, true);
        assert !BootVideoRecovery.sameConnectedHub(null, null, true);
        assert !BootVideoRecovery.sameConnectedHub(hub, null, true);
        assert !BootVideoRecovery.sameConnectedHub(hub, "/dev/bus/usb/001/003", true);
        assert !BootVideoRecovery.sameConnectedHub(hub, hub, false);
        assert !BootVideoRecovery.sameConnectedHub(hub, hub, null);
    }

    private static boolean needsRetry(String log) throws Exception {
        return BootVideoRecovery.videoClockTimedOut(new BufferedReader(new StringReader(log)));
    }
}
