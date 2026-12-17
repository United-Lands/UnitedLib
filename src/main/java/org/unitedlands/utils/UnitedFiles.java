package org.unitedlands.utils;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Small, synchronous file helpers. All text is read and written as UTF-8.
 *
 * <p>For writes from the main thread, prefer {@link UnitedDataWriter}, which uses
 * {@link #writeAtomic(File, String)} on a background thread.
 */
public final class UnitedFiles {

    private UnitedFiles() {}

    /**
     * Writes {@code content} to a temporary file next to {@code file} and then moves it into place, so a
     * crash mid-write never leaves a truncated file behind. Missing parent directories are created.
     */
    public static void writeAtomic(File file, String content) throws IOException {
        var parent = file.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists())
            throw new IOException("Could not create directory " + parent.getPath());

        var tempFile = new File(parent, file.getName() + ".tmp");
        Files.writeString(tempFile.toPath(), content, StandardCharsets.UTF_8);

        try {
            Files.move(tempFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tempFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Reads the whole file, or returns {@code null} if it doesn't exist. */
    public static String readString(File file) throws IOException {
        if (!file.exists())
            return null;
        return Files.readString(file.toPath(), StandardCharsets.UTF_8);
    }

    /** Deletes the file if it exists. Returns whether a file was deleted. */
    public static boolean delete(File file) throws IOException {
        return Files.deleteIfExists(file.toPath());
    }

    /** "ExceptionType: message", for compact log lines. */
    public static String describe(Exception ex) {
        return ex.getClass().getSimpleName() + (ex.getMessage() != null ? ": " + ex.getMessage() : "");
    }

}
