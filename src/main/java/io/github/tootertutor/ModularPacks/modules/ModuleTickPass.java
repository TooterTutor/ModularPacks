package io.github.tootertutor.ModularPacks.modules;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Claims for shared work that should run at most once in an engine pass. */
public final class ModuleTickPass {

    private record FurnaceKey(UUID storageId, UUID moduleId) {
    }

    private final Set<FurnaceKey> furnaces = new HashSet<>();
    private final Set<UUID> autocrafting = new HashSet<>();

    /** Open furnace screens get first claim before carried or placed work. */
    public boolean claimFurnace(UUID storageId, UUID moduleId) {
        return furnaces.add(new FurnaceKey(storageId, moduleId));
    }

    boolean claimAutocrafting(UUID storageId) {
        return autocrafting.add(storageId);
    }
}
