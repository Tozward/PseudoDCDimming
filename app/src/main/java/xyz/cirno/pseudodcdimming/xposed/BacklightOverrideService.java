package xyz.cirno.pseudodcdimming.xposed;

import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedHelpers;
import xyz.cirno.pseudodcdimming.BacklightOverridePreference;
import xyz.cirno.pseudodcdimming.BacklightRequest;
import xyz.cirno.pseudodcdimming.BuildConfig;
import xyz.cirno.pseudodcdimming.IBacklightOverrideService;
import xyz.cirno.pseudodcdimming.IBacklightOverrideStateListener;

public class BacklightOverrideService {
    private static final String TAG = "BacklightOverrideService";
    // Adjacent to Android's invert-colors layer (300), without taking ownership of it.
    private static final int GAIN_LAYER = 299;

    private final ClassLoader systemServerClassLoader;
    private final Handler displayHandler;
    private final Os4DisplayGate displayGate;
    private boolean wasDisplayReady;
    public final IBacklightOverrideService binderService = new BinderService();
    private final Runnable replayPreference = this::reapplyPreference;
    private final AtomicBoolean replayScheduled = new AtomicBoolean();

    private volatile BacklightAdapterProxy adapter;
    private volatile DisplayDeviceConfigProxy displayConfig;
    private volatile BacklightOverridePreferenceLocal preference = BacklightOverridePreferenceLocal.DEFAULT;
    private volatile BacklightOverrideState last = BacklightOverrideState.INVALID;
    private final AtomicInteger powerModeChanges = new AtomicInteger();
    private final ThreadPoolExecutor callbackExecutor =
            new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private final CopyOnWriteArrayList<IBacklightOverrideStateListener> callbacks =
            new CopyOnWriteArrayList<>();
    private final AtomicBoolean callbackPending = new AtomicBoolean();
    private final AtomicBoolean callbackScheduled = new AtomicBoolean();

    private volatile DisplayTransformManagerProxy transformManager;
    private volatile boolean gainLayerOccupied;
    private float appliedGain = 1.0f;
    private float[] reusableGainMatrix;

    BacklightOverrideService(ClassLoader classLoader, Handler displayHandler,
                             Os4DisplayGate displayGate) {
        systemServerClassLoader = classLoader;
        this.displayHandler = displayHandler;
        this.displayGate = displayGate;
    }

    void attachDisplay(BacklightAdapterProxy adapter, DisplayDeviceConfigProxy config) {
        var persisted = displayConfig == null ? readPersistentPreference() : getPreferenceForBinder();
        displayConfig = config;
        last = BacklightOverrideState.INVALID;
        this.adapter = adapter;
        if (!DimmingPolicy.isValidLevel(persisted.minimumOverrideBacklightLevel)) {
            persisted.minimumOverrideBacklightLevel = 0.0f;
        }
        setPreference(persisted, false);
        Log.i(TAG, "Connected to the primary internal display");
    }

    BacklightAdapterProxy getAdapter(Object backlightAdapter) {
        var current = adapter;
        return current != null && current.isAdapter(backlightAdapter) ? current : null;
    }

    private boolean isStableOn(BacklightAdapterProxy current) {
        return adapter == current && powerModeChanges.get() == 0 && current.isScreenOn();
    }

    private int displayAdmission(BacklightAdapterProxy current) {
        if (!isStableOn(current)) return 0;
        return displayGate == null ? Os4DisplayGate.FULLY_READY : displayGate.admission();
    }

    boolean canDimDisplay(BacklightAdapterProxy current) {
        return (displayAdmission(current) & Os4DisplayGate.READY) != 0;
    }

    void onPowerStateUpdated() {
        boolean ready = (displayGate.admission() & Os4DisplayGate.READY) != 0;
        if (ready && !wasDisplayReady && preference.enabled) scheduleReplay();
        wasDisplayReady = ready;
    }

