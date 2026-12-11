package xyz.cirno.pseudodcdimming.xposed;

import android.content.pm.IPackageManager;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.InvocationTargetException;
import java.util.NoSuchElementException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import xyz.cirno.pseudodcdimming.BacklightOverridePreference;
import xyz.cirno.pseudodcdimming.BacklightRequest;
import xyz.cirno.pseudodcdimming.BuildConfig;
import xyz.cirno.pseudodcdimming.CalibrationReading;
import xyz.cirno.pseudodcdimming.IBacklightOverrideService;
import xyz.cirno.pseudodcdimming.IBacklightOverrideStateListener;

public class BacklightOverrideService {
    private static final String TAG = "BacklightOverrideService";
    private static final long CALIBRATION_RESTORE_TIMEOUT_MS = 1_500;
    private static final float CALIBRATION_MATCH_TOLERANCE = 0.0000004f;
    private static final int MAX_REPAIRS = 2;
    private static final long GAIN_CLEAR_RETRY_DELAY_MS = 16;
    private static final long GAIN_PROBE_RETRY_DELAY_MS = 1_000;
    private static final CalibrationState NO_CALIBRATION = new CalibrationState(null, null, Float.NaN);
    // Adjacent to Android's invert-colors layer (300), without taking ownership of it.
    private static final int GAIN_LAYER = 299;

    private final ClassLoader systemServerClassLoader;
    private final Os4DisplayGate displayGate;
    private final boolean reuseGainMatrix;
    private final BacklightOverridePreference initialPreference;
    private final ReentrantLock transformLock = new ReentrantLock();
    private final BacklightOrder order = new BacklightOrder();
    public final IBacklightOverrideService binderService = new BinderService();
    private final Runnable replayPreference = this::reapplyPreference;
    private final AtomicBoolean replayScheduled = new AtomicBoolean();
    private final AtomicLong workVersion = new AtomicLong();
    private final AtomicReference<GainClear> pendingGainClear = new AtomicReference<>();
    private final AtomicInteger repairBudget = new AtomicInteger();
    private final ThreadLocal<ReplayContext> replayContext = new ThreadLocal<>();

    private volatile Handler replayHandler;
    private volatile long checkedWorkVersion;
    private final AtomicReference<CalibrationState> calibration = new AtomicReference<>(NO_CALIBRATION);
    private volatile Os4CalibrationBrightness calibrationBrightness;
    private volatile BacklightAdapterProxy adapter;
    private volatile DisplayDeviceConfigProxy displayConfig;
    private volatile BacklightOverridePreferenceLocal preference = BacklightOverridePreferenceLocal.DEFAULT;
    private final AtomicReference<Published> last = new AtomicReference<>(new Published(
            BacklightOverrideState.INVALID, -1, -1, false, null, NO_CALIBRATION, false));
    private final ThreadPoolExecutor callbackExecutor = new ThreadPoolExecutor(
            0, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            runnable -> new Thread(runnable, "PseudoDcNotify"));
    private final Object callbackRegistrationLock = new Object();
    private volatile boolean hasCallbacks;
    private final RemoteCallbackList<IBacklightOverrideStateListener> callbacks = new RemoteCallbackList<>() {
        @Override
        public void onCallbackDied(IBacklightOverrideStateListener callback) {
            synchronized (callbackRegistrationLock) {
                hasCallbacks = getRegisteredCallbackCount() != 0;
            }
        }
    };
    private final AtomicBoolean callbackPending = new AtomicBoolean();
    private final AtomicBoolean callbackScheduled = new AtomicBoolean();

    private volatile DisplayTransformManagerProxy transformManager;
    private volatile boolean gainControlUnavailable;
    private volatile float appliedGain = 1.0f;
    private volatile boolean gainKnown = true;
    private long gainWriteToken;
    private long gainProbeAfter;
    private float[] reusableGainMatrix;

