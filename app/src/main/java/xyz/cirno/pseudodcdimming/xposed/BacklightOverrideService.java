package xyz.cirno.pseudodcdimming.xposed;

import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import xyz.cirno.pseudodcdimming.BacklightOverridePreference;
import xyz.cirno.pseudodcdimming.BacklightRequest;
import xyz.cirno.pseudodcdimming.CalibrationReading;
import xyz.cirno.pseudodcdimming.IBacklightOverrideService;
import xyz.cirno.pseudodcdimming.IBacklightOverrideStateListener;

public class BacklightOverrideService {
    private static final String TAG = "BacklightOverrideService";
    // Adjacent to Android's invert-colors layer (300), without taking ownership of it.
    private static final int GAIN_LAYER = 299;

    private final ClassLoader systemServerClassLoader;
    private final Handler displayHandler;
    private final Os4DisplayGate displayGate;
    private final BacklightOverridePreference initialPreference;
    private boolean wasDisplayReady;
    public final IBacklightOverrideService binderService = new BinderService();
    private final Runnable replayPreference = this::reapplyPreference;
    private final AtomicBoolean replayScheduled = new AtomicBoolean();
    private final AtomicBoolean calibrationReplayRequested = new AtomicBoolean();
    private final Set<Integer> authorizedClientUids = ConcurrentHashMap.newKeySet();

