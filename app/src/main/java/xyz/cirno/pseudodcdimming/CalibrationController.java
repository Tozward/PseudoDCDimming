package xyz.cirno.pseudodcdimming;

final class CalibrationController {
    private static final float STABILITY_TOLERANCE = 0.00001f;
    private static final float HAL_MATCH_TOLERANCE = 0.0000004f;
    private static final float MIN_WINDOW = 0.000001f;
    // One step at four decimal places in the percentage editor, on a normalized scale.
    private static final float MAX_PLATEAU_BRACKET = 0.000001f;
    private static final int STABLE_SAMPLES = 2;
    private static final int MISSING_DRIVER_SAMPLES = 3;
    private static final int MAX_SEARCH_STEPS = 24;

    enum Decision {
        WAIT, CHANGE_TARGET, MATCH, CLOSEST, UNREACHABLE
    }

    private final float requestedHal;
    private float windowCandidate;
    private Bound lower;
    private Bound upper;
    private Bound closest;
    private Bound verifying;
    private float previousWindow = Float.NaN;
    private float previousMeasuredHal = Float.NaN;
    private float lastHal = Float.NaN;
    private long lastSequence = -1;
    private long sequenceBeforeWindow = -1;
    private int lastLevel = -1;
    private int stableSamples;
    private int searchSteps;

    CalibrationController(float requestedHal) {
        this.requestedHal = requestedHal;
        windowCandidate = Math.max(MIN_WINDOW, requestedHal);
    }

    static boolean validTarget(float hal) {
        return Float.isFinite(hal) && hal > 0.0f && hal <= 1.0f;
    }

    float windowCandidate() {
        return windowCandidate;
    }

    Decision observe(boolean available, float hal, int driverLevel, long requestSequence) {
        if (!available || !Float.isFinite(hal) || hal < 0.0f || hal > 1.0f) {
            stableSamples = 0;
            return Decision.WAIT;
        }
        if (requestSequence < lastSequence) return Decision.WAIT;
        if (requestSequence >= 0) lastSequence = requestSequence;
        boolean publicationUnchanged = sequenceBeforeWindow >= 0 && lastSequence == sequenceBeforeWindow;
        if (verifying != null && publicationUnchanged) return Decision.WAIT;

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
        if (stableSamples < requiredSamples) {
            return Decision.WAIT;
        }

        if (Math.abs(hal - requestedHal) <= HAL_MATCH_TOLERANCE) {
            if (Math.abs(previousHal - requestedHal) > HAL_MATCH_TOLERANCE) return Decision.WAIT;
            return Decision.MATCH;
        }
        if (verifying != null) {
            if (level != verifying.level()
                    || Math.abs(hal - verifying.hal()) > HAL_MATCH_TOLERANCE
                    || Math.abs(previousHal - verifying.hal()) > HAL_MATCH_TOLERANCE) {
                return Decision.WAIT;
            }
            if (verifying == closest) return Decision.CLOSEST;
            verifying = closest;
            return moveTo(closest.window());
        }
        return nextCandidate(hal < requestedHal, hal, level);
    }

    private Decision nextCandidate(boolean increase, float hal, int level) {
        if (increase) {
            lower = updateBound(lower, hal, level);
        } else {
            upper = updateBound(upper, hal, level);
        }
        float lowerWindow = lower == null ? MIN_WINDOW : lower.window();
        float upperWindow = upper == null ? 1.0f : upper.window();
        boolean bracketed = lower != null && upper != null;
        if (bracketed && upperWindow > lowerWindow && upperWindow - lowerWindow <= MAX_PLATEAU_BRACKET
                && (lower.plateau() || upper.plateau())) {
            closest = requestedHal - lower.hal() <= upper.hal() - requestedHal ? lower : upper;
            // Cross the bracket before accepting a fallback, even if currently on its closer side.
            verifying = closest.window() == windowCandidate ? (increase ? upper : lower) : closest;
            return moveTo(verifying.window());
        }
        if (++searchSteps >= MAX_SEARCH_STEPS || upperWindow <= lowerWindow) {
            return Decision.UNREACHABLE;
        }

        float next = estimateWindow(hal, bracketed);
        if (!bracketed) {
            float edge = increase ? upperWindow : lowerWindow;
            if (Math.abs(edge - windowCandidate) < 0.002f || (increase ? next >= edge : next <= edge)) {
                next = edge;
            }
        }
        if (!Float.isFinite(next) || next == windowCandidate
                || next < lowerWindow || next > upperWindow
                || (bracketed && (next == lowerWindow || next == upperWindow))) {
            next = lowerWindow + (upperWindow - lowerWindow) * 0.5f;
        }
        if (next == windowCandidate || (bracketed && (next <= lowerWindow || next >= upperWindow))) {
            return Decision.UNREACHABLE;
        }
        previousWindow = windowCandidate;
        previousMeasuredHal = hal;
        return moveTo(next);
    }

    private Bound updateBound(Bound previous, float hal, int level) {
        boolean plateau = previous != null && previous.window() != windowCandidate
                && previous.hal() == hal && previous.level() == level;
        return new Bound(windowCandidate, hal, level, plateau);
    }

    private Decision moveTo(float window) {
        windowCandidate = window;
        sequenceBeforeWindow = lastSequence;
        stableSamples = 0;
        return Decision.CHANGE_TARGET;
    }

    private float estimateWindow(float hal, boolean bracketed) {
        if (bracketed && upper.hal() > lower.hal()) {
            if (lower.plateau() || upper.plateau()) return Float.NaN;
            float fraction = (requestedHal - lower.hal()) / (upper.hal() - lower.hal());
            // Bisect instead when interpolation would keep probing a clamped range.
            if (fraction < 0.1f || fraction > 0.9f) return Float.NaN;
            return lower.window() + fraction * (upper.window() - lower.window());
        }
        float measuredDifference = hal - previousMeasuredHal;
        float windowDifference = windowCandidate - previousWindow;
        if (Math.abs(measuredDifference) > HAL_MATCH_TOLERANCE
                && measuredDifference * windowDifference > 0.0f) {
            return windowCandidate + (requestedHal - hal) * windowDifference / measuredDifference;
        }
        if (Float.isFinite(previousMeasuredHal) && Math.abs(measuredDifference) <= HAL_MATCH_TOLERANCE) {
            // The firmware clamped or quantized both inputs to the same measured level.
            return Float.NaN;
        }
        return hal > 0.0f ? windowCandidate * requestedHal / hal : Float.NaN;
    }

    private record Bound(float window, float hal, int level, boolean plateau) {}
}
