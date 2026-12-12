package xyz.cirno.pseudodcdimming.xposed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BacklightOrderTest {
    private static final int OFF = 0;
    private static final int DOZE = 1;
    private static final int NORMAL = 2;
    private static final int DOZE_SUSPEND = 3;

    @Test
    public void newerSystemRequestInvalidatesReplayAndOlderSystemCompletion() {
        var order = new BacklightOrder();
        long power = order.powerEpoch();
        long original = order.beginSystemCall();
        assertTrue(order.current(original, power));
        assertFalse(order.permitsReplay(original, power));
        assertTrue(order.endSystemCall());
        assertTrue(order.permitsReplay(original, power));

        long earlier = order.beginSystemCall();
        long latest = order.beginSystemCall();
        assertFalse(order.current(original, power));
        assertFalse(order.current(earlier, power));
        assertTrue(order.current(latest, power));
        assertFalse(order.endSystemCall());
        assertFalse(order.permitsReplay(latest, power));
        assertTrue(order.endSystemCall());
        assertTrue(order.permitsReplay(latest, power));
    }

    @Test
    public void crossedPowerModeRejectsOldWorkAndWaitsForLastTransition() {
        var order = new BacklightOrder();
        long oldPower = order.powerEpoch();
        long previous = order.beginSystemCall();
        order.endSystemCall();

        order.beginPowerChange(DOZE);
        long nextPower = order.beginPowerChange(NORMAL);
        assertFalse(order.current(previous, oldPower));
        long latest = order.beginSystemCall();
        order.endSystemCall();
        assertFalse(order.permitsReplay(latest, nextPower));
        order.endPowerChange();
        assertFalse(order.permitsReplay(latest, nextPower));
        order.endPowerChange();
        assertTrue(order.permitsReplay(latest, nextPower));
    }

    @Test
    public void delayedDozeCallbackCannotInvalidateNewerPowerGeneration() {
        var order = new BacklightOrder();
        long dozeEntry = order.powerEpoch();
        long on = order.beginPowerChange(NORMAL);
        order.endPowerChange();
        assertNull(order.invalidateForDozeBrightness(dozeEntry));
        assertEquals(on, order.powerEpoch());

        var next = order.invalidateForDozeBrightness(on);
        assertEquals(on + 1, next.epoch());
    }

    @Test
    public void wakeCanCarryOnlyTheImmediatelyPreviousRequest() {
        var order = new BacklightOrder();
        long oldPower = order.powerEpoch();
        long wakeBrightness = order.beginSystemCall();
        order.endSystemCall();

        long newPower = order.beginPowerChange(NORMAL);
        assertTrue(order.canCarryWakeRequest(wakeBrightness, oldPower, newPower));
        assertFalse(order.canCarryWakeRequest(wakeBrightness, oldPower - 1, newPower));
        order.endPowerChange();
        long newer = order.beginSystemCall();
        assertFalse(order.canCarryWakeRequest(wakeBrightness, oldPower, newPower));
        order.endSystemCall();
        assertTrue(order.permitsReplay(newer, newPower));
    }

    @Test
    public void aodPositiveBeforeOrAfterDozeCanClearDuringDozeSuspend() {
        var order = new BacklightOrder();
        var screen = new FakeScreen();
        var beforeDoze = order.invalidateForDozeBrightness(order.powerEpoch());
        changePower(order, DOZE);
        changePower(order, DOZE_SUSPEND);
        screen.clearForAod(order, beforeDoze);
        assertEquals(1.0f, screen.gain, 0);

        changePower(order, DOZE);
        screen.gain = 0.4f;
        var afterDoze = order.invalidateForDozeBrightness(order.powerEpoch());
        screen.clearForAod(order, afterDoze);
        assertEquals(1.0f, screen.gain, 0);
    }

    @Test
    public void aodClearCannotCrossNormalOffOrReattach() {
        for (int exitMode : new int[] { NORMAL, OFF, -1 }) {
            var order = new BacklightOrder();
            var screen = new FakeScreen();
            changePower(order, DOZE);
            var aod = order.invalidateForDozeBrightness(order.powerEpoch());
            if (exitMode == -1) order.invalidatePower();
            else changePower(order, exitMode);
            changePower(order, DOZE_SUSPEND);

            screen.clearForAod(order, aod);
            assertEquals(0.4f, screen.gain, 0);
        }
    }

    @Test
    public void finalOldReplayCannotLeaveNewerPhysicalBrightnessOverwritten() {
        var order = new BacklightOrder();
        var screen = new FakeScreen();
        long power = order.powerEpoch();
        long old = order.beginSystemCall();
        screen.brightness = 9.10f;
        order.endSystemCall();
        assertTrue(order.permitsReplay(old, power));
        assertFalse(order.armOvertakenReplayRepair(old, power));

        // The final repair passes its last guard but pauses before the sink.
        Runnable finishLastOldReplay = () -> screen.brightness = 9.10f;
        long newer = order.beginSystemCall();
        screen.brightness = 12.0f;
        order.endSystemCall();
        finishLastOldReplay.run();
        assertEquals(9.10f, screen.brightness, 0);

        assertTrue(order.armOvertakenReplayRepair(old, power));
        assertTrue(order.permitsReplay(newer, power));
        screen.brightness = 12.0f;
        assertEquals(12.0f, screen.brightness, 0);
        assertFalse(order.armOvertakenReplayRepair(old, power));
    }

    @Test
    public void overtakenReplayCannotRepairAcrossPower() {
        var order = new BacklightOrder();
        long oldPower = order.powerEpoch();
        long old = order.beginSystemCall();
        order.endSystemCall();
        changePower(order, DOZE);
        assertFalse(order.armOvertakenReplayRepair(old, oldPower));
    }

    @Test
    public void rollbackRequiresSameWriteEvenWhenGainValuesEqual() {
        assertTrue(BacklightOrder.ownsGainWrite(4, 4, 8, 8));
        assertFalse(BacklightOrder.ownsGainWrite(4, 5, 8, 8));
        assertFalse(BacklightOrder.ownsGainWrite(4, 4, 8, 9));
    }

    private static void changePower(BacklightOrder order, int mode) {
        order.beginPowerChange(mode);
        order.endPowerChange();
    }

    private static final class FakeScreen {
        float gain = 0.4f;
        float brightness;

        void clearForAod(BacklightOrder order, BacklightOrder.PowerStamp positive) {
            if (order.powerStable() && order.powerStamp().allowsGainClear(positive.epoch(), positive.aodSegment())) {
                gain = 1.0f;
            }
        }
    }
}
