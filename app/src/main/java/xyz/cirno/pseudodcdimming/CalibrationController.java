package xyz.cirno.pseudodcdimming;

final class CalibrationController {
    private static final float STABILITY_TOLERANCE = 0.00001f;
    private static final int STABLE_SAMPLES = 2;
    private static final int MISSING_DRIVER_SAMPLES = 3;

    enum Decision {
        WAIT, CHANGE_TARGET, MATCH, CLOSEST
    }

    private final float requestedHal;
    private float candidate;
    private Reading originalReading;
    private boolean returningToOriginal;
    private boolean comparisonInvalidated;
    private float lastHal = Float.NaN;
    private long lastSequence = -1;
    private long contentSequence = -1;
    private long sequenceBeforeTarget = -1;
    private int lastLevel = -1;
    private int stableSamples;

    CalibrationController(float requestedHal) {
        this.requestedHal = requestedHal;
        candidate = requestedHal;
    }

    float candidate() {
        return candidate;
    }

    Decision observe(boolean available, float hal, int driverLevel, long requestSequence, long contentSequence) {
        if (contentSequence >= 0 && contentSequence != this.contentSequence) {
            if (this.contentSequence >= 0 && originalReading != null) comparisonInvalidated = true;
            this.contentSequence = contentSequence;
            stableSamples = 0;
            lastHal = Float.NaN;
        }
        if (!available || !Float.isFinite(hal) || hal < 0.0f || hal > 1.0f) {
            stableSamples = 0;
            return Decision.WAIT;
        }
        if (requestSequence < lastSequence) return Decision.WAIT;
        lastSequence = requestSequence;
        boolean publicationUnchanged = sequenceBeforeTarget >= 0 && lastSequence == sequenceBeforeTarget;

        int level = driverLevel >= 0 ? driverLevel : -1;
        float previousHal = lastHal;
        if (level == lastLevel && Math.abs(hal - previousHal) <= STABILITY_TOLERANCE) {
            stableSamples++;
        } else {
            stableSamples = 1;
        }
        lastLevel = level;
        lastHal = hal;
        int requiredSamples = level < 0 || publicationUnchanged ? MISSING_DRIVER_SAMPLES : STABLE_SAMPLES;
        if (stableSamples < requiredSamples) return Decision.WAIT;

        if (matchesTarget(hal) && matchesTarget(previousHal)) return Decision.MATCH;
        if (comparisonInvalidated) return Decision.CLOSEST;
        if (returningToOriginal) {
            // A late sample from the probe must not be displayed as the original reading.
            if (level != originalReading.level() || Math.abs(hal - originalReading.hal()) > STABILITY_TOLERANCE) {
                return Decision.WAIT;
            }
            return Decision.CLOSEST;
        }
        if (originalReading == null) {
            float error = requestedHal - hal;
            float neighbor = requestedHal + error;
            // The native strategy already accepts panel brightness directly. Allow one local
            // correction for rounding, never invert the mapping of a distant firmware clamp.
            if (!CalibrationTarget.permitsProbe(requestedHal, neighbor) || neighbor == candidate) {
                return Decision.CLOSEST;
            }
            originalReading = new Reading(hal, level);
            return moveTo(neighbor);
        }

        if (Math.abs(hal - requestedHal) < Math.abs(originalReading.hal() - requestedHal)) {
            return Decision.CLOSEST;
        }
        returningToOriginal = true;
        return moveTo(requestedHal);
    }

    private boolean matchesTarget(float hal) {
        return Math.abs(hal - requestedHal) <= CalibrationTarget.MATCH_TOLERANCE;
    }

    private Decision moveTo(float target) {
        candidate = target;
        sequenceBeforeTarget = lastSequence;
        stableSamples = 0;
        lastHal = Float.NaN;
        return Decision.CHANGE_TARGET;
    }

    private record Reading(float hal, int level) {}
}
