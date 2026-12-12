package xyz.cirno.pseudodcdimming.xposed;

import java.util.concurrent.atomic.AtomicLong;

/** A monotonic deadline that cannot be renewed after expiration or explicit closure. */
final class CalibrationLease {
    private static final long DURATION_MS = 15_000;
    private final AtomicLong deadline;

    CalibrationLease(long now) {
        deadline = new AtomicLong(now + DURATION_MS);
    }

    boolean isLive(long now) {
        return expireOrRemaining(now) > 0;
    }

    boolean renew(long now) {
        long previous;
        do {
            previous = deadline.get();
            if (previous <= now) {
                if (previous == 0 || deadline.compareAndSet(previous, 0)) return false;
                continue;
            }
            // Binder threads can enter in one order and reach the compare-and-set in another.
            if (now + DURATION_MS <= previous) return true;
            if (deadline.compareAndSet(previous, now + DURATION_MS)) return true;
        } while (true);
    }

    long expireOrRemaining(long now) {
        long previous;
        do {
            previous = deadline.get();
            if (previous == 0) return 0;
            if (previous > now) return previous - now;
        } while (!deadline.compareAndSet(previous, 0));
        return 0;
    }

    void close() {
        deadline.set(0);
    }
}