    boolean beginPowerModeChange(IBinder token, boolean clearBefore) {
        var current = adapter;
        if (current == null || !current.isDisplay(token)) return false;
        powerModeChanges.incrementAndGet();
        current.forget();
        if (clearBefore) setTransformGain(1.0f);
        return true;
    }

    void endPowerModeChange(boolean clearAfter) {
        try {
            if (clearAfter) setTransformGain(1.0f);
        } finally {
            powerModeChanges.decrementAndGet();
        }
    }

    void onDozeBrightnessApplied(long physicalId) {
        var current = adapter;
        if (current != null && current.isDisplay(physicalId) && !canDimDisplay(current)) {
            setTransformGain(1.0f);
        }
    }

    private BacklightOverridePreference readPersistentPreference() {
        var pref = new BacklightOverridePreference();
        try {
            var xsp = new XSharedPreferences(BuildConfig.APPLICATION_ID, "config");
            pref.enabled = xsp.getBoolean("enabled", false);
            pref.minimumOverrideBacklightLevel = xsp.getFloat("minimum_brightness", 0.0f);
            pref.duplicateApplicationWorkaround = xsp.getBoolean("gain_applied_twice", false);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read saved preferences", e);
        }
        return pref;
    }

    private void setPreference(BacklightOverridePreference pref, boolean refreshDisplay) {
        if (pref == null || !DimmingPolicy.isValidLevel(pref.minimumOverrideBacklightLevel)) return;
        var config = displayConfig;
        float newMinimumNits = config == null ? Float.NaN
                : config.getNitsFromBacklight(pref.minimumOverrideBacklightLevel);
        preference = new BacklightOverridePreferenceLocal(pref.enabled, pref.minimumOverrideBacklightLevel,
                newMinimumNits, pref.duplicateApplicationWorkaround);

        if (refreshDisplay) scheduleReplay();
    }

    private void scheduleReplay() {
        var current = adapter;
        if (displayHandler == null || current == null || !current.hasRequestToReplay()) return;
        if (replayScheduled.compareAndSet(false, true) && !displayHandler.post(replayPreference)) {
            replayScheduled.set(false);
        }
    }

    private void reapplyPreference() {
        replayScheduled.set(false);
        var current = adapter;
        var latest = last;
        if ((latest.dimmingAllowed && latest.effectivePreference == preference)
                || current == null || !canDimDisplay(current)) return;
        current.reapplyLatestRequest();
    }

    private BacklightOverridePreference getPreferenceForBinder() {
        var pref = preference;
        var result = new BacklightOverridePreference();
        result.enabled = pref.enabled;
        result.minimumOverrideBacklightLevel = pref.minimumOverrideBacklightLevel;
        result.duplicateApplicationWorkaround = pref.duplicateApplicationWorkaround;
        return result;
    }

    BacklightOverrideState lastUpdate() {
        return last;
    }

    BacklightOverrideState calculate(BacklightAdapterProxy current, float sdrLevel, float sdrNits,
                                     float level, float nits) {
        var previous = last;
        var request = previous.request.matches(sdrLevel, sdrNits, level, nits)
                ? previous.request : new BacklightRequest(sdrLevel, sdrNits, level, nits);
        var pref = preference;
        boolean canDim = DimmingPolicy.isValidLevel(level) && canDimDisplay(current);
        if (previous.matches(request, pref, canDim)) return previous;
        var config = displayConfig;
        return DimmingPolicy.adjust(request, pref, config == null ? Float.NaN
                : config.minimumBacklightNits, canDim);
    }

