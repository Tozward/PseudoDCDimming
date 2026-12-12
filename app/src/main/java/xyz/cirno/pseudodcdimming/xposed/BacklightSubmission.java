package xyz.cirno.pseudodcdimming.xposed;

/** Tracks a platform proxy result within the synchronous scope of one display setter. */
final class BacklightSubmission<T> {
    enum Result {
        UNOBSERVED, ACCEPTED_BY_PROXY, REJECTED_BY_PROXY;

        boolean permitsGainCommit() {
            return this != REJECTED_BY_PROXY;
        }
    }

    private T display;
    private int depth;
    private Result result = Result.UNOBSERVED;

    void begin(T display) {
        if (depth++ == 0) {
            this.display = display;
            result = Result.UNOBSERVED;
        }
    }

    void observe(T display, boolean accepted) {
        if (depth != 1 || !this.display.equals(display) || result == Result.REJECTED_BY_PROXY) return;
        result = accepted ? Result.ACCEPTED_BY_PROXY : Result.REJECTED_BY_PROXY;
    }

    Result end() {
        if (--depth != 0) return Result.UNOBSERVED;
        display = null;
        return result;
    }
}
