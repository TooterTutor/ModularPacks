package io.github.tootertutor.ModularPacks.data;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Caches what kind of tick work a backpack can do. Active modules still load
 * current state
 * through SQLite's ordered queue. Eligibility belongs to the effective storage;
 * requested backpack IDs are mapped separately so link changes cannot reuse it.
 */
public final class ModuleTickEligibilityCache {

    private static final int MAX_STORAGES = 512;
    private static final int MAX_ALIASES = 1024;
    private static final int MAX_SNAPSHOT_BYTES = 64 * 1024;

    private final LinkedHashMap<UUID, UUID> owners = new LinkedHashMap<>(16, 0.75f, true);
    private final LinkedHashMap<UUID, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private long revision;

    public enum TickWork {
        NONE, CARRIED_ONLY, PLACED_OR_CARRIED;

        public boolean canSkip(boolean carried) {
            return this == NONE || (this == CARRIED_ONLY && !carried);
        }
    }

    private record Entry(TickWork work, Map<Integer, UUID> slots, Map<UUID, byte[]> snapshots) {
    }

    public synchronized TickWork find(UUID backpackId) {
        UUID owner = owners.get(backpackId);
        Entry entry = owner == null ? null : entries.get(owner);
        return entry == null ? null : entry.work();
    }

    public synchronized long revision() {
        return revision;
    }

    /** Remembers eligibility without storing mutable module state or contents. */
    public synchronized void remember(BackpackData data, TickWork work, long observedRevision) {
        if (observedRevision != revision)
            return;

        Set<UUID> ids = Set.copyOf(data.installedModules().values());
        long bytes = 0;
        for (UUID id : ids) {
            byte[] snapshot = data.installedSnapshots().get(id);
            if (snapshot != null) {
                bytes += snapshot.length;
                if (bytes > MAX_SNAPSHOT_BYTES)
                    return;
            }
        }

        UUID storageId = data.getEffectiveBackpackId();
        if (!entries.containsKey(storageId)) {
            Map<UUID, byte[]> snapshots = new HashMap<>();
            for (UUID id : ids) {
                byte[] snapshot = data.installedSnapshots().get(id);
                if (snapshot != null)
                    snapshots.put(id, snapshot.clone());
            }
            entries.put(storageId, new Entry(work, Map.copyOf(data.installedModules()), snapshots));
            if (entries.size() > MAX_STORAGES)
                entries.pollFirstEntry();
        }

        owners.put(data.backpackId(), storageId);
        if (owners.size() > MAX_ALIASES)
            owners.pollFirstEntry();
    }

    /** Clears decisions based on the old upgrade configuration or database. */
    public synchronized void clear() {
        revision++;
        owners.clear();
        entries.clear();
    }

    synchronized void beforeFullWrite(UUID requestId, UUID storageId, Map<Integer, UUID> slots,
            Map<UUID, byte[]> snapshots) {
        revision++;
        forgetChangedLink(requestId, storageId);
        invalidateIfModulesChanged(storageId, slots, snapshots);
    }

    synchronized void beforeModuleReplacement(UUID storageId, Map<Integer, UUID> slots, Map<UUID, byte[]> snapshots) {
        revision++;
        invalidateIfModulesChanged(storageId, slots, snapshots);
    }

    synchronized void beforeModuleUpdate(UUID storageId, Set<UUID> changedIds, Map<UUID, byte[]> snapshots) {
        revision++;
        Entry entry = entries.get(storageId);
        if (entry == null)
            return;

        for (UUID moduleId : changedIds) {
            if (entry.slots().containsValue(moduleId)
                    && !Arrays.equals(entry.snapshots().get(moduleId), snapshots.get(moduleId))) {
                entries.remove(storageId);
                return;
            }
        }
    }

    synchronized void beforeLinkWrite(UUID requestId, UUID storageId) {
        revision++;
        forgetChangedLink(requestId, storageId);
    }

    synchronized void beforeDisconnect(UUID hostId) {
        revision++;
        owners.values().removeIf(hostId::equals);
    }

    private void forgetChangedLink(UUID requestId, UUID storageId) {
        UUID known = owners.get(requestId);
        if (known != null && !known.equals(storageId))
            owners.remove(requestId);
    }

    private void invalidateIfModulesChanged(UUID storageId, Map<Integer, UUID> slots, Map<UUID, byte[]> snapshots) {
        Entry entry = entries.get(storageId);
        if (entry == null)
            return;
        if (!entry.slots().equals(slots)) {
            entries.remove(storageId);
            return;
        }
        for (UUID moduleId : slots.values()) {
            if (!Arrays.equals(entry.snapshots().get(moduleId), snapshots.get(moduleId))) {
                entries.remove(storageId);
                return;
            }
        }
    }
}
