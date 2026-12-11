package xyz.cirno.pseudodcdimming.xposed;

import net.jcip.annotations.Immutable;

import xyz.cirno.pseudodcdimming.BacklightRequest;

@Immutable
public final class BacklightOverrideState {
    public final BacklightRequest request;
    public final BacklightRequest overrideRequest;
    public final float gain;
    public final BacklightOverridePreferenceLocal effectivePreference;
    public BacklightOverrideState(BacklightRequest request, BacklightRequest overrideRequest, float gain,
                                  BacklightOverridePreferenceLocal effectivePreference) {
        this.request = request;
        this.overrideRequest = overrideRequest;
        this.gain = gain;
        this.effectivePreference = effectivePreference;
    }
    static BacklightOverrideState unchanged(BacklightRequest request, BacklightOverridePreferenceLocal preference) {
        return new BacklightOverrideState(request, request, 1.0f, preference);
    }

    float transformGain() {
        return effectivePreference.duplicateApplicationWorkaround ? (float) Math.sqrt(gain) : gain;
    }

    public static final BacklightOverrideState INVALID = unchanged(
            BacklightRequest.INVALID, BacklightOverridePreferenceLocal.DEFAULT);
}
