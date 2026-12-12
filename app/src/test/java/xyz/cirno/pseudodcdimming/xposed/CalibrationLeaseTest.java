package xyz.cirno.pseudodcdimming.xposed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CalibrationLeaseTest {
    @Test
    public void ownerThatRemainsAliveLosesAuthorizationWhenItsLeaseExpires() {
        var lease = new CalibrationLease(1_000);
        assertTrue(lease.isLive(15_999));
        // Brightness hooks must stop applying this override before the watchdog runs.
        assertFalse(lease.isLive(16_000));
        assertFalse(lease.renew(16_000));
        assertFalse(lease.renew(15_998));
        assertEquals(0, lease.expireOrRemaining(20_000));
        assertFalse(lease.renew(2_000));
    }

    @Test
    public void foregroundRenewalKeepsWhiteScreenActiveWithoutReschedulingTheFirstWatchdog() {
        var lease = new CalibrationLease(1_000);
        assertTrue(lease.renew(6_000));
        assertTrue(lease.renew(11_000));
        assertEquals(10_000, lease.expireOrRemaining(16_000));
        assertTrue(lease.isLive(25_999));
        assertEquals(0, lease.expireOrRemaining(26_000));
    }

    @Test
    public void delayedRenewalCannotShortenTheLease() {
        var lease = new CalibrationLease(1_000);
        assertTrue(lease.renew(6_000));
        assertTrue(lease.renew(5_000));
        assertEquals(5_000, lease.expireOrRemaining(16_000));
    }

    @Test
    public void lateOperationFromStoppedOwnerCannotAffectNewLease() {
        var oldLease = new CalibrationLease(1_000);
        oldLease.close();
        var newLease = new CalibrationLease(2_000);
        assertFalse(oldLease.renew(3_000));
        assertEquals(0, oldLease.expireOrRemaining(16_000));
        assertTrue(newLease.isLive(16_000));
    }
}
