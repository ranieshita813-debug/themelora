package com.example.rt;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Extracts a tar.gz tarball into a target directory.
 *
 * <p>A pure-Java tar reader supporting POSIX ustar, GNU long names and PAX
 * extended headers. It does not shell out to {@code tar}.
 *
 * <ul>
 *   <li>Regular files use typeflag {@code '0'} (and legacy {@code '\0'}).</li>
 *   <li>Link names come from offset 157, not the ustar magic at 257.</li>
 *   <li>Symlinks keep their literal target so they resolve inside the rootfs.</li>
 *   <li>Entries that would escape {@code destDir} are rejected.</li>
 *   <li>Directory permissions are applied last, so read-only directories do not
 *       block extraction of their contents.</li>
 * </ul>
 */
public final class TarExtractor {

    private static final String TAG = "TarExtractor";
    private static final int BLOCK_SIZE = 512;

    // USTAR header layout (offsets and lengths in bytes).
    private static final int NAME_OFF = 0,     NAME_LEN = 100;
    private static final int MODE_OFF = 100,   MODE_LEN = 8;
    private static final int SIZE_OFF = 124,   SIZE_LEN = 12;
    private static final int TYPE_OFF = 156;
    private static final int LINK_OFF = 157,   LINK_LEN = 100;
    private static final int MAGIC_OFF = 257;   // "ustar\0" (POSIX) or "ustar  \0" (GNU)
    private static final int PREFIX_OFF = 345, PREFIX_LEN = 155;

    private static final byte TYPE_REGULAR      = '0';
    private static final byte TYPE_REGULAR_OLD  = '\0';
    private static final byte TYPE_HARDLINK     = '1';
    private static final byte TYPE_SYMLINK      = '2';
    private static final byte TYPE_DIR          = '5';
    private static final byte TYPE_GNU_LONGNAME = 'L';
    private static final byte TYPE_GNU_LONGLINK = 'K';
    private static final byte TYPE_PAX_EXTENDED = 'x';
    private static final byte TYPE_PAX_GLOBAL   = 'g';

    private static final long MAX_METADATA_BYTES = 16L * 1024 * 1024;

    private TarExtractor() {}

    /** Optional progress listener. */
    public interface ProgressListener {
        void onProgress(long bytesRead, long totalSize);
    }

    /** Directory whose permissions are applied after its contents are written. */
    private static final class DirMode {
        final File dir;
        final int mode;

        DirMode(File dir, int mode) {
            this.dir = dir;
            this.mode = mode;
        }
    }

