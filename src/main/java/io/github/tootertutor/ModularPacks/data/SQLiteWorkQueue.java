package io.github.tootertutor.ModularPacks.data;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Owns the SQLite connection's execution order. Jobs must never call back into
 * Bukkit.
 */
final class SQLiteWorkQueue {

    private final Logger logger;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(128), Thread.ofPlatform().daemon().name("ModularPacks-SQLite").factory());
    // Worker-confined. Keep the latest full snapshot of each requesting backpack if
    // disk writes fail.
    private final Map<SaveKey, Runnable> uncommitted = new LinkedHashMap<>();

    private record SaveKey(UUID backpackId, UUID storageId) {
    }

    SQLiteWorkQueue(Logger logger) {
        this.logger = logger;
    }

    <T> T call(Supplier<T> action) {
        FutureTask<T> task = new FutureTask<>(() -> {
            drainSaves();
            return action.get();
        });
        enqueue(task);
        return await(task);
    }

    void write(Runnable action) {
        call(() -> {
            action.run();
            return null;
        });
    }

    void save(UUID backpackId, UUID storageId, Runnable action, boolean wait) {
        SaveKey key = new SaveKey(backpackId, storageId);
        FutureTask<Void> task = new FutureTask<>(() -> {
            boolean first = uncommitted.isEmpty();
            uncommitted.remove(key);
            uncommitted.put(key, action);

            try {
                drainSaves();
            } catch (RuntimeException ex) {
                if (first)
                    logger.log(Level.SEVERE, "Backpack saves are blocked; pending snapshots will be retried", ex);
                if (wait)
                    throw ex;
            }
            return null;
        });
        enqueue(task);
        if (wait)
            await(task);
    }

    void close(Runnable closeConnection) {
        FutureTask<Void> task = new FutureTask<>(() -> {
            try {
                drainSaves();
            } catch (RuntimeException ex) {
                logger.log(Level.SEVERE, "Could not flush " + uncommitted.size()
                        + " backpack save(s) before closing SQLite: " + uncommitted.keySet(), ex);
            } finally {
                closeConnection.run();
            }
            return null;
        });
        synchronized (this) {
            if (worker.isShutdown())
                return;
            enqueue(task);
            worker.shutdown();
        }
        await(task);
    }

    private void drainSaves() {
        var pending = uncommitted.entrySet().iterator();
        while (pending.hasNext()) {
            var save = pending.next();
            save.getValue().run();
            pending.remove();
        }
    }

    private synchronized void enqueue(Runnable task) {
        if (worker.isShutdown())
            throw new IllegalStateException("ModularPacks SQLite queue is closed");
        // Block only under overload rather than discarding a snapshot or violating
        // FIFO.
        try {
            worker.execute(task);
        } catch (RejectedExecutionException full) {
            boolean interrupted = false;
            for (;;) {
                try {
                    worker.getQueue().put(task);
                    break;
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    private static <T> T await(FutureTask<T> task) {
        boolean interrupted = false;
        try {
            for (;;) {
                try {
                    return task.get();
                } catch (InterruptedException ex) {
                    interrupted = true;
                } catch (ExecutionException ex) {
                    if (ex.getCause() instanceof RuntimeException runtime)
                        throw runtime;
                    if (ex.getCause() instanceof Error error)
                        throw error;
                    throw new IllegalStateException("SQLite worker failed", ex.getCause());
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }
}
