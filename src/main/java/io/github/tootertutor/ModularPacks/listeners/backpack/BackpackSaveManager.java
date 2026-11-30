package io.github.tootertutor.ModularPacks.listeners.backpack;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.logging.Level;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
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
    private static final int SAVE_QUIET_TICKS = 8;

    private final ModularPacksPlugin plugin;
    private final BackpackMenuRenderer renderer;

    private final Map<UUID, Integer> lastStorageInteractionTick = new HashMap<>();
    private final Map<UUID, Integer> dirtySinceTick = new HashMap<>();
    private final Map<SaveKey, PendingSave> pendingSaves = new HashMap<>();

    private record SaveKey(UUID playerId, UUID backpackId) {
    }

    private static final class PendingSave {
        private BukkitTask captureTask;
        private BukkitTask compressionTask;
        private BukkitTask saveTask;
        private BackpackData source;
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
            if (source != data || !data.needsStorageEncoding() || data.storageRevision() != snapshot.revision())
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
        int now = Bukkit.getCurrentTick();
        lastStorageInteractionTick.put(player.getUniqueId(), now);
        dirtySinceTick.put(player.getUniqueId(), now);
        scheduleSave(player, holder);
    }

    public void scheduleSave(Player player, BackpackMenuHolder holder) {
        UUID backpackId = holder.backpackId();
        SaveKey key = new SaveKey(player.getUniqueId(), backpackId);
        cancelPendingSave(player, backpackId);

        PendingSave pending = new PendingSave();
        pending.captureTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            BackpackMenuHolder current = openHolder(player, backpackId);
            if (current != null)
                startCompression(pending, current.data());
        }, SAVE_DEBOUNCE_TICKS - COMPRESSION_LEAD_TICKS);
        pending.saveTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            pendingSaves.remove(key);
            pending.cancelPreparation();

            BackpackMenuHolder current = openHolder(player, backpackId);
            if (current == null || !isSafeToPersist(player, Bukkit.getCurrentTick()))
                return;

            renderer.saveVisibleStorageToData(current);
            pending.usePreparedContents(current.data());
            plugin.repo().saveBackpackAsync(current.data());
            plugin.sessions().refreshLinkedBackpacksThrottled(current.backpackId(), current.data());

            dirtySinceTick.remove(player.getUniqueId());
        }, SAVE_DEBOUNCE_TICKS);
        pendingSaves.put(key, pending);
    }

    private static BackpackMenuHolder openHolder(Player player, UUID backpackId) {
        if (!player.isOnline())
            return null;
        Inventory top = player.getOpenInventory().getTopInventory();
        return top.getHolder() instanceof BackpackMenuHolder current && current.backpackId().equals(backpackId)
                ? current
                : null;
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

    public void flushSaveNow(Player player, BackpackMenuHolder holder) {
        flushSaveNow(player, holder, false);
    }

    public void flushSaveNow(Player player, BackpackMenuHolder holder, boolean force) {
        cancelPendingSave(player, holder.backpackId());

        Inventory top = player.getOpenInventory().getTopInventory();
        if (top.getHolder() instanceof BackpackMenuHolder current
                && current.backpackId().equals(holder.backpackId())) {
            renderer.saveVisibleStorageToData(current);
            plugin.repo().saveBackpack(current.data());
            plugin.sessions().refreshLinkedBackpacksThrottled(current.backpackId(), current.data());
        } else {
            // fallback: save the provided holder's data directly
            plugin.repo().saveBackpack(holder.data());
            plugin.sessions().refreshLinkedBackpacksThrottled(holder.backpackId(), holder.data());
        }

        dirtySinceTick.remove(player.getUniqueId());
    }

    public void cancelPendingSave(Player player, UUID backpackId) {
        SaveKey key = new SaveKey(player.getUniqueId(), backpackId);
        PendingSave existing = pendingSaves.remove(key);
        if (existing != null)
            existing.cancel();
    }

    /** Captures edits that have not yet reached the normal debounce deadline. */
    public void flushOnDisable() {
        for (var entry : pendingSaves.entrySet()) {
            SaveKey key = entry.getKey();
            PendingSave pending = entry.getValue();
            pending.cancel();
            Player player = Bukkit.getPlayer(key.playerId());
            if (player == null)
                continue;
            BackpackMenuHolder current = openHolder(player, key.backpackId());
            if (current == null)
                continue;
            try {
                pending.usePreparedContents(current.data());
                plugin.repo().saveBackpackAsync(current.data());
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.SEVERE, "Could not capture pending backpack " + key.backpackId(), ex);
            }
        }
        pendingSaves.clear();
    }

    public void clearPlayerData(UUID playerId) {
        lastStorageInteractionTick.remove(playerId);
        dirtySinceTick.remove(playerId);
    }

    private boolean isSafeToPersist(Player player, int now) {
        if (player == null || !player.isOnline())
            return false;

        UUID playerId = player.getUniqueId();

        int last = lastStorageInteractionTick.getOrDefault(playerId, Integer.MIN_VALUE);
        if (last != Integer.MIN_VALUE && (now - last) <= SAVE_QUIET_TICKS)
            return false;

        return true;
    }
}
