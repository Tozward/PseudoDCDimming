package xyz.cirno.pseudodcdimming.xposed;

import android.os.IBinder;
import android.util.Log;
import android.view.Display;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import xyz.cirno.pseudodcdimming.BacklightRequest;

final class BacklightAdapterProxy {
    private static final String TAG = "PseudoDcBacklight.Xposed";
    private final Object adapter;
    private final Object displayDevice;
    private final IBinder token;
    private final long physicalId;
    private final Method setBacklightMethod;
    private final Field requestedState;
    private final Field committedState;
    private volatile Replay lastRequest;
    private volatile boolean hasHdrLayers;

    BacklightAdapterProxy(Object adapter, Object displayDevice, IBinder token, long physicalId,
                          Method setBacklightMethod, Field requestedState, Field committedState) {
        this.adapter = adapter;
        this.displayDevice = displayDevice;
        this.token = token;
        this.physicalId = physicalId;
        this.setBacklightMethod = setBacklightMethod;
        this.requestedState = requestedState;
        this.committedState = committedState;
    }

    boolean isAdapter(Object candidate) {
        return adapter == candidate;
    }

    boolean isDisplay(IBinder candidate) {
        return token.equals(candidate);
    }

    boolean isDisplay(long candidateId) {
        return physicalId == candidateId;
    }

    boolean hasHdrLayers() {
        return hasHdrLayers;
    }

    boolean updateHdrLayers(boolean present) {
        if (hasHdrLayers == present) return false;
        hasHdrLayers = present;
        return true;
    }

    boolean isScreenOn() {
        try {
            return DimmingPolicy.canDimDisplay(requestedState.getInt(displayDevice),
                    committedState.getInt(displayDevice), Display.STATE_ON);
        } catch (IllegalAccessException e) {
            return false;
        }
    }

    void remember(BacklightRequest request, boolean galleryHdrBoost) {
        var replay = lastRequest;
        if (replay == null || replay.request != request || replay.galleryHdrBoost != galleryHdrBoost) {
            lastRequest = new Replay(request, galleryHdrBoost);
        }
    }

    void forget() {
        lastRequest = null;
    }

    boolean hasRequestToReplay() {
        return lastRequest != null;
    }

    boolean reapplyLatestRequest() {
        var replay = lastRequest;
        if (replay == null || !isScreenOn()) return false;
        var request = replay.request;
        try {
            if (setBacklightMethod.getParameterCount() == 5) {
                setBacklightMethod.invoke(adapter, request.sdrBacklightLevel, request.sdrBacklightNits,
                        request.backlightLevel, request.backlightNits, replay.galleryHdrBoost);
            } else {
                setBacklightMethod.invoke(adapter, request.sdrBacklightLevel, request.sdrBacklightNits,
                        request.backlightLevel, request.backlightNits);
            }
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Could not replay display brightness", e);
            return false;
        }
    }

    private record Replay(BacklightRequest request, boolean galleryHdrBoost) {}
}
