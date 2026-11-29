package com.example.rt;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.util.zip.GZIPInputStream;

/**
 * Extracts a tar.gz tarball into a target directory.
 *
 * <p>This is a minimal pure-Java tar extractor using {@link
 * java.util.zip.GZIPInputStream}. It preserves file modes and symbolic
 * links where the archive uses them. It does not shell out to {@code tar}.
 */
public final class TarExtractor {

    private static final int BLOCK_SIZE = 512;
    private static final int NAME_FIELD = 0;
    private static final int MODE_FIELD = 100;
    private static final int UID_FIELD = 108;
    private static final int GID_FIELD = 116;
    private static final int SIZE_FIELD = 124;
    private static final int TYPEFLAG_FIELD = 156;
    private static final int LINKNAME_FIELD = 257;

    private static final byte TYPEFLAG_REGULAR = 0;
    private static final byte TYPEFLAG_REGULAR_OLD = '\0';
    private static final byte TYPEFLAG_DIR = '5';
    private static final byte TYPEFLAG_SYMLINK = '2';
    private static final byte TYPEFLAG_HARDLINK = '1';
    // Regular and regular-old share the same value; handle both in one case.

    private TarExtractor() {}

    /**
     * Extracts a gzip-compressed tarball into {@code destDir}.
     *
     * @param tarball   the .tar.gz file.
     * @param destDir   the target directory (will be created if missing).
     * @param listener  optional progress listener (bytes read, total size).
     * @throws IOException on read/write or tar format errors.
     */
    public static void extract(File tarball, File destDir,
                               ProgressListener listener) throws IOException {
        if (!tarball.exists()) {
            throw new IOException("Tarball not found: " + tarball);
        }
        destDir.mkdirs();

        long total = tarball.length();
        long readSoFar = 0;

        try (InputStream raw = new FileInputStream(tarball);
             InputStream gz = new GZIPInputStream(raw);
             BufferedInputStream in = new BufferedInputStream(gz)) {

            while (true) {
                byte[] header = readBlock(in, BLOCK_SIZE);
                if (header == null) {
                    break; // EOF
                }
                readSoFar += BLOCK_SIZE;

                // End-of-archive: two zero blocks
                if (isZeroBlock(header)) {
                    break;
                }

                String name = NullSanitizer.strip(new String(header, NAME_FIELD, 100,
                        StandardCharsets.UTF_8).trim());
                String modeStr = new String(header, MODE_FIELD, 8,
                        StandardCharsets.UTF_8).trim();
                String sizeStr = new String(header, SIZE_FIELD, 12,
                        StandardCharsets.UTF_8).trim();
                byte typeflag = header[TYPEFLAG_FIELD];
                String linkName = NullSanitizer.strip(new String(header, LINKNAME_FIELD, 100,
                        StandardCharsets.UTF_8).trim());

                long size = parseOctal(sizeStr);

                File target = new File(destDir, name);

                switch (typeflag) {
                    case TYPEFLAG_DIR:
                        target.mkdirs();
                        applyPermissions(target, modeStr);
                        break;
                    case TYPEFLAG_REGULAR:
                        File parent = target.getParentFile();
                        if (parent != null && !parent.exists()) {
                            if (!parent.mkdirs()) {
                                throw new IOException(
                                        "Cannot create directory: " + parent);
                            }
                        } else if (parent != null && !parent.isDirectory()) {
                            // A file exists where a directory is needed; remove it
                            if (!parent.delete() || !parent.mkdirs()) {
                                throw new IOException(
                                        "Cannot create directory: " + parent);
                            }
                        }
                        try (FileOutputStream out =
                                     new FileOutputStream(target)) {
                            byte[] buf = new byte[8192];
                            long remaining = size;
                            while (remaining > 0) {
                                int toRead = (int) Math.min(
                                        buf.length, remaining);
                                int n = in.read(buf, 0, toRead);
                                if (n <= 0) {
                                    throw new IOException(
                                            "Unexpected EOF in tar entry: "
                                                    + name);
                                }
                                out.write(buf, 0, n);
                                remaining -= n;
                                readSoFar += n;
                                if (listener != null) {
                                    listener.onProgress(readSoFar, total);
                                }
                            }
                            applyPermissions(target, modeStr);
                        }
                        break;
                    case TYPEFLAG_SYMLINK:
                        try {
                            java.nio.file.Files.createSymbolicLink(
                                    target.toPath(), new File(destDir,
                                            linkName).toPath());
                        } catch (UnsupportedOperationException e) {
                            // Symlinks not supported on this filesystem;
                            // skip silently.
                            Log.w("TarExtractor", "Symlink not supported: "
                                    + name);
                        }
                        skipBytes(in, size);
                        readSoFar += size;
                        break;
                    case TYPEFLAG_HARDLINK:
                        File linkTarget = new File(destDir, linkName);
                        if (linkTarget.exists()) {
                            try {
                                java.nio.file.Files.createLink(
                                        target.toPath(),
                                        linkTarget.toPath());
                            } catch (UnsupportedOperationException e) {
                                Log.w("TarExtractor", "Hard link not supported: "
                                        + name);
                            }
                        }
                        skipBytes(in, size);
                        readSoFar += size;
                        break;
                    default:
                        // Unknown typeflag: skip the data
                        skipBytes(in, size);
                        readSoFar += size;
                        break;
                }

                // Pad to block boundary
                long pad = (BLOCK_SIZE - (size % BLOCK_SIZE)) % BLOCK_SIZE;
                skipBytes(in, pad);
                readSoFar += pad;
            }
        }
    }

    private static byte[] readBlock(InputStream in, int len)
            throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                if (off == 0) {
                    return null; // clean EOF
                }
                throw new IOException("Unexpected EOF reading tar header");
            }
            off += n;
        }
        return buf;
    }

    private static void skipBytes(InputStream in, long count)
            throws IOException {
        long remaining = count;
        while (remaining > 0) {
            long n = in.skip(remaining);
            if (n <= 0) {
                // skip may return 0; fall back to byte-by-byte
                int b = in.read();
                if (b < 0) {
                    throw new IOException("Unexpected EOF while skipping");
                }
                remaining--;
            } else {
                remaining -= n;
            }
        }
    }

    private static boolean isZeroBlock(byte[] block) {
        for (byte b : block) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static long parseOctal(String s) {
        if (s == null || s.trim().isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(s.trim(), 8);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static void applyPermissions(File f, String modeStr) {
        try {
            int mode = Integer.parseInt(modeStr.trim(), 8);
            boolean readable = (mode & 256) != 0;   // 0o400
            boolean writable = (mode & 128) != 0;   // 0o200
            boolean executable = (mode & 64) != 0;  // 0o100
            f.setReadable(readable, false);
            f.setWritable(writable, false);
            f.setExecutable(executable, false);
        } catch (NumberFormatException e) {
            // Ignore bad mode strings
        }
    }

    /** Optional progress listener. */
    public interface ProgressListener {
        void onProgress(long bytesRead, long totalSize);
    }
}
