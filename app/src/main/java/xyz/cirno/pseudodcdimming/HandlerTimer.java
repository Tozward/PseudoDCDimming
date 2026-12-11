package xyz.cirno.pseudodcdimming;

import android.os.Handler;

final class HandlerTimer {
    private final Handler handler;
    private final long intervalMillis;
    private final Runnable pendingCallback;
    private boolean active;
    private boolean pending;

    HandlerTimer(Handler handler, long intervalMillis, Runnable callback) {
        this.handler = handler;
        this.intervalMillis = intervalMillis;
        pendingCallback = () -> {
            synchronized (this) {
                pending = false;
                if (!active) return;
            }
            callback.run();
        };
    }

    synchronized void start() {
        active = true;
    }

    synchronized void request() {
        if (active && !pending) pending = handler.postDelayed(pendingCallback, intervalMillis);
    }

    synchronized void stop() {
        active = false;
        handler.removeCallbacks(pendingCallback);
        pending = false;
    }
}