    /**
     * Extracts a gzip-compressed tarball into {@code destDir}.
     *
     * @param tarball  the .tar.gz file.
     * @param destDir  the target directory (created if missing).
     * @param listener optional progress listener (tar bytes consumed, total file size).
     * @throws IOException on read/write errors, unsafe entry paths, or a malformed archive.
     */
    public static void extract(File tarball, File destDir,
                               ProgressListener listener) throws IOException {
        if (!tarball.exists()) {
            throw new IOException("Tarball not found: " + tarball);
        }
        if (!destDir.isDirectory() && !destDir.mkdirs()) {
            throw new IOException("Cannot create directory: " + destDir);
        }
        final Path destRoot = destDir.getAbsoluteFile().toPath().normalize();

        final long total = tarball.length();
        long consumed = 0;
        final List<DirMode> dirModes = new ArrayList<>();

        // Metadata that applies to the NEXT real entry.
        String pendingLongName = null;
        String pendingLongLink = null;
        String paxPath = null;
        String paxLinkPath = null;

        try (InputStream raw = new FileInputStream(tarball);
             BufferedInputStream in =
                     new BufferedInputStream(new GZIPInputStream(raw, 65536), 65536)) {

            while (true) {
                byte[] header = readBlock(in);
                if (header == null) {
                    break;                  // EOF without end-of-archive marker
                }
                if (isZeroBlock(header)) {
                    break;                  // end-of-archive marker
                }
                consumed += BLOCK_SIZE;

                long size = parseSize(header);
                byte type = header[TYPE_OFF];

                // Metadata entries describe the entry that follows them.
                if (type == TYPE_GNU_LONGNAME || type == TYPE_GNU_LONGLINK
                        || type == TYPE_PAX_EXTENDED || type == TYPE_PAX_GLOBAL) {
                    byte[] data = readData(in, size);
                    consumed += paddedLength(size);
                    if (type == TYPE_GNU_LONGNAME) {
                        pendingLongName = cString(data, 0, data.length);
                    } else if (type == TYPE_GNU_LONGLINK) {
                        pendingLongLink = cString(data, 0, data.length);
                    } else if (type == TYPE_PAX_EXTENDED) {
                        Map<String, String> pax = parsePax(data);
                        paxPath = pax.get("path");
                        paxLinkPath = pax.get("linkpath");
                    }
                    // PAX 'g' (global) headers carry nothing this extractor needs.
                    if (listener != null) listener.onProgress(consumed, total);
                    continue;
                }

                String name = pendingLongName != null ? pendingLongName
                        : (paxPath != null ? paxPath : entryName(header));
                String linkName = pendingLongLink != null ? pendingLongLink
                        : (paxLinkPath != null ? paxLinkPath
                        : cString(header, LINK_OFF, LINK_LEN));
                pendingLongName = null;
                pendingLongLink = null;
                paxPath = null;
                paxLinkPath = null;

                File target = resolveInside(destRoot, destDir, name);
                int mode = parseMode(header);

                if (type == TYPE_DIR) {
                    if (!target.isDirectory() && !target.mkdirs()) {
                        throw new IOException("Cannot create directory: " + target);
                    }
                    dirModes.add(new DirMode(target, mode));
                    skipData(in, size);
                    consumed += paddedLength(size);

                } else if (type == TYPE_REGULAR || type == TYPE_REGULAR_OLD) {
                    ensureParent(target);
                    deleteIfPresent(target);   // never write through an existing symlink
                    try (FileOutputStream out = new FileOutputStream(target)) {
                        byte[] buf = new byte[65536];
                        long remaining = size;
                        while (remaining > 0) {
                            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                            if (n < 0) {
                                throw new IOException("Unexpected EOF in tar entry: " + name);
                            }
                            out.write(buf, 0, n);
                            remaining -= n;
                            consumed += n;
                            if (listener != null) listener.onProgress(consumed, total);
                        }
                    }
                    applyFileMode(target, mode);
                    skipPadding(in, size);
                    consumed += paddedLength(size) - size;

                } else if (type == TYPE_SYMLINK) {
                    ensureParent(target);
                    deleteIfPresent(target);
                    try {
                        // Literal target: absolute links must resolve inside the rootfs
                        // at run time, and relative links resolve from their own location.
                        Files.createSymbolicLink(target.toPath(), Paths.get(linkName));
                    } catch (UnsupportedOperationException e) {
                        Log.w(TAG, "Symlink not supported: " + name);
                    }
                    skipData(in, size);
                    consumed += paddedLength(size);

                } else if (type == TYPE_HARDLINK) {
                    File linkTarget = resolveInside(destRoot, destDir, linkName);
                    if (!linkTarget.exists()) {
                        throw new IOException("Hard link target missing for " + name
                                + " -> " + linkName);
                    }
                    ensureParent(target);
                    deleteIfPresent(target);
                    try {
                        Files.createLink(target.toPath(), linkTarget.toPath());
                    } catch (UnsupportedOperationException | IOException e) {
                        // Some filesystems (or sandboxes) refuse link(2). Copying the
                        // content gives the same result for an executable or library.
                        Log.w(TAG, "Hard link failed for " + name + " (" + e.getMessage()
                                + "); copying instead");
                        Files.copy(linkTarget.toPath(), target.toPath());
                        applyFileMode(target, mode);
                    }
                    skipData(in, size);
                    consumed += paddedLength(size);

                } else {
                    // Devices, FIFOs and unknown types are not needed in the rootfs.
                    skipData(in, size);
                    consumed += paddedLength(size);
                }
            }
        }

        // Directory modes last, deepest first, so children are written first.
        for (int i = dirModes.size() - 1; i >= 0; i--) {
            applyDirMode(dirModes.get(i).dir);
        }
    }

