package com.example.rt;

import android.content.Context;

import java.io.File;
import java.io.IOException;

/**
 * Runs verification probes inside the rootfs through proot.
 */
public final class ProbeRunner {

    private ProbeRunner() {}

    /**
     * Runs a probe command inside the rootfs through proot to verify the
     * environment is functional.
     *
     * @param context   Android context.
     * @param rootfsDir Rootfs directory.
     * @param prootPath Path to the bundled proot binary (libproot.so).
     * @return true if the probe exits 0.
     */
    public static boolean runProbe(Context context, File rootfsDir,
                                   File prootPath) {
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
}
