package xyz.cirno.pseudodcdimming.xposed;

import java.util.concurrent.atomic.AtomicReference;

import xyz.cirno.pseudodcdimming.BacklightRequest;

/** Trial for shennong at its measured daily floor. This build never writes matrix layer 299. */
final class NativeSdrPolicy {
    private static final float TEST_FLOOR = 0.091f;
    private static final float MINIMUM_RATIO = 0.90f;

    private enum Status { WAITING, ARMED, REJECTED }

    static final class Privacy {
        volatile boolean currentNeutral;
        volatile boolean targetNeutral;
    }

    private final Privacy privacy;
    private final AtomicReference<Status> status = new AtomicReference<>(Status.WAITING);

    NativeSdrPolicy(Privacy privacy) {
        this.privacy = privacy;
    }

    private boolean neutralPrivacy() {
        return privacy.currentNeutral && privacy.targetNeutral;
    }

    void observeStock(BacklightRequest request, BacklightOverridePreferenceLocal pref, HdrContent content,
                      BacklightSubmission.Result submission) {
        if (neutralPrivacy() && submission == BacklightSubmission.Result.ACCEPTED_BY_PROXY && content.confirmedSdr()
                && eligiblePreference(pref) && DimmingPolicy.isMatchedSdr(request)
                && request.backlightLevel >= pref.minimumOverrideBacklightLevel) {
            status.compareAndSet(Status.WAITING, Status.ARMED);
        }
    }

    void reject() {
        status.set(Status.REJECTED);
    }

    boolean permits(HdrContent content) {
        return status.get() == Status.ARMED && neutralPrivacy() && content.confirmedSdr();
    }

    BacklightOverrideState adjust(BacklightRequest request, BacklightOverridePreferenceLocal pref,
                                  HdrContent content, boolean ready) {
        if (!ready || !permits(content) || !eligiblePreference(pref) || !DimmingPolicy.isMatchedSdr(request)
                || request.backlightLevel >= pref.minimumOverrideBacklightLevel) {
            return BacklightOverrideState.unchanged(request, pref, false);
        }
        float ratio = request.sdrBacklightNits / pref.minimumOverrideBacklightNits;
        if (!(ratio >= MINIMUM_RATIO && ratio < 1.0f)) {
            return BacklightOverrideState.unchanged(request, pref, false);
        }
        var adjusted = new BacklightRequest(request.sdrBacklightLevel, request.sdrBacklightNits,
                pref.minimumOverrideBacklightLevel, pref.minimumOverrideBacklightNits);
        return new BacklightOverrideState(request, adjusted, ratio, pref, true, 1.0f);
    }

    private static boolean eligiblePreference(BacklightOverridePreferenceLocal pref) {
        return pref.enabled && !pref.duplicateApplicationWorkaround
                && Math.abs(pref.minimumOverrideBacklightLevel - TEST_FLOOR) <= Math.ulp(TEST_FLOOR)
                && Float.isFinite(pref.minimumOverrideBacklightNits) && pref.minimumOverrideBacklightNits > 0.0f;
    }
}
