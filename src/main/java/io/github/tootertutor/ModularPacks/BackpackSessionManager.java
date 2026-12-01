package io.github.tootertutor.ModularPacks;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import io.github.tootertutor.ModularPacks.api.ModularPacksAPI;
import io.github.tootertutor.ModularPacks.api.modules.IModule;
import io.github.tootertutor.ModularPacks.config.BackpackTypeDef;
import io.github.tootertutor.ModularPacks.data.BackpackData;
import io.github.tootertutor.ModularPacks.gui.BackpackMenuHolder;
import io.github.tootertutor.ModularPacks.gui.ColorPickerHolder;
import io.github.tootertutor.ModularPacks.gui.ModuleScreenHolder;
import io.github.tootertutor.ModularPacks.gui.PumpSettingsHolder;
import io.github.tootertutor.ModularPacks.gui.ResourcePackMenuHolder;
import io.github.tootertutor.ModularPacks.gui.SettingsMenuHolder;
import io.github.tootertutor.ModularPacks.item.BackpackItems;
import io.github.tootertutor.ModularPacks.item.Keys;
import io.github.tootertutor.ModularPacks.modules.quiver.QuiverSelectionMenuHolder;
import io.github.tootertutor.ModularPacks.util.ItemStacks;
import io.github.tootertutor.ModularPacks.util.Text;

/**
 * Tracks active backpack "sessions" (open backpack GUI or a module GUI for that
 * backpack) and provides linked-backpack item refreshes.
 */
public final class BackpackSessionManager {

    private static final int LINKED_REFRESH_MIN_TICKS = 20; // 1s, throttled for engines
    private static final int CLEANUP_INTERVAL_TICKS = 6000; // 5 minutes
    private static final int CLEANUP_INACTIVE_TICKS = 72000; // 1 hour
    private static final int EXCLUSIVE_TRANSITION_TICKS = 12;

    private final ModularPacksPlugin plugin;
    private final BackpackItems backpackItems;

    // Physical backpack -> viewer IDs. Private backpacks and structural settings
    // remain exclusive.
    private final Map<UUID, Set<UUID>> viewersByBackpack = new HashMap<>();
    private final Map<UUID, UUID> sessionStorageOwners = new HashMap<>();

    // Effective owner -> live main storage menus, each with its own page and
    // cursor.
    private final Map<UUID, Set<BackpackMenuHolder>> storageViews = new HashMap<>();
    private final Map<UUID, ExclusiveAction> exclusiveActions = new HashMap<>();

    private record ExclusiveAction(UUID viewerId, int untilTick) {
    }

    private record ModuleKey(UUID host, UUID module) {
    }

    private record ModuleEditor(BackpackMenuHolder source, Inventory inventory) {
        boolean active() {
            return source.viewer().isOnline()
                    && source.viewer().getOpenInventory().getTopInventory() == inventory;
        }
    }

    private final Map<ModuleKey, ModuleEditor> moduleEditors = new HashMap<>();

    public boolean mayUseModules(BackpackMenuHolder source) {
        Player player = source.viewer();
        if (source.accessRevoked())
            return false;
        UUID owner = source.data().moduleAccessOwner();
        if (owner != null && !owner.equals(player.getUniqueId()))
            return false;
        if (!source.isPlacedContext())
            return true;
        var placed = plugin.placedBackpacks().getAt(source.placedLocation());
        return placed != null && source.backpackId().equals(placed.backpackId())
                && (source.data().placedPublic() || placed.isOwnedBy(player.getUniqueId()));
    }

    private ModuleKey moduleKey(BackpackMenuHolder source, UUID module) {
        return new ModuleKey(source.data().getEffectiveBackpackId(), module);
    }

    public boolean moduleInUse(BackpackMenuHolder source, UUID module) {
        var key = moduleKey(source, module);
        var editor = moduleEditors.get(key);
        if (editor == null)
            return false;
        if (editor.active())
            return true;
        moduleEditors.remove(key);
        return false;
    }

