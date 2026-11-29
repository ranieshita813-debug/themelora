package com.example.rt;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Downloads the rootfs tarball with resume, retry, and progress reporting.
 *
 * <p>Supports HTTP Range requests for resumable downloads. Falls back to a
 * full restart if the server does not support ranges.
 */
public final class DownloadTask {

    public interface Listener {
        void onProgress(long downloaded, long total, int percent);
        void onStage(String stage);
        void onSuccess(File tarball);
        void onFailure(String message);
    }

    private final Context context;
    private final String url;
    private final String expectedSha256;
    private final File dest;
    private final File tmpFile;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean cancelled;
    private int lastPercent = 0;

    public DownloadTask(Context context, String url, String expectedSha256,
                        File dest, File tmpFile, Listener listener) {
        this.context = context;
        this.url = url;
        this.expectedSha256 = expectedSha256;
        this.dest = dest;
        this.tmpFile = tmpFile;
        this.listener = listener;
    }

    public void cancel() {
        cancelled = true;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    /**
     * Checks whether the device has any network connection.
     */
    public static boolean isNetworkAvailable(Context context) {
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return false;
        }
        android.net.Network net = cm.getActiveNetwork();
        if (net == null) {
            return false;
        }
        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
        return caps != null
                && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
    }

    /**
     * Checks whether only Wi-Fi is available (cellular is not).
     */
    public static boolean isWifiOnly(Context context) {
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return true;
        }
        android.net.Network net = cm.getActiveNetwork();
        if (net == null) {
            return false;
        }
        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
        return caps != null
                && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
    }

    /**
     * Runs the download on the calling thread (caller should use a background
     * thread or service).
     */
    public void run() throws IOException {
        if (cancelled) {
            return;
        }

        // Check network first
        if (!isNetworkAvailable(context)) {
            listener.onFailure("No network connection available");
            return;
        }

        long existing = 0;
        boolean supportsRanges = false;

        if (tmpFile.exists()) {
            existing = tmpFile.length();
            // Probe the server for range support and total size
            long remoteSize = remoteContentLength();
            if (remoteSize > 0 && remoteSize >= existing) {
                supportsRanges = true;
            } else {
                // Cannot resume; restart from zero
                existing = 0;
                tmpFile.delete();
            }
        }

        long remoteSize = remoteContentLength();
        if (remoteSize <= 0) {
            // Unknown size; proceed without progress percentage
            remoteSize = -1;
        }

        listener.onStage("Downloading");
        // A complete partial file would get HTTP 416 on a Range request; skip straight
        // to verification in that case.
        if (!(remoteSize > 0 && existing == remoteSize)) {
            downloadChunk(existing, supportsRanges, remoteSize);
        }

        if (cancelled) {
            return;
        }

        // Verify SHA-256
        listener.onStage("Verifying");
        String actual = Sha256.of(tmpFile);
        if (!expectedSha256.equalsIgnoreCase(actual)) {
            tmpFile.delete();
            listener.onFailure("Checksum mismatch: expected " + expectedSha256
                    + ", got " + actual);
            return;
        }

        // Rename tmp to final
        if (!tmpFile.renameTo(dest)) {
            // Fallback: copy then delete
            Files.copy(tmpFile.toPath(), dest.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            tmpFile.delete();
        }

        listener.onSuccess(dest);
    }

    private long remoteContentLength() throws IOException {
        // Try HEAD first (lighter), fall back to GET if needed
        long size = headContentLength();
        if (size > 0) {
            return size;
        }
        return getContentLength();
    }

    private long headContentLength() throws IOException {
        URL u = new URL(url);
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("HEAD");
        conn.setConnectTimeout(SetupConstants.DOWNLOAD_TIMEOUT_MS);
        conn.setReadTimeout(SetupConstants.DOWNLOAD_TIMEOUT_MS);
        try {
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307) {
                String loc = conn.getHeaderField("Location");
                if (loc != null) {
                    URL redirect = new URL(u, loc);
                    conn = (HttpURLConnection) redirect.openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestMethod("HEAD");
                    conn.setConnectTimeout(SetupConstants.DOWNLOAD_TIMEOUT_MS);
                    conn.setReadTimeout(SetupConstants.DOWNLOAD_TIMEOUT_MS);
                    code = conn.getResponseCode();
                }
            }
            if (code == HttpURLConnection.HTTP_OK) {
                return conn.getContentLengthLong();
            }
        } finally {
            conn.disconnect();
        }
        return -1;
    }

    private long getContentLength() throws IOException {
        URL u = new URL(url);
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(SetupConstants.DOWNLOAD_TIMEOUT_MS);
        conn.setReadTimeout(SetupConstants.DOWNLOAD_TIMEOUT_MS);
        try {
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307) {
                String loc = conn.getHeaderField("Location");
                if (loc != null) {
                    URL redirect = new URL(u, loc);
                    conn = (HttpURLConnection) redirect.openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestMethod("GET");
                    conn.setConnectTimeout(SetupConstants.DOWNLOAD_TIMEOUT_MS);
                    conn.setReadTimeout(SetupConstants.DOWNLOAD_TIMEOUT_MS);
                    code = conn.getResponseCode();
                }
            }
            if (code == HttpURLConnection.HTTP_OK
                    || code == HttpURLConnection.HTTP_PARTIAL) {
                return conn.getContentLengthLong();
            }
        } finally {
            conn.disconnect();
        }
        return -1;
    }

    private void downloadChunk(long startPos, boolean supportsRanges, long remoteSize)
            throws IOException {
        int attempt = 0;
        long lastPercent = -1;

        while (attempt < SetupConstants.MAX_DOWNLOAD_RETRIES && !cancelled) {
            attempt++;
            try {
                // Resume from what is already on disk (a failed attempt may have
                // written more than the original starting offset).
                long resumeFrom = (attempt == 1) ? startPos
                        : (tmpFile.exists() ? tmpFile.length() : 0);
                doDownload(resumeFrom, supportsRanges, remoteSize);
                return; // success
            } catch (IOException e) {
                if (cancelled) {
                    return;
                }
                if (attempt >= SetupConstants.MAX_DOWNLOAD_RETRIES) {
                    throw e;
                }
                // Exponential backoff
                try {
                    Thread.sleep(SetupConstants.DOWNLOAD_RETRY_BACKOFF_MS * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                // Re-probe range support after failure
                supportsRanges = true;
            }
        }
    }

    private void doDownload(long startPos, boolean supportsRanges, long remoteSize)
            throws IOException {
        URL u = new URL(url);
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(SetupConstants.DOWNLOAD_TIMEOUT_MS);
        conn.setReadTimeout(SetupConstants.DOWNLOAD_TIMEOUT_MS);

        if (supportsRanges && startPos > 0) {
            conn.setRequestProperty("Range", "bytes=" + startPos + "-");
        }

        try {
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307) {
                String loc = conn.getHeaderField("Location");
                if (loc != null) {
                    URL redirect = new URL(u, loc);
                    conn = (HttpURLConnection) redirect.openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestMethod("GET");
                    conn.setConnectTimeout(SetupConstants.DOWNLOAD_TIMEOUT_MS);
                    conn.setReadTimeout(SetupConstants.DOWNLOAD_TIMEOUT_MS);
                    if (supportsRanges && startPos > 0) {
                        conn.setRequestProperty("Range", "bytes=" + startPos + "-");
                    }
                    code = conn.getResponseCode();
                }
            }

            boolean serverSupportsRanges = supportsRanges
                    && (code == HttpURLConnection.HTTP_PARTIAL);
            if (!serverSupportsRanges && startPos > 0) {
                // Server doesn't support ranges; restart from zero
                startPos = 0;
                tmpFile.delete();
            }

            if (code != HttpURLConnection.HTTP_OK
                    && code != HttpURLConnection.HTTP_PARTIAL) {
                throw new IOException("HTTP " + code);
            }

            try (InputStream in = new BufferedInputStream(conn.getInputStream());
                 RandomAccessFile raf = new RandomAccessFile(tmpFile, "rw")) {
                raf.seek(startPos);
                byte[] buf = new byte[8192];
                long written = startPos;
                int n;
                while ((n = in.read(buf)) != -1 && !cancelled) {
                    raf.write(buf, 0, n);
                    written += n;
                    int percent = (remoteSize > 0)
                            ? (int) ((written * 100L) / remoteSize)
                            : -1;
                    if (percent != lastPercent) {
                        lastPercent = percent;
                        final long w = written;
                        final int p = percent;
                        mainHandler.post(() -> listener.onProgress(w, remoteSize, p));
                    }
                }
                if (cancelled) {
                    return;
                }
            } finally {
                conn.disconnect();
            }
        } catch (Exception e) {
            conn.disconnect();
            throw new IOException(e);
        }
    }
}
