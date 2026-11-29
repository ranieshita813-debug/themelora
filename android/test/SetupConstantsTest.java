package com.example.rt.test;

import com.example.rt.SetupConstants;

import junit.framework.TestCase;

/** Unit tests for SetupConstants. */
public class SetupConstantsTest extends TestCase {

    public void testRootfsUrlIsHttps() {
        assertTrue(SetupConstants.ROOTFS_URL.startsWith("https://"));
    }

    public void testRootfsUrlContainsArm64() {
        assertTrue(SetupConstants.ROOTFS_URL.contains("arm64"));
    }

    public void testSha256Is64HexChars() {
        String sha = SetupConstants.ROOTFS_SHA256;
        assertEquals(64, sha.length());
        for (int i = 0; i < sha.length(); i++) {
            char c = sha.charAt(i);
            assertTrue("Not a hex char at " + i + ": " + c,
                    (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'));
        }
    }

    public void testVersionIsNonEmpty() {
        assertTrue(SetupConstants.ROOTFS_VERSION.length() > 0);
    }

    public void testMinStorageIsPositive() {
        assertTrue(SetupConstants.MIN_STORAGE_BYTES > 0);
    }

    public void testDefaultTimeoutIsReasonable() {
        assertTrue(SetupConstants.DEFAULT_CMD_TIMEOUT_SECONDS > 0);
        assertTrue(SetupConstants.DEFAULT_CMD_TIMEOUT_SECONDS
                <= SetupConstants.MAX_CMD_TIMEOUT_SECONDS);
    }
}