    /**
     * Run outside inventory events. Close saves the editor's inputs before
     * returning.
     */
    public void closeModuleEditor(BackpackMenuHolder source, UUID module) {
        closeModuleEditor(moduleKey(source, module));
    }

    private void closeModuleEditor(ModuleKey key) {
        var editor = moduleEditors.get(key);
        if (editor != null && editor.active())
            editor.source().viewer().closeInventory(InventoryCloseEvent.Reason.PLUGIN);
        moduleEditors.remove(key, editor);
    }

    public void openModuleEditor(BackpackMenuHolder source, UUID module, Runnable open) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player player = source.viewer();
            if (!player.isOnline() || player.getOpenInventory().getTopInventory().getHolder() != source
                    || !mayUseModules(source) || !source.data().installedModules().containsValue(module))
                return;
            var key = moduleKey(source, module);
            if (moduleInUse(source, module)) {
                // The host owner can take over from a guest who will not close it.
                if (source.data().shareHostId() != null || !source.canConfigure(player, plugin.placedBackpacks())) {
                    player.sendMessage(Text.c(plugin.lang().text(player, "gui.feedback.moduleInUse")));
                    return;
                }
                closeModuleEditor(key);
            }
            Inventory from = player.getOpenInventory().getTopInventory();
            open.run();
            Inventory opened = player.getOpenInventory().getTopInventory();
            if (opened != from && isViewerStillInSession(player.getUniqueId(), source.backpackId())) {
                moduleEditors.put(key, new ModuleEditor(source, opened));
            }
        });
    }

    /**
     * Apply an owner-only override to the live sharing group and close affected
     * editors.
     */
    public void moduleAccessChanged(BackpackMenuHolder source, UUID owner) {
        UUID host = source.data().getEffectiveBackpackId();
        source.data().moduleAccessOwner(owner);
        for (BackpackMenuHolder peer : activeStorageViews(host))
            peer.data().moduleAccessOwner(owner);
        for (var entry : Map.copyOf(moduleEditors).entrySet()) {
            if (!host.equals(entry.getKey().host()))
                continue;
            var editor = entry.getValue();
            editor.source().data().moduleAccessOwner(owner);
            if (owner != null && !owner.equals(editor.source().viewer().getUniqueId()))
                closeModuleEditor(entry.getKey());
        }
    }

    /**
     * Publish committed edits without replacing a peer's live storage or placement
     * metadata.
     */
    public void moduleSaved(BackpackData data, UUID module) {
        for (BackpackMenuHolder view : activeStorageViews(data.getEffectiveBackpackId())) {
            if (view.accessRevoked())
                continue;
            copyModule(data.moduleStates(), view.data().moduleStates(), module);
            copyModule(data.installedSnapshots(), view.data().installedSnapshots(), module);
            view.data().installedModules().forEach((socket, id) -> {
                if (module.equals(id))
                    plugin.getBackpackMenuRenderer().renderUpgradeSocket(view, socket);
            });
        }
    }

    private static void copyModule(Map<UUID, byte[]> from, Map<UUID, byte[]> to, UUID module) {
        byte[] state = from.get(module);
        if (state == null)
            to.remove(module);
        else
            to.put(module, state);
    }

    public void socketsChanged(BackpackMenuHolder source, int socket) {
        plugin.getBackpackMenuRenderer().renderUpgradeSocket(source, socket);
        for (BackpackMenuHolder peer : storagePeers(source)) {
            if (peer.accessRevoked())
                continue;
            peer.data().replaceModulesFrom(source.data());
            plugin.getBackpackMenuRenderer().renderUpgradeSocket(peer, socket);
        }
    }

    // backpackId -> last refresh tick
    private final Map<UUID, Integer> lastLinkedRefreshTick = new HashMap<>();

    private int lastCleanupTick = 0;

    public BackpackSessionManager(ModularPacksPlugin plugin) {
        this.plugin = plugin;
        this.backpackItems = new BackpackItems(plugin);
    }

    public UUID lockedTo(UUID backpackId) {
        if (backpackId == null)
            return null;
        for (UUID viewerId : viewersByBackpack.getOrDefault(backpackId, Set.of())) {
            if (holdsSession(viewerId, backpackId))
                return viewerId;
        }
        return null;
    }

    public String lockedToName(UUID backpackId) {
        UUID viewer = lockedTo(backpackId);
        if (viewer == null)
            return null;
        Player p = Bukkit.getPlayer(viewer);
        return p == null ? null : p.getName();
    }

    /**
     * Returns the viewer holding any lock in this backpack's sharing group.
     * Event-driven modules use this to avoid racing a stale open shared GUI.
     */
    public UUID lockedViewerInGroup(UUID backpackId) {
        if (backpackId == null)
            return null;

        Set<UUID> group = sharingGroup(backpackId);
        for (UUID memberId : group) {
            UUID viewerId = lockedTo(memberId);
            if (viewerId != null)
                return viewerId;
        }
        return null;
    }

    /**
     * Admits parallel storage menus for linked or publicly accessible placed
     * backpacks. An active module editor can coexist with storage, while
     * structural settings and admin overrides still control the entire group.
     */
    public boolean tryLock(Player viewer, UUID backpackId, boolean adminOverride) {
        if (viewer == null || backpackId == null)
            return false;

        UUID viewerId = viewer.getUniqueId();
        if (!adminOverride && viewersByBackpack.getOrDefault(backpackId, Set.of()).contains(viewerId)
                && isViewerStillInSession(viewerId, backpackId))
            return true;

        Set<UUID> group = sharingGroup(backpackId);
        if (adminOverride) {
            closeGroupSessions(group, viewerId);
        } else {
            for (UUID id : group) {
                for (UUID other : viewersByBackpack.getOrDefault(id, Set.of())) {
                    if (other.equals(viewerId) || !holdsSession(other, id))
                        continue;
                    Player player = Bukkit.getPlayer(other);
                    if (isParallelModuleEditor(id, other))
                        continue;
                    if (transitioning(id, other) || player == null)
                        return false;
                    var top = player.getOpenInventory().getTopInventory().getHolder();
                    var menu = top instanceof BackpackMenuHolder storage ? storage
                            : top instanceof SettingsMenuHolder settings ? settings.backpackMenuHolder() : null;
                    if (menu == null || !menu.backpackId().equals(id) || !permitsParallelViews(menu))
                        return false;
                }
            }
        }

        viewersByBackpack.computeIfAbsent(backpackId, id -> new HashSet<>()).add(viewerId);
        return true;
    }

    private boolean isParallelModuleEditor(UUID physicalId, UUID viewer) {
        for (ModuleEditor editor : moduleEditors.values()) {
            var source = editor.source();
            if (source.backpackId().equals(physicalId) && source.viewer().getUniqueId().equals(viewer)
                    && editor.active()) {
                return permitsParallelViews(source);
            }
        }
        return false;
    }

    private boolean permitsParallelViews(BackpackMenuHolder menu) {
        return menu.data().isShared() || menu.data().shareHostId() != null
                || (menu.isPlacedContext() && menu.data().placedPublic());
    }

    public boolean prepareMenu(BackpackMenuHolder holder) {
        UUID owner = holder.data().getEffectiveBackpackId();
        for (BackpackMenuHolder active : activeStorageViews(owner)) {
            if (active.logicalSlots() != holder.logicalSlots())
                return false; // A configuration change cannot split live storage state.
            holder.data().useMenuContentsFrom(active.data());
            // Changing the sort lock requires exclusive access.
            holder.data().sortLocked(active.data().sortLocked());
            holder.sortLocked(active.sortLocked());
            break;
        }
        return true;
    }

    public void storageOpened(BackpackMenuHolder holder) {
        UUID owner = holder.data().getEffectiveBackpackId();
        sessionStorageOwners.put(holder.backpackId(), owner);
        storageViews.computeIfAbsent(owner, id -> new HashSet<>()).add(holder);
    }

    public void storageClosed(BackpackMenuHolder holder) {
        UUID owner = holder.data().getEffectiveBackpackId();
        var views = storageViews.get(owner);
        if (views != null) {
            views.remove(holder);
            if (views.isEmpty())
                storageViews.remove(owner);
        }
    }

    public Set<BackpackMenuHolder> storagePeers(BackpackMenuHolder holder) {
        var peers = new HashSet<>(activeStorageViews(holder.data().getEffectiveBackpackId()));
        peers.remove(holder);
        return peers;
    }

    /**
     * Applies the placement policy to existing views without touching linked
     * aliases.
     * Paper closes the exact revoked view after the click event and settles its
     * cursor.
     */
    public void placedAccessChanged(BackpackMenuHolder source, boolean publicAccess) {
        for (BackpackMenuHolder view : storagePeers(source)) {
            if (!view.isPlacedContext() || !source.backpackId().equals(view.backpackId()))
                continue;

            view.data().placedPublic(publicAccess);
            Player guest = view.viewer();
            var placed = plugin.placedBackpacks().getAt(view.placedLocation());
            if (publicAccess || (placed != null && placed.isOwnedBy(guest.getUniqueId())) || view.accessRevoked())
                continue;

            view.revokeAccess();
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!guest.isOnline() || guest.getOpenInventory().getTopInventory().getHolder() != view)
                    return;
                guest.closeInventory(InventoryCloseEvent.Reason.PLUGIN);
                guest.sendMessage(Text.c(plugin.lang().text(guest, "backpack.access.revoked")));
            });
        }
    }

    public void closeRevokedPlacedEditors(BackpackMenuHolder source) {
        for (var entry : Map.copyOf(moduleEditors).entrySet()) {
            var editor = entry.getValue();
            var origin = editor.source();
            if (!origin.isPlacedContext() || !source.backpackId().equals(origin.backpackId()))
                continue;
            origin.data().placedPublic(source.data().placedPublic());
            if (!mayUseModules(origin))
                closeModuleEditor(entry.getKey());
        }
    }

    private Set<BackpackMenuHolder> activeStorageViews(UUID owner) {
        var views = storageViews.get(owner);
        if (views == null)
            return Set.of();
        views.removeIf(holder -> !holder.viewer().isOnline()
                || holder.viewer().getOpenInventory().getTopInventory().getHolder() != holder);
        if (views.isEmpty())
            storageViews.remove(owner);
        return views;
    }

    public boolean beginExclusiveAction(BackpackMenuHolder holder) {
        if (!storagePeers(holder).isEmpty())
            return false;
        UUID viewerId = holder.viewer().getUniqueId();
        for (UUID id : sharingGroup(holder.backpackId())) {
            for (UUID other : viewersByBackpack.getOrDefault(id, Set.of())) {
                if (!viewerId.equals(other) && holdsSession(other, id))
                    return false;
            }
        }
        // Covers next-tick screen transitions and debounced socket edits.
        exclusiveActions.put(holder.backpackId(),
                new ExclusiveAction(viewerId, Bukkit.getCurrentTick() + EXCLUSIVE_TRANSITION_TICKS));
        return true;
    }

    private boolean transitioning(UUID backpackId, UUID viewerId) {
        ExclusiveAction action = exclusiveActions.get(backpackId);
        return action != null && action.viewerId().equals(viewerId)
                && Bukkit.getCurrentTick() - action.untilTick() <= 0;
    }

    private boolean holdsSession(UUID viewerId, UUID backpackId) {
        Player player = Bukkit.getPlayer(viewerId);
        return player != null && player.isOnline()
                && (transitioning(backpackId, viewerId) || isViewerStillInSession(viewerId, backpackId));
    }

    public void onOtherInventoryClose(Player player) {
        UUID viewerId = player.getUniqueId();
        for (var entry : viewersByBackpack.entrySet()) {
            if (entry.getValue().contains(viewerId))
                onRelatedInventoryClose(player, entry.getKey());
        }
    }

    /**
     * Called when the viewer closes any inventory related to this backpack. Unlock
     * happens after a short delay so transitions (backpack -> module, module ->
     * backpack) don't drop the lock, and so a cancelled module-open can be
     * recovered by re-opening the backpack UI.
     */
    public void onRelatedInventoryClose(Player viewer, UUID backpackId) {
        if (viewer == null || backpackId == null)
            return;

        UUID viewerId = viewer.getUniqueId();
        if (!viewersByBackpack.getOrDefault(backpackId, Set.of()).contains(viewerId))
            return;

        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            moduleEditors.values().removeIf(editor -> editor.source().viewer().getUniqueId().equals(viewerId)
                    && !editor.active());
            if (isViewerStillInSession(viewerId, backpackId))
                return;
            releaseViewer(backpackId, viewerId);
        }, 2L);
    }

    public void releaseAllFor(UUID viewerId) {
        if (viewerId == null)
            return;
        moduleEditors.values().removeIf(editor -> editor.source().viewer().getUniqueId().equals(viewerId));
        for (UUID backpackId : Set.copyOf(viewersByBackpack.keySet()))
            releaseViewer(backpackId, viewerId);
    }

    private void releaseViewer(UUID backpackId, UUID viewerId) {
        Set<UUID> viewers = viewersByBackpack.get(backpackId);
        if (viewers != null && viewers.remove(viewerId) && viewers.isEmpty()) {
            viewersByBackpack.remove(backpackId);
            sessionStorageOwners.remove(backpackId);
        }
        ExclusiveAction action = exclusiveActions.get(backpackId);
        if (action != null && action.viewerId().equals(viewerId))
            exclusiveActions.remove(backpackId);
    }

    /**
     * Refresh all online players' backpack items that point at this backpackId.
     * Throttled to avoid scanning inventories too frequently (magnet/feeding).
     */
    public void refreshLinkedBackpacksThrottled(UUID backpackId, BackpackData data) {
        if (backpackId == null || data == null)
            return;

        int now = Bukkit.getCurrentTick();

        // Periodic cleanup to prevent memory leak
        if (now - lastCleanupTick > CLEANUP_INTERVAL_TICKS) {
            moduleEditors.values().removeIf(editor -> !editor.active());
            cleanupInactiveSessions(now);
            lastCleanupTick = now;
        }

        int last = lastLinkedRefreshTick.getOrDefault(backpackId, -999999);
        if (now - last < LINKED_REFRESH_MIN_TICKS)
            return;
        lastLinkedRefreshTick.put(backpackId, now);

        BackpackTypeDef type = plugin.cfg().findType(data.backpackType());
        if (type == null)
            return;

        int totalSlots = type.rows() * 9;
        Keys keys = plugin.keys();

        for (Player p : Bukkit.getOnlinePlayers()) {
            ItemStack equipped = plugin.modelManager().equippedBackpack(p);
            if (isLinkedBackpack(keys, equipped, backpackId)
                    && backpackItems.refreshInPlace(equipped, type, backpackId, data, totalSlots)) {
                plugin.modelManager().backSlot().update(p, equipped);
                plugin.modelManager().scanPlayerForModels(p);
            }
            ItemStack[] contents = p.getInventory().getContents();
            if (contents != null) {
                for (int i = 0; i < contents.length; i++) {
                    ItemStack it = contents[i];
                    if (!isLinkedBackpack(keys, it, backpackId))
                        continue;
                    if (backpackItems.refreshInPlace(it, type, backpackId, data, totalSlots)) {
                        p.getInventory().setItem(i, it);
                    }
                }
            }

            ItemStack cursor = p.getItemOnCursor();
            if (isLinkedBackpack(keys, cursor, backpackId)) {
                if (backpackItems.refreshInPlace(cursor, type, backpackId, data, totalSlots)) {
                    p.setItemOnCursor(cursor);
                }
            }
        }
    }

    private boolean isViewerStillInSession(UUID viewerId, UUID backpackId) {
        Player p = Bukkit.getPlayer(viewerId);
        if (p == null || !p.isOnline())
            return false;

        var view = p.getOpenInventory();
        if (view == null)
            return false;

        var top = view.getTopInventory();
        if (top == null)
            return false;

        var holder = top.getHolder();
        if (holder instanceof BackpackMenuHolder bmh) {
            return backpackId.equals(bmh.backpackId());
        }
        if (holder instanceof ModuleScreenHolder msh) {
            return backpackId.equals(msh.backpackId());
        }
        if (holder instanceof QuiverSelectionMenuHolder qsh) {
            return backpackId.equals(qsh.backpackId());
        }

        if (holder instanceof SettingsMenuHolder settings)
            return backpackId.equals(settings.backpackId());
        if (holder instanceof ColorPickerHolder picker)
            return backpackId.equals(picker.backpackMenuHolder().backpackId());
        if (holder instanceof ResourcePackMenuHolder resource && resource.source() != null)
            return backpackId.equals(resource.source().backpackId());
        if (holder instanceof PumpSettingsHolder pump)
            return backpackId.equals(pump.backpackId());
        ExclusiveAction action = exclusiveActions.get(backpackId);
        if (top.getType() == InventoryType.ANVIL && action != null && action.viewerId().equals(viewerId))
            return true; // Settings' AnvilGUI dialogs do not expose our holder.

        // Check all registered modules for active sessions
        for (IModule module : ModularPacksAPI.getInstance().getModuleRegistry().getAllModules()) {
            UUID moduleBackpackId = module.getSessionBackpackId(p);
            if (moduleBackpackId != null && moduleBackpackId.equals(backpackId)) {
                return true;
            }
        }

        return false;
    }

    public void closeSession(UUID backpackId, String message) {
        closeSession(backpackId, message, null);
    }

    public void closeSession(UUID backpackId, String message, UUID exceptViewer) {
        for (UUID viewerId : Set.copyOf(viewersByBackpack.getOrDefault(backpackId, Set.of()))) {
            if (viewerId.equals(exceptViewer))
                continue;
            Player viewer = Bukkit.getPlayer(viewerId);
            if (viewer != null && isViewerStillInSession(viewerId, backpackId)) {
                viewer.sendMessage(Text.c(plugin.lang().text(viewer, message)));
                viewer.closeInventory();
            }
            releaseViewer(backpackId, viewerId);
        }
    }

    private void closeGroupSessions(Set<UUID> group, UUID exceptViewer) {
        for (UUID id : group) {
            for (UUID viewerId : Set.copyOf(viewersByBackpack.getOrDefault(id, Set.of()))) {
                if (viewerId.equals(exceptViewer))
                    continue;
                Player player = Bukkit.getPlayer(viewerId);
                if (player != null && isViewerStillInSession(viewerId, id)) {
                    player.sendMessage(Text.c("&cAnother player has taken over this backpack."));
                    player.closeInventory();
                }
                releaseViewer(id, viewerId);
            }
        }
    }

    private Set<UUID> sharingGroup(UUID backpackId) {
        Set<UUID> group = new HashSet<>();
        group.add(backpackId);

        String typeId = plugin.repo().findBackpackType(backpackId);
        if (typeId == null)
            return group;

        BackpackData data = plugin.repo().loadOrCreate(backpackId, typeId);
        if (data.isShareHost()) {
            group.addAll(plugin.repo().listJoinedBackpacks(backpackId));
        } else if (data.shareHostId() != null) {
            UUID hostId = data.shareHostId();
            group.add(hostId);
            group.addAll(plugin.repo().listJoinedBackpacks(hostId));
        }
        return group;
    }

    private static boolean isLinkedBackpack(Keys keys, ItemStack it, UUID backpackId) {
        if (keys == null || backpackId == null)
            return false;
        if (ItemStacks.isAir(it) || !it.hasItemMeta())
            return false;
        ItemMeta meta = it.getItemMeta();
        if (meta == null)
            return false;
        String idStr = meta.getPersistentDataContainer().get(keys.BACKPACK_ID, PersistentDataType.STRING);
        if (idStr == null)
            return false;
        try {
            return backpackId.equals(UUID.fromString(idStr));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /**
     * Remove entries from lastLinkedRefreshTick that haven't been accessed recently
     * to prevent unbounded memory growth.
     */
    private void cleanupInactiveSessions(int currentTick) {
        lastLinkedRefreshTick.entrySet().removeIf(entry -> (currentTick - entry.getValue()) > CLEANUP_INACTIVE_TICKS);
    }
}
