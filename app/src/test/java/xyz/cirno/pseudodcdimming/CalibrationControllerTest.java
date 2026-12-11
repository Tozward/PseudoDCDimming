package xyz.cirno.pseudodcdimming;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CalibrationControllerTest {
    @Test
    public void usesTheNativeTargetOnTheFirstPass() {
        float target = 0.07207f;
        var controller = new CalibrationController(target);
        assertEquals(target, controller.candidate(), 0.0f);
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, target, 327, 1));
        assertEquals(CalibrationController.Decision.MATCH, controller.observe(true, target, 327, 1));
        assertEquals(target, controller.candidate(), 0.0f);
    }

    @Test
    public void matchesOnlyAfterTheHalTargetAndDbvHaveSettled() {
        var controller = new CalibrationController(0.07207f);
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.06f, 270, -1));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.07207f, 326, -1));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.07207f, 327, -1));
        assertEquals(CalibrationController.Decision.MATCH, controller.observe(true, 0.07207f, 327, -1));
    }

    @Test
    public void convergesOnAcceptedHalUsingTheHyperOsWindowReadback() {
        float requestedHal = 0.0721f;
        var controller = new CalibrationController(requestedHal);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET,
                settle(controller, 0.036442406f, 167));
        float proportionalWindow = controller.candidate();
        assertEquals(0.1426f, proportionalWindow, 0.001f);

        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.067f, 313, -1));
        assertEquals(CalibrationController.Decision.CHANGE_TARGET, settle(controller, 0.069f, 313));
        assertTrue(controller.candidate() > proportionalWindow);
        assertTrue(controller.candidate() < 0.17f);
        assertEquals(CalibrationController.Decision.MATCH, settle(controller, 0.0721002f, 327));
    }

    @Test
    public void distinguishesAdjacentAcceptedHalTargetsAtFourDecimalPercentagePrecision() {
        var controller = new CalibrationController(0.07207f);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET,
                settle(controller, 0.072069f, 326));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.072069f, 327, -1));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.0720702f, 327, -1));
        assertEquals(CalibrationController.Decision.MATCH, controller.observe(true, 0.0720702f, 327, -1));
    }

    @Test
    public void reportsHalAboveFirmwareClampAsUnreachable() {
        var controller = new CalibrationController(0.9f);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET, settle(controller, 0.6f, 2600));
        assertEquals(1.0f, controller.candidate(), 0.0f);
        assertEquals(CalibrationController.Decision.UNREACHABLE, settle(controller, 0.6f, 2600));
    }

    @Test
    public void matchesHalWhenDriverReadbackIsUnavailable() {
        var controller = new CalibrationController(0.07207f);
        assertEquals(CalibrationController.Decision.WAIT, settle(controller, 0.07207f, -1));
        assertEquals(CalibrationController.Decision.MATCH, controller.observe(true, 0.07207f, -1, -1));
    }

    @Test
    public void convergesWhenInitialWindowValuesShareAClampedBrightness() {
        var controller = new CalibrationController(0.0721f);
        var result = CalibrationController.Decision.CHANGE_TARGET;
        for (int attempt = 0; attempt < 22 && result == CalibrationController.Decision.CHANGE_TARGET; attempt++) {
            float measured = 0.07f + 0.93f * Math.max(0, controller.candidate() - 0.15f) / 0.85f;
            result = settle(controller, measured, Math.round(4095 * measured));
        }
        assertEquals(CalibrationController.Decision.MATCH, result);
    }

    @Test
    public void distinguishesReportedZeroDbvFromMissingDriverReadback() {
        var controller = new CalibrationController(0.001f);
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.001f, -1, -1));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.001f, 0, -1));
        assertEquals(CalibrationController.Decision.MATCH, controller.observe(true, 0.001f, 0, -1));
    }

    @Test
    public void ignoresOlderPublicationWhenTheTargetSeemsStable() {
        var controller = new CalibrationController(0.07207f);
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.04f, 170, 3));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.07207f, 327, 2));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.07207f, 327, 4));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.07207f, 327, 3));
        assertEquals(CalibrationController.Decision.MATCH, controller.observe(true, 0.07207f, 327, 4));
    }

    @Test
    public void confirmsClosestOnFreshReadbackAfterCrossingQuantizedBracket() {
        var controller = new CalibrationController(0.5f);
        long sequence = approachQuantizedBracket(controller);
        assertEquals(0.5f, controller.candidate(), 0.0f);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET,
                settle(controller, 0.507f, 2057, ++sequence));
        assertTrue(controller.candidate() < 0.5f);

        for (int i = 0; i < 3; i++) {
            assertEquals(CalibrationController.Decision.WAIT,
                    controller.observe(true, 0.498f, 2041, sequence));
        }
        assertEquals(CalibrationController.Decision.CLOSEST,
                settle(controller, 0.498f, 2041, ++sequence));
    }

    @Test
    public void doesNotAcceptClosestWhenTheExpectedDbvIsNotConfirmed() {
        var controller = new CalibrationController(0.5f);
        long sequence = approachQuantizedBracket(controller);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET,
                settle(controller, 0.507f, 2057, ++sequence));
        assertEquals(CalibrationController.Decision.WAIT,
                settle(controller, 0.498f, 2042, ++sequence));
        assertEquals(CalibrationController.Decision.CLOSEST,
                settle(controller, 0.498f, 2041, ++sequence));
    }

    private static long approachQuantizedBracket(CalibrationController controller) {
        for (long sequence = 1; sequence <= 24; sequence++) {
            boolean upper = controller.candidate() >= 0.5f;
            assertEquals(CalibrationController.Decision.CHANGE_TARGET, settle(controller,
                    upper ? 0.507f : 0.498f, upper ? 2057 : 2041, sequence));
            if (!upper && controller.candidate() == 0.5f) return sequence;
        }
        throw new AssertionError("Did not select the opposite side for quantization confirmation");
    }

    private static CalibrationController.Decision settle(CalibrationController controller, float hal, int dbv) {
        return settle(controller, hal, dbv, -1);
    }

    private static CalibrationController.Decision settle(
            CalibrationController controller, float hal, int dbv, long sequence) {
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, hal, dbv, sequence));
        return controller.observe(true, hal, dbv, sequence);
    }
}