    // ---------- path handling ----------

    /**
     * Maps an archive entry name to a file inside {@code destDir}. The check is
     * lexical (after normalizing {@code ..}) so that absolute symlinks already
     * present in the rootfs do not cause false rejections.
     */
    private static File resolveInside(Path destRoot, File destDir, String name)
            throws IOException {
        String clean = name;
        while (clean.startsWith("./")) clean = clean.substring(2);
        while (clean.startsWith("/")) clean = clean.substring(1);
        File f = new File(destDir, clean);
        Path p = f.getAbsoluteFile().toPath().normalize();
        if (!p.startsWith(destRoot)) {
            throw new IOException("Unsafe path in archive: " + name);
        }
        return f;
    }

    /** Ensures the parent directory exists, replacing a stray file if needed. */
    private static void ensureParent(File target) throws IOException {
        File parent = target.getParentFile();
        if (parent == null || parent.isDirectory()) {
            return;
        }
        if (parent.exists() && !parent.isDirectory() && !parent.delete()) {
            throw new IOException("Cannot replace file with directory: " + parent);
        }
        if (!parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Cannot create directory: " + parent);
        }
    }

    /**
     * Removes an existing file or symlink at {@code f} so it can be replaced.
     * Uses NOFOLLOW so an existing symlink is removed rather than followed.
     */
    private static void deleteIfPresent(File f) throws IOException {
        Path p = f.toPath();
        if (Files.isSymbolicLink(p) || (Files.exists(p, LinkOption.NOFOLLOW_LINKS)
                && !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))) {
            Files.delete(p);
        }
    }

    /**
     * The ustar name is split across the name field and (for POSIX ustar only)
     * the prefix field. GNU archives use "ustar  \0" at the magic and store
     * atime data at the prefix offset, so the prefix is ignored for them.
     */
    private static String entryName(byte[] header) {
        String name = cString(header, NAME_OFF, NAME_LEN);
        if (isPosixUstar(header)) {
            String prefix = cString(header, PREFIX_OFF, PREFIX_LEN);
            if (!prefix.isEmpty()) {
                return prefix + "/" + name;
            }
        }
        return name;
    }

    private static boolean isPosixUstar(byte[] header) {
        return header[MAGIC_OFF] == 'u' && header[MAGIC_OFF + 1] == 's'
                && header[MAGIC_OFF + 2] == 't' && header[MAGIC_OFF + 3] == 'a'
                && header[MAGIC_OFF + 4] == 'r' && header[MAGIC_OFF + 5] == 0;
    }

    // ---------- header field parsing ----------

    /** Reads a NUL-terminated (or full-length) string field. */
    private static String cString(byte[] buf, int off, int len) {
        int end = off;
        int limit = Math.min(buf.length, off + len);
        while (end < limit && buf[end] != 0) {
            end++;
        }
        return new String(buf, off, end - off, StandardCharsets.UTF_8);
    }

    /** Parses the size field: octal, or base-256 when the high bit is set. */
    private static long parseSize(byte[] header) throws IOException {
        if ((header[SIZE_OFF] & 0x80) != 0) {
            long v = header[SIZE_OFF] & 0x7F;
            for (int i = 1; i < SIZE_LEN; i++) {
                v = (v << 8) | (header[SIZE_OFF + i] & 0xFF);
            }
            return v;
        }
        String s = cString(header, SIZE_OFF, SIZE_LEN).trim();
        if (s.isEmpty()) {
            return 0;
        }
        try {
            long v = Long.parseLong(s, 8);
            if (v < 0) {
                throw new IOException("Negative size in tar header");
            }
            return v;
        } catch (NumberFormatException e) {
            throw new IOException("Malformed size field in tar header: " + s, e);
        }
    }

    private static int parseMode(byte[] header) {
        String s = cString(header, MODE_OFF, MODE_LEN).trim();
        try {
            return s.isEmpty() ? 0644 : Integer.parseInt(s, 8);
        } catch (NumberFormatException e) {
            return 0644;
        }
    }

    /** Parses PAX records of the form "&lt;len&gt; &lt;key&gt;=&lt;value&gt;\n". */
    private static Map<String, String> parsePax(byte[] data) {
        Map<String, String> out = new HashMap<>();
        int pos = 0;
        while (pos < data.length) {
            int sp = pos;
            while (sp < data.length && data[sp] != ' ') sp++;
            if (sp >= data.length) break;
            int recLen;
            try {
                recLen = Integer.parseInt(
                        new String(data, pos, sp - pos, StandardCharsets.US_ASCII));
            } catch (NumberFormatException e) {
                break;
            }
            if (recLen <= 0 || pos + recLen > data.length) break;
            int recEnd = pos + recLen;
            int eq = sp + 1;
            while (eq < recEnd && data[eq] != '=') eq++;
            if (eq < recEnd) {
                String key = new String(data, sp + 1, eq - sp - 1, StandardCharsets.UTF_8);
                int valEnd = recEnd - 1; // drop trailing '\n'
                String val = new String(data, eq + 1, valEnd - eq - 1, StandardCharsets.UTF_8);
                out.put(key, val);
            }
            pos = recEnd;
        }
        return out;
    }

    // ---------- stream helpers ----------

    private static byte[] readBlock(InputStream in) throws IOException {
        byte[] buf = new byte[BLOCK_SIZE];
        int off = 0;
        while (off < BLOCK_SIZE) {
            int n = in.read(buf, off, BLOCK_SIZE - off);
            if (n < 0) {
                if (off == 0) return null;
                throw new IOException("Unexpected EOF reading tar header");
            }
            off += n;
        }
        return buf;
    }

    /** Reads a metadata entry's data (and its padding). */
    private static byte[] readData(InputStream in, long size) throws IOException {
        if (size > MAX_METADATA_BYTES) {
            throw new IOException("Metadata entry too large: " + size);
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) size);
        byte[] buf = new byte[8192];
        long remaining = size;
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) {
                throw new IOException("Unexpected EOF in metadata entry");
            }
            bos.write(buf, 0, n);
            remaining -= n;
        }
        skipPadding(in, size);
        return bos.toByteArray();
    }

    /** Skips an entry's data and its trailing padding. */
    private static void skipData(InputStream in, long size) throws IOException {
        skipFully(in, size);
        skipPadding(in, size);
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = paddedLength(size) - size;
        if (pad > 0) {
            skipFully(in, pad);
        }
    }

    private static long paddedLength(long size) {
        return ((size + BLOCK_SIZE - 1) / BLOCK_SIZE) * BLOCK_SIZE;
    }

    /** Reads and discards exactly {@code count} bytes. */
    private static void skipFully(InputStream in, long count) throws IOException {
        long remaining = count;
        byte[] scratch = new byte[8192];
        while (remaining > 0) {
            int n = in.read(scratch, 0, (int) Math.min(scratch.length, remaining));
            if (n < 0) {
                throw new IOException("Unexpected EOF while skipping tar data");
            }
            remaining -= n;
        }
    }

    private static boolean isZeroBlock(byte[] block) {
        for (byte b : block) {
            if (b != 0) return false;
        }
        return true;
    }

    // ---------- permissions ----------

    /** Applies owner permission bits to a regular file. */
    private static void applyFileMode(File f, int mode) {
        f.setReadable(true, true);
        f.setWritable((mode & 0200) != 0, true);
        f.setExecutable((mode & 0100) != 0, true);
    }

    /**
     * Keeps directories owner-writable. This is deliberate: a read-only
     * directory would make later re-extraction and recursive deletion fail.
     */
    private static void applyDirMode(File d) {
        d.setReadable(true, true);
        d.setWritable(true, true);
        d.setExecutable(true, true);
    }
}
