package xyz.cirno.pseudodcdimming;

public final class CalibrationTarget {
    static final float MATCH_TOLERANCE = 0.0000004f;
    // 0.001 percentage point on the settings page.
    static final float MAX_PROBE_DELTA = 0.00001f;

    private CalibrationTarget() {}

    public static boolean isValid(float target) {
        return Float.isFinite(target) && target > 0.0f && target <= 1.0f;
    }

    public static boolean permitsProbe(float requested, float candidate) {
        return isValid(requested) && isValid(candidate)
                && candidate >= requested - MAX_PROBE_DELTA
                && candidate <= requested + MAX_PROBE_DELTA;
    }
}
