package xyz.cirno.pseudodcdimming.xposed;

import net.jcip.annotations.Immutable;

import xyz.cirno.pseudodcdimming.BacklightRequest;

@Immutable
public final class BacklightOverrideState {
    public final BacklightRequest request;
    public final BacklightRequest overrideRequest;
    public final float gain;
    public final BacklightOverridePreferenceLocal effectivePreference;
    final boolean dimmingAllowed;
    private final float transformGain;

    BacklightOverrideState(BacklightRequest request, BacklightRequest overrideRequest, float gain,
                           BacklightOverridePreferenceLocal effectivePreference, boolean dimmingAllowed) {
        this.request = request;
        this.overrideRequest = overrideRequest;
        this.gain = gain;
        this.effectivePreference = effectivePreference;
        this.dimmingAllowed = dimmingAllowed;
        transformGain = gain < 1.0f && effectivePreference.duplicateApplicationWorkaround
                ? (float) Math.sqrt(gain) : gain;
    }

    static BacklightOverrideState unchanged(BacklightRequest request,
                                            BacklightOverridePreferenceLocal preference, boolean canDim) {
        return new BacklightOverrideState(request, request, 1.0f, preference, canDim);
    }

    boolean matches(BacklightRequest raw, BacklightOverridePreferenceLocal preference, boolean canDim) {
        return this != INVALID && request == raw && effectivePreference == preference
                && dimmingAllowed == canDim;
    }

    float transformGain() {
        return transformGain;
    }

    public static final BacklightOverrideState INVALID = unchanged(
            BacklightRequest.INVALID, BacklightOverridePreferenceLocal.DEFAULT, false);
}
