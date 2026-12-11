package xyz.cirno.pseudodcdimming.xposed;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Identifies work that may still publish a result for the current display. */
final class BacklightOrder {
    private final AtomicLong requestEpoch = new AtomicLong();
    private final AtomicLong powerEpoch = new AtomicLong();
    private final AtomicInteger systemCalls = new AtomicInteger();
    private final AtomicInteger powerChanges = new AtomicInteger();

    long beginSystemCall() {
        systemCalls.incrementAndGet();
        return requestEpoch.incrementAndGet();
    }

    boolean endSystemCall() {
        return systemCalls.decrementAndGet() == 0;
    }

    long beginPowerChange() {
        powerChanges.incrementAndGet();
        return invalidatePower();
    }

    void endPowerChange() {
        powerChanges.decrementAndGet();
    }

    long invalidatePower() {
        // Advance power first so observers reject old work even between the two writes.
        long epoch = powerEpoch.incrementAndGet();
        requestEpoch.incrementAndGet();
        return epoch;
    }

    long invalidatePower(long expected) {
        long next = expected + 1;
        if (!powerEpoch.compareAndSet(expected, next)) return -1;
        requestEpoch.incrementAndGet();
        return next;
    }

    long powerEpoch() {
        return powerEpoch.get();
    }

    boolean canCarryWakeRequest(long request, long previousPower, long newPower) {
        return newPower == previousPower + 1 && powerEpoch.get() == newPower
                && requestEpoch.get() == request + 1;
    }

    boolean powerStable() {
        return powerChanges.get() == 0;
    }

    boolean current(long request, long power) {
        return requestEpoch.get() == request && powerEpoch.get() == power && powerStable();
    }

    boolean permitsReplay(long request, long power) {
        return systemCalls.get() == 0 && current(request, power);
    }

    static boolean ownsGainWrite(long writeToken, long currentToken, long power, long currentPower) {
        return writeToken == currentToken && power == currentPower;
    }
}
