package xyz.cirno.pseudodcdimming.xposed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import xyz.cirno.pseudodcdimming.BacklightRequest;
import xyz.cirno.pseudodcdimming.CalibrationReading;

public class HdrContentTest {
    @Test
    public void distinguishesBootstrapFromExplicitClear() {
        var unknown = HdrContent.initial(false);
        assertFalse(unknown.permitsMatchedSdr());
        var monitored = HdrContent.initial(true);
        assertTrue(monitored.permitsMatchedSdr());
        assertFalse(monitored.confirmedSdr());
        assertTrue(monitored.observe(HdrContent.Source.DISPLAY, 0).confirmedSdr());
    }

    @Test
    public void staleClearFromAnotherListenerCannotReleaseHdrAfterUnregister() {
        var active = HdrContent.initial(true).observe(HdrContent.Source.DISPLAY, 0)
                .observe(HdrContent.Source.HBM, 1);
        assertFalse(active.permitsMatchedSdr());
        var unknown = active.registration(HdrContent.Source.HBM, false);
        assertFalse(unknown.hasHdrLayers());
        assertFalse(unknown.permitsMatchedSdr());
        assertSame(unknown, unknown.observe(HdrContent.Source.HBM, 0));
        assertTrue(unknown.observe(HdrContent.Source.DISPLAY, 0).confirmedSdr());
    }

    @Test
    public void eitherPositiveListenerBlocksAndCompletedRoundTripChangesGeneration() {
        var sdr = HdrContent.initial(true).observe(HdrContent.Source.DISPLAY, 0);
        var hdr = sdr.observe(HdrContent.Source.DISPLAY, 1).observe(HdrContent.Source.HBM, 1);
        var oneClear = hdr.observe(HdrContent.Source.DISPLAY, 0);
        assertFalse(oneClear.permitsMatchedSdr());
        var returned = oneClear.observe(HdrContent.Source.HBM, 0);
        assertTrue(returned.confirmedSdr());
        assertNotEquals(sdr.sequence(), returned.sequence());
        assertSame(returned, returned.observe(HdrContent.Source.HBM, 0));
    }

    @Test
    public void readbackKeepsHdrPanelAndSdrWhitePointSeparate() {
        var reading = new CalibrationReading();
        reading.driverLevel = 1883;
        BrightnessReadback.copyChannels(reading,
                new BacklightRequest(0.08428759f, 85.25f, 0.426037f, 426.26f));
        assertEquals(0.08428759f, reading.halBrightness, 0f);
        assertEquals(85.25f, reading.nits, 0f);
        assertEquals(0.426037f, reading.totalHalBrightness, 0f);
        assertEquals(426.26f, reading.totalNits, 0f);
        assertEquals(1883, reading.driverLevel);
    }
}
