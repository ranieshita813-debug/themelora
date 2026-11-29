package com.example.rt.test;

import com.example.rt.SetupState;

import junit.framework.TestCase;

/** Unit tests for SetupState. */
public class SetupStateTest extends TestCase {

    public void testIsReady() {
        assertTrue(SetupState.READY.isReady());
        assertFalse(SetupState.NOT_STARTED.isReady());
        assertFalse(SetupState.DOWNLOADING.isReady());
        assertFalse(SetupState.FAILED.isReady());
    }

    public void testIsTerminalFailure() {
        assertTrue(SetupState.FAILED.isTerminalFailure());
        assertFalse(SetupState.READY.isTerminalFailure());
        assertFalse(SetupState.NOT_STARTED.isTerminalFailure());
    }

    public void testAllStatesAreDistinct() {
        assertNotSame(SetupState.NOT_STARTED, SetupState.DOWNLOADING);
        assertNotSame(SetupState.DOWNLOADING, SetupState.EXTRACTING);
        assertNotSame(SetupState.EXTRACTING, SetupState.VERIFYING);
        assertNotSame(SetupState.VERIFYING, SetupState.READY);
        assertNotSame(SetupState.READY, SetupState.FAILED);
    }

    public void testStateNames() {
        assertEquals("NOT_STARTED", SetupState.NOT_STARTED.name());
        assertEquals("DOWNLOADING", SetupState.DOWNLOADING.name());
        assertEquals("EXTRACTING", SetupState.EXTRACTING.name());
        assertEquals("VERIFYING", SetupState.VERIFYING.name());
        assertEquals("READY", SetupState.READY.name());
        assertEquals("FAILED", SetupState.FAILED.name());
    }
}
