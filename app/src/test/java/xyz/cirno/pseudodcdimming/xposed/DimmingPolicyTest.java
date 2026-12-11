package xyz.cirno.pseudodcdimming.xposed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import xyz.cirno.pseudodcdimming.BacklightRequest;

public class DimmingPolicyTest {
    private static final int OFF = 1;
    private static final int ON = 2;
    private static final int DOZE = 3;
    private static final int DOZE_SUSPEND = 4;
    private static final BacklightOverridePreferenceLocal PREF =
            new BacklightOverridePreferenceLocal(true, 0.12f, 100.0f, false);

    @Test
    public void offSentinelPassesThroughEvenIfDisplayStillReportsOn() {
        var request = new BacklightRequest(-1.0f, 2.0f, -1.0f, 2.0f);
        var result = DimmingPolicy.adjust(request, PREF, 2.0f, true);
        assertSame(request, result.overrideRequest);
        assertEquals(1.0f, result.gain, 0.0f);
    }

    @Test
    public void bothStatesMustBeOnBeforeDimming() {
        assertFalse(DimmingPolicy.canDimDisplay(ON, OFF, ON));
        assertFalse(DimmingPolicy.canDimDisplay(ON, DOZE_SUSPEND, ON));
        assertFalse(DimmingPolicy.canDimDisplay(DOZE, ON, ON));
        assertFalse(DimmingPolicy.canDimDisplay(OFF, OFF, ON));
        assertTrue(DimmingPolicy.canDimDisplay(ON, ON, ON));

        var request = new BacklightRequest(0.02f, 20.0f, 0.02f, 20.0f);
        var result = DimmingPolicy.adjust(request, PREF, 2.0f, false);
        assertSame(request, result.overrideRequest);
        assertEquals(1.0f, result.gain, 0.0f);
    }

    @Test
    public void prelitPanelDoesNotPermitDimmingUntilWakeHasFinished() {
        assertFalse(DimmingPolicy.isWakeDisplayReady(false, false, 1.0f));
        assertFalse(DimmingPolicy.isWakeDisplayReady(true, true, 1.0f));
        assertFalse(DimmingPolicy.isWakeDisplayReady(true, false, 0.99f));
        assertFalse(DimmingPolicy.isWakeDisplayReady(true, false, Float.NaN));
        assertTrue(DimmingPolicy.isWakeDisplayReady(true, false, 1.0f));
    }

    @Test
    public void separateDozeHardwareMustApplyBrightnessBeforeClearingGain() {
        assertTrue(DimmingPolicy.clearGainAfterPowerMode(DimmingPolicy.POWER_MODE_OFF, true));
        assertFalse(DimmingPolicy.clearGainAfterPowerMode(1, true));
        assertFalse(DimmingPolicy.clearGainAfterPowerMode(3, true));
        assertFalse(DimmingPolicy.clearGainAfterPowerMode(DimmingPolicy.POWER_MODE_NORMAL, true));
        assertTrue(DimmingPolicy.clearGainAfterPowerMode(1, false));
    }

    @Test
    public void aCachedAmbientResultCannotSuppressDimmingAfterWake() {
        var request = new BacklightRequest(0.02f, 20.0f, 0.02f, 20.0f);
        var ambient = DimmingPolicy.adjust(request, PREF, 2.0f, false);
        var awake = DimmingPolicy.adjust(request, PREF, 2.0f, true);
        assertTrue(ambient.matches(request, PREF, false));
        assertFalse(ambient.matches(request, PREF, true));
        assertTrue(awake.matches(request, PREF, true));
        assertFalse(awake.matches(request, PREF, false));
        assertTrue(request.matches(0.02f, 20.0f, 0.02f, 20.0f));
        assertFalse(request.matches(0.02f, 20.0f, -1.0f, 20.0f));
    }

    @Test
    public void screenOnAppliesFloorAndGainAtValidZeroBrightness() {
        var result = DimmingPolicy.adjust(new BacklightRequest(0.0f, 2.0f, 0.0f, 2.0f),
                PREF, 2.0f, true);
        assertEquals(0.12f, result.overrideRequest.backlightLevel, 0.0f);
        assertEquals(0.12f, result.overrideRequest.sdrBacklightLevel, 0.0f);
        assertEquals(100.0f, result.overrideRequest.backlightNits, 0.0f);
        assertEquals(0.02f, result.gain, 0.0f);
    }

    @Test
    public void leavesDistinctSdrBrightnessAndInvalidPanelValuesAlone() {
        var hdr = new BacklightRequest(0.01f, 10.0f, 0.08f, 80.0f);
        var result = DimmingPolicy.adjust(hdr, PREF, 2.0f, true);
        assertEquals(hdr.sdrBacklightLevel, result.overrideRequest.sdrBacklightLevel, 0.0f);
        assertEquals(0.8f, result.gain, 0.0f);

        var invalid = new BacklightRequest(0.02f, Float.NaN, 0.02f, -1.0f);
        assertSame(invalid, DimmingPolicy.adjust(invalid, PREF, 2.0f, true).overrideRequest);
        assertSame(hdr, DimmingPolicy.adjust(hdr, PREF, Float.NaN, true).overrideRequest);
        assertFalse(DimmingPolicy.isValidLevel(Float.NaN));
    }
}
