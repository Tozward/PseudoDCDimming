package xyz.cirno.pseudodcdimming.xposed;

import android.os.IBinder;
import android.util.Log;
import android.view.Display;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;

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
    private final PanelBacklight panelBacklight = new PanelBacklight();
    private final AtomicReference<HdrContent> content;
    final NativeSdrPolicy nativeSdr;

    BacklightAdapterProxy(Object adapter, Object displayDevice, IBinder token, long physicalId,
                          Method setBacklightMethod, Field requestedState, Field committedState,
                          boolean hdrObservationAvailable, NativeSdrPolicy nativeSdr) {
        this.adapter = adapter;
        this.displayDevice = displayDevice;
        this.token = token;
        this.physicalId = physicalId;
        this.setBacklightMethod = setBacklightMethod;
        this.requestedState = requestedState;
        this.committedState = committedState;
        content = new AtomicReference<>(HdrContent.initial(hdrObservationAvailable));
        this.nativeSdr = nativeSdr;
    }

    boolean isAdapter(Object candidate) {
        return adapter == candidate;
    }

    boolean isDevice(Object candidate) {
        return displayDevice == candidate;
    }

    boolean isDisplay(IBinder candidate) {
        return token.equals(candidate);
    }

    IBinder displayToken() {
        return token;
    }

    boolean isDisplay(long candidateId) {
        return physicalId == candidateId;
    }

    PanelBacklight.Reading readPanelBacklight() {
        return panelBacklight.read();
    }

    HdrContent content() {
        return content.get();
    }

    boolean updateHdrLayers(HdrContent.Source source, int layerCount) {
        HdrContent before;
        HdrContent after;
        do {
            before = content.get();
            after = before.observe(source, layerCount);
            if (before == after) return false;
        } while (!content.compareAndSet(before, after));
        return true;
    }

    boolean updateHdrRegistration(HdrContent.Source source, boolean active) {
        HdrContent before;
        HdrContent after;
        do {
            before = content.get();
            after = before.registration(source, active);
            if (before == after) return false;
        } while (!content.compareAndSet(before, after));
        return true;
    }

    boolean isRequestedOn() {
        try {
            return requestedState.getInt(displayDevice) == Display.STATE_ON;
        } catch (IllegalAccessException e) {
            return false;
        }
    }

    boolean isScreenOn() {
        try {
            return DimmingPolicy.canDimDisplay(requestedState.getInt(displayDevice),
                    committedState.getInt(displayDevice), Display.STATE_ON);
        } catch (IllegalAccessException e) {
            return false;
        }
    }

    boolean replay(Replay replay) {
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

    record Replay(BacklightRequest request, boolean galleryHdrBoost, long sequence, long powerEpoch) {}
}
