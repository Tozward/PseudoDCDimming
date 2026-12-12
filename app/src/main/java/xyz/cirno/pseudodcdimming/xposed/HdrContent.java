package xyz.cirno.pseudodcdimming.xposed;

record HdrContent(Signal hbm, Signal display, boolean hbmRegistered, boolean displayRegistered,
                  boolean allowInitialMatchedSdr, boolean awaitingFreshEvidence, long sequence) {
    enum Source { HBM, DISPLAY }
    enum Signal { UNKNOWN, CLEAR, HDR }

    static HdrContent initial(boolean observationAvailable) {
        return new HdrContent(Signal.UNKNOWN, Signal.UNKNOWN, true, true, observationAvailable, false, 0);
    }

    boolean hasHdrLayers() {
        return hbm == Signal.HDR || display == Signal.HDR;
    }

    boolean confirmedSdr() {
        return !hasHdrLayers() && !awaitingFreshEvidence && (hbm == Signal.CLEAR || display == Signal.CLEAR);
    }

    boolean permitsMatchedSdr() {
        // SurfaceFlinger can omit an initial zero. Native equal pairs can keep ordinary
        // SDR working until an observation, but cannot override lost positive HDR evidence.
        return confirmedSdr() || (!hasHdrLayers() && !awaitingFreshEvidence && allowInitialMatchedSdr);
    }

    HdrContent observe(Source source, int layerCount) {
        if (layerCount < 0 || !(source == Source.HBM ? hbmRegistered : displayRegistered)) return this;
        var signal = layerCount > 0 ? Signal.HDR : Signal.CLEAR;
        return changed(source == Source.HBM ? signal : hbm, source == Source.DISPLAY ? signal : display,
                hbmRegistered, displayRegistered, false);
    }

    HdrContent registration(Source source, boolean active) {
        var removed = source == Source.HBM ? hbm : display;
        boolean lostHdr = !active && removed == Signal.HDR;
        var nextHbm = source == Source.HBM || (lostHdr && hbm == Signal.CLEAR) ? Signal.UNKNOWN : hbm;
        var nextDisplay = source == Source.DISPLAY || (lostHdr && display == Signal.CLEAR)
                ? Signal.UNKNOWN : display;
        return changed(nextHbm, nextDisplay, source == Source.HBM ? active : hbmRegistered,
                source == Source.DISPLAY ? active : displayRegistered, awaitingFreshEvidence || lostHdr);
    }

    private HdrContent changed(Signal nextHbm, Signal nextDisplay, boolean hbmActive, boolean displayActive,
                               boolean awaiting) {
        if (hbm == nextHbm && display == nextDisplay && hbmRegistered == hbmActive
                && displayRegistered == displayActive && awaitingFreshEvidence == awaiting) return this;
        return new HdrContent(nextHbm, nextDisplay, hbmActive, displayActive,
                allowInitialMatchedSdr, awaiting, sequence + 1);
    }
}
