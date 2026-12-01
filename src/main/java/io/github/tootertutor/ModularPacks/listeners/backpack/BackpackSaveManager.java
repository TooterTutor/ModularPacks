package io.github.tootertutor.ModularPacks.listeners.backpack;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.logging.Level;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import io.github.tootertutor.ModularPacks.ModularPacksPlugin;
import io.github.tootertutor.ModularPacks.data.BackpackData;
import io.github.tootertutor.ModularPacks.gui.BackpackMenuHolder;
import io.github.tootertutor.ModularPacks.gui.BackpackMenuRenderer;
import io.github.tootertutor.ModularPacks.storage.BackpackStorageService.EncodingSnapshot;

/**
 * Manages debounced saving of backpack data to prevent excessive database
 * writes during rapid inventory changes.
 */
public final class BackpackSaveManager {

    private static final long SAVE_DEBOUNCE_TICKS = 10;
    private static final long COMPRESSION_LEAD_TICKS = 2;
    private final ModularPacksPlugin plugin;
    private final BackpackMenuRenderer renderer;
    private final Map<UUID, PendingSave> pendingSaves = new HashMap<>();

    private static final class PendingSave {
        private BukkitTask captureTask;
        private BukkitTask compressionTask;
        private BukkitTask saveTask;
        private BackpackData source;
        private boolean full;
        private EncodingSnapshot snapshot;
        private CompletableFuture<byte[]> compressed;

        void cancelPreparation() {
            if (captureTask != null)
                captureTask.cancel();
            if (compressionTask != null)
                compressionTask.cancel();
        }

        void cancel() {
            cancelPreparation();
            saveTask.cancel();
        }

        void usePreparedContents(BackpackData data) {
            if (snapshot == null || !source.sharesMenuContentsWith(data) || !data.needsStorageEncoding()
                    || data.storageRevision() != snapshot.revision())
                return;

            byte[] bytes = null;
            try {
                bytes = compressed.getNow(null);
            } catch (CompletionException ignored) {
                // Retry at the normal synchronous persistence boundary.
            }
            data.cacheEncodedContentsIfCurrent(snapshot.revision(), bytes == null ? snapshot.compress() : bytes);
        }
    }

    public BackpackSaveManager(ModularPacksPlugin plugin, BackpackMenuRenderer renderer) {
        this.plugin = plugin;
        this.renderer = renderer;
    }

    public void markInteraction(Player player, BackpackMenuHolder holder) {
        renderer.refreshSharedStorage(holder);
        schedule(player, holder, false);
    }

    public void scheduleSave(Player player, BackpackMenuHolder holder) {
        schedule(player, holder, true);
    }

    private void schedule(Player player, BackpackMenuHolder holder, boolean full) {
        BackpackData data = holder.data();
        UUID owner = data.getEffectiveBackpackId();
        PendingSave previous = pendingSaves.get(owner);
        // Storage edits are already visible to a pending full save. Do not
        // extend the exclusive module/settings window for ordinary clicks.
        if (previous != null && previous.full && !full)
            return;
        if (previous != null)
            previous.cancel();

        PendingSave pending = new PendingSave();
        pending.full = full;
        pending.source = data;
        pending.captureTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            startCompression(pending, pending.source);
        }, SAVE_DEBOUNCE_TICKS - COMPRESSION_LEAD_TICKS);
        pending.saveTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            pendingSaves.remove(owner, pending);
            pending.cancelPreparation();
            persist(pending, pending.source, false);
        }, SAVE_DEBOUNCE_TICKS);
        pendingSaves.put(owner, pending);
    }

    private void startCompression(PendingSave pending, BackpackData data) {
        EncodingSnapshot snapshot;
        try {
            snapshot = plugin.backpackStorage().captureEncodingSnapshot(data);
        } catch (RuntimeException ignored) {
            // Let the synchronous save handle failures at the persistence boundary.
            return;
        }
        if (snapshot == null)
            return;

        CompletableFuture<byte[]> result = new CompletableFuture<>();
        pending.source = data;
        pending.snapshot = snapshot;
        pending.compressed = result;
        pending.compressionTask = Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                result.complete(snapshot.compress());
            } catch (RuntimeException ex) {
                result.completeExceptionally(ex);
            }
        });
    }

    /**
     * A module setting may follow a still-debounced install into the same socket.
     */
    public void flushPendingFullSave(Player player, BackpackMenuHolder holder) {
        PendingSave pending = pendingSaves.get(holder.data().getEffectiveBackpackId());
        if (pending != null && pending.full)
            flushSaveNow(player, holder);
    }

    public void flushSaveNow(Player player, BackpackMenuHolder holder) {
        flushSaveNow(player, holder, false);
    }

    public void flushSaveNow(Player player, BackpackMenuHolder holder, boolean force) {
        BackpackData data = holder.data();
        PendingSave pending = pendingSaves.remove(data.getEffectiveBackpackId());
        if (pending != null) {
            pending.cancel();
            persist(pending, pending.source, true);
        } else if (force || data.needsStorageEncoding()) {
            persist(null, data, true);
        }
    }

    private void persist(PendingSave pending, BackpackData data, boolean wait) {
        if (pending != null)
            pending.usePreparedContents(data);

        if (pending != null && pending.full) {
            if (wait)
                plugin.repo().saveBackpack(data);
            else
                plugin.repo().saveBackpackAsync(data);
        } else {
            plugin.repo().saveMenuContents(data, wait);
        }
        plugin.sessions().refreshLinkedBackpacksThrottled(data.backpackId(), data);
    }

    /** Captures edits that have not yet reached the normal debounce deadline. */
    public void flushOnDisable() {
        for (var entry : pendingSaves.entrySet()) {
            PendingSave pending = entry.getValue();
            pending.cancel();
            try {
                persist(pending, pending.source, false);
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.SEVERE, "Could not capture pending backpack " + entry.getKey(), ex);
            }
        }
        pendingSaves.clear();
    }
}
