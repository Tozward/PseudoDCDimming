package xyz.cirno.pseudodcdimming.xposed;

import xyz.cirno.pseudodcdimming.BacklightRequest;
import xyz.cirno.pseudodcdimming.util.PerceptualQuantizer;

final class DimmingPolicy {
    // SurfaceControl power modes, distinct from android.view.Display states.
    static final int POWER_MODE_OFF = 0;
    static final int POWER_MODE_NORMAL = 2;

    private DimmingPolicy() {}

    static boolean clearGainAfterPowerMode(int mode, boolean hasSeparateDozeBrightness) {
        return mode == POWER_MODE_OFF || (!hasSeparateDozeBrightness && mode != POWER_MODE_NORMAL);
    }

    static boolean canDimDisplay(int requestedState, int committedState, int onState) {
        return requestedState == onState && committedState == onState;
    }

    static boolean isWakeDisplayReady(boolean policyReportsOn, boolean screenOnBlocked,
                                      float colorFadeLevel) {
        return policyReportsOn && !screenOnBlocked && colorFadeLevel == 1.0f;
    }

    static boolean isValidLevel(float level) {
        return Float.isFinite(level) && level >= 0.0f && level <= 1.0f;
    }

    static boolean lowerGainBeforeBrightness(BacklightRequest previous, BacklightRequest next,
                                             float appliedGain, float targetGain) {
        return targetGain < appliedGain
                && (brightnessRises(previous.backlightLevel, next.backlightLevel)
                    || brightnessRises(previous.sdrBacklightLevel, next.sdrBacklightLevel)
                    || brightnessRises(previous.backlightNits, next.backlightNits)
                    || brightnessRises(previous.sdrBacklightNits, next.sdrBacklightNits));
    }

    private static boolean brightnessRises(float previous, float next) {
        return Float.isFinite(next) && next >= 0.0f
                && (!Float.isFinite(previous) || previous < 0.0f || next > previous);
    }

    static boolean allowsContentDimming(boolean hasHdrLayers, boolean galleryHdrBoost) {
        return !hasHdrLayers && !galleryHdrBoost;
    }

    static BacklightOverrideState adjust(BacklightRequest request,
                                         BacklightOverridePreferenceLocal preference,
                                         float deviceMinimumNits, boolean canDim) {
        // Negative backlight is a power-state sentinel, not a user brightness.
        if (!canDim || !preference.enabled || !isValidLevel(request.backlightLevel)
                || request.backlightLevel >= preference.minimumOverrideBacklightLevel
                || !isValidLevel(preference.minimumOverrideBacklightLevel)
                || !Float.isFinite(request.backlightNits) || request.backlightNits < 0.0f
                || !Float.isFinite(preference.minimumOverrideBacklightNits)
                || preference.minimumOverrideBacklightNits <= 0.0f
                || !Float.isFinite(deviceMinimumNits) || deviceMinimumNits < 0.0f) {
            return BacklightOverrideState.unchanged(request, preference, canDim);
        }

        float gain = Math.max(request.backlightNits, deviceMinimumNits)
                / preference.minimumOverrideBacklightNits;
        if (!(gain > 0.0f && gain < 1.0f)) {
            return BacklightOverrideState.unchanged(request, preference, canDim);
        }

        float sdrBacklight = request.sdrBacklightLevel;
        float sdrNits = request.sdrBacklightNits;
        if (isValidLevel(sdrBacklight) && Float.isFinite(sdrNits) && sdrNits >= 0.0f
                && (sdrNits == request.backlightNits
                || Math.abs(PerceptualQuantizer.NitsToSignal(sdrNits)
                        - PerceptualQuantizer.NitsToSignal(request.backlightNits)) < 1.0 / 512.0)) {
            sdrBacklight = preference.minimumOverrideBacklightLevel;
            sdrNits = preference.minimumOverrideBacklightNits;
        }
        var adjusted = new BacklightRequest(sdrBacklight, sdrNits,
                preference.minimumOverrideBacklightLevel, preference.minimumOverrideBacklightNits);
        return new BacklightOverrideState(request, adjusted, gain, preference, true);
    }
}
