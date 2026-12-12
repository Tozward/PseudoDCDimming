package xyz.cirno.pseudodcdimming.xposed;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Identifies work that may still publish a result for the current display. */
final class BacklightOrder {
    private static final int POWER_MODE_DOZE = 1;
    private static final int POWER_MODE_DOZE_SUSPEND = 3;

    private final AtomicLong requestEpoch = new AtomicLong();
    private final AtomicReference<PowerStamp> power = new AtomicReference<>(
            new PowerStamp(0, 0, false));
    private final AtomicInteger systemCalls = new AtomicInteger();
    private final AtomicInteger powerChanges = new AtomicInteger();
    private final AtomicReference<OvertakenRepair> lastOvertakenRepair = new AtomicReference<>();

    long beginSystemCall() {
        systemCalls.incrementAndGet();
        return requestEpoch.incrementAndGet();
    }

    boolean endSystemCall() {
        return systemCalls.decrementAndGet() == 0;
    }

    long beginPowerChange(int mode) {
        powerChanges.incrementAndGet();
        boolean lowPower = mode == POWER_MODE_DOZE || mode == POWER_MODE_DOZE_SUSPEND;
        return advancePower(lowPower);
    }

    void endPowerChange() {
        powerChanges.decrementAndGet();
    }

    long invalidatePower() {
        return advancePower(false);
    }

    private long advancePower(boolean lowPower) {
        // Advance power first so observers reject old work even between the two writes.
        var next = power.updateAndGet(previous -> new PowerStamp(previous.epoch() + 1,
                lowPower ? previous.aodSegment() : previous.aodSegment() + 1, lowPower));
        requestEpoch.incrementAndGet();
        return next.epoch();
    }

    PowerStamp invalidateForDozeBrightness(long expected) {
        var previous = power.get();
        if (previous.epoch() != expected) return null;
        var next = new PowerStamp(expected + 1, previous.aodSegment(), previous.lowPower());
        if (!power.compareAndSet(previous, next)) return null;
        requestEpoch.incrementAndGet();
        return next;
    }

    long powerEpoch() {
        return power.get().epoch();
    }

    PowerStamp powerStamp() {
        return power.get();
    }

    boolean armOvertakenReplayRepair(long staleRequest, long expectedPower) {
        while (powerEpoch() == expectedPower) {
            long latest = requestEpoch.get();
            var armed = lastOvertakenRepair.get();
            if (latest <= staleRequest || (armed != null && (armed.power() > expectedPower
                    || (armed.power() == expectedPower && armed.request() >= latest)))) return false;
            if (lastOvertakenRepair.compareAndSet(armed, new OvertakenRepair(expectedPower, latest))) {
                return powerEpoch() == expectedPower;
            }
        }
        return false;
    }

    boolean canCarryWakeRequest(long request, long previousPower, long newPower) {
        return newPower == previousPower + 1 && powerEpoch() == newPower
                && requestEpoch.get() == request + 1;
    }

    boolean powerStable() {
        return powerChanges.get() == 0;
    }

    boolean current(long request, long power) {
        return requestEpoch.get() == request && powerEpoch() == power && powerStable();
    }

    boolean permitsReplay(long request, long power) {
        return systemCalls.get() == 0 && current(request, power);
    }

    static boolean ownsGainWrite(long writeToken, long currentToken, long power, long currentPower) {
        return writeToken == currentToken && power == currentPower;
    }

    record PowerStamp(long epoch, long aodSegment, boolean lowPower) {
        boolean allowsGainClear(long clearEpoch, long clearAodSegment) {
            return epoch == clearEpoch || (epoch > clearEpoch && lowPower && aodSegment == clearAodSegment);
        }
    }

    private record OvertakenRepair(long power, long request) {}
}
