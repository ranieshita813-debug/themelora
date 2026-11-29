package com.example.rt;

/**
 * Constants for the remote rootfs setup.
 *
 * <p>The rootfs URL and SHA-256 must match an actual Ubuntu Base (or Debian)
 * arm64 tarball. Replace the placeholder values with real ones before
 * building for production.
 */
public final class SetupConstants {

    /** Ubuntu Base 24.04 arm64 rootfs tarball URL. */
    public static final String ROOTFS_URL =
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/"
                    + "ubuntu-base-24.04-base-arm64.tar.gz";

    /** Expected SHA-256 of the tarball. Replace with the real hash. */
    public static final String ROOTFS_SHA256 =
            "0000000000000000000000000000000000000000000000000000000000000000";

    /** Expected rootfs version string. */
    public static final String ROOTFS_VERSION = "24.04";

    /** Minimum free storage required before download (1.5 GiB). */
    public static final long MIN_STORAGE_BYTES = 1500L * 1024 * 1024;

    /** HTTP download timeout in milliseconds. */
    public static final int DOWNLOAD_TIMEOUT_MS = 30_000;

    /** Maximum number of download retry attempts. */
    public static final int MAX_DOWNLOAD_RETRIES = 3;

    /** Initial backoff delay between retries in milliseconds. */
    public static final int DOWNLOAD_RETRY_BACKOFF_MS = 5_000;

    /** Default timeout for /cmd in seconds. */
    public static final int DEFAULT_CMD_TIMEOUT_SECONDS = 30;

    /** Maximum allowed /cmd timeout in seconds (10 minutes). */
    public static final int MAX_CMD_TIMEOUT_SECONDS = 600;

    private SetupConstants() {}
}
