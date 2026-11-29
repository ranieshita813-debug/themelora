package com.example.rt;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Deletes directory trees without following symbolic links.
 *
 * <p>Symlinks are removed as links. Their targets are never entered, so a link
 * such as {@code bin -> usr/bin} or an absolute link into the host filesystem
 * cannot make cleanup delete files outside the rootfs, and a loop cannot
 * recurse forever. Directories are made owner-writable first so their entries
 * can be removed. Anything that still cannot be removed is reported.
 */
public final class FileTree {

    private FileTree() {}

    /**
     * Deletes {@code root} and everything under it.
     *
     * @throws IOException if any entry could not be removed; the message names it.
     */
    public static void deleteRecursively(File root) throws IOException {
        if (root == null || !Files.exists(root.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        List<String> failed = new ArrayList<>();
        deleteInto(root, failed);
        if (!failed.isEmpty()) {
            throw new IOException("Could not remove " + failed.size() + " entries, first: "
                    + failed.get(0));
        }
    }

    private static void deleteInto(File f, List<String> failed) {
        Path p = f.toPath();
        if (Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            f.setReadable(true, true);
            f.setWritable(true, true);
            f.setExecutable(true, true);
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteInto(child, failed);
                }
            }
        }
        try {
            Files.delete(p);
        } catch (IOException e) {
            failed.add(f.getPath() + " (" + e.getClass().getSimpleName() + ")");
        }
    }
}
