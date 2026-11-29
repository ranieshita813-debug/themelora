package com.example.rt;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Manages setup state for the remote rootfs.
 *
 * <p>State is persisted in {@code filesDir/setup_state.txt} as a two-line
 * file: state name on line 1, version string on line 2.
 */
public final class SetupManager {

    private static final String TAG = "SetupManager";

    private static final String STATE_FILE_NAME = "setup_state.txt";
    private static final String ROOTFS_DIR_NAME = "rootfs";
    private static final String ROOTFS_TMP_DIR_NAME = "rootfs.tmp";
    private static final String TARBALL_FILE_NAME = "rootfs.tar.gz";
    private static final String TARBALL_TMP_FILE_NAME = "rootfs.tar.gz.tmp";

    private final Context context;
    private final File filesDir;

    public SetupManager(Context context) {
        this.context = context;
        this.filesDir = context.getFilesDir();
    }

    /** Returns the files directory used by this app. */
    public File getFilesDir() {
        return filesDir;
    }

    /** Returns the rootfs directory. */
    public File getRootfsDir() {
        return new File(filesDir, ROOTFS_DIR_NAME);
    }

    /** Returns the temporary extraction directory. */
    public File getRootfsTmpDir() {
        return new File(filesDir, ROOTFS_TMP_DIR_NAME);
    }

    /** Returns the tarball file. */
    public File getTarballFile() {
        return new File(filesDir, TARBALL_FILE_NAME);
    }

    /** Returns the temporary tarball file used during download. */
    public File getTarballTmpFile() {
        return new File(filesDir, TARBALL_TMP_FILE_NAME);
    }

    /** Returns the shell_rc.sh path. */
    public File getShellRcFile() {
        return new File(filesDir, "shell_rc.sh");
    }

    /**
     * Reads the persisted setup state.
     *
     * @return the current {@link SetupState}, or {@link SetupState#NOT_STARTED}
     *     if no state file exists.
     */
    public SetupState readState() {
        File f = stateFile();
        if (!f.exists()) {
            return SetupState.NOT_STARTED;
        }
        try {
            java.util.List<String> lines = Files.readAllLines(f.toPath(),
                    StandardCharsets.UTF_8);
            if (lines.isEmpty()) {
                return SetupState.NOT_STARTED;
            }
            String name = lines.get(0).trim();
            try {
                return SetupState.valueOf(name);
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "Unknown state name: " + name);
                return SetupState.NOT_STARTED;
            }
        } catch (IOException e) {
            Log.w(TAG, "Failed to read setup state", e);
            return SetupState.NOT_STARTED;
        }
    }

    /**
     * Reads the persisted rootfs version.
     *
     * @return the version string, or {@code null} if none is stored.
     */
    public String readVersion() {
        File f = stateFile();
        if (!f.exists()) {
            return null;
        }
        try {
            java.util.List<String> lines = Files.readAllLines(f.toPath(),
                    StandardCharsets.UTF_8);
            if (lines.size() >= 2) {
                return lines.get(1).trim();
            }
        } catch (IOException e) {
            Log.w(TAG, "Failed to read setup version", e);
        }
        return null;
    }

    /**
     * Persists the setup state and version.
     */
    public void writeState(SetupState state, String version) {
        File f = stateFile();
        try {
            String content = state.name() + "\n" + (version == null ? "" : version) + "\n";
            Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "Failed to write setup state", e);
        }
    }

    /** Returns true if setup is READY and the stored version matches expected. */
    public boolean isSetupReadyAndCurrent(String expectedVersion) {
        if (readState() != SetupState.READY) {
            return false;
        }
        String stored = readVersion();
        return expectedVersion != null
                && expectedVersion.equals(stored)
                && getRootfsDir().exists()
                && new File(getRootfsDir(), "bin").exists();
    }

    /** Clears all setup state and rootfs files. */
    public void reset() {
        writeState(SetupState.NOT_STARTED, null);
        recursiveDelete(getTarballFile());
        recursiveDelete(getTarballTmpFile());
        recursiveDelete(getRootfsDir());
        recursiveDelete(getRootfsTmpDir());
    }

    /** Returns true if any rootfs tarball temp file exists (for resume). */
    public boolean hasPartialTarball() {
        return getTarballTmpFile().exists() || getTarballFile().exists();
    }

    /** Returns free storage bytes on the filesDir volume. */
    public long getFreeStorageBytes() {
        return filesDir.getFreeSpace();
    }

    /** Returns true if free storage is at least the minimum required. */
    public boolean hasEnoughStorage() {
        return getFreeStorageBytes() >= SetupConstants.MIN_STORAGE_BYTES;
    }

    private File stateFile() {
        return new File(filesDir, STATE_FILE_NAME);
    }

    private void recursiveDelete(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    recursiveDelete(child);
                }
            }
        }
        f.delete();
    }
}