    private volatile CalibrationSession calibration;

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
                             Os4DisplayGate displayGate, BacklightOverridePreference initialPreference) {
        systemServerClassLoader = classLoader;
        this.displayHandler = displayHandler;
        this.displayGate = displayGate;
        this.initialPreference = initialPreference;
    }

    void attachDisplay(BacklightAdapterProxy adapter, DisplayDeviceConfigProxy config) {
        var persisted = displayConfig == null ? initialPreference : getPreferenceForBinder();
        displayConfig = config;
        last = BacklightOverrideState.INVALID;
        this.adapter = adapter;
        invalidateCalibrationReading();
        if (persisted != null) {
            if (!DimmingPolicy.isValidLevel(persisted.minimumOverrideBacklightLevel)) {
                persisted.minimumOverrideBacklightLevel = 0.0f;
            }
            setPreference(persisted, false);
        }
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
        if (ready && !wasDisplayReady && (preference.enabled || calibration != null
                || calibrationReplayRequested.get())) scheduleReplay();
        wasDisplayReady = ready;
    }

    boolean beginPowerModeChange(IBinder token, boolean clearBefore) {
        var current = adapter;
        if (current == null || !current.isDisplay(token)) return false;
        powerModeChanges.incrementAndGet();
        current.forget();
        invalidateCalibrationReading();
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
            invalidateCalibrationReading();
            setTransformGain(1.0f);
        }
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
        if (current == null || !canDimDisplay(current)) return;
        var latest = last;
        boolean forceReplay = calibrationReplayRequested.getAndSet(false);
        if (!forceReplay && latest.dimmingAllowed && latest.effectivePreference == preference) return;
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

    CalibrationSession calibrationSession() {
        return calibration;
    }

    BacklightOverrideState calculate(BacklightAdapterProxy current, CalibrationSession session,
                                     float sdrLevel, float sdrNits, float level, float nits) {
        var previous = last;
        var request = previous.request.matches(sdrLevel, sdrNits, level, nits)
                ? previous.request : new BacklightRequest(sdrLevel, sdrNits, level, nits);
        var pref = preference;
        boolean canDim = session == null && DimmingPolicy.isValidLevel(level) && canDimDisplay(current);
        if (previous.matches(request, pref, canDim)) return previous;
        var config = displayConfig;
        return DimmingPolicy.adjust(request, pref, config == null ? Float.NaN
                : config.minimumBacklightNits, canDim);
    }

    void finishBacklight(BacklightAdapterProxy current, CalibrationSession sessionAtEntry,
                         BacklightOverrideState state, boolean galleryHdrBoost) {
        boolean changed;
        boolean calibrationChanged;
        synchronized (this) {
            if (adapter != current) return;
            var activeSession = calibration;
            calibrationChanged = sessionAtEntry != activeSession;
            int admission = DimmingPolicy.isValidLevel(state.request.backlightLevel)
                    ? displayAdmission(current) : 0;
            boolean ready = (admission & Os4DisplayGate.READY) != 0;
            boolean unmodified = state.overrideRequest == state.request;
            if (ready && activeSession == null) {
                setTransformGain(state.transformGain());
            } else if (unmodified) {
                // Clear only after the panel has received unmodified brightness.
                setTransformGain(1.0f);
            }
            if ((admission & Os4DisplayGate.NORMAL_REQUEST) != 0) {
                current.remember(state.request, galleryHdrBoost);
            } else {
                current.forget();
            }
            if (activeSession != null) {
                activeSession.reading = !calibrationChanged && ready && unmodified
                        && appliedGain == 1.0f ? state.overrideRequest : BacklightRequest.INVALID;
            }
            changed = last != state;
            if (changed) last = state;
        }
        if (calibrationChanged) requestCalibrationReplay();
        if (changed) scheduleCallback();
    }

    void authorizeClient(int uid) {
        authorizedClientUids.add(uid);
    }

    private boolean beginCalibration(IBinder owner, int uid) {
        if (owner == null || displayHandler == null) return false;
        synchronized (this) {
            if (adapter == null) return false;
            var current = calibration;
            if (current != null) return current.uid == uid && current.owner.equals(owner);
            var session = new CalibrationSession(owner, uid);
            try {
                owner.linkToDeath(session, 0);
            } catch (RemoteException e) {
                return false;
            }
            calibration = session;
        }
        requestCalibrationReplay();
        return true;
    }

    private void endCalibration(CalibrationSession session, boolean unlink) {
        synchronized (this) {
            if (calibration != session) return;
            calibration = null;
        }
        if (unlink) {
            try {
                session.owner.unlinkToDeath(session, 0);
            } catch (NoSuchElementException ignored) {
                // The owner may already be dead.
            }
        }
        requestCalibrationReplay();
    }

    private void requestCalibrationReplay() {
        calibrationReplayRequested.set(true);
        scheduleReplay();
    }

    private void invalidateCalibrationReading() {
        if (calibration == null) return;
        synchronized (this) {
            var session = calibration;
            if (session != null) session.reading = BacklightRequest.INVALID;
        }
    }

    private CalibrationReading readCalibration(int uid) {
        var current = adapter;
        var session = calibration;
        var request = acceptedCalibrationRequest(current, session, uid);
        var reading = new CalibrationReading();
        reading.halBrightness = Float.NaN;
        reading.nits = Float.NaN;
        if (request == null) return reading;

        int driverLevel = PanelBacklight.readLevel();
        int driverMaximum = PanelBacklight.readMaximum();
        if (request != acceptedCalibrationRequest(current, session, uid)) return reading;

        reading.halBrightness = request.sdrBacklightLevel;
        reading.nits = request.sdrBacklightNits;
        reading.driverLevel = driverLevel;
        reading.driverMaximum = driverMaximum;
        reading.available = true;
        return reading;
    }

    private synchronized BacklightRequest acceptedCalibrationRequest(
            BacklightAdapterProxy current, CalibrationSession session, int uid) {
        if (current == null || session != calibration || !current.hasRequestToReplay()
                || !canDimDisplay(current)
                || (session != null && session.uid != uid)) return null;

        var request = session == null ? last.overrideRequest : session.reading;
        return DimmingPolicy.isValidLevel(request.sdrBacklightLevel)
                && Float.isFinite(request.sdrBacklightNits) && request.sdrBacklightNits >= 0.0f
                ? request : null;
    }

    final class CalibrationSession implements IBinder.DeathRecipient {
        private final IBinder owner;
        private final int uid;
        private BacklightRequest reading = BacklightRequest.INVALID;

        private CalibrationSession(IBinder owner, int uid) {
            this.owner = owner;
            this.uid = uid;
        }

        @Override
        public void binderDied() {
            endCalibration(this, false);
        }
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
                var localServices = Reflect.type(systemServerClassLoader, "com.android.server.LocalServices");
                var managerType = Reflect.type(systemServerClassLoader,
                        "com.android.server.display.color.DisplayTransformManager");
                var manager = Reflect.method(localServices, "getService", Class.class)
                        .invoke(null, managerType);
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
        return (gain == 1.0f || (calibration == null && canDimDisplay(current))) && setTransformGain(gain);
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
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code >= IBinder.FIRST_CALL_TRANSACTION && code <= IBinder.LAST_CALL_TRANSACTION
                    && !authorizedClientUids.contains(Binder.getCallingUid())) {
                throw new SecurityException("Caller is not the module application");
            }
            return super.onTransact(code, data, reply, flags);
        }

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

        @Override
        public CalibrationReading getCalibrationReading() {
            return readCalibration(Binder.getCallingUid());
        }

        @Override
        public boolean startCalibration(IBinder owner) {
            return beginCalibration(owner, Binder.getCallingUid());
        }

        @Override
        public void stopCalibration(IBinder owner) {
            var session = calibration;
            if (session != null && session.uid == Binder.getCallingUid() && session.owner.equals(owner)) {
                endCalibration(session, true);
            }
        }
    }
}