    void finishBacklight(BacklightAdapterProxy current, BacklightOverrideState state, boolean galleryHdrBoost) {
        synchronized (this) {
            if (adapter != current) return;
            int admission = DimmingPolicy.isValidLevel(state.request.backlightLevel)
                    ? displayAdmission(current) : 0;
            if ((admission & Os4DisplayGate.READY) != 0) {
                setTransformGain(state.transformGain());
            } else if (state.overrideRequest == state.request) {
                // Clear only after the panel has received unmodified brightness.
                setTransformGain(1.0f);
            }
            if ((admission & Os4DisplayGate.NORMAL_REQUEST) != 0) {
                current.remember(state.request, galleryHdrBoost);
            } else {
                current.forget();
            }
            if (last == state) return;
            last = state;
        }
        scheduleCallback();
    }

    private void scheduleCallback() {
        if (callbacks.isEmpty()) return;
        callbackPending.set(true);
        if (!callbackScheduled.compareAndSet(false, true)) return;
        callbackExecutor.execute(this::dispatchLatest);
    }

    private void dispatchLatest() {
        callbackPending.set(false);
        var state = last;
        try {
            for (var listener : callbacks) {
                try {
                    listener.onBacklightUpdated(state.request, state.overrideRequest, state.gain);
                } catch (RemoteException e) {
                    callbacks.remove(listener);
                }
            }
        } finally {
            callbackScheduled.set(false);
            if (callbackPending.get()) scheduleCallback();
        }
    }

    boolean hasGainControl() {
        return transformManager != null || (!gainLayerOccupied && findGainControl());
    }

    private synchronized boolean findGainControl() {
        if (gainLayerOccupied) return false;
        if (transformManager == null) {
            try {
                var localServices = XposedHelpers.findClass("com.android.server.LocalServices", systemServerClassLoader);
                var managerType = XposedHelpers.findClass(
                        "com.android.server.display.color.DisplayTransformManager", systemServerClassLoader);
                var manager = XposedHelpers.callStaticMethod(localServices, "getService", managerType);
                if (manager == null) return false;
                var candidate = new DisplayTransformManagerProxy(manager);
                if (candidate.hasColorMatrix(GAIN_LAYER)) {
                    gainLayerOccupied = true;
                    Log.w(TAG, "Color matrix layer " + GAIN_LAYER + " is already in use");
                    return false;
                }
                transformManager = candidate;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                gainLayerOccupied = true;
                Log.w(TAG, "Cannot use the display color matrix", e);
                return false;
            }
        }
        return true;
    }

    synchronized boolean setDimmingGain(BacklightAdapterProxy current, float gain) {
        return (gain == 1.0f || canDimDisplay(current)) && setTransformGain(gain);
    }

    synchronized boolean setTransformGain(float gain) {
        if (appliedGain == gain) return true;
        if (!hasGainControl()) return false;
        try {
            float[] matrix = null;
            if (gain != 1.0f) {
                // HyperOS 4 copies the input array before returning.
                if (displayGate != null && reusableGainMatrix != null) {
                    matrix = reusableGainMatrix;
                } else {
                    matrix = new float[16];
                    matrix[15] = 1.0f;
                    if (displayGate != null) reusableGainMatrix = matrix;
                }
                matrix[0] = matrix[5] = matrix[10] = gain;
            }
            transformManager.setColorMatrix(GAIN_LAYER, matrix);
            appliedGain = gain;
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Could not update the display color matrix", e);
            return false;
        }
    }

    private final class BinderService extends IBacklightOverrideService.Stub {
        @Override
        public BacklightOverridePreference getPreference() {
            return getPreferenceForBinder();
        }

        @Override
        public void putPreference(BacklightOverridePreference pref) {
            setPreference(pref, true);
        }

        @Override
        public void registerBacklightOverrideStateListener(IBacklightOverrideStateListener listener) {
            if (listener == null) return;
            callbacks.addIfAbsent(listener);
            scheduleCallback();
        }

        @Override
        public void removeBacklightOverrideStateListener(IBacklightOverrideStateListener listener) {
            if (listener != null) callbacks.removeIf(it -> it.asBinder().equals(listener.asBinder()));
        }
    }
}
