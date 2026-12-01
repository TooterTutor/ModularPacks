package io.github.tootertutor.ModularPacks.listeners.backpack;

import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.ShulkerBox;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import io.github.tootertutor.ModularPacks.ModularPacksPlugin;
import io.github.tootertutor.ModularPacks.config.ScreenType;
import io.github.tootertutor.ModularPacks.data.BackpackData;
import io.github.tootertutor.ModularPacks.data.ItemStackCodec;
import io.github.tootertutor.ModularPacks.gui.BackpackMenuHolder;
import io.github.tootertutor.ModularPacks.gui.BackpackMenuRenderer;
import io.github.tootertutor.ModularPacks.gui.BackpackSettingsMenu;
import io.github.tootertutor.ModularPacks.gui.ColorPickerHolder;
import io.github.tootertutor.ModularPacks.gui.ModuleScreenHolder;
import io.github.tootertutor.ModularPacks.gui.ResourcePackMenuHolder;
import io.github.tootertutor.ModularPacks.gui.ScreenRouter;
import io.github.tootertutor.ModularPacks.gui.SettingsMenuHolder;
import io.github.tootertutor.ModularPacks.gui.SlotLayout;
import io.github.tootertutor.ModularPacks.item.Keys;
import io.github.tootertutor.ModularPacks.listeners.module.ModuleSocketHandler;
import io.github.tootertutor.ModularPacks.modules.furnace.FurnaceStateCodec;
import io.github.tootertutor.ModularPacks.storage.BackpackStorage;
import io.github.tootertutor.ModularPacks.storage.StoredStack;
import io.github.tootertutor.ModularPacks.util.ItemStacks;
import io.github.tootertutor.ModularPacks.util.Text;

/**
 * Main event listener for backpack inventory interactions.
 * Delegates complex logic to specialized service classes:
 * - BackpackSaveManager: Save debouncing
 * - SortingModGuard: Sorting mod detection
 * - BackpackInventoryService: Inventory operations
 * - ModuleSocketHandler: Module interactions
 */
public final class BackpackMenuListener implements Listener {

    private final ModularPacksPlugin plugin;
    private final BackpackMenuRenderer renderer;

    // Service instances
    private final BackpackSaveManager saveManager;
    private final SortingModGuard sortGuard;
    private final BackpackInventoryService inventoryService;
    private final BackpackVirtualStorageController virtualStorageController;
    private final ModuleSocketHandler moduleHandler;
    private final BackpackSharingHost sharingHost;
    private final BackpackSharingJoiner sharingJoiner;
    private final BackpackSettingsMenu settingsMenu;

    // UI-specific state (page navigation)
    private final Map<UUID, BackpackMenuHolder> resizingViews = new HashMap<>();
    private final Map<UUID, Integer> lastPageChangeTick = new HashMap<>();

    public BackpackMenuListener(ModularPacksPlugin plugin) {
        this(plugin, new BackpackMenuRenderer(plugin), new ScreenRouter(plugin));
    }

    public BackpackMenuListener(ModularPacksPlugin plugin, BackpackMenuRenderer renderer, ScreenRouter screens) {
        this.plugin = plugin;
        this.renderer = renderer;

        // Initialize service classes
        this.saveManager = new BackpackSaveManager(plugin, renderer);
        this.inventoryService = new BackpackInventoryService(plugin);
        this.virtualStorageController = new BackpackVirtualStorageController(plugin, renderer, saveManager);
        this.sortGuard = new SortingModGuard(plugin, renderer, inventoryService, saveManager);
        this.moduleHandler = new ModuleSocketHandler(plugin, renderer, screens, saveManager);
        this.sharingHost = new BackpackSharingHost(plugin, renderer, saveManager);
        this.sharingJoiner = new BackpackSharingJoiner(plugin, renderer, saveManager);
        this.settingsMenu = new BackpackSettingsMenu(plugin, sharingHost, sharingJoiner);
    }

