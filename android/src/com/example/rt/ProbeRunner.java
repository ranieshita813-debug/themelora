package com.example.rt;

import java.io.File;

/**
 * Verifies the extracted rootfs structure.
 *
 * <p>When proot is available (libproot.so bundled in the APK), it runs a probe
 * command inside the rootfs through proot. When proot is not available, it
 * checks that the rootfs directory structure looks valid (has /bin, /usr/bin,
 * etc.). Both approaches mark READY only if the rootfs is usable.
 */
public final class ProbeRunner {

    private ProbeRunner() {}

    /** Verify that the rootfs is usable.
     *
     *  @param rootfsDir Rootfs directory.
     *  @param prootPath Path to the bundled proot binary (libproot.so), or null
     *  if proot is not bundled.
     *  @return true if the probe passes.
     */
    public static boolean runProbe(File rootfsDir, File prootPath) {
        if (prootPath != null && prootPath.exists() && prootPath.canExecute()) {
            return runProotProbe(rootfsDir, prootPath);
        }
        // No proot available: fall back to structural verification.
        return runStructureProbe(rootfsDir);
    }

    /** Run a probe inside the rootfs through proot. */
    private static boolean runProotProbe(File rootfsDir, File prootPath) {
        String[] envp = {
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:"
                        + "/sbin:/bin",
                "HOME=/root",
                "TERM=xterm-256color",
        };

        String[] cmd = {
                prootPath.getAbsolutePath(),
                "-r", rootfsDir.getAbsolutePath(),
                "-0",
                "-b", "/dev",
                "-b", "/proc",
                "-b", "/sys",
                "-w", "/root",
                "/usr/bin/env", "-i",
                "HOME=/root",
                "TERM=xterm-256color",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:"
                        + "/sbin:/bin",
                "/bin/sh", "-c", "true"
        };

        try {
            Process p = Runtime.getRuntime().exec(cmd, envp, null);
            boolean finished = p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** Structural probe: check that key directories exist in the rootfs.
     *  Used when proot is not available. */
    private static boolean runStructureProbe(File rootfsDir) {
        if (rootfsDir == null || !rootfsDir.exists() || !rootfsDir.isDirectory()) {
            return false;
        }
        // Key directories that must exist in a valid rootfs
        String[] requiredDirs = {
                "bin",
                "usr",
                "usr/bin",
                "usr/sbin",
                "lib",
                "etc",
                "var",
        };
        for (String d : requiredDirs) {
            File f = new File(rootfsDir, d);
            if (!f.exists() || !f.isDirectory()) {
                return false;
            }
        }
        // Must have at least one executable in /bin or /usr/bin
        File bin = new File(rootfsDir, "bin");
        File usrBin = new File(rootfsDir, "usr/bin");
        if (bin.listFiles() == null || bin.listFiles().length == 0) {
            if (usrBin.listFiles() == null || usrBin.listFiles().length == 0) {
                return false;
            }
        }
        return true;
    }
}
