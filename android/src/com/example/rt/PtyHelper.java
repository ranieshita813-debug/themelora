package com.example.rt;

import android.os.ParcelFileDescriptor;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Starts an interactive shell inside a real PTY so the WebSocket shell gets a
 * controlling terminal.
 *
 * <p>The native {@code startShell} allocates a PTY, forks, and the child calls
 * {@code setsid()}, acquires the slave as its controlling terminal, and execs
 * the shell. The parent keeps the master fd. That fd is adopted into a
 * {@link ParcelFileDescriptor}, which is the supported way to wrap a raw fd on
 * Android (no reflection on {@code FileDescriptor}).
 */
public final class PtyHelper {

    static {
        System.loadLibrary("malorapty");
    }

    private final ParcelFileDescriptor pfd;
    private final int master;
    private final int pid;
    private final InputStream in;   // shell output -> WebSocket
    private final OutputStream out; // WebSocket keystrokes -> shell stdin
    private volatile boolean closed = false;

    private PtyHelper(ParcelFileDescriptor pfd, int master, int pid,
                      InputStream in, OutputStream out) {
        this.pfd = pfd;
        this.master = master;
        this.pid = pid;
        this.in = in;
        this.out = out;
    }

    /** Packed long: low 32 bits = master fd, high 32 bits = child pid. */
    private static native long startShell(String workdir, String[] envp);

    /**
     * Applies terminal size (rows/cols) to the PTY master via TIOCSWINSZ.
     *
     * @return 0 on success, -1 on failure.
     */
    private static native int setWinsize(int master, int rows, int cols);

    /**
     * Starts the shell in a new PTY with {@code workdir} as its cwd and
     * {@code envp} as its environment.
     *
     * @throws IOException if the PTY could not be allocated.
     */
    public static PtyHelper start(String workdir, String[] envp) throws IOException {
        long packed = startShell(workdir, envp);
        int master = (int) (packed & 0xFFFFFFFFL);
        int pid = (int) (packed >>> 32);
        if (master < 0) {
            throw new IOException("failed to allocate PTY / start shell");
        }
        // Adopt the fd; the ParcelFileDescriptor owns it from here on.
        ParcelFileDescriptor pfd = ParcelFileDescriptor.adoptFd(master);
        FileDescriptor fd = pfd.getFileDescriptor();
        InputStream in = new FileInputStream(fd);
        OutputStream out = new FileOutputStream(fd);
        return new PtyHelper(pfd, master, pid, in, out);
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

    /** Kill the shell's process group and release the master fd. Idempotent. */
    public void destroy() {
        if (closed) {
            return;
        }
        closed = true;
        if (pid > 0) {
            try {
                // The child is a session leader; signal its whole process group.
                android.system.Os.kill(-pid, 9); // SIGKILL
            } catch (Throwable ignored) {
                // Closing the master below also makes the child get EIO and exit.
            }
        }
        // The streams do not own the fd separately: closing them closes the
        // fd once, and the ParcelFileDescriptor close is then a no-op.
        try {
            in.close();
        } catch (IOException ignored) {
        }
        try {
            out.close();
        } catch (IOException ignored) {
        }
        try {
            pfd.close();
        } catch (IOException ignored) {
        }
    }
}