    /** Flushes edits that are still being debounced before SQLite closes. */
    public void flushPendingSavesOnDisable() {
        saveManager.flushOnDisable();
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player player))
            return;

        var topHolder = e.getView().getTopInventory().getHolder();

        if (topHolder instanceof ResourcePackMenuHolder resourcePackHolder) {
            e.setCancelled(true);
            if (e.getRawSlot() >= 0 && e.getRawSlot() < e.getView().getTopInventory().getSize()) {
                plugin.resourcePacks().handleMenuClick(player, resourcePackHolder, e.getRawSlot());
            }
            return;
        }

        // Handle settings menu clicks
        if (topHolder instanceof SettingsMenuHolder settingsHolder) {
            e.setCancelled(true);
            if (e.getRawSlot() >= 0 && e.getRawSlot() < e.getView().getTopInventory().getSize()) {
                settingsMenu.handleClick(player, settingsHolder.backpackMenuHolder(), e.getRawSlot(), e.getClick());
            }
            return;
        }

        if (topHolder instanceof ColorPickerHolder colorHolder) {
            e.setCancelled(true);
            if (e.getRawSlot() >= 0 && e.getRawSlot() < e.getView().getTopInventory().getSize()) {
                settingsMenu.handleColorPickerClick(player, colorHolder.backpackMenuHolder(), e.getRawSlot(),
                        e.getClick());
            }
            return;
        }

        if (!(topHolder instanceof BackpackMenuHolder holder))
            return;
        if (holder.accessRevoked()) {
            e.setCancelled(true);
            return;
        }

        Inventory top = e.getView().getTopInventory();
        int topSize = top.getSize();

        if (e.getClickedInventory() == null)
            return;

        int now = Bukkit.getCurrentTick();

        boolean clickedTop = e.getClickedInventory().equals(top);
        int rawSlot = e.getRawSlot();

        int visibleStorage = SlotLayout.bottomRowStart(topSize);

        // Hard block: never allow swapping a backpack item into an open backpack
        if (isBackpackHotbarSwap(player, e) || isBackpack(e.getCursor()) || isBackpack(e.getCurrentItem())) {
            e.setCancelled(true);
            Bukkit.getScheduler().runTask(plugin, player::updateInventory);
            return;
        }

        // Respect container rules (AllowShulkerBoxes / AllowBundles)
        if (clickedTop && rawSlot >= 0 && rawSlot < visibleStorage) {
            InventoryAction action = e.getAction();
            if (action == InventoryAction.PLACE_ALL
                    || action == InventoryAction.PLACE_ONE
                    || action == InventoryAction.PLACE_SOME
                    || action == InventoryAction.SWAP_WITH_CURSOR) {
                ItemStack cursor = e.getCursor();
                if (ItemStacks.isNotAir(cursor) && !plugin.cfg().isAllowedInBackpack(cursor)) {
                    e.setCancelled(true);
                    Bukkit.getScheduler().runTask(plugin, player::updateInventory);
                    return;
                }
                if (hasNestedBlacklistedItems(cursor)) {
                    e.setCancelled(true);
                    Bukkit.getScheduler().runTask(plugin, player::updateInventory);
                    sendNestedBlacklistMessage(player, cursor);
                    return;
                }
            }

            if (action == InventoryAction.HOTBAR_SWAP) {
                int btn = e.getHotbarButton();
                ItemStack equipmentItem = e.getClick() == ClickType.SWAP_OFFHAND
                        ? player.getInventory().getItemInOffHand()
                        : (btn >= 0 && btn <= 8 ? player.getInventory().getItem(btn) : null);
                if (ItemStacks.isNotAir(equipmentItem)) {
                    if (!plugin.cfg().isAllowedInBackpack(equipmentItem)) {
                        e.setCancelled(true);
                        Bukkit.getScheduler().runTask(plugin, player::updateInventory);
                        return;
                    }
                    if (hasNestedBlacklistedItems(equipmentItem)) {
                        e.setCancelled(true);
                        Bukkit.getScheduler().runTask(plugin, player::updateInventory);
                        sendNestedBlacklistMessage(player, equipmentItem);
                        return;
                    }
                }
            }
        }

        // Block BOTTOM inventory clicks with NOTHING action
        if (!clickedTop && e.getAction() == InventoryAction.NOTHING) {
            e.setCancelled(true);
            return;
        }

        // Detect sorting mod bursts
        boolean relevantToBackpack = clickedTop || e.getAction() == InventoryAction.MOVE_TO_OTHER_INVENTORY
                || e.getAction() == InventoryAction.COLLECT_TO_CURSOR
                || e.getAction() == InventoryAction.HOTBAR_SWAP;

        if (relevantToBackpack && sortGuard.isSortingModBurst(player, now)) {
            e.setCancelled(true);
            sortGuard.stabilizeAfterBurst(player, holder);
            return;
        }

        // Protect invalid slots on the last page
        if (clickedTop && holder.paginated()) {
            int raw = e.getRawSlot();

            if (raw >= 0 && raw < visibleStorage) {
                int remaining = holder.logicalSlots() - holder.page() * 45;
                int valid = Math.max(0, Math.min(45, remaining));
                valid = Math.min(valid, visibleStorage);

                if (raw >= valid) {
                    e.setCancelled(true);
                    return;
                }
            }
        }

        if (e.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
            virtualStorageController.handleCollectToCursor(e, player, holder);
            return;
        }

        if (clickedTop && rawSlot >= 0 && rawSlot < visibleStorage) {
            virtualStorageController.handleStorageClick(e, player, holder, rawSlot);
            return;
        }

        boolean shiftRightSortToggle = clickedTop
                && e.getClick() == ClickType.SHIFT_RIGHT
                && rawSlot == SlotLayout.sortButtonSlot(topSize, holder.upgradeSlots(), holder.paginated());

        // Shift-click handling
        if (!shiftRightSortToggle && e.getAction() == InventoryAction.MOVE_TO_OTHER_INVENTORY) {

            // Shift-click from top -> player
            if (clickedTop) {
                // Route socket clicks to module handler
                if (holder.upgradeSlots().contains(rawSlot)) {
                    moduleHandler.handleUpgradeSocketClick(e, player, holder, rawSlot);
                    return;
                }
                if (rawSlot >= visibleStorage) {
                    e.setCancelled(true);
                }
                return;
            }

            // Shift-click from player -> top: insert into logical storage
            e.setCancelled(true);

            ItemStack moving = e.getCurrentItem();
            if (ItemStacks.isAir(moving))
                return;
            if (isBackpack(moving)) {
                Bukkit.getScheduler().runTask(plugin, player::updateInventory);
                return;
            }
            if (!plugin.cfg().isAllowedInBackpack(moving)) {
                Bukkit.getScheduler().runTask(plugin, player::updateInventory);
                return;
            }
            if (hasNestedBlacklistedItems(moving)) {
                Bukkit.getScheduler().runTask(plugin, player::updateInventory);
                sendNestedBlacklistMessage(player, moving);
                return;
            }

            Bukkit.getScheduler().runTask(plugin, player::updateInventory);
            renderer.saveVisibleStorageToData(holder);

            ItemStack remainder = inventoryService.insertIntoBackpackLogical(holder, moving.clone());

            if (remainder == null || remainder.getAmount() <= 0) {
                e.setCurrentItem(null);
            } else {
                e.setCurrentItem(remainder);
            }

            renderer.render(holder);
            saveManager.markInteraction(player, holder);
            return;
        }

        // Protect nav row (except upgrade sockets)
        if (clickedTop && rawSlot >= visibleStorage) {

            if (holder.upgradeSlots().contains(rawSlot)) {
                moduleHandler.handleUpgradeSocketClick(e, player, holder, rawSlot);
                return;
            }

            int sortSlot = SlotLayout.sortButtonSlot(topSize, holder.upgradeSlots(), holder.paginated());
            if (sortSlot >= 0 && rawSlot == sortSlot) {
                e.setCancelled(true);
                ItemStack cursor = player.getItemOnCursor();
                if (ItemStacks.isNotAir(cursor)) {
                    Bukkit.getScheduler().runTask(plugin, player::updateInventory);
                    return;
                }

                boolean shiftRightClick = e.getClick() == ClickType.SHIFT_RIGHT;
                if (shiftRightClick) {
                    if (!beginExclusiveAction(player, holder))
                        return;
                    boolean locked = !holder.sortLocked();
                    plugin.repo().saveSortLock(holder.data().getEffectiveBackpackId(), locked);
                    holder.sortLocked(locked);
                    holder.data().sortLocked(locked);
                    player.sendMessage(Text.c(locked ? plugin.lang().text(player, "gui.feedback.locked")
                            : plugin.lang().text(player, "gui.feedback.unlocked")));
                    renderer.render(holder);
                    return;
                }

                if (e.getClick().isRightClick() && !e.getClick().isShiftClick()) {
                    if (holder.sortLocked()) {
                        player.sendMessage(Text.c(plugin.lang().text(player, "gui.feedback.sortLocked")));
                        return;
                    }

                    holder.sortMode(holder.sortMode().next());
                    renderer.render(holder);
                    return;
                }

                if (holder.sortLocked()) {
                    player.sendMessage(Text.c(plugin.lang().text(player, "gui.feedback.sortLocked")));
                    return;
                }

                inventoryService.sortBackpack(holder, renderer);
                renderer.render(holder);
                saveManager.markInteraction(player, holder);
                return;
            }

            // Mode button (now opens settings menu)
            int modeSlot = SlotLayout.modeButtonSlot(topSize, holder.upgradeSlots(), holder.paginated(), sortSlot);
            if (modeSlot >= 0 && rawSlot == modeSlot) {
                e.setCancelled(true);
                if (!holder.canConfigure(player, plugin.placedBackpacks())) {
                    player.sendMessage(Text.c(plugin.lang().text(player, "gui.settings.ownerOnly")));
                    return;
                }
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (holder.accessRevoked() || !player.isOnline()
                            || player.getOpenInventory().getTopInventory().getHolder() != holder)
                        return;
                    settingsMenu.openSettingsMenu(player, holder);
                });
                return;
            }

            if (holder.paginated()) {
                int prevSlot = SlotLayout.prevButtonSlot(topSize);
                int nextSlot = SlotLayout.nextButtonSlot(topSize);

                if (rawSlot == prevSlot || rawSlot == nextSlot) {
                    e.setCancelled(true);
                    ItemStack cursor = player.getItemOnCursor();
                    if (ItemStacks.isNotAir(cursor)) {
                        Bukkit.getScheduler().runTask(plugin, player::updateInventory);
                        return;
                    }

                    // Prevent duplicate page changes on the same tick (ALT+scroll protection)
                    UUID playerId = player.getUniqueId();
                    Integer lastChangeTick = lastPageChangeTick.get(playerId);
                    if (lastChangeTick != null && lastChangeTick == now) {
                        return;
                    }
                    lastPageChangeTick.put(playerId, now);

                    int direction = (rawSlot == prevSlot) ? -1 : 1;
                    changePage(player, holder, holder.page() + direction);
                    return;
                }
            }

            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (!(e.getWhoClicked() instanceof Player player))
            return;

        var topHolder = e.getView().getTopInventory().getHolder();

        if (!(topHolder instanceof BackpackMenuHolder holder))
            return;
        if (holder.accessRevoked()) {
            e.setCancelled(true);
            return;
        }

        int now = Bukkit.getCurrentTick();

        Inventory top = e.getView().getTopInventory();
        int topSize = top.getSize();

        int visibleStorage = SlotLayout.bottomRowStart(topSize);

        ItemStack cursor = e.getOldCursor();
        if (ItemStacks.isNotAir(cursor) && !plugin.cfg().isAllowedInBackpack(cursor)) {
            for (int rawSlot : e.getRawSlots()) {
                if (rawSlot >= 0 && rawSlot < visibleStorage) {
                    e.setCancelled(true);
                    Bukkit.getScheduler().runTask(plugin, player::updateInventory);
                    return;
                }
            }
        }
        if (hasNestedBlacklistedItems(cursor)) {
            for (int rawSlot : e.getRawSlots()) {
                if (rawSlot >= 0 && rawSlot < visibleStorage) {
                    e.setCancelled(true);
                    Bukkit.getScheduler().runTask(plugin, player::updateInventory);
                    sendNestedBlacklistMessage(player, cursor);
                    return;
                }
            }
        }

        boolean targetsTop = false;
        for (int rawSlot : e.getRawSlots()) {
            if (rawSlot >= 0 && rawSlot < topSize) {
                targetsTop = true;
                break;
            }
        }
        if (targetsTop && sortGuard.isSortingModBurst(player, now)) {
            e.setCancelled(true);
            sortGuard.stabilizeAfterBurst(player, holder);
            return;
        }

        for (int rawSlot : e.getRawSlots()) {
            if (rawSlot < topSize && rawSlot >= visibleStorage) {
                e.setCancelled(true);
                return;
            }
        }

        // Cancel drags that target invalid slots on the last page
        if (holder.paginated()) {
            int remaining = holder.logicalSlots() - holder.page() * 45;
            int valid = Math.max(0, Math.min(45, remaining));
            valid = Math.min(valid, visibleStorage);

            for (int rawSlot : e.getRawSlots()) {
                if (rawSlot < topSize && rawSlot >= 0 && rawSlot < visibleStorage && rawSlot >= valid) {
                    e.setCancelled(true);
                    return;
                }
            }
        }

        if (targetsTop) {
            virtualStorageController.handleDrag(e, player, holder, visibleStorage);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent e) {
        if (!(e.getPlayer() instanceof Player player))
            return;
        if (!(e.getView().getTopInventory().getHolder() instanceof BackpackMenuHolder holder))
            return;

        plugin.sessions().storageOpened(holder);
        if (!resizingViews.containsKey(player.getUniqueId())) {
            try {
                player.playSound(player.getLocation(), plugin.cfg().backpackOpenSound(), 1.0f, 1.0f);
            } catch (Exception ignored) {
            }
        }

        // Eject disallowed items on open
        Bukkit.getScheduler().runTask(plugin, () -> {
            Inventory top = player.getOpenInventory().getTopInventory();
            if (top.getHolder() != holder || holder.accessRevoked())
                return;
            BackpackMenuHolder openHolder = holder;

            EjectResult moved = ejectProhibitedFromData(player, openHolder);
            if (moved.backpacks > 0 || moved.blocked > 0) {
                renderer.render(openHolder);
                saveManager.markInteraction(player, openHolder);
                if (moved.backpacks > 0) {
                    player.sendMessage(Text
                            .c(plugin.lang().text(player, "gui.feedback.ejectedBackpacks", "count", moved.backpacks)));
                }
                if (moved.blocked > 0) {
                    player.sendMessage(
                            Text.c(plugin.lang().text(player, "gui.feedback.ejectedItems", "count", moved.blocked)));
                }
                player.updateInventory();
            }
        });
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        if (!(e.getPlayer() instanceof Player player))
            return;

        // MODULE SCREEN CLOSE
        if (e.getInventory().getHolder() instanceof ModuleScreenHolder msh) {
            BackpackData data = plugin.repo().loadOrCreate(msh.backpackId(), msh.backpackType());
            Inventory inv = e.getInventory();

            // Furnace-like: save as FurnaceStateCodec
            if (msh.screenType() == ScreenType.SMELTING
                    || msh.screenType() == ScreenType.BLASTING
                    || msh.screenType() == ScreenType.SMOKING) {

                byte[] existing = data.moduleStates().get(msh.moduleId());
                FurnaceStateCodec.State old = FurnaceStateCodec.decode(existing);

                FurnaceStateCodec.State fs = new FurnaceStateCodec.State();
                fs.input = inv.getItem(0);
                fs.fuel = inv.getItem(1);
                fs.output = inv.getItem(2);

                if (old != null) {
                    fs.burnTime = old.burnTime;
                    fs.burnTotal = old.burnTotal;
                    fs.cookTime = old.cookTime;
                    fs.cookTotal = old.cookTotal;
                    fs.xpStored = old.xpStored;
                }

                data.moduleStates().put(msh.moduleId(), FurnaceStateCodec.encode(fs));
                plugin.repo().saveChangedModules(data, Set.of(msh.moduleId()));
                plugin.sessions().moduleSaved(data, msh.moduleId());
                plugin.sessions().refreshLinkedBackpacksThrottled(msh.backpackId(), data);
                plugin.sessions().onRelatedInventoryClose(player, msh.backpackId());
                return;
            }

            // Everything else: save as ItemStackCodec
            ItemStack[] items = new ItemStack[inv.getSize()];
            for (int i = 0; i < items.length; i++) {
                items[i] = inv.getItem(i);
            }

            // Clear derived output slots
            switch (msh.screenType()) {
                case CRAFTING -> {
                    if (items.length > 0)
                        items[0] = null;
                }
                case STONECUTTER -> {
                    if (items.length > 1)
                        items[1] = null;
                }
                case SMITHING -> {
                    if (items.length > 3)
                        items[3] = null;
                }
                case ANVIL -> {
                    if (items.length > 2)
                        items[2] = null;
                }
                default -> {
                }
            }

            // Restock module state merging
            if ((msh.screenType() == ScreenType.HOPPER || msh.screenType() == ScreenType.DROPPER)
                    && isRestockModule(msh, data)) {
                byte[] merged = mergeRestockState(data, msh.moduleId(), msh.screenType(), items);
                items = ItemStackCodec.fromBytes(merged);

                byte[] snap = data.installedSnapshots().get(msh.moduleId());
                if (snap != null && snap.length > 0) {
                    try {
                        ItemStack[] snapArr = ItemStackCodec.fromBytes(snap);
                        if (snapArr.length > 0 && snapArr[0] != null) {
                            ItemMeta meta = snapArr[0].getItemMeta();
                            if (meta != null) {
                                String b64 = Base64.getEncoder().encodeToString(merged);
                                meta.getPersistentDataContainer().set(plugin.keys().MODULE_STATE_B64,
                                        PersistentDataType.STRING, b64);
                                snapArr[0].setItemMeta(meta);
                                data.installedSnapshots().put(msh.moduleId(),
                                        ItemStackCodec.toBytes(snapArr));
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }

            data.moduleStates().put(msh.moduleId(), ItemStackCodec.toBytes(items));
            plugin.repo().saveChangedModules(data, Set.of(msh.moduleId()));
            plugin.sessions().moduleSaved(data, msh.moduleId());
            plugin.sessions().refreshLinkedBackpacksThrottled(msh.backpackId(), data);
            plugin.sessions().onRelatedInventoryClose(player, msh.backpackId());
            return;
        }

        // BACKPACK CLOSE
        if (e.getInventory().getHolder() instanceof BackpackMenuHolder holder) {
            plugin.sessions().storageClosed(holder);
            if (resizingViews.get(player.getUniqueId()) == holder) {
                return;
            }

            // Revoked views may flush committed moves, but must not take more items.
            EjectResult moved = holder.accessRevoked()
                    ? new EjectResult(0, 0)
                    : ejectProhibitedFromData(player, holder);
            if (moved.backpacks > 0) {
                player.sendMessage(
                        Text.c(plugin.lang().text(player, "gui.feedback.ejectedBackpacks", "count", moved.backpacks)));
            }
            if (moved.blocked > 0) {
                player.sendMessage(
                        Text.c(plugin.lang().text(player, "gui.feedback.ejectedItems", "count", moved.blocked)));
            }

            if (moved.backpacks > 0 || moved.blocked > 0)
                renderer.refreshSharedStorage(holder);
            saveManager.flushSaveNow(player, holder);
            moduleHandler.refreshBackpackItemsFor(player, holder);
            plugin.sessions().refreshLinkedBackpacksThrottled(holder.backpackId(), holder.data());
            plugin.sessions().onRelatedInventoryClose(player, holder.backpackId());

            try {
                player.playSound(player.getLocation(), plugin.cfg().backpackCloseSound(), 1.0f, 1.0f);
            } catch (Exception ignored) {
            }

            sortGuard.clearPlayerData(player.getUniqueId());
            return;
        }

        plugin.sessions().onOtherInventoryClose(player);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player player = e.getPlayer();
        if (player == null)
            return;
        UUID playerId = player.getUniqueId();
        plugin.sessions().releaseAllFor(playerId);

        sortGuard.clearPlayerData(playerId);
        resizingViews.remove(playerId);
        lastPageChangeTick.remove(playerId);
    }

    private void changePage(Player player, BackpackMenuHolder holder, int newPage) {
        renderer.saveVisibleStorageToData(holder);

        int clamped = Math.max(0, Math.min(newPage, pageCount(holder) - 1));
        if (clamped == holder.page())
            return;

        if (!plugin.cfg().resizeGui()) {
            holder.page(clamped);
            renderer.render(holder);
            return;
        }

        // Reopen next tick (resize GUI mode)
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!holder.accessRevoked() && player.isOnline()
                    && player.getOpenInventory().getTopInventory().getHolder() == holder) {
                UUID playerId = player.getUniqueId();
                resizingViews.put(playerId, holder);
                try {
                    renderer.openMenu(player, holder.data(), holder.type(), clamped, holder.placedLocation());
                } finally {
                    resizingViews.remove(playerId, holder);
                }
            }
        });
    }

    private boolean beginExclusiveAction(Player player, BackpackMenuHolder holder) {
        if (!holder.canConfigure(player, plugin.placedBackpacks())) {
            player.sendMessage(Text.c(plugin.lang().text(player, "gui.settings.ownerOnly")));
            return false;
        }
        if (plugin.sessions().beginExclusiveAction(holder))
            return true;
        player.sendMessage(Text.c(plugin.lang().get(player, "gui.sharing.storageBusy",
                "&cClose the other linked backpack views before changing settings or upgrades.")));
        return false;
    }

    private int pageCount(BackpackMenuHolder holder) {
        if (!holder.paginated())
            return 1;
        int logical = holder.logicalSlots();
        return Math.max(1, (int) Math.ceil(logical / 45.0));
    }

    private EjectResult ejectProhibitedFromData(Player player, BackpackMenuHolder holder) {
        if (player == null || holder == null)
            return new EjectResult(0, 0);

        int movedBackpacks = 0;
        int movedBlocked = 0;

        BackpackStorage storage = plugin.backpackStorage().loadForMenu(holder.data(), holder.logicalSlots());

        for (int i = 0; i < storage.size(); i++) {
            StoredStack stored = storage.get(i);
            if (stored == null)
                continue;
            ItemStack it = stored.prototype();

            if (isBackpack(it)) {
                storage.clear(i);
                giveOrDropStored(player, stored);
                movedBackpacks++;
                continue;
            }

            if (!plugin.cfg().isAllowedInBackpack(it)) {
                storage.clear(i);
                giveOrDropStored(player, stored);
                movedBlocked++;
            }
        }

        if (movedBackpacks > 0 || movedBlocked > 0) {
            plugin.backpackStorage().stageMenuEdit(holder.data(), storage);
            Bukkit.getScheduler().runTask(plugin, player::updateInventory);
        }

        return new EjectResult(movedBackpacks, movedBlocked);
    }

    private void giveOrDrop(Player player, ItemStack item) {
        if (player == null || ItemStacks.isAir(item))
            return;
        var leftovers = player.getInventory().addItem(item);
        if (!leftovers.isEmpty()) {
            leftovers.values().forEach(leftover -> player.getWorld().dropItemNaturally(player.getLocation(), leftover));
        }
    }

    private void giveOrDropStored(Player player, StoredStack stored) {
        if (player == null || stored == null)
            return;
        ItemStack prototype = stored.prototype();
        long remaining = stored.count();
        while (remaining > 0) {
            int amount = Math.toIntExact(Math.min(remaining, prototype.getMaxStackSize()));
            giveOrDrop(player, plugin.backpackStorage().materialize(prototype, amount));
            remaining -= amount;
        }
    }

    private boolean isBackpackHotbarSwap(Player player, InventoryClickEvent e) {
        if (player == null || e == null)
            return false;
        if (e.getClick() == ClickType.SWAP_OFFHAND)
            return isBackpack(player.getInventory().getItemInOffHand());
        int btn = e.getHotbarButton();
        if (btn < 0 || btn > 8)
            return false;
        ItemStack hotbar = player.getInventory().getItem(btn);
        return isBackpack(hotbar);
    }

    private boolean isBackpack(ItemStack item) {
        if (ItemStacks.isAir(item) || !item.hasItemMeta())
            return false;
        ItemMeta meta = item.getItemMeta();
        if (meta == null)
            return false;
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        Keys keys = plugin.keys();
        return pdc.has(keys.BACKPACK_ID, PersistentDataType.STRING)
                && pdc.has(keys.BACKPACK_TYPE, PersistentDataType.STRING);
    }

    private boolean isRestockModule(ModuleScreenHolder msh, BackpackData data) {
        if (msh == null || data == null)
            return false;
        byte[] snap = data.installedSnapshots().get(msh.moduleId());
        if (snap == null || snap.length == 0)
            return false;
        ItemStack[] arr;
        try {
            arr = ItemStackCodec.fromBytes(snap);
        } catch (Exception ex) {
            return false;
        }
        if (arr.length == 0 || arr[0] == null || !arr[0].hasItemMeta())
            return false;
        ItemMeta meta = arr[0].getItemMeta();
        if (meta == null)
            return false;
        String type = meta.getPersistentDataContainer().get(plugin.keys().MODULE_TYPE, PersistentDataType.STRING);
        return type != null && type.equalsIgnoreCase("Restock");
    }

    private byte[] mergeRestockState(BackpackData data, UUID moduleId, ScreenType screenType, ItemStack[] viewItems) {
        ItemStack[] stored = readRestockStoredState(data, moduleId);

        if (screenType == ScreenType.DROPPER) {
            for (int i = 0; i < 9; i++) {
                stored[i] = (viewItems != null && i < viewItems.length) ? sanitizeGhost(viewItems[i]) : null;
            }
        } else if (screenType == ScreenType.HOPPER) {
            int threshold = 16;
            if (viewItems != null && viewItems.length > 2 && ItemStacks.isNotAir(viewItems[2])) {
                int amt = viewItems[2].getAmount();
                if (amt > 0)
                    threshold = Math.max(1, Math.min(64, amt));
            }
            stored[9] = makeRestockThresholdMarker(threshold);
        }

        return ItemStackCodec.toBytes(stored);
    }

    private ItemStack[] readRestockStoredState(BackpackData data, UUID moduleId) {
        ItemStack[] out = new ItemStack[10];

        int threshold = plugin.cfg().getInt("Upgrades.Restock.RestockThreshold", 16);
        threshold = Math.max(1, Math.min(64, threshold));
        out[9] = makeRestockThresholdMarker(threshold);

        if (data == null || moduleId == null)
            return out;
        byte[] existing = data.moduleStates().get(moduleId);
        if (existing == null || existing.length == 0)
            return out;

        ItemStack[] arr;
        try {
            arr = ItemStackCodec.fromBytes(existing);
        } catch (Exception ex) {
            return out;
        }

        int limit = Math.min(9, arr.length);
        for (int i = 0; i < limit; i++) {
            out[i] = sanitizeGhost(arr[i]);
        }

        if (arr.length > 9 && ItemStacks.isNotAir(arr[9])) {
            int amt = arr[9].getAmount();
            if (amt > 0)
                out[9] = makeRestockThresholdMarker(amt);
        } else if (arr.length > 2 && ItemStacks.isNotAir(arr[2])) {
            int amt = arr[2].getAmount();
            if (amt > 0)
                out[9] = makeRestockThresholdMarker(amt);
        }

        return out;
    }

    private ItemStack sanitizeGhost(ItemStack it) {
        if (ItemStacks.isAir(it))
            return null;
        ItemStack s = it.clone();
        s.setAmount(1);
        return s;
    }

    private ItemStack makeRestockThresholdMarker(int threshold) {
        int t = Math.max(1, Math.min(64, threshold));
        ItemStack marker = new ItemStack(org.bukkit.Material.CHEST);
        marker.setAmount(t);
        ItemMeta meta = marker.getItemMeta();
        if (meta != null) {
            meta.displayName(net.kyori.adventure.text.Component.text("Restock Threshold"));
            marker.setItemMeta(meta);
        }
        return marker;
    }

    private boolean hasNestedBlacklistedItems(ItemStack stack) {
        return !collectNestedBlacklistedMaterials(stack).isEmpty();
    }

    private Set<Material> collectNestedBlacklistedMaterials(ItemStack stack) {
        Set<Material> blacklist = plugin.cfg().backpackInsertBlacklist();
        if (ItemStacks.isAir(stack) || blacklist == null || blacklist.isEmpty()) {
            return Set.of();
        }

        LinkedHashSet<Material> blocked = new LinkedHashSet<>();
        scanNestedContainersForBlacklisted(stack, blacklist, blocked, 0);
        return blocked;
    }

    private void scanNestedContainersForBlacklisted(ItemStack stack, Set<Material> blacklist,
            LinkedHashSet<Material> blocked, int depth) {
        if (ItemStacks.isAir(stack) || depth >= 8) {
            return;
        }

        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return;
        }

        if (meta instanceof BundleMeta bundleMeta) {
            List<ItemStack> items = bundleMeta.getItems();
            if (items == null || items.isEmpty()) {
                return;
            }
            for (ItemStack nested : items) {
                collectBlockedFromNestedItem(nested, blacklist, blocked, depth + 1);
            }
            return;
        }

        if (meta instanceof BlockStateMeta blockStateMeta
                && blockStateMeta.getBlockState() instanceof ShulkerBox shulkerBox) {
            for (ItemStack nested : shulkerBox.getInventory().getContents()) {
                collectBlockedFromNestedItem(nested, blacklist, blocked, depth + 1);
            }
        }
    }

    private void collectBlockedFromNestedItem(ItemStack nested, Set<Material> blacklist,
            LinkedHashSet<Material> blocked, int depth) {
        if (ItemStacks.isAir(nested)) {
            return;
        }
        if (blacklist.contains(nested.getType())) {
            blocked.add(nested.getType());
        }
        scanNestedContainersForBlacklisted(nested, blacklist, blocked, depth);
    }

    private void sendNestedBlacklistMessage(Player player, ItemStack stack) {
        if (player == null || ItemStacks.isAir(stack)) {
            return;
        }

        Set<Material> blocked = collectNestedBlacklistedMaterials(stack);
        if (blocked.isEmpty()) {
            return;
        }

        String blockedList = blocked.stream()
                .map(this::prettyMaterialName)
                .collect(Collectors.joining(", "));

        player.sendMessage(Text.c(plugin.lang().text(player, "gui.feedback.nestedBlacklist", "item",
                prettyMaterialName(stack.getType()), "blocked", blockedList)));
    }

    private String prettyMaterialName(Material material) {
        if (material == null) {
            return "Unknown";
        }

        String[] parts = material.name().toLowerCase(Locale.ROOT).split("_");
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append(' ');
            }
            out.append(Character.toUpperCase(part.charAt(0)));
            if (part.length() > 1) {
                out.append(part.substring(1));
            }
        }
        return out.toString();
    }

    private record EjectResult(int backpacks, int blocked) {
    }
}
