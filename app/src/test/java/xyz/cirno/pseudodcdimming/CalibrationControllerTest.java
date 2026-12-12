package xyz.cirno.pseudodcdimming;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CalibrationControllerTest {
    private static final float TARGET = 0.072070f;
    private static final CalibrationController.Decision WAIT = CalibrationController.Decision.WAIT;
    private static final CalibrationController.Decision CHANGE_TARGET = CalibrationController.Decision.CHANGE_TARGET;
    private static final CalibrationController.Decision MATCH = CalibrationController.Decision.MATCH;
    private static final CalibrationController.Decision CLOSEST = CalibrationController.Decision.CLOSEST;

    @Test
    public void usesTheNativeTargetOnTheFirstPass() {
        var controller = new CalibrationController(TARGET);
        assertEquals(TARGET, controller.candidate(), 0.0f);
        assertEquals(MATCH, settle(controller, TARGET, 327, 1, 1));
        assertEquals(TARGET, controller.candidate(), 0.0f);
    }

    @Test
    public void matchesOnlyAfterTheHalTargetAndDbvHaveSettled() {
        var controller = new CalibrationController(TARGET);
        assertEquals(WAIT, controller.observe(true, 0.06f, 270, 5, 1));
        assertEquals(WAIT, controller.observe(true, TARGET, 326, 6, 1));
        assertEquals(WAIT, controller.observe(true, TARGET, 327, 7, 1));
        assertEquals(MATCH, controller.observe(true, TARGET, 327, 7, 1));
    }

    @Test
    public void readsADistantClampWithoutSendingABrighterProbe() {
        var controller = new CalibrationController(0.9f);
        assertEquals(CLOSEST, settle(controller, 0.6f, 2600, 1, 1));
        assertEquals(0.9f, controller.candidate(), 0.0f);
    }

    @Test
    public void searchesOnlyOnceAndReturnsToTheOriginalOnAStablePlateau() {
        var controller = new CalibrationController(TARGET);
        assertEquals(CHANGE_TARGET, settle(controller, 0.072069f, 326, 1, 1));
        assertTrue(controller.candidate() > TARGET);
        assertTrue(CalibrationTarget.permitsProbe(TARGET, controller.candidate()));
        assertEquals(WAIT, settle(controller, 0.072069f, 326, 1, 1));
        assertEquals(CHANGE_TARGET, controller.observe(true, 0.072069f, 326, 1, 1));
        assertEquals(TARGET, controller.candidate(), 0.0f);
        assertEquals(CLOSEST, settle(controller, 0.072069f, 326, 2, 1));
    }

    @Test
    public void acceptsAnExactMeasurementFromTheNeighbor() {
        var controller = new CalibrationController(TARGET);
        assertEquals(CHANGE_TARGET, settle(controller, 0.072069f, 326, 1, 1));
        assertEquals(MATCH, settle(controller, TARGET, 327, 2, 1));
    }

    @Test
    public void doesNotAcceptLateProbeReadsDuringRestoration() {
        var controller = new CalibrationController(TARGET);
        assertEquals(CHANGE_TARGET, settle(controller, 0.072069f, 326, 1, 1));
        assertEquals(CHANGE_TARGET, settle(controller, 0.072074f, 328, 2, 1));
        assertEquals(TARGET, controller.candidate(), 0.0f);
        assertEquals(WAIT, settle(controller, 0.072074f, 328, 2, 1));
        assertEquals(WAIT, controller.observe(true, 0.072074f, 328, 2, 1));
        assertEquals(CLOSEST, settle(controller, 0.072069f, 326, 3, 1));
    }

    @Test
    public void doesNotMixStableSamplesAcrossContentChangesOrUnavailableSamples() {
        var controller = new CalibrationController(TARGET);
        assertEquals(WAIT, controller.observe(true, TARGET, 327, 1, 1));
        assertEquals(WAIT, controller.observe(false, Float.NaN, -1, -1, 1));
        assertEquals(WAIT, controller.observe(true, TARGET, 327, 1, 1));
        assertEquals(WAIT, controller.observe(true, TARGET, 327, 2, 2));
        assertEquals(MATCH, controller.observe(true, TARGET, 327, 2, 2));
    }

    @Test
    public void discardsObsoleteProbeComparisonOnNewContent() {
        var controller = new CalibrationController(TARGET);
        assertEquals(CHANGE_TARGET, settle(controller, 0.072069f, 326, 1, 1));
        assertEquals(WAIT, controller.observe(false, Float.NaN, -1, -1, 2));
        assertEquals(CLOSEST, settle(controller, 0.072075f, 328, 2, 3));
        assertTrue(CalibrationTarget.permitsProbe(TARGET, controller.candidate()));
    }

    @Test
    public void matchesHalWhenDriverReadbackIsUnavailable() {
        var controller = new CalibrationController(TARGET);
        assertEquals(WAIT, settle(controller, TARGET, -1, 1, 1));
        assertEquals(MATCH, controller.observe(true, TARGET, -1, 1, 1));
    }

    @Test
    public void distinguishesReportedZeroDbvFromMissingDriverReadback() {
        var controller = new CalibrationController(0.001f);
        assertEquals(WAIT, controller.observe(true, 0.001f, -1, 1, 1));
        assertEquals(WAIT, controller.observe(true, 0.001f, 0, 1, 1));
        assertEquals(MATCH, controller.observe(true, 0.001f, 0, 1, 1));
    }

    @Test
    public void ignoresOlderPublicationsWhenTheTargetSeemsStable() {
        var controller = new CalibrationController(TARGET);
        assertEquals(WAIT, controller.observe(true, 0.04f, 170, 3, 1));
        assertEquals(WAIT, controller.observe(true, TARGET, 327, 2, 1));
        assertEquals(WAIT, controller.observe(true, TARGET, 327, 4, 1));
        assertEquals(WAIT, controller.observe(true, TARGET, 327, 3, 1));
        assertEquals(MATCH, controller.observe(true, TARGET, 327, 4, 1));
    }

    @Test
    public void serverRejectsWideAndInvalidProbes() {
        assertTrue(CalibrationTarget.permitsProbe(TARGET, 0.072071f));
        assertFalse(CalibrationTarget.permitsProbe(TARGET, 0.536f));
        assertFalse(CalibrationTarget.permitsProbe(TARGET, Float.NaN));
        assertFalse(CalibrationTarget.permitsProbe(TARGET, 0.0f));
        assertFalse(CalibrationTarget.permitsProbe(1.0f, Math.nextUp(1.0f)));
    }

    private static CalibrationController.Decision settle(CalibrationController controller,
            float hal, int dbv, long sequence, long contentSequence) {
        assertEquals(WAIT, controller.observe(true, hal, dbv, sequence, contentSequence));
        return controller.observe(true, hal, dbv, sequence, contentSequence);
    }
}
