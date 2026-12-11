package xyz.cirno.pseudodcdimming;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CalibrationControllerTest {
    @Test
    public void recordsOnlyAfterTheHalTargetAndDbvHaveSettled() {
        var controller = new CalibrationController(0.07207f, 0.07207f, -1);
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.06f, 270, 4095));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.07207f, 326, 4095));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.07207f, 327, 4095));
        assertEquals(CalibrationController.Decision.MATCH, controller.observe(true, 0.07207f, 327, 4095));
    }

    @Test
    public void convergesOnAcceptedHalUsingTheHyperOsWindowReadback() {
        float requestedHal = 0.0721f;
        var controller = new CalibrationController(requestedHal, requestedHal, -1);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET,
                settle(controller, 0.036442406f, 167));
        float proportionalWindow = controller.windowCandidate();
        assertEquals(0.1426f, proportionalWindow, 0.001f);

        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.067f, 313, 4095));
        assertEquals(CalibrationController.Decision.CHANGE_TARGET, settle(controller, 0.069f, 313));
        assertTrue(controller.windowCandidate() > proportionalWindow);
        assertTrue(controller.windowCandidate() < 0.17f);
        assertEquals(CalibrationController.Decision.MATCH, settle(controller, 0.0721002f, 327));
    }

    @Test
    public void distinguishesAdjacentAcceptedHalTargetsAtFourDecimalPercentagePrecision() {
        var controller = new CalibrationController(0.14f, 0.07207f, -1);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET,
                settle(controller, 0.072069f, 326));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.072069f, 327, 4095));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.0720702f, 327, 4095));
        assertEquals(CalibrationController.Decision.MATCH,
                controller.observe(true, 0.0720702f, 327, 4095));
    }

    @Test
    public void searchesWithMeasuredDbvAndAcceptsOnlyAnExactMatch() {
        var controller = new CalibrationController(0.1f, Float.NaN, 327);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET, settle(controller, 0.068f, 322));
        float higher = controller.windowCandidate();
        assertTrue(higher > 0.1f);

        assertEquals(CalibrationController.Decision.CHANGE_TARGET, settle(controller, 0.076f, 340));
        assertTrue(controller.windowCandidate() > 0.1f);
        assertTrue(controller.windowCandidate() < higher);
        assertEquals(CalibrationController.Decision.MATCH, settle(controller, 0.07207f, 327));
    }

    @Test
    public void doesNotPersistApproximateDbvWhenTheDriverSkipsTheTarget() {
        var controller = new CalibrationController(0.1f, Float.NaN, 327);
        CalibrationController.Decision decision = CalibrationController.Decision.CHANGE_TARGET;
        for (int attempt = 0; attempt < 22 && decision == CalibrationController.Decision.CHANGE_TARGET;
                attempt++) {
            boolean below = controller.windowCandidate() < 0.1f;
            decision = settle(controller, below ? 0.07200f : 0.07220f, below ? 326 : 328);
        }
        assertEquals(CalibrationController.Decision.UNREACHABLE, decision);
    }

    @Test
    public void reportsHalAboveFirmwareClampAsUnreachable() {
        var controller = new CalibrationController(0.9f, 0.9f, -1);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET, settle(controller, 0.6f, 2600));
        assertEquals(1.0f, controller.windowCandidate(), 0.0f);
        assertEquals(CalibrationController.Decision.UNREACHABLE, settle(controller, 0.6f, 2600));
    }

    @Test
    public void allowsFloatOnlyVisualTestWithoutDriverReadback() {
        var controller = new CalibrationController(0.07207f, 0.07207f, -1);
        assertEquals(CalibrationController.Decision.WAIT, settle(controller, 0.07207f, -1));
        assertEquals(CalibrationController.Decision.MATCH_WITHOUT_DBV,
                controller.observe(true, 0.07207f, -1, -1));
        assertFalse(controller.sawDriverLevel());
    }

    @Test
    public void requiresDriverReadbackForDbvTarget() {
        var controller = new CalibrationController(0.07207f, Float.NaN, 327);
        assertEquals(CalibrationController.Decision.WAIT, settle(controller, 0.0364f, -1));
        assertEquals(CalibrationController.Decision.DRIVER_UNAVAILABLE,
                controller.observe(true, 0.0364f, -1, -1));
    }

    @Test
    public void convergesWhenInitialWindowValuesShareAClampedBrightness() {
        var controller = new CalibrationController(0.0721f, 0.0721f, -1);
        var result = CalibrationController.Decision.CHANGE_TARGET;
        for (int attempt = 0; attempt < 22 && result == CalibrationController.Decision.CHANGE_TARGET; attempt++) {
            float measured = 0.07f + 0.93f * Math.max(0, controller.windowCandidate() - 0.15f) / 0.85f;
            result = settle(controller, measured, Math.round(4095 * measured));
        }
        assertEquals(CalibrationController.Decision.MATCH, result);
    }

    @Test
    public void usesReportedZeroDbvAsALowerBound() {
        var controller = new CalibrationController(0.0721f, Float.NaN, 327);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET, settle(controller, 0.07f, 0));
        assertTrue(controller.windowCandidate() > 0.0721f);
    }

    @Test
    public void refusesDbvAboveReportedMaximum() {
        var controller = new CalibrationController(1.0f, Float.NaN, 4096);
        assertEquals(CalibrationController.Decision.OUT_OF_RANGE,
                controller.observe(true, 0.9f, 4095, 4095));
    }

    private static CalibrationController.Decision settle(CalibrationController controller, float hal, int dbv) {
        int max = dbv < 0 ? -1 : 4095;
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, hal, dbv, max));
        return controller.observe(true, hal, dbv, max);
    }
}
