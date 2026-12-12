package xyz.cirno.pseudodcdimming.xposed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BacklightSubmissionTest {
    @Test
    public void rejectedBacklightDoesNotClearTheCurrentGain() {
        var submission = new BacklightSubmission<String>();
        var display = new FakeDisplay();
        submission.begin("main");
        submission.observe("main", display.setBacklight(5.0f, false));
        var result = submission.end();
        if (result.permitsGainCommit()) display.gain = 1.0f;

        assertEquals(BacklightSubmission.Result.REJECTED_BY_PROXY, result);
        assertEquals(9.10f, display.brightness, 0);
        assertEquals(0.5f, display.gain, 0);
    }

    @Test
    public void nestedAndOtherDisplayCallbacksCannotConfirmOuterSetter() {
        var submission = new BacklightSubmission<String>();
        submission.begin("main");
        submission.observe("external", true);
        submission.begin("main");
        submission.observe("main", true);
        assertEquals(BacklightSubmission.Result.UNOBSERVED, submission.end());
        var result = submission.end();
        assertEquals(BacklightSubmission.Result.UNOBSERVED, result);
        assertTrue(result.permitsGainCommit());
    }

    @Test
    public void rejectionTakesPriorityAndNextSetterStartsUnobserved() {
        var submission = new BacklightSubmission<String>();
        submission.begin("main");
        submission.observe("main", true);
        submission.observe("main", false);
        submission.observe("main", true);
        assertFalse(submission.end().permitsGainCommit());

        submission.begin("main");
        submission.observe("main", true);
        assertEquals(BacklightSubmission.Result.ACCEPTED_BY_PROXY, submission.end());
        submission.begin("main");
        assertEquals(BacklightSubmission.Result.UNOBSERVED, submission.end());
    }

    private static final class FakeDisplay {
        float brightness = 9.10f;
        float gain = 0.5f;

        boolean setBacklight(float next, boolean accepted) {
            if (accepted) brightness = next;
            return accepted;
        }
    }
}
