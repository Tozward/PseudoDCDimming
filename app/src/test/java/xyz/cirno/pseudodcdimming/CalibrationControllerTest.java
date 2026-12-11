package xyz.cirno.pseudodcdimming;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CalibrationControllerTest {
    @Test
    public void matchesOnlyAfterTheHalTargetAndDbvHaveSettled() {
        var controller = new CalibrationController(0.07207f);
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.06f, 270));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.07207f, 326));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.07207f, 327));
        assertEquals(CalibrationController.Decision.MATCH, controller.observe(true, 0.07207f, 327));
    }

    @Test
    public void convergesOnAcceptedHalUsingTheHyperOsWindowReadback() {
        float requestedHal = 0.0721f;
        var controller = new CalibrationController(requestedHal);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET,
                settle(controller, 0.036442406f, 167));
        float proportionalWindow = controller.windowCandidate();
        assertEquals(0.1426f, proportionalWindow, 0.001f);

        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.067f, 313));
        assertEquals(CalibrationController.Decision.CHANGE_TARGET, settle(controller, 0.069f, 313));
        assertTrue(controller.windowCandidate() > proportionalWindow);
        assertTrue(controller.windowCandidate() < 0.17f);
        assertEquals(CalibrationController.Decision.MATCH, settle(controller, 0.0721002f, 327));
    }

    @Test
    public void distinguishesAdjacentAcceptedHalTargetsAtFourDecimalPercentagePrecision() {
        var controller = new CalibrationController(0.07207f);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET,
                settle(controller, 0.072069f, 326));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.072069f, 327));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.0720702f, 327));
        assertEquals(CalibrationController.Decision.MATCH, controller.observe(true, 0.0720702f, 327));
    }

    @Test
    public void reportsHalAboveFirmwareClampAsUnreachable() {
        var controller = new CalibrationController(0.9f);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET, settle(controller, 0.6f, 2600));
        assertEquals(1.0f, controller.windowCandidate(), 0.0f);
        assertEquals(CalibrationController.Decision.UNREACHABLE, settle(controller, 0.6f, 2600));
    }

    @Test
    public void matchesHalWhenDriverReadbackIsUnavailable() {
        var controller = new CalibrationController(0.07207f);
        assertEquals(CalibrationController.Decision.WAIT, settle(controller, 0.07207f, -1));
        assertEquals(CalibrationController.Decision.MATCH, controller.observe(true, 0.07207f, -1));
    }

    @Test
    public void convergesWhenInitialWindowValuesShareAClampedBrightness() {
        var controller = new CalibrationController(0.0721f);
        var result = CalibrationController.Decision.CHANGE_TARGET;
        for (int attempt = 0; attempt < 22 && result == CalibrationController.Decision.CHANGE_TARGET; attempt++) {
            float measured = 0.07f + 0.93f * Math.max(0, controller.windowCandidate() - 0.15f) / 0.85f;
            result = settle(controller, measured, Math.round(4095 * measured));
        }
        assertEquals(CalibrationController.Decision.MATCH, result);
    }

    @Test
    public void distinguishesReportedZeroDbvFromMissingDriverReadback() {
        var controller = new CalibrationController(0.001f);
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.001f, -1));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.001f, 0));
        assertEquals(CalibrationController.Decision.MATCH, controller.observe(true, 0.001f, 0));
    }

    private static CalibrationController.Decision settle(CalibrationController controller, float hal, int dbv) {
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, hal, dbv));
        return controller.observe(true, hal, dbv);
    }
}
