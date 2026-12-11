package xyz.cirno.pseudodcdimming;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CalibrationControllerTest {
    @Test
    public void recordsOnlyAfterTheHalTargetAndDbvHaveSettled() {
        var controller = new CalibrationController(0.07207f, -1);
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.06f, 270, 4095));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.07207f, 326, 4095));
        assertEquals(CalibrationController.Decision.WAIT, controller.observe(true, 0.07207f, 327, 4095));
        assertEquals(CalibrationController.Decision.MATCH, controller.observe(true, 0.07207f, 327, 4095));
    }

    @Test
    public void searchesWithMeasuredDbvAndAcceptsOnlyAnExactMatch() {
        var controller = new CalibrationController(0.1f, 327);
        assertEquals(CalibrationController.Decision.CHANGE_TARGET, settle(controller, 322));
        float higher = controller.targetHal();
        assertTrue(higher > 0.1f);

        assertEquals(CalibrationController.Decision.CHANGE_TARGET, settle(controller, 1100));
        assertTrue(controller.targetHal() > 0.1f);
        assertTrue(controller.targetHal() < higher);
        assertEquals(CalibrationController.Decision.MATCH, settle(controller, 327));
    }

    @Test
    public void doesNotPersistApproximateDbvWhenTheDriverSkipsTheTarget() {
        var controller = new CalibrationController(0.1f, 327);
        CalibrationController.Decision decision = CalibrationController.Decision.CHANGE_TARGET;
        for (int attempt = 0; attempt < 16 && decision == CalibrationController.Decision.CHANGE_TARGET;
                attempt++) {
            decision = settle(controller, controller.targetHal() < 0.1f ? 326 : 328);
        }
        assertEquals(CalibrationController.Decision.UNREACHABLE, decision);
    }

    @Test
    public void allowsFloatOnlyVisualTestWithoutDriverReadback() {
        var controller = new CalibrationController(0.07207f, -1);
        assertEquals(CalibrationController.Decision.WAIT, settle(controller, -1));
        assertEquals(CalibrationController.Decision.MATCH_WITHOUT_DBV,
                controller.observe(true, controller.targetHal(), -1, -1));
        assertFalse(controller.sawDriverLevel());
    }

    @Test
    public void requiresDriverReadbackForDbvTarget() {
        var controller = new CalibrationController(0.07207f, 327);
        assertEquals(CalibrationController.Decision.WAIT, settle(controller, -1));
        assertEquals(CalibrationController.Decision.DRIVER_UNAVAILABLE,
                controller.observe(true, controller.targetHal(), -1, -1));
    }

    @Test
    public void refusesDbvAboveReportedMaximum() {
        var controller = new CalibrationController(1.0f, 4096);
        assertEquals(CalibrationController.Decision.OUT_OF_RANGE,
                controller.observe(true, controller.targetHal(), 4095, 4095));
    }

    private static CalibrationController.Decision settle(CalibrationController controller, int dbv) {
        int max = dbv < 0 ? -1 : 4095;
        assertEquals(CalibrationController.Decision.WAIT,
                controller.observe(true, controller.targetHal(), dbv, max));
        return controller.observe(true, controller.targetHal(), dbv, max);
    }
}
