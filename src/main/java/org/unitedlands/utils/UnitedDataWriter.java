package org.unitedlands.utils;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Writes text files on a background thread, one writer thread per plugin.
 *
 * <ul>
 *   <li>Writes are atomic (see {@link UnitedFiles#writeAtomic(File, String)}) and UTF-8.</li>
 *   <li>Writes to the same file are coalesced: if a file is changed again before its previous write ran,
 *       only the latest content is written. Callbacks of all coalesced writes are still called.</li>
 *   <li>{@link #read(File)} sees queued and in-progress writes, so a read right after a write never returns
 *       stale data from disk.</li>
 *   <li>Callbacks run on the main thread, and are skipped once the owning plugin is disabled.</li>
 *   <li>UnitedLib flushes and stops a plugin's writer when that plugin is disabled, after its
 *       {@code onDisable()}, so writes queued during shutdown are still saved.</li>
 * </ul>
 *
 * <p>Usage: {@code United.dataWriter().write(file, content);} or keep {@code UnitedDataWriter.of(plugin)}.
 * The content is already serialized text, so any format works (e.g. Gson output or
 * {@code YamlConfiguration.saveToString()}).
 */
public final class UnitedDataWriter {

    private static final long TIMEOUT_SECONDS = 10;

    private static final Map<JavaPlugin, UnitedDataWriter> writers = new ConcurrentHashMap<>();

    private final JavaPlugin plugin;
    private final ExecutorService executor;

    // Guarded by lock. A file is either waiting (pending), being written (inFlight), or both if it
    // was changed again while being written.
    private final Object lock = new Object();
    private final Map<Path, Operation> pending = new HashMap<>();
    private final Map<Path, Operation> inFlight = new HashMap<>();

    private static final class Operation {
        String content; // null = delete
        final List<Consumer<Boolean>> callbacks = new ArrayList<>();
    }

    private UnitedDataWriter(JavaPlugin plugin, boolean background) {
        this.plugin = plugin;
        this.executor = background
                ? Executors.newSingleThreadExecutor(runnable -> {
                    var thread = new Thread(runnable, plugin.getName() + "-DataWriter");
                    thread.setDaemon(true);
                    return thread;
                })
                : null;
    }

    // ────────────────────────────────────────────
    //   Access & lifecycle
    // ────────────────────────────────────────────

    /**
     * The writer of the given plugin. A plugin that isn't enabled (e.g. during its own {@code onDisable()}
     * after the writer was already stopped) gets a writer that writes synchronously instead.
     */
    public static UnitedDataWriter of(JavaPlugin plugin) {
        var writer = writers.get(plugin);
        if (writer != null)
            return writer;
        if (!plugin.isEnabled())
            return new UnitedDataWriter(plugin, false);
        return writers.computeIfAbsent(plugin, p -> new UnitedDataWriter(p, true));
    }

    /** Flushes and stops the plugin's writer. Called by UnitedLib when the plugin is disabled. */
    public static void shutdown(JavaPlugin plugin) {
        var writer = writers.remove(plugin);
        if (writer != null)
            writer.stop();
    }

    public static void shutdownAll() {
        for (var plugin : List.copyOf(writers.keySet()))
            shutdown(plugin);
    }

    // ────────────────────────────────────────────
    //   Writing
    // ────────────────────────────────────────────

    public void write(File file, String content) {
        write(file, content, null);
    }

    /** {@code callback} receives whether the write succeeded, on the main thread. */
    public void write(File file, String content, Consumer<Boolean> callback) {
        if (content == null)
            throw new IllegalArgumentException("content must not be null, use delete() to remove a file");
        enqueue(file, content, callback);
    }

    public void delete(File file) {
        delete(file, null);
    }

    /** {@code callback} receives whether the delete succeeded, on the main thread. */
    public void delete(File file, Consumer<Boolean> callback) {
        enqueue(file, null, callback);
    }

    // ────────────────────────────────────────────
    //   Reading
    // ────────────────────────────────────────────

    /**
     * Reads the file's current content, including writes that are queued or in progress. Returns
     * {@code null} if the file doesn't exist or a delete is queued.
     */
    public String read(File file) throws IOException {
        var key = key(file);
        synchronized (lock) {
            var operation = pending.get(key);
            if (operation == null)
                operation = inFlight.get(key);
            if (operation != null)
                return operation.content;
        }
        return UnitedFiles.readString(file);
    }

    /** Whether a write or delete for this file hasn't reached the disk yet. */
    public boolean hasPending(File file) {
        var key = key(file);
        synchronized (lock) {
            return pending.containsKey(key) || inFlight.containsKey(key);
        }
    }

    /** Blocks until everything queued so far is on disk, or the timeout is reached. */
    public void flush() {
        if (executor == null)
            return;
        try {
            executor.submit(() -> {}).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (RejectedExecutionException ex) {
            // Already stopped, and stop() waited for the queue.
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            United.logger().error("Timed out waiting for pending data writes of " + plugin.getName() + ": "
                    + UnitedFiles.describe(ex));
        }
    }

    // ────────────────────────────────────────────
    //   Internal
    // ────────────────────────────────────────────

    private static Path key(File file) {
        return file.toPath().toAbsolutePath().normalize();
    }

    private void enqueue(File file, String content, Consumer<Boolean> callback) {
        var key = key(file);
        boolean submit;
        synchronized (lock) {
            var operation = pending.get(key);
            submit = operation == null;
            if (submit) {
                operation = new Operation();
                pending.put(key, operation);
            }
            operation.content = content;
            if (callback != null)
                operation.callbacks.add(callback);
        }

        if (!submit)
            return;

        if (executor == null) {
            process(key, file);
            return;
        }
        try {
            executor.execute(() -> process(key, file));
        } catch (RejectedExecutionException ex) {
            // Writer already stopped: write on the calling thread instead of losing the data.
            process(key, file);
        }
    }

    private void process(Path key, File file) {
        Operation operation;
        synchronized (lock) {
            operation = pending.remove(key);
            if (operation == null)
                return;
            inFlight.put(key, operation);
        }

        boolean success;
        try {
            if (operation.content == null)
                UnitedFiles.delete(file);
            else
                UnitedFiles.writeAtomic(file, operation.content);
            success = true;
        } catch (Exception ex) {
            United.logger().error("Failed to " + (operation.content == null ? "delete " : "write ") + file.getPath()
                    + ": " + UnitedFiles.describe(ex), plugin.getName());
            success = false;
        } finally {
            synchronized (lock) {
                inFlight.remove(key, operation);
            }
        }

        runCallbacks(operation.callbacks, success);
    }

    private void runCallbacks(List<Consumer<Boolean>> callbacks, boolean success) {
        if (callbacks.isEmpty() || !plugin.isEnabled())
            return;

        Runnable run = () -> callbacks.forEach(callback -> {
            try {
                callback.accept(success);
            } catch (Exception ex) {
                United.logger().error("Data writer callback failed: " + UnitedFiles.describe(ex), plugin.getName());
            }
        });

        if (Bukkit.isPrimaryThread())
            run.run();
        else
            Bukkit.getScheduler().runTask(plugin, run);
    }

    private void stop() {
        if (executor == null)
            return;

        executor.shutdown();
        try {
            if (!executor.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                synchronized (lock) {
                    United.logger().error("Data writer did not finish in time, unsaved files: " + pending.keySet(),
                            plugin.getName());
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

}
