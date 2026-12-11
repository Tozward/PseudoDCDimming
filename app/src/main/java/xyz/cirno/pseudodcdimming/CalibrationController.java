package xyz.cirno.pseudodcdimming;

final class CalibrationController {
    private static final float HAL_TOLERANCE = 0.00001f;
    private static final int STABLE_SAMPLES = 2;
    private static final int MISSING_DRIVER_SAMPLES = 3;
    private static final int MAX_SEARCH_STEPS = 16;

    enum Decision {
        WAIT, CHANGE_TARGET, MATCH, MATCH_WITHOUT_DBV, DRIVER_UNAVAILABLE, OUT_OF_RANGE, UNREACHABLE
    }

    private final int requestedDbv;
    private float targetHal;
    private float lowerHal = 0.0f;
    private float upperHal = 1.0f;
    private int previousLevel = -1;
    private int stableSamples;
    private int searchSteps;
    private boolean sawDriverLevel;

    CalibrationController(float initialHal, int requestedDbv) {
        this.requestedDbv = requestedDbv;
        targetHal = initialHal;
    }

    static boolean validTarget(float hal) {
        return Float.isFinite(hal) && hal > 0.0f && hal <= 1.0f;
    }

    float targetHal() {
        return targetHal;
    }

    boolean sawDriverLevel() {
        return sawDriverLevel;
    }

    Decision observe(boolean available, float hal, int driverLevel, int driverMaximum) {
        sawDriverLevel |= driverLevel >= 0;
        if (driverMaximum > 0 && requestedDbv > driverMaximum) return Decision.OUT_OF_RANGE;
        if (!available || !validTarget(hal) || Math.abs(hal - targetHal) > HAL_TOLERANCE) {
            stableSamples = 0;
            return Decision.WAIT;
        }

        int level = driverLevel < 0 ? -1 : driverLevel;
        stableSamples = level == previousLevel ? stableSamples + 1 : 1;
        previousLevel = level;
        if (level < 0) {
            if (stableSamples < MISSING_DRIVER_SAMPLES) return Decision.WAIT;
            return requestedDbv > 0 ? Decision.DRIVER_UNAVAILABLE : Decision.MATCH_WITHOUT_DBV;
        }
        if (stableSamples < STABLE_SAMPLES) return Decision.WAIT;
        if (requestedDbv <= 0 || requestedDbv == level) return Decision.MATCH;

        if (level < requestedDbv) {
            lowerHal = targetHal;
        } else {
            upperHal = targetHal;
        }
        float next = lowerHal + (upperHal - lowerHal) * 0.5f;
        if (++searchSteps == MAX_SEARCH_STEPS || next <= lowerHal || next >= upperHal) {
            return Decision.UNREACHABLE;
        }
        targetHal = next;
        stableSamples = 0;
        return Decision.CHANGE_TARGET;
    }
}