    BacklightOverrideService(ClassLoader classLoader, Os4DisplayGate displayGate,
                             BacklightOverridePreference initialPreference, boolean reuseGainMatrix) {
        systemServerClassLoader = classLoader;
        this.displayGate = displayGate;
        this.reuseGainMatrix = reuseGainMatrix;
        this.initialPreference = initialPreference;
        var thread = new HandlerThread("PseudoDcReplay") {
            @Override
            protected void onLooperPrepared() {
                replayHandler = new Handler(Looper.myLooper());
                queuePendingWork();
            }
        };
        thread.start();
    }

    void attachDisplay(BacklightAdapterProxy adapter, DisplayDeviceConfigProxy config) {
        var persisted = displayConfig == null ? initialPreference : getPreferenceForBinder();
        order.invalidatePower();
        displayConfig = config;
        last.set(new Published(BacklightOverrideState.INVALID, -1, -1, false, null, NO_CALIBRATION, false));
        this.adapter = adapter;
        scheduleReplay();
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

    private int displayAdmission(BacklightAdapterProxy current) {
        if (adapter != current || !order.powerStable() || !current.isScreenOn()) return 0;
        return displayGate == null ? Os4DisplayGate.FULLY_READY : displayGate.admission();
    }

    boolean canDimDisplay(BacklightAdapterProxy current) {
        return (displayAdmission(current) & Os4DisplayGate.READY) != 0;
    }

    void onPowerStateUpdated() {
        queuePendingWork();
    }

    void setCalibrationBrightness(Os4CalibrationBrightness brightness) {
        calibrationBrightness = brightness;
    }

    boolean supportsCalibration() {
        return calibrationBrightness != null;
    }

    Os4CalibrationBrightness calibrationBrightnessPass() {
        var state = calibration.get();
        var brightness = calibrationBrightness;
        if (state == NO_CALIBRATION || brightness == null) return null;
        brightness.enter(state);
        return brightness;
    }

    boolean canApplyCalibration(CalibrationState state) {
        var current = adapter;
        return state.active() != null && calibration.get() == state && current != null
                && canDimDisplay(current) && !current.hasHdrLayers();
    }

    void onCalibrationTemporaryStrategy(CalibrationState state) {
        if (state.selection == null) setCalibrationSelection(state, state.targetHal(), state.targetHal());
    }

    boolean setCalibrationSelection(CalibrationState state, float sdr, float total) {
        var current = adapter;
        if (calibration.get() != state || current == null || !canDimDisplay(current) || current.hasHdrLayers()
                || !DimmingPolicy.isValidLevel(sdr) || !DimmingPolicy.isValidLevel(total)) return false;
        var previous = state.selection;
        if (previous == null || previous.sdr() != sdr || previous.total() != total) {
            state.selection = new SelectedBrightness(sdr, total);
        }
        return true;
    }

    void onCalibrationBrightnessSelected(CalibrationState state, float sdr, float total) {
        if (!setCalibrationSelection(state, sdr, total)) return;
        var applied = last.get();
        // PhotonicModulator may skip a native request when its target has not changed.
        if (applied.original() == null || !matchesCalibrationSelection(state, applied.original().request())) return;
        if (state.restoring() != null || applied.calibration() != state || !applied.complete()
                || applied.state().overrideRequest != applied.state().request) {
            scheduleReplay();
        }
    }

    private boolean matchesCalibrationSelection(CalibrationState state, BacklightRequest request) {
        var selected = state.selection;
        return selected != null && Math.abs(selected.sdr() - request.sdrBacklightLevel) <= CALIBRATION_MATCH_TOLERANCE
                && Math.abs(selected.total() - request.backlightLevel) <= CALIBRATION_MATCH_TOLERANCE;
    }

    private boolean isCalibrationTarget(CalibrationState state, BacklightRequest request) {
        return state.active() != null && matchesCalibrationSelection(state, request);
    }

    void onDisplayCommitted(Object device) {
        var current = adapter;
        if (current != null && current.isDevice(device)) queuePendingWork();
    }

    long beginPowerModeChange(IBinder token, boolean enteringNormal) {
        var current = adapter;
        if (current == null || !current.isDisplay(token)) return -1;
        var before = last.get();
        long power = order.beginPowerChange();
        if (enteringNormal && before.wakeCandidate() && before.original() != null
                && order.canCarryWakeRequest(before.sequence(), before.power(), power)) {
            // The firmware can send valid ON brightness before its NORMAL power call.
            var original = before.original();
            var carried = new BacklightAdapterProxy.Replay(original.request(), original.galleryHdrBoost(),
                    original.sequence() + 1, power);
            last.compareAndSet(before, new Published(before.state(), carried.sequence(), power,
                    false, carried, before.calibration(), false));
        }
        return power;
    }

    void endPowerModeChange(long power, boolean clearAfter) {
        if (clearAfter) requestGainClear(power);
        order.endPowerChange();
        scheduleReplay();
    }

    long powerEpoch() {
        return order.powerEpoch();
    }

    void onDozeBrightnessApplied(long physicalId, long entryPower) {
        var current = adapter;
        if (current == null || !current.isDisplay(physicalId)
                || entryPower != order.powerEpoch() || canDimDisplay(current)) return;
        long power = order.invalidatePower(entryPower);
        if (power < 0) return;
        requestGainClear(power);
        scheduleReplay();
    }

    private void requestGainClear(long power) {
        var clear = new GainClear(power, MAX_REPAIRS);
        pendingGainClear.accumulateAndGet(clear,
                (previous, next) -> previous == null || previous.power() < next.power() ? next : previous);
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
        workVersion.incrementAndGet();
        queuePendingWork();
    }

    private void queuePendingWork() {
        var handler = replayHandler;
        if (handler == null || (workVersion.get() == checkedWorkVersion
                && pendingGainClear.get() == null)) return;
        if (replayScheduled.compareAndSet(false, true) && !handler.post(replayPreference)) {
            replayScheduled.set(false);
        }
    }

    private void reapplyPreference() {
        replayScheduled.set(false);
        long version = workVersion.get();
        var current = adapter;
        if (current == null) return;
        clearGainIfPending(current);
        if (checkedWorkVersion == version || !canDimDisplay(current)) return;
        var state = calibration.get();
        var applied = last.get();
        var request = applied.original();
        if (request == null || !order.permitsReplay(request.sequence(), request.powerEpoch())) return;
        if (state != NO_CALIBRATION && !matchesCalibrationSelection(state, request.request())) return;

        int repairs = repairBudget.getAndSet(0);
        if ((repairs == 0 && state == NO_CALIBRATION && alreadyApplied(applied, current, request))
                || replayForState(current, request, state, repairs == 0 ? MAX_REPAIRS : repairs - 1)) {
            checkedWorkVersion = version;
        } else if (repairs > 0) {
            repairBudget.accumulateAndGet(repairs, Math::max);
        }
    }

    private boolean alreadyApplied(Published applied, BacklightAdapterProxy current,
                                   BacklightAdapterProxy.Replay request) {
        var latest = applied.state();
        boolean hdr = !DimmingPolicy.allowsContentDimming(current.hasHdrLayers(), request.galleryHdrBoost());
        return applied.complete() && applied.sequence() == request.sequence()
                && applied.power() == request.powerEpoch()
                && latest.effectivePreference == preference && hdr != latest.dimmingAllowed
                && gainKnown && appliedGain == latest.transformGain();
    }

    private boolean replayForState(BacklightAdapterProxy current, BacklightAdapterProxy.Replay request,
                                   CalibrationState state, int repairsLeft) {
        var replay = new ReplayContext(current, request, state, repairsLeft);
        if (!allowReplay(replay)) return false;
        replayContext.set(replay);
        try {
            if (!current.replay(request)) reconcile(replay, request.powerEpoch());
            return true;
        } finally {
            replayContext.remove();
        }
    }

    ReplayContext currentReplay() {
        return replayContext.get();
    }

    boolean allowReplay(ReplayContext replay) {
        return adapter == replay.adapter() && calibration.get() == replay.calibration()
                && last.get().original() == replay.request()
                && order.permitsReplay(replay.request().sequence(), replay.request().powerEpoch())
                && canDimDisplay(replay.adapter());
    }

    private boolean currentCall(BacklightAdapterProxy current, long sequence, long power,
                                ReplayContext replay) {
        return adapter == current && order.current(sequence, power)
                && (replay == null || (calibration.get() == replay.calibration()
                        && last.get().original() == replay.request()
                        && order.permitsReplay(sequence, power)));
    }

    long beginSystemCall() {
        return order.beginSystemCall();
    }

    void systemCallFailed(BacklightAdapterProxy current, long sequence, long power) {
        var before = last.get();
        var original = before.original();
        if (original != null && original.sequence() + 1 == sequence && original.powerEpoch() == power
                && currentCall(current, sequence, power, null)) {
            // Recover the last confirmed input, without labelling the failed write as applied.
            var previous = new BacklightAdapterProxy.Replay(original.request(), original.galleryHdrBoost(),
                    sequence, power);
            last.compareAndSet(before, new Published(before.state(), sequence, power, false,
                    previous, before.calibration(), false));
        }
        reconcile(null, power);
    }

    void endSystemCall() {
        if (order.endSystemCall()) queuePendingWork();
    }

    void reconcile(ReplayContext replay, long power) {
        if (order.powerEpoch() != power || gainControlUnavailable) return;
        int retries = replay == null ? MAX_REPAIRS : replay.repairsLeft();
        if (retries > 0) {
            repairBudget.accumulateAndGet(retries, Math::max);
            scheduleReplay();
        }
    }

    private void clearGainIfPending(BacklightAdapterProxy current) {
        var clear = pendingGainClear.get();
        if (clear == null || !order.powerStable()) return;
        long power = clear.power();
        if (power != order.powerEpoch() || canDimDisplay(current)) {
            pendingGainClear.compareAndSet(clear, null);
            return;
        }
        if (!tryTransform()) return;
        boolean retry = false;
        try {
            if (pendingGainClear.compareAndSet(clear, null)
                    && adapter == current && order.powerStable() && order.powerEpoch() == power
                    && !canDimDisplay(current)) {
                boolean sent = sendGainLocked(1.0f);
                recordGainLocked(1.0f, sent && order.powerEpoch() == power);
                retry = !sent && clear.repairsLeft() > 0 && !gainControlUnavailable;
            }
        } finally {
            unlockTransform();
        }
        if (retry && pendingGainClear.compareAndSet(null, new GainClear(power, clear.repairsLeft() - 1))) {
            replayHandler.postDelayed(this::queuePendingWork, GAIN_CLEAR_RETRY_DELAY_MS);
        }
    }

    private record GainClear(long power, int repairsLeft) {}

    private BacklightOverridePreference getPreferenceForBinder() {
        var pref = preference;
        var result = new BacklightOverridePreference();
        result.enabled = pref.enabled;
        result.minimumOverrideBacklightLevel = pref.minimumOverrideBacklightLevel;
        result.duplicateApplicationWorkaround = pref.duplicateApplicationWorkaround;
        return result;
    }

    BacklightRequest previousBrightness(long power) {
        var applied = last.get();
        return applied.power() == power && applied.complete()
                ? applied.state().overrideRequest : BacklightRequest.INVALID;
    }

    float appliedGain() {
        return gainKnown ? appliedGain : 1.0f;
    }

    CalibrationState calibrationState() {
        return calibration.get();
    }

    BacklightOverrideState calculate(BacklightAdapterProxy current, CalibrationState calibrationAtEntry,
                                     float sdrLevel, float sdrNits, float level, float nits,
                                     boolean galleryHdrBoost) {
        var previous = last.get().state();
        var request = previous.request.matches(sdrLevel, sdrNits, level, nits)
                ? previous.request : new BacklightRequest(sdrLevel, sdrNits, level, nits);
        var pref = preference;
        boolean canDim = !isCalibrationTarget(calibrationAtEntry, request) && DimmingPolicy.isValidLevel(level)
                && DimmingPolicy.allowsContentDimming(current.hasHdrLayers(), galleryHdrBoost)
                && canDimDisplay(current);
        if (previous.matches(request, pref, canDim)) return previous;
        var config = displayConfig;
        return DimmingPolicy.adjust(request, pref, config == null ? Float.NaN
                : config.minimumBacklightNits, canDim);
    }

    void finishBacklight(BacklightAdapterProxy current, CalibrationState atEntry,
                         BacklightOverrideState state, boolean galleryHdrBoost, boolean needsRetry,
                         long sequence, long power, ReplayContext replay) {
        boolean unmodified = state.overrideRequest == state.request;
        int admission = DimmingPolicy.isValidLevel(state.request.backlightLevel) ? displayAdmission(current) : 0;
        boolean ready = (admission & Os4DisplayGate.READY) != 0;
        var observedCalibration = calibration.get();
        boolean defer = !unmodified && (!ready || isCalibrationTarget(observedCalibration, state.request)
                || current.hasHdrLayers());
        long gainToken = -1;
        if (!defer && atEntry == observedCalibration && currentCall(current, sequence, power, replay)) {
            gainToken = commitGain(current, sequence, power, replay, atEntry, state.request,
                    unmodified ? 1.0f : state.transformGain());
        }
        boolean complete = gainToken >= 0 && !needsRetry
                && atEntry == observedCalibration && state.effectivePreference == preference;
        var previous = last.get();
        boolean wakeCandidate = replay == null && !ready && unmodified
                && DimmingPolicy.isValidLevel(state.request.backlightLevel)
                && current.isRequestedOn()
                && (displayGate == null || (displayGate.admission() & Os4DisplayGate.NORMAL_REQUEST) != 0);
        var original = replay == null
                ? ((admission & Os4DisplayGate.NORMAL_REQUEST) != 0 || wakeCandidate
                   ? new BacklightAdapterProxy.Replay(state.request, galleryHdrBoost, sequence, power) : null)
                : replay.request();
        var next = new Published(state, sequence, power, complete, original, atEntry, wakeCandidate);
        if (!currentCall(current, sequence, power, replay) || !last.compareAndSet(previous, next)) {
            reconcile(replay, power);
            return;
        }
        if (ready && complete && atEntry.restoring() != null && matchesCalibrationSelection(atEntry, state.request)
                && calibration.compareAndSet(atEntry, NO_CALIBRATION)) {
            replayHandler.removeCallbacks(atEntry.restoring());
        }
        if (ready && !complete) reconcile(replay, power);
        if (previous.state() != state || previous.complete() != complete) scheduleCallback();
    }

    private record Published(BacklightOverrideState state, long sequence, long power, boolean complete,
                             BacklightAdapterProxy.Replay original, CalibrationState calibration,
                             boolean wakeCandidate) {}

    record ReplayContext(BacklightAdapterProxy adapter, BacklightAdapterProxy.Replay request,
                         CalibrationState calibration, int repairsLeft) {}

    record GainWrite(long token, float previousGain) {}

    boolean isModuleCaller(int uid) {
        final long identity = Binder.clearCallingIdentity();
        try {
            var packageManager = IPackageManager.Stub.asInterface(ServiceManager.getService("package"));
            return packageManager != null && BuildConfig.APPLICATION_ID.equals(packageManager.getNameForUid(uid));
        } catch (RemoteException | RuntimeException e) {
            return false;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private boolean beginCalibration(IBinder owner, int uid, float targetHal) {
        var brightness = calibrationBrightness;
        var current = adapter;
        if (owner == null || replayHandler == null || brightness == null || current == null
                || !canDimDisplay(current) || current.hasHdrLayers() || !validCalibrationTarget(targetHal)) return false;
        var before = calibration.get();
        var active = before.active();
        if (active != null) return updateCalibration(owner, uid, targetHal);
        if (before.restoring() != null) return false;
        var session = new CalibrationSession(owner, uid);
        try {
            owner.linkToDeath(session, 0);
        } catch (RemoteException e) {
            return false;
        }
        if (!session.dead && calibration.compareAndSet(before, new CalibrationState(session, null, targetHal))) {
            if (session.dead || !brightness.requestUpdate(displayGate.controller())) {
                endCalibration(session, !session.dead);
                return false;
            }
            return true;
        }
        unlinkCalibration(session);
        active = calibration.get().active();
        return active != null && updateCalibration(owner, uid, targetHal);
    }

    private static boolean validCalibrationTarget(float targetHal) {
        return DimmingPolicy.isValidLevel(targetHal) && targetHal > 0.0f;
    }

    private boolean updateCalibration(IBinder owner, int uid, float targetHal) {
        var before = calibration.get();
        var active = before.active();
        if (!validCalibrationTarget(targetHal) || active == null || active.uid != uid
                || !active.owner.equals(owner)) return false;
        if (before.targetHal() == targetHal) return true;
        var next = new CalibrationState(active, null, targetHal);
        return calibration.compareAndSet(before, next)
                && calibrationBrightness.requestUpdate(displayGate.controller());
    }

    private void unlinkCalibration(CalibrationSession session) {
        try {
            session.owner.unlinkToDeath(session, 0);
        } catch (NoSuchElementException ignored) {
            // The owner may already be dead.
        }
    }

    private void endCalibration(CalibrationSession session, boolean unlink) {
        CalibrationState before;
        do {
            before = calibration.get();
            if (before.active() != session) return;
        } while (!calibration.compareAndSet(before, new CalibrationState(null, session, Float.NaN)));
        if (!replayHandler.postDelayed(session, CALIBRATION_RESTORE_TIMEOUT_MS)) abandonCalibrationRestore(session);
        calibrationBrightness.requestUpdate(displayGate.controller());
        if (unlink) unlinkCalibration(session);
    }

    private void abandonCalibrationRestore(CalibrationSession session) {
        var before = calibration.get();
        if (before.restoring() != session) return;
        // With no native target confirmation, never replay the final test value after ending.
        last.getAndUpdate(applied -> applied.calibration().active() == session
                || applied.calibration().restoring() == session
                ? new Published(applied.state(), applied.sequence(), applied.power(), false, null, before, false)
                : applied);
        if (calibration.compareAndSet(before, NO_CALIBRATION)) scheduleReplay();
    }

    private CalibrationReading readCalibration(int uid) {
        var current = adapter;
        var session = calibration.get();
        var applied = acceptedCalibrationRequest(current, session, uid);
        var reading = new CalibrationReading();
        reading.halBrightness = Float.NaN;
        reading.nits = Float.NaN;
        if (applied == null) return reading;

        var driver = current.readPanelBacklight();
        if (applied != acceptedCalibrationRequest(current, session, uid)) return reading;

        var request = applied.state().overrideRequest;
        reading.requestSequence = applied.sequence();
        reading.halBrightness = request.sdrBacklightLevel;
        reading.nits = request.sdrBacklightNits;
        reading.driverLevel = driver.level();
        reading.driverMaximum = driver.maximum();
        reading.available = true;
        return reading;
    }

    private Published acceptedCalibrationRequest(
            BacklightAdapterProxy current, CalibrationState state, int uid) {
        if (current == null || state.restoring() != null || !canDimDisplay(current)) return null;
        var active = state.active();
        var applied = last.get();
        if (adapter != current || state != calibration.get() || applied.original() == null
                || applied.calibration().active() != active
                || !applied.complete() || !order.current(applied.sequence(), applied.power())
                || (active != null && (active.uid != uid || applied.calibration() != state
                        || applied.state().overrideRequest != applied.state().request
                        || !isCalibrationTarget(state, applied.state().request)))) return null;
        var request = applied.state().overrideRequest;
        return DimmingPolicy.isValidLevel(request.sdrBacklightLevel)
                && Float.isFinite(request.sdrBacklightNits) && request.sdrBacklightNits >= 0.0f
                ? applied : null;
    }

    static final class CalibrationState {
        private final CalibrationSession active;
        private final CalibrationSession restoring;
        private final float targetHal;
        private volatile SelectedBrightness selection;

        CalibrationState(CalibrationSession active, CalibrationSession restoring, float targetHal) {
            this.active = active;
            this.restoring = restoring;
            this.targetHal = targetHal;
        }

        CalibrationSession active() { return active; }
        CalibrationSession restoring() { return restoring; }
        float targetHal() { return targetHal; }
    }

    private record SelectedBrightness(float sdr, float total) {}

    private final class CalibrationSession implements IBinder.DeathRecipient, Runnable {
        private final IBinder owner;
        private final int uid;
        private volatile boolean dead;

        private CalibrationSession(IBinder owner, int uid) {
            this.owner = owner;
            this.uid = uid;
        }

        @Override
        public void binderDied() {
            dead = true;
            endCalibration(this, false);
        }

        @Override
        public void run() {
            abandonCalibrationRestore(this);
        }
    }

    private void scheduleCallback() {
        if (!hasCallbacks) return;
        callbackPending.set(true);
        if (!callbackScheduled.compareAndSet(false, true)) return;
        callbackExecutor.execute(this::dispatchLatest);
    }

    private void dispatchLatest() {
        callbackPending.set(false);
        var state = last.get().state();
        try {
            int count = callbacks.beginBroadcast();
            try {
                for (int i = 0; i < count; i++) {
                    try {
                        callbacks.getBroadcastItem(i).onBacklightUpdated(
                                state.request, state.overrideRequest, state.gain);
                    } catch (RemoteException ignored) {
                        // RemoteCallbackList removes callbacks when the client dies.
                    }
                }
            } finally {
                callbacks.finishBroadcast();
            }
        } finally {
            callbackScheduled.set(false);
            if (callbackPending.get()) scheduleCallback();
        }
    }

    private boolean hasGainControlLocked() {
        if (gainControlUnavailable) return false;
        if (transformManager != null) return true;
        if (gainProbeAfter != 0 && SystemClock.uptimeMillis() < gainProbeAfter) return false;
        try {
            var localServices = Reflect.type(systemServerClassLoader, "com.android.server.LocalServices");
            var managerType = Reflect.type(systemServerClassLoader,
                    "com.android.server.display.color.DisplayTransformManager");
            var manager = Reflect.method(localServices, "getService", Class.class).invoke(null, managerType);
            if (manager == null) return deferGainProbe();
            var candidate = new DisplayTransformManagerProxy(manager);
            if (candidate.hasColorMatrix(GAIN_LAYER)) {
                gainControlUnavailable = true;
                Log.w(TAG, "Color matrix layer " + GAIN_LAYER + " is already in use");
                return false;
            }
            transformManager = candidate;
            return true;
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                Log.w(TAG, "Display color matrix probe failed temporarily", cause);
                return deferGainProbe();
            }
            return disableGainControl(e);
        } catch (ReflectiveOperationException | SecurityException | LinkageError e) {
            return disableGainControl(e);
        } catch (RuntimeException e) {
            Log.w(TAG, "Display color matrix probe failed temporarily", e);
            return deferGainProbe();
        }
    }

    private boolean deferGainProbe() {
        // A later display request can retry. There is no background task for initialization.
        gainProbeAfter = SystemClock.uptimeMillis() + GAIN_PROBE_RETRY_DELAY_MS;
        return false;
    }

    private boolean disableGainControl(Throwable failure) {
        gainControlUnavailable = true;
        Log.w(TAG, "Cannot use the display color matrix", failure);
        return false;
    }

    boolean canPrepareBacklight(BacklightAdapterProxy current, long sequence, long power,
                                CalibrationState atEntry, ReplayContext replay) {
        if (!tryTransform()) return false;
        try {
            return currentCall(current, sequence, power, replay) && atEntry == calibration.get()
                    && !current.hasHdrLayers() && hasGainControlLocked();
        } finally {
            unlockTransform();
        }
    }

    GainWrite lowerGain(BacklightAdapterProxy current, long sequence, long power,
                        CalibrationState atEntry, float target, ReplayContext replay) {
        if (!tryTransform()) return null;
        try {
            if (!currentCall(current, sequence, power, replay) || atEntry != calibration.get()
                    || current.hasHdrLayers() || (replay != null && !allowReplay(replay))) return null;
            float previous = gainKnown ? appliedGain : Float.NaN;
            boolean sent = sendGainLocked(target);
            long token = recordGainLocked(target, sent && currentCall(current, sequence, power, replay));
            return token >= 0 ? new GainWrite(token, previous) : null;
        } finally {
            unlockTransform();
        }
    }

    void restoreDimmingGain(BacklightAdapterProxy current, long sequence, long power,
                            ReplayContext replay, GainWrite write) {
        if (!tryTransform()) return;
        try {
            if (Float.isFinite(write.previousGain()) && currentCall(current, sequence, power, replay)
                    && BacklightOrder.ownsGainWrite(write.token(), gainWriteToken, power, order.powerEpoch())) {
                boolean sent = sendGainLocked(write.previousGain());
                recordGainLocked(write.previousGain(), sent && currentCall(current, sequence, power, replay));
            }
        } finally {
            unlockTransform();
        }
    }

    private long commitGain(BacklightAdapterProxy current, long sequence, long power,
                            ReplayContext replay, CalibrationState atEntry, BacklightRequest request, float gain) {
        if (!tryTransform()) return -1;
        try {
            if (!currentCall(current, sequence, power, replay) || calibration.get() != atEntry
                    || (gain < 1.0f && (isCalibrationTarget(atEntry, request) || current.hasHdrLayers()))) return -1;
            boolean sent = sendGainLocked(gain);
            return recordGainLocked(gain, sent && currentCall(current, sequence, power, replay));
        } finally {
            unlockTransform();
        }
    }

    private boolean tryTransform() {
        return !transformLock.isHeldByCurrentThread() && transformLock.tryLock();
    }

    private void unlockTransform() {
        transformLock.unlock();
        if (pendingGainClear.get() != null) queuePendingWork();
    }

    private long recordGainLocked(float gain, boolean accepted) {
        long token = ++gainWriteToken;
        if (accepted) appliedGain = gain;
        gainKnown = accepted;
        return accepted ? token : -1;
    }

    private boolean sendGainLocked(float gain) {
        if (gainKnown && appliedGain == gain) return true;
        if (!hasGainControlLocked()) return false;
        try {
            float[] matrix = null;
            if (gain != 1.0f) {
                if (reuseGainMatrix && reusableGainMatrix != null) {
                    matrix = reusableGainMatrix;
                } else {
                    matrix = new float[16];
                    matrix[15] = 1.0f;
                    if (reuseGainMatrix) reusableGainMatrix = matrix;
                }
                matrix[0] = matrix[5] = matrix[10] = gain;
            }
            transformManager.setColorMatrix(GAIN_LAYER, matrix);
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
                    && !isModuleCaller(Binder.getCallingUid())) {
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
            synchronized (callbackRegistrationLock) {
                callbacks.register(listener);
                hasCallbacks = callbacks.getRegisteredCallbackCount() != 0;
            }
            scheduleCallback();
        }

        @Override
        public void removeBacklightOverrideStateListener(IBacklightOverrideStateListener listener) {
            if (listener == null) return;
            synchronized (callbackRegistrationLock) {
                callbacks.unregister(listener);
                hasCallbacks = callbacks.getRegisteredCallbackCount() != 0;
            }
        }

        @Override
        public CalibrationReading getCalibrationReading() {
            return readCalibration(Binder.getCallingUid());
        }

        @Override
        public boolean startCalibration(IBinder owner, float targetHal) {
            return beginCalibration(owner, Binder.getCallingUid(), targetHal);
        }

        @Override
        public boolean updateCalibration(IBinder owner, float targetHal) {
            return BacklightOverrideService.this.updateCalibration(owner, Binder.getCallingUid(), targetHal);
        }

        @Override
        public void stopCalibration(IBinder owner) {
            var session = calibration.get().active();
            if (session != null && session.uid == Binder.getCallingUid() && session.owner.equals(owner)) {
                endCalibration(session, true);
            }
        }
    }
}
