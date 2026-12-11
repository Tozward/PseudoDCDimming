package xyz.cirno.pseudodcdimming;

final class CalibrationController {
    private static final float STABILITY_TOLERANCE = 0.00001f;
    private static final float HAL_MATCH_TOLERANCE = 0.0000004f;
    private static final float MIN_WINDOW = 0.000001f;
    private static final int STABLE_SAMPLES = 2;
    private static final int MISSING_DRIVER_SAMPLES = 3;
    private static final int MAX_SEARCH_STEPS = 22;

    enum Decision {
        WAIT, CHANGE_TARGET, MATCH, UNREACHABLE
    }

    private final float requestedHal;
    private float windowCandidate;
    private float lowerWindow = MIN_WINDOW;
    private float upperWindow = 1.0f;
    private float lowerHal = Float.NaN;
    private float upperHal = Float.NaN;
    private float previousWindow = Float.NaN;
    private float previousMeasuredHal = Float.NaN;
    private float lastHal = Float.NaN;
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

    Decision observe(boolean available, float hal, int driverLevel) {
        if (!available || !Float.isFinite(hal) || hal < 0.0f || hal > 1.0f) {
            stableSamples = 0;
            return Decision.WAIT;
        }

        int level = driverLevel >= 0 ? driverLevel : -1;
        float previousHal = lastHal;
        if (level == lastLevel && Math.abs(hal - previousHal) <= STABILITY_TOLERANCE) {
            stableSamples++;
        } else {
            stableSamples = 1;
        }
        lastLevel = level;
        lastHal = hal;
        if (stableSamples < (level < 0 ? MISSING_DRIVER_SAMPLES : STABLE_SAMPLES)) {
            return Decision.WAIT;
        }

        if (Math.abs(hal - requestedHal) <= HAL_MATCH_TOLERANCE) {
            if (Math.abs(previousHal - requestedHal) > HAL_MATCH_TOLERANCE) return Decision.WAIT;
            return Decision.MATCH;
        }
        return nextCandidate(hal < requestedHal, hal);
    }

    private Decision nextCandidate(boolean increase, float hal) {
        if (increase) {
            lowerWindow = windowCandidate;
            lowerHal = hal;
        } else {
            upperWindow = windowCandidate;
            upperHal = hal;
        }
        if (++searchSteps >= MAX_SEARCH_STEPS || upperWindow <= lowerWindow) {
            return Decision.UNREACHABLE;
        }

        boolean bracketed = Float.isFinite(lowerHal) && Float.isFinite(upperHal);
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
        windowCandidate = next;
        stableSamples = 0;
        return Decision.CHANGE_TARGET;
    }

    private float estimateWindow(float hal, boolean bracketed) {
        if (bracketed && upperHal > lowerHal) {
            float fraction = (requestedHal - lowerHal) / (upperHal - lowerHal);
            // Bisect instead when interpolation would keep probing a clamped range.
            if (fraction < 0.1f || fraction > 0.9f) return Float.NaN;
            return lowerWindow + fraction * (upperWindow - lowerWindow);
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
}
