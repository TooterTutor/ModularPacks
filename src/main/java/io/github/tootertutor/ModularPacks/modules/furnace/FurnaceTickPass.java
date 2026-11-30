package io.github.tootertutor.ModularPacks.modules.furnace;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Tracks which shared furnaces have already had a chance to advance during one
 * engine pass. An open furnace screen gets first claim.
 */
public final class FurnaceTickPass {

    private record Key(UUID storageId, UUID moduleId) {
    }

    private final Set<Key> claimed = new HashSet<>();

    public boolean claim(UUID storageId, UUID moduleId) {
        return claimed.add(new Key(storageId, moduleId));
    }
}
