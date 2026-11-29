package com.example.rt;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;

/**
 * Starts an interactive shell inside a real PTY so the WebSocket shell gets a
 * controlling terminal (fixes "can't find tty fd" and the lack of any input).
 *
 * The native {@code startShell} allocates a PTY, forks, and the child calls
 * {@code setsid()}, acquires the slave as its controlling terminal, and execs
 * {@code /system/bin/sh -i}. The parent keeps the master fd; Java wraps it in
 * {@link FileInputStream}/{@link FileOutputStream} to shuttle bytes to/from the
 * WebSocket. {@link #destroy()} closes the master and signals the child.
 */
public final class PtyHelper {

    static {
        System.loadLibrary("malorapty");
    }

    private final int master;
    private final int pid;
    private final InputStream in;   // shell output -> WebSocket
    private final OutputStream out; // WebSocket keystrokes -> shell stdin
    private volatile boolean closed = false;

    private PtyHelper(int master, int pid, InputStream in, OutputStream out) {
        this.master = master;
        this.pid = pid;
        this.in = in;
        this.out = out;
    }

    /**
     * Packed long: low 32 bits = master fd, high 32 bits = child pid.
     */
    private static native long startShell(String workdir, String[] envp);

    /**
     * Apply terminal size (rows/cols) to the PTY master via TIOCSWINSZ.
     *
     * @return 0 on success, -1 on failure.
     */
    private static native int setWinsize(int master, int rows, int cols);

    /**
     * Start {@code /system/bin/sh -i} in a new PTY with {@code workdir} as its cwd
     * and {@code envp} as its environment.
     *
     * @throws IOException if the PTY could not be allocated or streams could not be made.
     */
    public static PtyHelper start(String workdir, String[] envp) throws IOException {
        long packed = startShell(workdir, envp);
        int master = (int) (packed & 0xFFFFFFFFL);
        int pid = (int) (packed >>> 32);
        if (master < 0) {
            throw new IOException("failed to allocate PTY / start shell");
        }
        FileDescriptor fd = new FileDescriptor();
        try {
            Field fld = FileDescriptor.class.getDeclaredField("fd");
            fld.setAccessible(true);
            fld.setInt(fd, master);
        } catch (ReflectiveOperationException e) {
            closeNumericFd(master);
            throw new IOException("cannot wrap master fd", e);
        }
        InputStream in = new FileInputStream(fd);
        OutputStream out = new FileOutputStream(fd);
        return new PtyHelper(master, pid, in, out);
    }

    /** Bytes arriving from the shell (written to the WebSocket). */
    public InputStream getInputStream() {
        return in;
    }

    /** Bytes to send to the shell (read from WebSocket frames). */
    public OutputStream getOutputStream() {
        return out;
    }

    public int getMaster() {
        return master;
    }

    public int getPid() {
        return pid;
    }

    /** Apply terminal size (rows/cols) to the PTY via TIOCSWINSZ. */
    public boolean setWinsize(int rows, int cols) {
        return setWinsize(master, rows, cols) == 0;
    }

    /** Close the master fd and terminate the shell process group. */
    public void destroy() {
        if (closed) return;
        closed = true;
        try {
            if (pid > 0) {
                // Child is a session leader; signal its whole process group.
                try {
                    android.system.Os.kill(-pid, 9); // SIGKILL
                } catch (Throwable ignored) {
                    // Fall back: closing the master gives the child EIO and it exits.
                }
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
            try {
                out.close();
            } catch (IOException ignored) {
            }
            closeNumericFd(master);
        }
    }

    /** Close a raw numeric fd by wrapping it in a fresh FileDescriptor. */
    private static void closeNumericFd(int fd) {
        try {
            FileDescriptor fdObj = new FileDescriptor();
            Field fld = FileDescriptor.class.getDeclaredField("fd");
            fld.setAccessible(true);
            fld.setInt(fdObj, fd);
            new FileInputStream(fdObj).close();
        } catch (Throwable ignored) {
        }
    }
}
