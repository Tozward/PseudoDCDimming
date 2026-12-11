package xyz.cirno.pseudodcdimming.xposed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BacklightOrderTest {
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

        order.beginPowerChange();
        long nextPower = order.beginPowerChange();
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
        long on = order.beginPowerChange();
        order.endPowerChange();
        assertEquals(-1, order.invalidatePower(dozeEntry));
        assertEquals(on, order.powerEpoch());

        long next = order.invalidatePower(on);
        assertEquals(on + 1, next);
    }

    @Test
    public void wakeCanCarryOnlyTheImmediatelyPreviousRequest() {
        var order = new BacklightOrder();
        long oldPower = order.powerEpoch();
        long wakeBrightness = order.beginSystemCall();
        order.endSystemCall();

        long newPower = order.beginPowerChange();
        assertTrue(order.canCarryWakeRequest(wakeBrightness, oldPower, newPower));
        assertFalse(order.canCarryWakeRequest(wakeBrightness, oldPower - 1, newPower));
        order.endPowerChange();
        long newer = order.beginSystemCall();
        assertFalse(order.canCarryWakeRequest(wakeBrightness, oldPower, newPower));
        order.endSystemCall();
        assertTrue(order.permitsReplay(newer, newPower));
    }

    @Test
    public void rollbackRequiresSameWriteEvenWhenGainValuesEqual() {
        assertTrue(BacklightOrder.ownsGainWrite(4, 4, 8, 8));
        assertFalse(BacklightOrder.ownsGainWrite(4, 5, 8, 8));
        assertFalse(BacklightOrder.ownsGainWrite(4, 4, 8, 9));
    }
}
