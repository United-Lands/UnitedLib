package org.unitedlands.classes.database;

import org.bukkit.plugin.java.JavaPlugin;
import org.unitedlands.utils.United;

import com.j256.ormlite.dao.Dao;
import com.j256.ormlite.field.FieldType;
import com.j256.ormlite.misc.TransactionManager;
import com.j256.ormlite.support.ConnectionSource;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

public abstract class BaseDbService<T extends Identifiable> {

    protected final Dao<T, UUID> dao;

    private static final int BATCH_SIZE = 500;

    private static final Map<ConnectionSource, ExecutorService> WRITE_EXECUTORS = new ConcurrentHashMap<>();
    private static final ExecutorService READ_EXECUTOR = Executors.newFixedThreadPool(4,
            threadFactory("unitedlands-db-read"));

    // Outstanding writes per connection source, i.e. per plugin
    private static final Map<ConnectionSource, Set<CompletableFuture<?>>> PENDING_WRITES = new ConcurrentHashMap<>();

    @FunctionalInterface
    protected interface SqlSupplier<R> {
        R get() throws SQLException;
    }

    private final String logTag;

    public BaseDbService(Dao<T, UUID> dao) {
        this.dao = dao;
        this.logTag = resolveLogTag(dao.getDataClass());
    }

    private static String resolveLogTag(Class<?> dataClass) {
        try {
            return JavaPlugin.getProvidingPlugin(dataClass).getName();
        } catch (IllegalArgumentException | IllegalStateException ex) {
            // Class wasn't loaded by a plugin class loader
            return "UnitedLib";
        }
    }

