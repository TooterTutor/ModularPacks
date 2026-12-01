package io.github.tootertutor.ModularPacks.data;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Bounded snapshots of committed module rows; never caches inventory contents.
 */
final class ModuleTickStateCache {

    private static final int MAX_STORAGES = 256;
    private static final int MAX_ALIASES = 512;
    private static final int MAX_BYTES_PER_STORAGE = 128 * 1024;

    private final LinkedHashMap<UUID, Alias> aliases = new LinkedHashMap<>(16, 0.75f, true);
    private final LinkedHashMap<UUID, Storage> storages = new LinkedHashMap<>(16, 0.75f, true);

    private record Alias(UUID storageId, UUID hostId, boolean shared, String password) {
    }

    private record Storage(String type, String name, boolean sortLocked, Map<Integer, UUID> slots,
            Map<UUID, byte[]> snapshots, Map<UUID, byte[]> states) {
    }

    synchronized BackpackData find(UUID backpackId) {
        Alias alias = aliases.get(backpackId);
        if (alias == null)
            return null;

        Storage storage = storages.get(alias.storageId());
        if (storage == null)
            return null;

        var result = new BackpackData(backpackId, storage.type());
        result.shareHostId(alias.hostId());
        result.setShared(alias.shared());
        result.sharePassword(alias.password());
        result.backpackName(storage.name());
        result.sortLocked(storage.sortLocked());
        result.installedModules().putAll(storage.slots());
        copyBlobs(storage.snapshots(), result.installedSnapshots());
        copyBlobs(storage.states(), result.moduleStates());
        return result;
    }

    synchronized void remember(BackpackData data) {
        UUID owner = data.getEffectiveBackpackId();
        if (!fits(data.installedSnapshots(), data.moduleStates()))
            return;

        Map<UUID, byte[]> snapshots = new HashMap<>();
        Map<UUID, byte[]> states = new HashMap<>();
        copyBlobs(data.installedSnapshots(), snapshots);
        copyBlobs(data.moduleStates(), states);
        storages.put(owner, new Storage(data.backpackType(), data.backpackName(), data.sortLocked(),
                Map.copyOf(data.installedModules()), snapshots, states));
        aliases.put(data.backpackId(), new Alias(owner, data.shareHostId(), data.isShared(), data.sharePassword()));
        if (storages.size() > MAX_STORAGES)
            storages.pollFirstEntry();
        if (aliases.size() > MAX_ALIASES)
            aliases.pollFirstEntry();
    }

    /** Called only after a worker transaction commits a module delta. */
    synchronized void updateModules(BackpackData data, Set<UUID> changedIds) {
        UUID owner = data.getEffectiveBackpackId();
        Storage storage = storages.get(owner);
        if (storage == null)
            return;

        for (UUID id : changedIds) {
            if (storage.slots().containsValue(id)) {
                putBlob(storage.snapshots(), id, data.installedSnapshots().get(id));
                putBlob(storage.states(), id, data.moduleStates().get(id));
            }
        }
        if (!fits(storage.snapshots(), storage.states()))
            storages.remove(owner);
    }

    synchronized void updateSnapshot(UUID owner, UUID moduleId, byte[] snapshot) {
        Storage storage = storages.get(owner);
        if (storage == null || !storage.slots().containsValue(moduleId))
            return;
        putBlob(storage.snapshots(), moduleId, snapshot);
        if (!fits(storage.snapshots(), storage.states()))
            storages.remove(owner);
    }

    synchronized void invalidateStorage(UUID storageId) {
        storages.remove(storageId);
    }

    synchronized void invalidateAlias(UUID backpackId) {
        aliases.remove(backpackId);
    }

    synchronized void disconnect(UUID hostId) {
        aliases.values().removeIf(alias -> hostId.equals(alias.hostId()));
    }

    synchronized void clear() {
        aliases.clear();
        storages.clear();
    }

    private static boolean fits(Map<UUID, byte[]> snapshots, Map<UUID, byte[]> states) {
        long bytes = 0;
        for (byte[] blob : snapshots.values()) {
            if (blob != null)
                bytes += blob.length;
        }
        for (byte[] blob : states.values()) {
            if (blob != null)
                bytes += blob.length;
        }
        return bytes <= MAX_BYTES_PER_STORAGE;
    }

    private static void copyBlobs(Map<UUID, byte[]> source, Map<UUID, byte[]> target) {
        source.forEach((id, blob) -> putBlob(target, id, blob));
    }

    private static void putBlob(Map<UUID, byte[]> target, UUID id, byte[] blob) {
        if (blob == null) {
            target.remove(id);
        } else {
            target.put(id, blob.clone());
        }
    }
}
