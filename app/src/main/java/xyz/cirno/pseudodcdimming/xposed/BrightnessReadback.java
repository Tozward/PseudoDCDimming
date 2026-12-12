package xyz.cirno.pseudodcdimming.xposed;

import xyz.cirno.pseudodcdimming.BacklightRequest;
import xyz.cirno.pseudodcdimming.CalibrationReading;

final class BrightnessReadback {
    private BrightnessReadback() {}

    static void copyChannels(CalibrationReading reading, BacklightRequest submitted) {
        reading.halBrightness = submitted.sdrBacklightLevel;
        reading.nits = submitted.sdrBacklightNits;
        reading.totalHalBrightness = submitted.backlightLevel;
        reading.totalNits = submitted.backlightNits;
    }
}