    private static ThreadFactory threadFactory(String name) {
        var counter = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, name + "-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /**
     * Blocks until all writes issued through the given connection source have
     * completed, or the timeout expires. Plugins call this before closing their own
     * connection pool; the shared executors keep running for other plugins.
     *
     * @return true if all writes finished in time
     */
    public static boolean awaitPendingWrites(ConnectionSource connectionSource, long timeoutSeconds) {
        var writes = PENDING_WRITES.get(connectionSource);
        if (writes == null || writes.isEmpty())
            return true;

        var pending = writes.toArray(CompletableFuture[]::new);
        United.logger().info("[DB] Waiting for " + pending.length + " pending write(s)...");
        try {
            CompletableFuture.allOf(pending).get(timeoutSeconds, TimeUnit.SECONDS);
            return true;
        } catch (ExecutionException ex) {
            // Individual failures have already been logged
            return true;
        } catch (TimeoutException ex) {
            United.logger().error("[DB] Timed out waiting for " + writes.size() + " pending write(s).");
            return false;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Shuts down the shared executors. Only UnitedLib calls this, after all
     * dependent plugins have been disabled. Plugins use
     * {@link #awaitPendingWrites(ConnectionSource, long)} instead.
     */
    public static void shutdownExecutors(long timeoutSeconds) {
        READ_EXECUTOR.shutdownNow();
        for (var connectionSource : List.copyOf(WRITE_EXECUTORS.keySet()))
            shutdownWriter(connectionSource, timeoutSeconds);
    }

    public static boolean shutdownWriter(ConnectionSource connectionSource, long timeoutSeconds) {
        var executor = WRITE_EXECUTORS.remove(connectionSource);
        PENDING_WRITES.remove(connectionSource);
        if (executor == null)
            return true;

        executor.shutdown();
        try {
            if (executor.awaitTermination(timeoutSeconds, TimeUnit.SECONDS))
                return true;
            var dropped = executor.shutdownNow();
            United.logger().error("[DB] Timed out waiting for pending writes, " + dropped.size()
                    + " write(s) were not saved.", "UnitedLib");
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
            return false;
        }
    }

    private ExecutorService writeExecutor() {
        return WRITE_EXECUTORS.computeIfAbsent(dao.getConnectionSource(),
                k -> Executors.newSingleThreadExecutor(threadFactory("unitedlands-db-write-" + logTag)));
    }

    private static <R> CompletableFuture<R> submit(ExecutorService executor, Supplier<R> work) {
        try {
            return CompletableFuture.supplyAsync(work, executor);
        } catch (RejectedExecutionException ex) {
            try {
                return CompletableFuture.completedFuture(work.get());
            } catch (Exception inner) {
                return CompletableFuture.failedFuture(inner);
            }
        }
    }

    private <R> Supplier<R> logged(String operation, SqlSupplier<R> work, R fallback) {
        return () -> {
            try {
                return work.get();
            } catch (Exception e) {
                United.logger().error("[DB] " + operation + " failed: " + e.getMessage(), logTag);
                return fallback;
            }
        };
    }

    protected <R> CompletableFuture<R> readAsync(String operation, SqlSupplier<R> query, R fallback) {
        return submit(READ_EXECUTOR, logged(operation, query, fallback));
    }

    protected <R> CompletableFuture<R> readOrFailAsync(String operation, SqlSupplier<R> query) {
        return submit(READ_EXECUTOR, () -> {
            try {
                return query.get();
            } catch (Exception e) {
                United.logger().error("[DB] " + operation + " failed: " + e.getMessage(), logTag);
                throw new CompletionException(e);
            }
        });
    }

    protected <R> CompletableFuture<R> writeAsync(String operation, SqlSupplier<R> write, R fallback) {
        return submitWrite(logged(operation, write, fallback));
    }

    /**
     * Queues a write on the shared write executor and tracks it per connection
     * source, so the owning plugin can drain its writes on shutdown.
     */
    private <R> CompletableFuture<R> submitWrite(Supplier<R> work) {
        var writes = PENDING_WRITES.computeIfAbsent(dao.getConnectionSource(), k -> ConcurrentHashMap.newKeySet());
        var future = submit(writeExecutor(), work);
        writes.add(future);
        future.whenComplete((result, ex) -> writes.remove(future));
        return future;
    }

    private String describe(T entity) {
        return dao.getDataClass().getSimpleName() + " " + (entity != null ? entity.getUuid() : "null");
    }

    private String describe(String operation, Collection<T> entities) {
        return operation + " of " + entities.size() + " " + dao.getDataClass().getSimpleName() + " entities";
    }

    protected T snapshot(T entity) {
        try {
            var constructor = dao.getDataClass().getDeclaredConstructor();
            constructor.setAccessible(true);
            T copy = constructor.newInstance();
            for (FieldType field : dao.getTableInfo().getFieldTypes()) {
                field.assignField(dao.getConnectionSource(), copy, field.extractJavaFieldValue(entity), false,
                        null);
            }
            return copy;
        } catch (Exception ex) {
            United.logger().warning("[DB] Could not snapshot " + describe(entity) + ", writing live object: "
                    + ex.getMessage(), logTag);
            return entity;
        }
    }

    private List<T> snapshot(Collection<T> entities) {
        List<T> copies = new ArrayList<>(entities.size());
        for (T entity : entities)
            copies.add(snapshot(entity));
        return copies;
    }

    public CompletableFuture<Optional<T>> getAsync(UUID id) {
        return readAsync("Query of " + dao.getDataClass().getSimpleName() + " " + id,
                () -> Optional.ofNullable(dao.queryForId(id)), Optional.empty());
    }

    public CompletableFuture<List<T>> getAllAsync() {
        return readAsync("Query of all " + dao.getDataClass().getSimpleName() + " entities",
                () -> dao.queryForAll(), Collections.emptyList());
    }

    public CompletableFuture<List<T>> loadAllAsync() {
        return readOrFailAsync("Load of all " + dao.getDataClass().getSimpleName() + " entities",
                () -> dao.queryForAll());
    }

    public CompletableFuture<Boolean> createAsync(T entity) {
        var copy = snapshot(entity);
        return writeAsync("Create of " + describe(entity), () -> dao.create(copy) > 0, false);
    }

    public CompletableFuture<Integer> createAllAsync(Collection<T> entities) {
        return createAllAsync(entities, null);
    }

    public CompletableFuture<Integer> createAllAsync(Collection<T> entities,
            BiConsumer<Integer, Integer> onProgress) {

        List<T> list = snapshot(entities);
        String operation = describe("Create", entities);

        return submitWrite(() -> {
            int total = list.size();
            int batches = (total + BATCH_SIZE - 1) / BATCH_SIZE;
            int created = 0;
            long start = System.currentTimeMillis();
            // Progress logging is only useful for imports spanning several batches
            boolean verbose = batches > 1;

            if (verbose)
                United.logger().info("[DB] Starting import of " + total + " entities in " + batches + " batch(es).", logTag);

            for (int i = 0, batchNo = 1; i < total; i += BATCH_SIZE, batchNo++) {
                List<T> batch = list.subList(i, Math.min(i + BATCH_SIZE, total));
                long batchStart = System.currentTimeMillis();
                try {
                    created += TransactionManager.callInTransaction(
                            dao.getConnectionSource(), () -> dao.create(batch));
                } catch (SQLException e) {
                    United.logger().error("[DB] " + operation + " failed at batch " + batchNo + "/" + batches
                            + " (" + created + "/" + total + " already committed): " + e.getMessage(),
                            logTag);
                    throw new CompletionException(e);
                }

                int processed = Math.min(i + BATCH_SIZE, total);
                if (verbose)
                    United.logger().info(String.format("[DB] Batch %d/%d done (%d/%d, %d%%) in %d ms",
                            batchNo, batches, processed, total,
                            processed * 100 / total,
                            System.currentTimeMillis() - batchStart), logTag);

                if (onProgress != null) {
                    try {
                        onProgress.accept(processed, total);
                    } catch (Exception ignored) {
                        // a faulty callback shouldn't abort the import
                    }
                }
            }

            if (verbose)
                United.logger().info("[DB] Import finished: " + created + "/" + total + " entities in "
                        + (System.currentTimeMillis() - start) + " ms.", logTag);
            return created;
        });
    }

    public CompletableFuture<Boolean> updateAsync(T entity) {
        var copy = snapshot(entity);
        return writeAsync("Update of " + describe(entity), () -> dao.update(copy) > 0, false);
    }

    public CompletableFuture<Integer> updateAllAsync(Collection<T> entities) {
        return updateAllAsync(entities, null);
    }

    public CompletableFuture<Integer> updateAllAsync(Collection<T> entities,
            BiConsumer<Integer, Integer> onProgress) {

        List<T> list = snapshot(entities);
        String operation = describe("Update", entities);

        return submitWrite(() -> {
            int total = list.size();
            int batches = (total + BATCH_SIZE - 1) / BATCH_SIZE;
            int updated = 0;
            long start = System.currentTimeMillis();
            // Progress logging is only useful for updates spanning several batches
            boolean verbose = batches > 1;

            if (verbose)
                United.logger().info("[DB] Starting update of " + total + " entities in " + batches + " batch(es).", logTag);

            for (int i = 0, batchNo = 1; i < total; i += BATCH_SIZE, batchNo++) {
                List<T> batch = list.subList(i, Math.min(i + BATCH_SIZE, total));
                long batchStart = System.currentTimeMillis();
                try {
                    int batchUpdated = TransactionManager.callInTransaction(
                            dao.getConnectionSource(), () -> {
                                int count = 0;
                                for (T entity : batch) {
                                    count += dao.update(entity);
                                }
                                return count;
                            });
                    updated += batchUpdated;

                    if (batchUpdated < batch.size()) {
                        United.logger().warning("[DB] Batch " + batchNo + "/" + batches + ": only " + batchUpdated
                                + " of " + batch.size() + " rows were updated (missing rows?).", logTag);
                    }
                } catch (SQLException e) {
                    United.logger().error("[DB] " + operation + " failed at batch " + batchNo + "/" + batches
                            + " (" + updated + "/" + total + " already committed): " + e.getMessage(),
                            logTag);
                    throw new CompletionException(e);
                }

                int processed = Math.min(i + BATCH_SIZE, total);
                if (verbose)
                    United.logger().info(String.format("[DB] Update batch %d/%d done (%d/%d, %d%%) in %d ms",
                            batchNo, batches, processed, total,
                            processed * 100 / total,
                            System.currentTimeMillis() - batchStart), logTag);

                if (onProgress != null) {
                    try {
                        onProgress.accept(processed, total);
                    } catch (Exception ignored) {
                        // a faulty callback shouldn't abort the update
                    }
                }
            }

            if (verbose)
                United.logger().info("[DB] Update finished: " + updated + "/" + total + " entities in "
                        + (System.currentTimeMillis() - start) + " ms.", logTag);
            return updated;
        });
    }

    public CompletableFuture<Boolean> deleteAsync(T entity) {
        var copy = snapshot(entity);
        return writeAsync("Delete of " + describe(entity), () -> dao.delete(copy) > 0, false);
    }

    public CompletableFuture<Integer> deleteAllAsync(Collection<T> entities) {
        return deleteAllAsync(entities, null);
    }

    public CompletableFuture<Integer> deleteAllAsync(Collection<T> entities,
            BiConsumer<Integer, Integer> onProgress) {

        List<T> list = snapshot(entities);
        String operation = describe("Delete", entities);

        return submitWrite(() -> {
            int total = list.size();
            int batches = (total + BATCH_SIZE - 1) / BATCH_SIZE;
            int deleted = 0;
            long start = System.currentTimeMillis();
            // Progress logging is only useful for deletions spanning several batches
            boolean verbose = batches > 1;

            if (verbose)
                United.logger().info("[DB] Starting deletion of " + total + " entities in " + batches + " batch(es).", logTag);

            for (int i = 0, batchNo = 1; i < total; i += BATCH_SIZE, batchNo++) {
                List<T> batch = list.subList(i, Math.min(i + BATCH_SIZE, total));
                long batchStart = System.currentTimeMillis();
                try {
                    deleted += TransactionManager.callInTransaction(
                            dao.getConnectionSource(), () -> dao.delete(batch));
                } catch (SQLException e) {
                    United.logger().error("[DB] " + operation + " failed at batch " + batchNo + "/" + batches
                            + " (" + deleted + "/" + total + " already deleted): " + e.getMessage(),
                            logTag);
                    throw new CompletionException(e);
                }

                int processed = Math.min(i + BATCH_SIZE, total);
                if (verbose)
                    United.logger().info(String.format("[DB] Delete batch %d/%d done (%d/%d, %d%%) in %d ms",
                            batchNo, batches, processed, total,
                            processed * 100 / total,
                            System.currentTimeMillis() - batchStart), logTag);

                if (onProgress != null) {
                    try {
                        onProgress.accept(processed, total);
                    } catch (Exception ignored) {
                        // a faulty callback shouldn't abort the deletion
                    }
                }
            }

            if (verbose)
                United.logger().info("[DB] Deletion finished: " + deleted + "/" + total + " entities in "
                        + (System.currentTimeMillis() - start) + " ms.", logTag);
            return deleted;
        });
    }
}
