package io.github.tootertutor.ModularPacks.data;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import io.github.tootertutor.ModularPacks.storage.BackpackStorage;

/**
 * Backpack persistent state (per backpack UUID).
 * - contents: full logical storage (rows*9), NOT just current page
 * - installedModules: slotIndex (0..upgradeSlots-1) -> moduleId
 * - installedSnapshots: moduleId -> serialized ItemStack snapshot (fallback
 * safety)
 */
public final class BackpackData {

    private final UUID backpackId;
    private String backpackType;

    // A shared menu group owns one logical storage state, not one copy per viewer.
    private MenuContents contents = new MenuContents();

    private static final class MenuContents {
        private byte[] encoded;
        private BackpackStorage decoded;
        private boolean needsEncoding;
        private long revision;
    }

    public void useMenuContentsFrom(BackpackData active) {
        if (!getEffectiveBackpackId().equals(active.getEffectiveBackpackId())) {
            throw new IllegalArgumentException("Backpack menu storage owners do not match");
        }
        contents = active.contents;
    }

    public boolean sharesMenuContentsWith(BackpackData other) {
        return contents == other.contents;
    }

    private final Map<Integer, UUID> installedModules = new HashMap<>();
    private final Map<UUID, byte[]> installedSnapshots = new HashMap<>();
    private final Map<UUID, byte[]> moduleStates = new HashMap<>();

    // Sharing fields
    private boolean isShared = false;
    private String sharePassword = "";
    private UUID shareHostId = null; // null if this is the host, otherwise UUID of the host backpack

    // Sort fields
    private boolean sortLocked = false;

    private boolean placedPublic = true; // Per physical backpack, never inherited from its host.

    public boolean placedPublic() {
        return placedPublic;
    }

    public void placedPublic(boolean allowed) {
        placedPublic = allowed;
    }

    // Effective host's optional restriction on direct module interactions.
    private UUID moduleAccessOwner;

    public UUID moduleAccessOwner() {
        return moduleAccessOwner;
    }

    public void moduleAccessOwner(UUID owner) {
        moduleAccessOwner = owner;
    }

    // Settings fields
    private String backpackName = ""; // Empty string means use default type name

    public BackpackData(UUID backpackId, String backpackType) {
        this.backpackId = backpackId;
        this.backpackType = backpackType;
    }

    public UUID backpackId() {
        return backpackId;
    }

    public String backpackType() {
        return backpackType;
    }

    public void backpackType(String type) {
        this.backpackType = type;
    }

    public byte[] contentsBytes() {
        return contents.encoded;
    }

    public void contentsBytes(byte[] bytes) {
        contents.revision++;
        contents.encoded = bytes;
        contents.decoded = null;
        contents.needsEncoding = false;
    }

    public BackpackStorage decodedContentsCopy() {
        return contents.decoded == null ? null : contents.decoded.copy();
    }

    public void cacheDecodedContents(BackpackStorage contents) {
        if (this.contents.decoded == null) {
            this.contents.decoded = contents.copy();
        }
    }

    public void stageDecodedContents(BackpackStorage contents) {
        this.contents.decoded = contents.copy();
        this.contents.revision++;
        this.contents.needsEncoding = true;
    }

    public boolean needsStorageEncoding() {
        return contents.needsEncoding;
    }

    public long storageRevision() {
        return contents.revision;
    }

    /** Accepts background output only if it still represents an unsaved edit. */
    public void cacheEncodedContentsIfCurrent(long revision, byte[] encoded) {
        if (contents.needsEncoding && contents.revision == revision) {
            cacheEncodedContents(encoded);
        }
    }

    /** Caches a completed encoding without invalidating the live decoded slots. */
    public void cacheEncodedContents(byte[] encoded) {
        contents.encoded = encoded;
        contents.needsEncoding = false;
    }

    public void replaceModulesFrom(BackpackData current) {
        if (current == this)
            return;
        installedModules.clear();
        installedModules.putAll(current.installedModules);
        installedSnapshots.clear();
        installedSnapshots.putAll(current.installedSnapshots);
        moduleStates.clear();
        moduleStates.putAll(current.moduleStates);
    }

    public Map<Integer, UUID> installedModules() {
        return installedModules;
    }

    public Map<UUID, byte[]> installedSnapshots() {
        return installedSnapshots;
    }

    public Map<UUID, byte[]> moduleStates() {
        return moduleStates;
    }

    public boolean isShared() {
        return isShared;
    }

    public void setShared(boolean shared) {
        this.isShared = shared;
    }

    public String sharePassword() {
        return sharePassword;
    }

    public void sharePassword(String password) {
        this.sharePassword = password == null ? "" : password;
    }

    public UUID shareHostId() {
        return shareHostId;
    }

    public void shareHostId(UUID hostId) {
        if (!java.util.Objects.equals(this.shareHostId, hostId)) {
            MenuContents detached = new MenuContents();
            detached.encoded = contents.encoded;
            detached.decoded = contents.decoded;
            detached.needsEncoding = contents.needsEncoding;
            detached.revision = contents.revision + 1;
            contents = detached;
        }
        this.shareHostId = hostId;
    }

    public boolean sortLocked() {
        return sortLocked;
    }

    public void sortLocked(boolean locked) {
        this.sortLocked = locked;
    }

    /**
     * Get the effective backpack ID to load data from.
     * If this backpack is joined to a host, return the host ID; otherwise return
     * this backpack's ID.
     */
    public UUID getEffectiveBackpackId() {
        return shareHostId != null ? shareHostId : backpackId;
    }

    /**
     * Check if this backpack is a host (shared but has no host ID).
     */
    public boolean isShareHost() {
        return isShared && shareHostId == null;
    }

    public String backpackName() {
        return backpackName == null ? "" : backpackName;
    }

    public void backpackName(String name) {
        this.backpackName = name == null ? "" : name;
    }

}
