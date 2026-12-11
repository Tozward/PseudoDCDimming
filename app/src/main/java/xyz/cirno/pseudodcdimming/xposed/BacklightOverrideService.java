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
    private static final long CALIBRATION_RESTORE_DELAY_MS = 120;
    private static final CalibrationState NO_CALIBRATION = new CalibrationState(null, null);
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
    private final Set<Integer> authorizedClientUids = ConcurrentHashMap.newKeySet();

    private volatile CalibrationState calibration = NO_CALIBRATION;
    private volatile CalibrationState replayingCalibration;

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
    private volatile float appliedGain = 1.0f;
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
        if (ready && !wasDisplayReady && (preference.enabled || calibration.active() != null)) {
            scheduleReplay();
        }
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

    boolean onHdrLayersChanged(IBinder token, int layerCount) {
        var current = adapter;
        return current != null && current.isDisplay(token)
                && current.updateHdrLayers(layerCount > 0) && preference.enabled;
    }

    void scheduleReplay() {
        var current = adapter;
        if (displayHandler == null || current == null || !current.hasRequestToReplay()) return;
        if (replayScheduled.compareAndSet(false, true) && !displayHandler.post(replayPreference)) {
            replayScheduled.set(false);
        }
    }

    private void reapplyPreference() {
        replayScheduled.set(false);
        var state = calibration;
        if (state.restoring() != null) return;
        var current = adapter;
        if (current == null || !canDimDisplay(current)) return;
        var latest = last;
        boolean matchesContent = current.hasHdrLayers()
                ? latest.overrideRequest == latest.request && appliedGain == 1.0f
                : latest.dimmingAllowed;
        if (state.active() == null && matchesContent && latest.effectivePreference == preference) return;
        replayForState(current, state);
    }

    private void replayForState(BacklightAdapterProxy current, CalibrationState state) {
        if (calibration != state) return;
        replayingCalibration = state;
        try {
            current.reapplyLatestRequest();
        } finally {
            replayingCalibration = null;
        }
    }

    boolean isObsoleteReplay(CalibrationState state) {
        var replay = replayingCalibration;
        return replay != null && replay != state && displayHandler.getLooper().isCurrentThread();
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

    float appliedGain() {
        return appliedGain;
    }

    CalibrationState calibrationState() {
        return calibration;
    }

    BacklightOverrideState calculate(BacklightAdapterProxy current, CalibrationState calibrationAtEntry,
                                     float sdrLevel, float sdrNits, float level, float nits,
                                     boolean galleryHdrBoost) {
        var previous = last;
        var request = previous.request.matches(sdrLevel, sdrNits, level, nits)
                ? previous.request : new BacklightRequest(sdrLevel, sdrNits, level, nits);
        var pref = preference;
        boolean canDim = calibrationAtEntry.active() == null && DimmingPolicy.isValidLevel(level)
                && DimmingPolicy.allowsContentDimming(current.hasHdrLayers(), galleryHdrBoost)
                && canDimDisplay(current);
        if (previous.matches(request, pref, canDim)) return previous;
        var config = displayConfig;
        return DimmingPolicy.adjust(request, pref, config == null ? Float.NaN
                : config.minimumBacklightNits, canDim);
    }

    void finishBacklight(BacklightAdapterProxy current, CalibrationState calibrationAtEntry,
                         BacklightOverrideState state, boolean galleryHdrBoost) {
        boolean changed;
        boolean replayForActiveCalibration;
        boolean replayForHdr;
        synchronized (this) {
            if (adapter != current) return;
            var currentCalibration = calibration;
            var activeSession = currentCalibration.active();
            boolean calibrationUnchanged = calibrationAtEntry == currentCalibration;
            replayForActiveCalibration = activeSession != null && !calibrationUnchanged
                    && calibrationAtEntry.active() == null;
            int admission = DimmingPolicy.isValidLevel(state.request.backlightLevel)
                    ? displayAdmission(current) : 0;
            boolean ready = (admission & Os4DisplayGate.READY) != 0;
            boolean unmodified = state.overrideRequest == state.request;
            replayForHdr = ready && current.hasHdrLayers() && !unmodified;
            if (ready && activeSession == null && !replayForHdr) {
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
                activeSession.reading = calibrationUnchanged && ready && unmodified
                        && appliedGain == 1.0f ? state.overrideRequest : BacklightRequest.INVALID;
            }
            changed = last != state;
            if (changed) last = state;
            if (ready && calibrationUnchanged && currentCalibration.restoring() != null) {
                calibration = new CalibrationState(null, null);
            }
        }
        if (replayForActiveCalibration || replayForHdr) scheduleReplay();
        if (changed) scheduleCallback();
    }

    void authorizeClient(int uid) {
        authorizedClientUids.add(uid);
    }

    private boolean beginCalibration(IBinder owner, int uid) {
        if (owner == null || displayHandler == null) return false;
        synchronized (this) {
            if (adapter == null) return false;
            var current = calibration.active();
            if (current != null) return current.uid == uid && current.owner.equals(owner);
            var session = new CalibrationSession(owner, uid);
            try {
                owner.linkToDeath(session, 0);
            } catch (RemoteException e) {
                return false;
            }
            var restoring = calibration.restoring();
            if (restoring != null) displayHandler.removeCallbacks(restoring);
            calibration = new CalibrationState(session, null);
        }
        scheduleReplay();
        return true;
    }

    private void endCalibration(CalibrationSession session, boolean unlink) {
        synchronized (this) {
            if (calibration.active() != session) return;
            calibration = new CalibrationState(null, session);
            // Let WindowManager restore the window's brightness before we fall back to replay.
            if (!displayHandler.postDelayed(session, CALIBRATION_RESTORE_DELAY_MS)) {
                calibration = new CalibrationState(null, null);
            }
        }
        if (unlink) {
            try {
                session.owner.unlinkToDeath(session, 0);
            } catch (NoSuchElementException ignored) {
                // The owner may already be dead.
            }
        }
    }

    private void restoreAfterCalibration(CalibrationSession session) {
        var state = calibration;
        if (state.restoring() != session) return;
        try {
            var current = adapter;
            if (current == null || !canDimDisplay(current)) return;
            var latest = last;
            if (latest.dimmingAllowed && latest.effectivePreference == preference) return;
            replayForState(current, state);
        } finally {
            synchronized (this) {
                if (calibration == state) calibration = new CalibrationState(null, null);
            }
        }
    }

    private void invalidateCalibrationReading() {
        if (calibration.active() == null) return;
        synchronized (this) {
            var session = calibration.active();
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
            BacklightAdapterProxy current, CalibrationState state, int uid) {
        var active = state.active();
        if (current == null || state != calibration || !current.hasRequestToReplay()
                || !canDimDisplay(current) || (active != null && active.uid != uid)) return null;

        var request = active == null ? last.overrideRequest : active.reading;
        return DimmingPolicy.isValidLevel(request.sdrBacklightLevel)
                && Float.isFinite(request.sdrBacklightNits) && request.sdrBacklightNits >= 0.0f
                ? request : null;
    }

    record CalibrationState(CalibrationSession active, CalibrationSession restoring) {}

    private final class CalibrationSession implements IBinder.DeathRecipient, Runnable {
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

        @Override
        public void run() {
            restoreAfterCalibration(this);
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
        return adapter == current && (gain == 1.0f
                || (calibration.active() == null && !current.hasHdrLayers() && canDimDisplay(current)))
                && setTransformGain(gain);
    }

    synchronized void restoreDimmingGain(BacklightAdapterProxy current, float attempted, float previous) {
        if (appliedGain == attempted) setDimmingGain(current, previous);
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
            var session = calibration.active();
            if (session != null && session.uid == Binder.getCallingUid() && session.owner.equals(owner)) {
                endCalibration(session, true);
            }
        }
    }
}
