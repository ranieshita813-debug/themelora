package com.example.rt;

/**
 * Setup state for the remote rootfs.
 *
 * <p>States:
 *   NOT_STARTED   - Setup has never been attempted.
 *   DOWNLOADING   - Tarball download in progress.
 *   EXTRACTING    - Tarball extraction in progress.
 *   VERIFYING     - Post-extraction probe in progress.
 *   READY         - Rootfs is verified and usable.
 *   FAILED        - Setup failed; last error stored separately.
 */
public enum SetupState {
    NOT_STARTED,
    DOWNLOADING,
    EXTRACTING,
    VERIFYING,
    READY,
    FAILED;

    /** Returns true if the state is a terminal failure state. */
    public boolean isTerminalFailure() {
        return this == FAILED;
    }

    /** Returns true if setup is complete and usable. */
    public boolean isReady() {
        return this == READY;
    }
}
