package xyz.cirno.pseudodcdimming.xposed;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HyperOsVersionTest {
    @Test
    public void detectsOs4MinorAndBuildVersions() {
        assertTrue(HyperOsVersion.isOs4("OS4"));
        assertTrue(HyperOsVersion.isOs4("OS4.0"));
        assertTrue(HyperOsVersion.isOs4("OS4.1"));
        assertTrue(HyperOsVersion.isOs4("OS4.10.2.XNBCNXM"));
    }

    @Test
    public void keepsOtherAndUnknownVersionsOutsideTheOs4Pipeline() {
        assertFalse(HyperOsVersion.isOs4(null));
        assertFalse(HyperOsVersion.isOs4(""));
        assertFalse(HyperOsVersion.isOs4("OS3.0"));
        assertFalse(HyperOsVersion.isOs4("OS40.0"));
        assertFalse(HyperOsVersion.isOs4("OS4."));
        assertFalse(HyperOsVersion.isOs4("OS4.unknown"));
        assertFalse(HyperOsVersion.isOs4("OS5.0"));
    }
}
