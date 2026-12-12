package xyz.cirno.pseudodcdimming.xposed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import org.junit.Test;

import xyz.cirno.pseudodcdimming.BacklightRequest;

public class NativeSdrPolicyTest {
    private static final BacklightOverridePreferenceLocal PREF =
            new BacklightOverridePreferenceLocal(true, 0.091f, 91.95f, false);
    private static final BacklightRequest BELOW = new BacklightRequest(0.082544f, 83.51f, 0.082544f, 83.51f);
    private static final BacklightRequest AT_FLOOR = new BacklightRequest(0.091f, 91.95f, 0.091f, 91.95f);
    private static final HdrContent UNKNOWN = HdrContent.initial(true);
    private static final HdrContent SDR = UNKNOWN.observe(HdrContent.Source.DISPLAY, 0);
    private final NativeSdrPolicy.Privacy privacy = new NativeSdrPolicy.Privacy();
    private final NativeSdrPolicy policy = new NativeSdrPolicy(privacy);

    @Test
    public void requiresNeutralPrivacyConfirmedSdrAndAcceptedStockBaseline() {
        policy.observeStock(AT_FLOOR, PREF, SDR, BacklightSubmission.Result.ACCEPTED_BY_PROXY);
        assertSame(BELOW, policy.adjust(BELOW, PREF, SDR, true).overrideRequest);

        privacy.currentNeutral = privacy.targetNeutral = true;
        policy.observeStock(AT_FLOOR, PREF, UNKNOWN, BacklightSubmission.Result.ACCEPTED_BY_PROXY);
        policy.observeStock(AT_FLOOR, PREF, SDR, BacklightSubmission.Result.UNOBSERVED);
        policy.observeStock(BELOW, PREF, SDR, BacklightSubmission.Result.ACCEPTED_BY_PROXY);
        assertSame(BELOW, policy.adjust(BELOW, PREF, SDR, true).overrideRequest);

        arm();
        var result = policy.adjust(BELOW, PREF, SDR, true);
        assertEquals(BELOW.sdrBacklightLevel, result.overrideRequest.sdrBacklightLevel, 0f);
        assertEquals(BELOW.sdrBacklightNits, result.overrideRequest.sdrBacklightNits, 0f);
        assertEquals(AT_FLOOR.backlightLevel, result.overrideRequest.backlightLevel, 0f);
        assertEquals(AT_FLOOR.backlightNits, result.overrideRequest.backlightNits, 0f);
        assertEquals(BELOW.sdrBacklightNits / AT_FLOOR.backlightNits, result.gain, 0f);
        assertEquals(1f, result.transformGain(), 0f);
    }

    @Test
    public void bypassesHdrPrivacySplitChannelsUnavailableDisplayAndDeeperTargets() {
        arm();
        var hdr = SDR.observe(HdrContent.Source.HBM, 1);
        assertSame(BELOW, policy.adjust(BELOW, PREF, hdr, true).overrideRequest);
        assertSame(BELOW, policy.adjust(BELOW, PREF, SDR, false).overrideRequest);

        var split = new BacklightRequest(0.07f, 71f, 0.085f, 86f);
        var deep = new BacklightRequest(0.06f, 61f, 0.06f, 61f);
        assertSame(split, policy.adjust(split, PREF, SDR, true).overrideRequest);
        assertSame(deep, policy.adjust(deep, PREF, SDR, true).overrideRequest);

        privacy.targetNeutral = false;
        assertSame(BELOW, policy.adjust(BELOW, PREF, SDR, true).overrideRequest);
    }

    @Test
    public void rejectionPreventsRearmingForTheDisplayAttachment() {
        arm();
        policy.reject();
        arm();
        assertSame(BELOW, policy.adjust(BELOW, PREF, SDR, true).overrideRequest);
    }

    @Test
    public void acceptsTheAdjacentFloatRepresentationOfNinePointOnePercent() {
        privacy.currentNeutral = privacy.targetNeutral = true;
        float level = 9.1f / 100.0f;
        var floor = new BacklightOverridePreferenceLocal(true, level, 91.95f, false);
        var atFloor = new BacklightRequest(level, 91.95f, level, 91.95f);
        policy.observeStock(atFloor, floor, SDR, BacklightSubmission.Result.ACCEPTED_BY_PROXY);
        assertEquals(level, policy.adjust(BELOW, floor, SDR, true).overrideRequest.backlightLevel, 0f);
    }

    private void arm() {
        privacy.currentNeutral = privacy.targetNeutral = true;
        policy.observeStock(AT_FLOOR, PREF, SDR, BacklightSubmission.Result.ACCEPTED_BY_PROXY);
    }
}
