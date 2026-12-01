package io.github.tootertutor.ModularPacks.listeners.module;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import io.github.tootertutor.ModularPacks.ModularPacksPlugin;
import io.github.tootertutor.ModularPacks.config.Placeholders;
import io.github.tootertutor.ModularPacks.config.ScreenType;
import io.github.tootertutor.ModularPacks.data.ItemStackCodec;
import io.github.tootertutor.ModularPacks.gui.BackpackMenuHolder;
import io.github.tootertutor.ModularPacks.gui.BackpackMenuRenderer;
import io.github.tootertutor.ModularPacks.gui.PumpSettingsHolder;
import io.github.tootertutor.ModularPacks.gui.ScreenRouter;
import io.github.tootertutor.ModularPacks.item.BackpackItems;
import io.github.tootertutor.ModularPacks.item.Keys;
import io.github.tootertutor.ModularPacks.listeners.backpack.BackpackSaveManager;
import io.github.tootertutor.ModularPacks.modules.tank.TankExperience;
import io.github.tootertutor.ModularPacks.modules.tank.TankModuleLogic;
import io.github.tootertutor.ModularPacks.modules.tank.TankStateCodec;
import io.github.tootertutor.ModularPacks.util.ItemStacks;
import io.github.tootertutor.ModularPacks.util.Text;

/**
 * Handles all module socket interactions: installation, removal, toggling,
 * and module-specific actions (Tank, Feeding, Jukebox, Pump, Restock).
 */
public final class ModuleSocketHandler {

    private final ModularPacksPlugin plugin;
    private final BackpackMenuRenderer renderer;
    private final BackpackItems backpackItems;
    private final ScreenRouter screens;
    private final BackpackSaveManager saveManager;

    public ModuleSocketHandler(ModularPacksPlugin plugin, BackpackMenuRenderer renderer, ScreenRouter screens,
            BackpackSaveManager saveManager) {
        this.plugin = plugin;
        this.renderer = renderer;
        this.backpackItems = new BackpackItems(plugin);
        this.screens = screens;
        this.saveManager = saveManager;
    }

    public void handleUpgradeSocketClick(
            InventoryClickEvent e,
            Player player,
            BackpackMenuHolder holder,
            int invSlot) {
        e.setCancelled(true);
        if (!plugin.sessions().mayUseModules(holder)) {
            player.sendMessage(Text.c(plugin.lang().text(player, "gui.feedback.moduleAccessDenied")));
            return;
        }
        int socket = holder.upgradeSlots().indexOf(invSlot);
        if (socket < 0)
            return;
        ItemStack clicked = e.getCurrentItem();
        ItemStack cursor = e.getCursor();
        ClickType click = e.getClick();

        if (ItemStacks.isAir(cursor) && isModuleItem(clicked)
                && handleModuleSetting(player, holder, invSlot, clicked, click)) {
            return;
        }

        // Cursor has an item
        if (ItemStacks.isNotAir(cursor)) {
            // INSTALL: cursor has module, socket empty
            if (isModuleItem(cursor) && isEmptySocket(clicked)) {
                if (!mayChangeSockets(player, holder))
                    return;
                reloadModules(holder);
                if (holder.data().installedModules().get(socket) == null)
                    installModuleFromCursor(player, holder, invSlot, cursor);
                return;
            }

            // TANK: bucket interactions on the installed tank module
            if (isTankModule(clicked)) {
                reloadModules(holder);
                if (!isCurrentSocket(holder, socket, clicked))
                    return;
                ItemStack updated = handleTankCursorClick(player, holder, clicked, cursor);
                if (updated != null) {
                    saveTankEdit(player, holder, updated);
                }
                return;
            }
            return;
        }

        // From here on: cursor is empty
        if (ItemStacks.isAir(clicked))
            return;

        if (!isModuleItem(clicked))
            return;

        // REMOVE (Shift+Right)
        if (click == ClickType.SHIFT_RIGHT) {
            if (!mayChangeSockets(player, holder))
                return;
            UUID expected = readModuleId(clicked);
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!player.isOnline() || player.getOpenInventory().getTopInventory().getHolder() != holder
                        || !plugin.sessions().mayUseModules(holder) || !mayChangeSockets(player, holder)
                        || ItemStacks.isNotAir(player.getItemOnCursor())
                        || expected == null || !expected.equals(holder.data().installedModules().get(socket)))
                    return;
                plugin.sessions().closeModuleEditor(holder, expected);
                reloadModules(holder);
                if (expected.equals(holder.data().installedModules().get(socket)))
                    removeModuleToPlayer(player, holder, invSlot);
            });
            return;
        }

        // MODULE ACTIONS (Tank: +1/-1 levels)
        if (isTankModule(clicked)) {
            if (click == ClickType.RIGHT) {
                String type = getModuleType(clicked);
                var def = plugin.cfg().findUpgrade(type);
                if (def == null || !def.secondaryAction())
                    return;
            }

            reloadModules(holder);
            if (!isCurrentSocket(holder, socket, clicked))
                return;
            ItemStack updated = handleTankEmptyCursorClick(player, holder, clicked, click);
            if (updated != null) {
                saveTankEdit(player, holder, updated);
            }
            return;
        }

        // SECONDARY ACTION (Quiver: exact projectile selection)
        if (click == ClickType.RIGHT && isQuiverModule(clicked)) {
            String type = getModuleType(clicked);
            var def = type == null ? null : plugin.cfg().findUpgrade(type);
            UUID moduleId = readModuleId(clicked);
            if (def == null || !def.secondaryAction() || moduleId == null)
                return;

            plugin.sessions().openModuleEditor(holder, moduleId, () -> {
                saveManager.flushSaveNow(player, holder, true);
                plugin.quiver().openSelection(player, holder.backpackId(), holder.type().id(), moduleId);
            });
            return;
        }

        // Restock: Primary=Whitelist (Dropper), Secondary=Threshold (Hopper)
        if (isRestockModule(clicked)) {
            if (click == ClickType.LEFT) {
                openRestockScreen(player, holder, clicked, ScreenType.DROPPER);
                return;
            }

            if (click == ClickType.RIGHT) {
                String type = getModuleType(clicked);
                var def = plugin.cfg().findUpgrade(type);
                if (def == null || !def.secondaryAction())
                    return;
                openRestockScreen(player, holder, clicked, ScreenType.HOPPER);
                return;
            }
        }

        // Pump/ExpPump: Primary opens settings UI
        if (click == ClickType.LEFT && (isPumpModule(clicked) || isExpPumpModule(clicked))) {
            openPumpSettingsScreen(player, holder, clicked);
            return;
        }

        // OPEN MODULE UI
        if (click == ClickType.LEFT) {
            openModuleScreen(player, holder, clicked);
            return;
        }

        // Only open on right-click if this module opts into a secondary action.
        if (click == ClickType.RIGHT) {
            String type = getModuleType(clicked);
            var def = plugin.cfg().findUpgrade(type);
            if (def != null && def.secondaryAction()) {
                openModuleScreen(player, holder, clicked);
            }
        }
    }

    private boolean mayChangeSockets(Player player, BackpackMenuHolder holder) {
        if (holder.canConfigure(player, plugin.placedBackpacks()))
            return true;
        player.sendMessage(Text.c(plugin.lang().text(player, "gui.settings.ownerOnly")));
        return false;
    }

    private void reloadModules(BackpackMenuHolder holder) {
        saveManager.flushPendingFullSave(holder.viewer(), holder);
        holder.data().replaceModulesFrom(plugin.repo().loadModuleTickData(holder.backpackId(), holder.type().id()));
    }

    private boolean isCurrentSocket(BackpackMenuHolder holder, int socket, ItemStack item) {
        UUID module = readModuleId(item);
        return module != null && module.equals(holder.data().installedModules().get(socket));
    }

    private void saveTankEdit(Player player, BackpackMenuHolder holder, ItemStack updated) {
        UUID module = readModuleId(updated);
        if (module == null || !holder.data().installedModules().containsValue(module))
            return;
        updateModuleSnapshot(holder, updated);
        plugin.repo().saveChangedModules(holder.data(), Set.of(module));
        plugin.sessions().moduleSaved(holder.data(), module);
        refreshBackpackItemsFor(player, holder);
    }

    /** Handles settings-only gestures without taking the shared storage lock. */
    private boolean handleModuleSetting(Player player, BackpackMenuHolder holder, int invSlot, ItemStack clicked,
            ClickType click) {
        boolean toggle = click == ClickType.SHIFT_LEFT;
        String type = getModuleType(clicked);
        if (!toggle && (click != ClickType.RIGHT || !(isFeedingModule(clicked) || isJukeboxModule(clicked)
                || isPumpModule(clicked) || isExpPumpModule(clicked)))) {
            return false;
        }

        var def = type == null ? null : plugin.cfg().findUpgrade(type);
        if (def == null || (toggle ? !def.toggleable() : !def.secondaryAction()))
            return true;

        int socket = holder.upgradeSlots().indexOf(invSlot);
        UUID moduleId = holder.data().installedModules().get(socket);
        if (moduleId == null || !moduleId.equals(readModuleId(clicked)))
            return true;

        if (plugin.sessions().moduleInUse(holder, moduleId)) {
            player.sendMessage(Text.c(plugin.lang().text(player, "gui.feedback.moduleInUse")));
            return true;
        }

        byte[] current = holder.data().installedSnapshots().get(moduleId);
        ItemStack[] snapshot = current == null ? null : ItemStackCodec.fromBytes(current);
        if (snapshot == null || snapshot.length == 0 || !type.equalsIgnoreCase(getModuleType(snapshot[0])))
            return true;
        ItemStack updated = snapshot[0];
        UUID snapshotId = readModuleId(updated);
        if (snapshotId != null && !moduleId.equals(snapshotId))
            return true;
        if (snapshotId == null) {
            ItemMeta meta = updated.getItemMeta();
            meta.getPersistentDataContainer().set(plugin.keys().MODULE_ID, PersistentDataType.STRING,
                    moduleId.toString());
            updated.setItemMeta(meta);
        }

        if (toggle) {
            updated = toggleModule(holder, updated);
            if (updated == null)
                return true;
        } else {
            boolean changed = isFeedingModule(updated) ? cycleFeedingSettings(updated)
                    : isJukeboxModule(updated) ? cycleJukeboxMode(updated)
                            : isPumpModule(updated) ? cyclePumpMode(updated, type)
                                    : isExpPumpModule(updated) && toggleExpPumpMending(updated);
            if (!changed)
                return true;
            refreshModuleVisuals(holder, updated);
        }

        saveManager.flushPendingFullSave(player, holder);
        byte[] encoded = ItemStackCodec.toBytes(new ItemStack[] { updated });
        plugin.repo().saveModuleSnapshotAsync(holder.data().getEffectiveBackpackId(), socket, moduleId, encoded);
        renderer.refreshSharedModule(holder, socket, moduleId, encoded);
        refreshBackpackItemsFor(player, holder);
        return true;
    }

    public void refreshBackpackItemsFor(Player player, BackpackMenuHolder holder) {
        if (player == null || holder == null)
            return;
        var inv = player.getInventory();
        ItemStack[] contents = inv.getContents();
        if (contents == null || contents.length == 0)
            return;

        boolean changed = false;
        UUID target = holder.backpackId();
        ItemStack equipped = plugin.modelManager().equippedBackpack(player);
        if (plugin.modelManager().backSlot().matches(equipped, target)
                && backpackItems.refreshInPlace(equipped, holder.type(), target, holder.data(),
                        holder.logicalSlots())) {
            plugin.modelManager().backSlot().update(player, equipped);
            plugin.modelManager().scanPlayerForModels(player);
        }
        for (int i = 0; i < contents.length; i++) {
            ItemStack it = contents[i];
            if (!isBackpack(it))
                continue;
            UUID id = readBackpackId(it);
            if (id == null || !id.equals(target))
                continue;

            if (backpackItems.refreshInPlace(it, holder.type(), target, holder.data(), holder.logicalSlots())) {
                inv.setItem(i, it);
                changed = true;
            }
        }

        if (changed) {
            Bukkit.getScheduler().runTask(plugin, player::updateInventory);
        }

        plugin.placedBackpacks().syncModuleCmd(holder.backpackId(), holder.data());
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

    private UUID readBackpackId(ItemStack item) {
        if (ItemStacks.isAir(item) || !item.hasItemMeta())
            return null;
        ItemMeta meta = item.getItemMeta();
        if (meta == null)
            return null;
        String idStr = meta.getPersistentDataContainer().get(plugin.keys().BACKPACK_ID, PersistentDataType.STRING);
        if (idStr == null || idStr.isBlank())
            return null;
        try {
            return UUID.fromString(idStr);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private boolean isTankModule(ItemStack moduleItem) {
        String type = getModuleType(moduleItem);
        return TankModuleLogic.isTankModuleType(type);
    }

    private boolean isFeedingModule(ItemStack moduleItem) {
        String type = getModuleType(moduleItem);
        return type != null && type.equalsIgnoreCase("Feeding");
    }

    private boolean isQuiverModule(ItemStack moduleItem) {
        String type = getModuleType(moduleItem);
        return type != null && type.equalsIgnoreCase("Quiver");
    }

    private boolean isJukeboxModule(ItemStack moduleItem) {
        String type = getModuleType(moduleItem);
        return type != null && type.equalsIgnoreCase("Jukebox");
    }

    private boolean isRestockModule(ItemStack moduleItem) {
        String type = getModuleType(moduleItem);
        return type != null && type.equalsIgnoreCase("Restock");
    }

    private boolean isPumpModule(ItemStack moduleItem) {
        String type = getModuleType(moduleItem);
        return type != null && type.equalsIgnoreCase("Pump");
    }

    private boolean isExpPumpModule(ItemStack moduleItem) {
        String type = getModuleType(moduleItem);
        return type != null && type.equalsIgnoreCase("ExpPump");
    }

    private void openRestockScreen(Player player, BackpackMenuHolder holder, ItemStack moduleItem, ScreenType screen) {
        if (player == null || holder == null || moduleItem == null || screen == null)
            return;

        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return;

        Keys keys = plugin.keys();
        String idStr = meta.getPersistentDataContainer().get(keys.MODULE_ID, PersistentDataType.STRING);
        if (idStr == null)
            return;

        UUID moduleId;
        try {
            moduleId = UUID.fromString(idStr);
        } catch (IllegalArgumentException ex) {
            return;
        }

        openScreen(player, holder, moduleId, screen);
    }

    private void openPumpSettingsScreen(Player player, BackpackMenuHolder holder, ItemStack moduleItem) {
        if (player == null || holder == null || moduleItem == null)
            return;

        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return;

        Keys keys = plugin.keys();
        String moduleType = meta.getPersistentDataContainer().get(keys.MODULE_TYPE, PersistentDataType.STRING);
        if (moduleType == null)
            return;

        String idStr = meta.getPersistentDataContainer().get(keys.MODULE_ID, PersistentDataType.STRING);
        if (idStr == null)
            return;

        UUID moduleId;
        try {
            moduleId = UUID.fromString(idStr);
        } catch (IllegalArgumentException ex) {
            return;
        }

        plugin.sessions().openModuleEditor(holder, moduleId, () -> {
            saveManager.flushSaveNow(player, holder);

            String title = moduleType.equalsIgnoreCase("ExpPump") ? plugin.lang().text(player, "gui.screens.expPump")
                    : plugin.lang().text(player, "gui.screens.pump");
            PumpSettingsHolder settingsHolder = new PumpSettingsHolder(
                    holder.backpackId(), holder.type().id(), moduleId, moduleType);
            var inv = plugin.getServer().createInventory(settingsHolder, InventoryType.HOPPER,
                    Text.c("&8" + title));
            player.openInventory(inv);
        });
    }

    private boolean cycleJukeboxMode(ItemStack moduleItem) {
        if (moduleItem == null || !moduleItem.hasItemMeta())
            return false;

        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return false;

        Keys keys = plugin.keys();
        var pdc = meta.getPersistentDataContainer();

        JukeboxMode current = JukeboxMode.fromString(
                pdc.get(keys.MODULE_JUKEBOX_MODE, PersistentDataType.STRING),
                plugin.cfg().getString("Upgrades.Jukebox.Mode", "RepeatAll"));
        JukeboxMode next = current.next();

        pdc.set(keys.MODULE_JUKEBOX_MODE, PersistentDataType.STRING, next.name());
        moduleItem.setItemMeta(meta);
        return true;
    }

    private boolean cycleFeedingSettings(ItemStack moduleItem) {
        if (moduleItem == null || !moduleItem.hasItemMeta())
            return false;

        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return false;

        Keys keys = plugin.keys();
        var pdc = meta.getPersistentDataContainer();

        FeedingSelectionMode mode = FeedingSelectionMode.fromString(
                pdc.get(keys.MODULE_FEEDING_SELECTION_MODE, PersistentDataType.STRING),
                plugin.cfg().getString("Upgrades.Feeding.SelectionMode", "BestCandidate"));
        FeedingPreference pref = FeedingPreference.fromString(
                pdc.get(keys.MODULE_FEEDING_PREFERENCE, PersistentDataType.STRING),
                plugin.cfg().getString("Upgrades.Feeding.Preference", "Nutrition"));

        FeedingSettings next = FeedingSettings.next(mode, pref);

        pdc.set(keys.MODULE_FEEDING_SELECTION_MODE, PersistentDataType.STRING, next.mode().name());
        pdc.set(keys.MODULE_FEEDING_PREFERENCE, PersistentDataType.STRING, next.preference().name());

        moduleItem.setItemMeta(meta);
        return true;
    }

    private boolean cyclePumpMode(ItemStack moduleItem, String moduleType) {
        if (moduleItem == null || !moduleItem.hasItemMeta())
            return false;

        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return false;

        Keys keys = plugin.keys();
        var pdc = meta.getPersistentDataContainer();

        String defaultMode = "DEPOSIT";
        if (moduleType != null) {
            defaultMode = plugin.cfg().getString("Upgrades." + moduleType + ".Mode", "Deposit");
        }

        PumpMode current = PumpMode.fromString(
                pdc.get(keys.MODULE_PUMP_MODE, PersistentDataType.STRING),
                defaultMode);
        PumpMode next = current.next();

        pdc.set(keys.MODULE_PUMP_MODE, PersistentDataType.STRING, next.name());
        moduleItem.setItemMeta(meta);
        return true;
    }

    private boolean toggleExpPumpMending(ItemStack moduleItem) {
        if (moduleItem == null || !moduleItem.hasItemMeta())
            return false;

        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return false;

        Keys keys = plugin.keys();
        var pdc = meta.getPersistentDataContainer();

        boolean fallback = plugin.cfg().getBoolean("Upgrades.ExpPump.MendEquippedItems", false);
        Byte stored = pdc.get(keys.MODULE_EXP_PUMP_MENDING, PersistentDataType.BYTE);
        boolean current = stored == null ? fallback : stored == 1;
        boolean next = !current;

        pdc.set(keys.MODULE_EXP_PUMP_MENDING, PersistentDataType.BYTE, (byte) (next ? 1 : 0));
        moduleItem.setItemMeta(meta);
        return true;
    }

    private ItemStack handleTankCursorClick(Player player, BackpackMenuHolder holder, ItemStack moduleItem,
            ItemStack cursor) {
        if (player == null || holder == null || moduleItem == null || cursor == null)
            return null;

        UUID moduleId = readModuleId(moduleItem);
        if (moduleId == null)
            return null;

        String moduleType = getModuleType(moduleItem);
        if (!TankModuleLogic.isFluidTankType(moduleType))
            return null;

        TankStateCodec.State state = TankStateCodec.decode(readModuleState(holder, moduleId, moduleItem));

        Material cursorMat = cursor.getType();
        if (TankModuleLogic.isSupportedFluidBucket(cursorMat)) {
            return tankDepositFluid(player, holder, moduleId, moduleItem, cursor, state, cursorMat, moduleType);
        }
        if (cursorMat == Material.BUCKET) {
            return tankWithdrawFluid(player, holder, moduleId, moduleItem, cursor, state, moduleType);
        }
        return null;
    }

    private ItemStack handleTankEmptyCursorClick(Player player, BackpackMenuHolder holder, ItemStack moduleItem,
            ClickType click) {
        if (player == null || holder == null || moduleItem == null || click == null)
            return null;

        UUID moduleId = readModuleId(moduleItem);
        if (moduleId == null)
            return null;

        String moduleType = getModuleType(moduleItem);
        boolean legacyTank = TankModuleLogic.isLegacyTankType(moduleType);
        boolean expTank = moduleType != null && moduleType.equalsIgnoreCase("ExperienceTank");
        if (!legacyTank && !expTank)
            return null;

        TankStateCodec.State state = TankStateCodec.decode(readModuleState(holder, moduleId, moduleItem));

        if (click == ClickType.RIGHT) {
            if (legacyTank && state.fluidBuckets <= 0 && state.expTotalPoints <= 0) {
                state.expMode = !state.expMode;
                return persistTankState(holder, moduleId, moduleItem, state, moduleType);
            }

            if ((state.expMode || expTank) && state.expTotalPoints > 0) {
                int pointsForOneLevel = pointsForOneDisplayedLevelGain(player);
                if (pointsForOneLevel <= 0)
                    return null;

                int grantedPoints = Math.min(state.expTotalPoints, pointsForOneLevel);
                state.expTotalPoints -= grantedPoints;
                player.giveExp(grantedPoints);
                return persistTankState(holder, moduleId, moduleItem, state, moduleType);
            }

            return null;
        }

        if (click == ClickType.LEFT) {
            if (!state.expMode && !expTank)
                return null;
            if (state.expTotalPoints >= TankModuleLogic.MAX_EXP_POINTS)
                return null;

            int pointsForOneLevel = pointsForOneDisplayedLevelLoss(player);
            if (pointsForOneLevel <= 0)
                return null;

            int room = TankModuleLogic.MAX_EXP_POINTS - state.expTotalPoints;
            int transferred = Math.min(room, pointsForOneLevel);
            if (transferred <= 0)
                return null;

            state.expTotalPoints += transferred;
            player.giveExp(-transferred);
            return persistTankState(holder, moduleId, moduleItem, state, moduleType);
        }

        return null;
    }

    private ItemStack tankDepositFluid(
            Player player,
            BackpackMenuHolder holder,
            UUID moduleId,
            ItemStack moduleItem,
            ItemStack cursor,
            TankStateCodec.State state,
            Material fluidBucket,
            String moduleType) {
        if (state.expMode || state.expTotalPoints > 0)
            return null;
        if (state.fluidBuckets >= TankModuleLogic.MAX_FLUID_BUCKETS)
            return null;

        String curFluid = state.fluidBucketMaterial;
        if (state.fluidBuckets > 0 && curFluid != null && !curFluid.equalsIgnoreCase(fluidBucket.name()))
            return null;

        state.fluidBucketMaterial = fluidBucket.name();
        state.fluidBuckets++;

        ItemStack newCursor = cursor.clone();
        if (newCursor.getAmount() <= 1) {
            player.setItemOnCursor(new ItemStack(Material.BUCKET, 1));
        } else {
            newCursor.setAmount(newCursor.getAmount() - 1);
            player.setItemOnCursor(newCursor);
            giveOrDrop(player, new ItemStack(Material.BUCKET, 1));
        }

        ItemStack updated = persistTankState(holder, moduleId, moduleItem, state, moduleType);
        Bukkit.getScheduler().runTask(plugin, player::updateInventory);
        return updated;
    }

    private ItemStack tankWithdrawFluid(
            Player player,
            BackpackMenuHolder holder,
            UUID moduleId,
            ItemStack moduleItem,
            ItemStack cursor,
            TankStateCodec.State state,
            String moduleType) {
        if (state.expMode || state.expTotalPoints > 0)
            return null;
        if (state.fluidBuckets <= 0)
            return null;

        Material fluidBucket = state.fluidBucketMaterial == null ? null
                : Material.matchMaterial(state.fluidBucketMaterial);
        if (fluidBucket == null || !TankModuleLogic.isSupportedFluidBucket(fluidBucket))
            return null;

        ItemStack newCursor = cursor.clone();
        if (newCursor.getAmount() <= 1) {
            player.setItemOnCursor(new ItemStack(fluidBucket, 1));
        } else {
            newCursor.setAmount(newCursor.getAmount() - 1);
            player.setItemOnCursor(newCursor);
            giveOrDrop(player, new ItemStack(fluidBucket, 1));
        }

        state.fluidBuckets--;
        if (state.fluidBuckets <= 0) {
            state.fluidBuckets = 0;
            state.fluidBucketMaterial = null;
        }

        ItemStack updated = persistTankState(holder, moduleId, moduleItem, state, moduleType);
        Bukkit.getScheduler().runTask(plugin, player::updateInventory);
        return updated;
    }

    private byte[] readModuleState(BackpackMenuHolder holder, UUID moduleId, ItemStack moduleItem) {
        byte[] fromHolder = holder.data().moduleStates().get(moduleId);
        if (fromHolder != null)
            return fromHolder;
        return readModuleStateFromItem(moduleItem);
    }

    private UUID readModuleId(ItemStack moduleItem) {
        if (moduleItem == null || !moduleItem.hasItemMeta())
            return null;
        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return null;
        String idStr = meta.getPersistentDataContainer().get(plugin.keys().MODULE_ID, PersistentDataType.STRING);
        if (idStr == null)
            return null;
        try {
            return UUID.fromString(idStr);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private ItemStack persistTankState(BackpackMenuHolder holder, UUID moduleId, ItemStack moduleItem,
            TankStateCodec.State state, String moduleType) {
        if (moduleType != null && moduleType.equalsIgnoreCase("FluidTank")) {
            state.expMode = false;
            state.expTotalPoints = 0;
        } else if (moduleType != null && moduleType.equalsIgnoreCase("ExperienceTank")) {
            state.expMode = true;
            state.fluidBuckets = 0;
            state.fluidBucketMaterial = null;
        } else {
            if (state.expTotalPoints > 0) {
                state.expMode = true;
                state.fluidBuckets = 0;
                state.fluidBucketMaterial = null;
            }
            if (state.fluidBuckets > 0) {
                state.expMode = false;
                state.expTotalPoints = 0;
            }
        }

        state.fluidBuckets = Math.max(0, Math.min(TankModuleLogic.MAX_FLUID_BUCKETS, state.fluidBuckets));
        state.expTotalPoints = Math.max(0, Math.min(TankModuleLogic.MAX_EXP_POINTS, state.expTotalPoints));

        byte[] bytes = TankStateCodec.encode(state);
        holder.data().moduleStates().put(moduleId, bytes);

        writeModuleStateToItem(moduleItem, bytes);

        return TankModuleLogic.applyVisuals(plugin, moduleItem, state);
    }

    private int pointsForOneDisplayedLevelGain(Player player) {
        if (player == null)
            return 0;

        int oldTotal = TankExperience.totalFromLevelAndProgress(player.getLevel(), player.getExp());
        int newTotal = TankExperience.totalFromLevelAndProgress(player.getLevel() + 1, player.getExp());
        return Math.max(0, newTotal - oldTotal);
    }

    private int pointsForOneDisplayedLevelLoss(Player player) {
        if (player == null)
            return 0;
        if (player.getLevel() <= 0)
            return 0;

        int oldTotal = TankExperience.totalFromLevelAndProgress(player.getLevel(), player.getExp());
        int newTotal = TankExperience.totalFromLevelAndProgress(player.getLevel() - 1, player.getExp());
        return Math.max(0, oldTotal - newTotal);
    }

    private void giveOrDrop(Player player, ItemStack item) {
        if (player == null || ItemStacks.isAir(item))
            return;
        var leftovers = player.getInventory().addItem(item);
        if (!leftovers.isEmpty()) {
            leftovers.values().forEach(leftover -> player.getWorld().dropItemNaturally(player.getLocation(), leftover));
        }
    }

    private boolean isModuleItem(ItemStack item) {
        if (item == null || !item.hasItemMeta())
            return false;
        PersistentDataContainer pdc = item.getItemMeta().getPersistentDataContainer();
        Keys keys = plugin.keys();
        return pdc.has(keys.MODULE_ID, PersistentDataType.STRING)
                && pdc.has(keys.MODULE_TYPE, PersistentDataType.STRING);
    }

    private void installModuleFromCursor(Player player, BackpackMenuHolder holder, int invSlot, ItemStack cursor) {
        Keys keys = plugin.keys();
        cursor = cursor.clone();

        ItemMeta meta = cursor.getItemMeta();
        if (meta == null)
            return;

        String moduleType = meta.getPersistentDataContainer().get(keys.MODULE_TYPE, PersistentDataType.STRING);
        if (moduleType == null)
            return;

        var installDecision = plugin.modulePolicy().canInstall(holder.data(), moduleType);
        if (!installDecision.allowed()) {
            playSocketFail(player);
            if (installDecision.reason() != null) {
                player.sendMessage(Text.c("&c" + installDecision.reason()));
            }
            return;
        }

        UUID moduleId = readModuleId(cursor);
        if (moduleId == null || holder.data().installedModules().containsValue(moduleId))
            return;

        int socketIndex = holder.upgradeSlots().indexOf(invSlot);
        if (socketIndex < 0)
            return;

        holder.data().installedModules().put(socketIndex, moduleId);

        byte[] importedState = readModuleStateFromItem(cursor);
        if (TankModuleLogic.isTankModuleType(moduleType) && importedState == null) {
            importedState = TankStateCodec.encode(new TankStateCodec.State());
        }
        if (importedState != null) {
            holder.data().moduleStates().put(moduleId, importedState);
            if (TankModuleLogic.isTankModuleType(moduleType)) {
                TankStateCodec.State tankState = TankStateCodec.decode(importedState);
                cursor = TankModuleLogic.applyVisuals(plugin, cursor, tankState);
            }
        }

        if (!TankModuleLogic.isTankModuleType(moduleType)) {
            applyModuleLore(cursor);
        }

        List<ItemStack> bundleContents = takeModuleBundleContents(cursor);
        holder.data().installedSnapshots().put(moduleId, ItemStackCodec.toBytes(new ItemStack[] { cursor }));
        commitSocketEdit(holder);
        player.setItemOnCursor(null);
        bundleContents.forEach(item -> giveOrDrop(player, item));
        plugin.sessions().socketsChanged(holder, socketIndex);
        refreshBackpackItemsFor(player, holder);
        playSocketSuccess(player);
    }

    private List<ItemStack> takeModuleBundleContents(ItemStack item) {
        if (!(item.getItemMeta() instanceof BundleMeta bundleMeta))
            return List.of();
        List<ItemStack> contents = List.copyOf(bundleMeta.getItems());
        if (!contents.isEmpty()) {
            bundleMeta.setItems(List.of());
            item.setItemMeta(bundleMeta);
        }
        return contents;
    }

    private void commitSocketEdit(BackpackMenuHolder holder) {
        try {
            plugin.repo().saveModules(holder.data());
        } catch (RuntimeException failure) {
            reloadModules(holder);
            throw failure;
        }
    }

    private void removeModuleToPlayer(Player player, BackpackMenuHolder holder, int invSlot) {
        int socketIndex = holder.upgradeSlots().indexOf(invSlot);
        if (socketIndex < 0)
            return;

        UUID moduleId = holder.data().installedModules().get(socketIndex);
        if (moduleId == null)
            return;

        var removalDecision = plugin.modulePolicy().canRemove(holder.data(), moduleId);
        if (!removalDecision.allowed()) {
            playSocketFail(player);
            if (removalDecision.reason() != null) {
                player.sendMessage(Text.c("&c" + removalDecision.reason()));
            }
            return;
        }

        ItemStack item = null;
        byte[] snap = holder.data().installedSnapshots().get(moduleId);
        if (snap != null) {
            ItemStack[] arr = ItemStackCodec.fromBytes(snap);
            if (arr.length > 0)
                item = arr[0];
        }

        byte[] state = holder.data().moduleStates().get(moduleId);
        if (item != null) {
            writeModuleStateToItem(item, state);
            if (isTankModule(item)) {
                TankStateCodec.State tankState = TankStateCodec.decode(state);
                item = TankModuleLogic.applyVisuals(plugin, item, tankState);
            } else {
                applyModuleLore(item);
            }
        }

        holder.data().installedModules().remove(socketIndex);
        holder.data().installedSnapshots().remove(moduleId);
        holder.data().moduleStates().remove(moduleId);

        commitSocketEdit(holder);
        if (item != null)
            giveOrDrop(player, item);
        plugin.sessions().socketsChanged(holder, socketIndex);
        refreshBackpackItemsFor(player, holder);
    }

    private ItemStack toggleModule(BackpackMenuHolder holder, ItemStack moduleItem) {
        if (holder == null || moduleItem == null)
            return null;

        String type = getModuleType(moduleItem);
        var def = type == null ? null : plugin.cfg().findUpgrade(type);
        if (def == null || !def.toggleable())
            return null;

        Keys keys = plugin.keys();
        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return null;

        Byte enabled = meta.getPersistentDataContainer().get(keys.MODULE_ENABLED, PersistentDataType.BYTE);
        byte newVal = (enabled != null && enabled == 1) ? (byte) 0 : (byte) 1;

        meta.getPersistentDataContainer().set(keys.MODULE_ENABLED, PersistentDataType.BYTE, newVal);
        moduleItem.setItemMeta(meta);

        return refreshModuleVisuals(holder, moduleItem);
    }

    private ItemStack refreshModuleVisuals(BackpackMenuHolder holder, ItemStack moduleItem) {
        if (ItemStacks.isAir(moduleItem) || !moduleItem.hasItemMeta())
            return null;

        String type = getModuleType(moduleItem);
        if (type == null)
            return null;

        if (TankModuleLogic.isTankModuleType(type)) {
            UUID moduleId = readModuleId(moduleItem);
            if (moduleId != null) {
                TankStateCodec.State state = TankStateCodec.decode(readModuleState(holder, moduleId, moduleItem));
                return TankModuleLogic.applyVisuals(plugin, moduleItem, state);
            }
        }

        applyModuleLore(moduleItem);
        return moduleItem;
    }

    private void applyModuleLore(ItemStack moduleItem) {
        if (ItemStacks.isAir(moduleItem) || !moduleItem.hasItemMeta())
            return;

        String type = getModuleType(moduleItem);
        if (type == null)
            return;

        var def = plugin.cfg().findUpgrade(type);
        if (def == null)
            return;

        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return;

        meta.displayName(Text.c(Placeholders.expandText(plugin, def, moduleItem, def.displayName())));
        List<String> expanded = Placeholders.expandLore(plugin, def, moduleItem, def.lore());
        meta.lore(Text.lore(expanded));
        moduleItem.setItemMeta(meta);
    }

    private void updateModuleSnapshot(BackpackMenuHolder holder, ItemStack moduleItem) {
        Keys keys = plugin.keys();
        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return;

        String idStr = meta.getPersistentDataContainer().get(keys.MODULE_ID, PersistentDataType.STRING);
        if (idStr == null)
            return;

        UUID moduleId = UUID.fromString(idStr);
        holder.data().installedSnapshots().put(moduleId,
                ItemStackCodec.toBytes(new ItemStack[] { moduleItem.clone() }));
    }

    private void openModuleScreen(Player player, BackpackMenuHolder holder, ItemStack moduleItem) {
        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return;

        Keys keys = plugin.keys();
        String moduleType = meta.getPersistentDataContainer().get(keys.MODULE_TYPE, PersistentDataType.STRING);
        if (moduleType == null)
            return;

        var def = plugin.cfg().findUpgrade(moduleType);
        if (def == null)
            return;

        String idStr = meta.getPersistentDataContainer().get(keys.MODULE_ID, PersistentDataType.STRING);
        if (idStr == null)
            return;

        UUID moduleId = UUID.fromString(idStr);

        ScreenType screenType = def.screenType();
        if (screenType == ScreenType.NONE) {
            // For custom modules with ScreenType.NONE, call the module's open() method
            // directly
            var module = plugin.moduleFactory().getRegistry().getModule(moduleType);
            if (module.isPresent()) {
                plugin.sessions().openModuleEditor(holder, moduleId, () -> {
                    saveManager.flushSaveNow(player, holder);
                    module.get().open(plugin, player, holder.backpackId(), holder.type().id(), moduleId);
                });
            } else {
                player.sendMessage(Text.c(plugin.lang().text(player, "gui.feedback.noModuleUi")));
            }
            return;
        }

        openScreen(player, holder, moduleId, screenType);
    }

    private void openScreen(Player player, BackpackMenuHolder holder, UUID moduleId, ScreenType screen) {
        plugin.sessions().openModuleEditor(holder, moduleId, () -> {
            saveManager.flushSaveNow(player, holder);
            screens.open(player, holder.backpackId(), holder.type().id(), moduleId, screen);
        });
    }

    private String getModuleType(ItemStack item) {
        if (item == null || !item.hasItemMeta())
            return null;
        ItemMeta meta = item.getItemMeta();
        String type = meta.getPersistentDataContainer().get(plugin.keys().MODULE_TYPE, PersistentDataType.STRING);
        return type;
    }

    private boolean isEmptySocket(ItemStack item) {
        if (ItemStacks.isAir(item))
            return true;
        return !isModuleItem(item);
    }

    private byte[] readModuleStateFromItem(ItemStack item) {
        if (item == null || !item.hasItemMeta())
            return null;

        ItemMeta meta = item.getItemMeta();
        String b64 = meta.getPersistentDataContainer().get(plugin.keys().MODULE_STATE_B64, PersistentDataType.STRING);
        if (b64 == null || b64.isBlank())
            return null;

        try {
            return java.util.Base64.getDecoder().decode(b64);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private void writeModuleStateToItem(ItemStack item, byte[] state) {
        if (item == null)
            return;

        ItemMeta meta = item.getItemMeta();
        if (meta == null)
            return;

        var pdc = meta.getPersistentDataContainer();

        if (state == null || state.length == 0) {
            pdc.remove(plugin.keys().MODULE_STATE_B64);
        } else {
            String b64 = java.util.Base64.getEncoder().encodeToString(state);
            pdc.set(plugin.keys().MODULE_STATE_B64, PersistentDataType.STRING, b64);
        }

        item.setItemMeta(meta);
    }

    private void playSocketSuccess(Player player) {
        player.playSound(player.getLocation(), Sound.BLOCK_END_PORTAL_FRAME_FILL, 1.0f, 1.0f);
    }

    private void playSocketFail(Player player) {
        player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 0.8f, 0.6f);
    }

    // Enums and records for module settings

    private enum JukeboxMode {
        SHUFFLE("Shuffle"),
        REPEAT_ONE("Repeat One"),
        REPEAT_ALL("Repeat All");

        JukeboxMode(String displayName) {
        }

        static JukeboxMode fromString(String raw, String fallbackRaw) {
            JukeboxMode parsed = parse(raw);
            if (parsed != null)
                return parsed;
            parsed = parse(fallbackRaw);
            if (parsed != null)
                return parsed;
            return REPEAT_ALL;
        }

        private static JukeboxMode parse(String raw) {
            if (raw == null)
                return null;
            String s = raw.trim().toUpperCase(java.util.Locale.ROOT);
            if (s.isEmpty())
                return null;
            return switch (s) {
                case "SHUFFLE", "RANDOM" -> SHUFFLE;
                case "REPEAT_ONE", "REPEAT1", "ONE" -> REPEAT_ONE;
                case "REPEAT_ALL", "REPEATALL", "ALL" -> REPEAT_ALL;
                default -> null;
            };
        }

        public JukeboxMode next() {
            return switch (this) {
                case SHUFFLE -> REPEAT_ONE;
                case REPEAT_ONE -> REPEAT_ALL;
                case REPEAT_ALL -> SHUFFLE;
            };
        }
    }

    private enum FeedingSelectionMode {
        BEST_CANDIDATE("Best Candidate"),
        WHITELIST_ORDER("Prefer First in Whitelist");

        FeedingSelectionMode(String displayName) {
        }

        static FeedingSelectionMode fromString(String raw, String fallbackRaw) {
            FeedingSelectionMode parsed = parse(raw);
            if (parsed != null)
                return parsed;
            parsed = parse(fallbackRaw);
            if (parsed != null)
                return parsed;
            return BEST_CANDIDATE;
        }

        private static FeedingSelectionMode parse(String raw) {
            if (raw == null)
                return null;
            String s = raw.trim().toUpperCase(java.util.Locale.ROOT);
            if (s.isEmpty())
                return null;
            return switch (s) {
                case "BEST", "BESTCANDIDATE", "BEST_CANDIDATE" -> BEST_CANDIDATE;
                case "WHITELIST", "WHITELISTORDER", "WHITELIST_ORDER", "PREFER_FIRST_IN_WHITELIST" -> WHITELIST_ORDER;
                default -> null;
            };
        }
    }

    private enum FeedingPreference {
        NUTRITION("Prefer Nutrition"),
        EFFECTS("Prefer Effects");

        FeedingPreference(String displayName) {
        }

        static FeedingPreference fromString(String raw, String fallbackRaw) {
            FeedingPreference parsed = parse(raw);
            if (parsed != null)
                return parsed;
            parsed = parse(fallbackRaw);
            if (parsed != null)
                return parsed;
            return NUTRITION;
        }

        private static FeedingPreference parse(String raw) {
            if (raw == null)
                return null;
            String s = raw.trim().toUpperCase(java.util.Locale.ROOT);
            if (s.isEmpty())
                return null;
            return switch (s) {
                case "NUTRITION" -> NUTRITION;
                case "EFFECT", "EFFECTS" -> EFFECTS;
                default -> null;
            };
        }
    }

    private record FeedingSettings(FeedingSelectionMode mode, FeedingPreference preference) {
        static FeedingSettings next(FeedingSelectionMode mode, FeedingPreference pref) {
            if (mode == null)
                mode = FeedingSelectionMode.BEST_CANDIDATE;
            if (pref == null)
                pref = FeedingPreference.NUTRITION;

            if (mode == FeedingSelectionMode.BEST_CANDIDATE && pref == FeedingPreference.NUTRITION) {
                return new FeedingSettings(FeedingSelectionMode.BEST_CANDIDATE, FeedingPreference.EFFECTS);
            }
            if (mode == FeedingSelectionMode.BEST_CANDIDATE && pref == FeedingPreference.EFFECTS) {
                return new FeedingSettings(FeedingSelectionMode.WHITELIST_ORDER, FeedingPreference.NUTRITION);
            }
            if (mode == FeedingSelectionMode.WHITELIST_ORDER && pref == FeedingPreference.NUTRITION) {
                return new FeedingSettings(FeedingSelectionMode.WHITELIST_ORDER, FeedingPreference.EFFECTS);
            }
            return new FeedingSettings(FeedingSelectionMode.BEST_CANDIDATE, FeedingPreference.NUTRITION);
        }
    }

    private enum PumpMode {
        DEPOSIT,
        WITHDRAW;

        static PumpMode fromString(String raw, String fallbackRaw) {
            PumpMode parsed = parse(raw);
            if (parsed != null)
                return parsed;
            parsed = parse(fallbackRaw);
            if (parsed != null)
                return parsed;
            return DEPOSIT;
        }

        private static PumpMode parse(String raw) {
            if (raw == null || raw.isBlank())
                return null;
            String s = raw.trim().toUpperCase(java.util.Locale.ROOT);
            if (s.contains("WITHDRAW") || s.contains("OUT"))
                return WITHDRAW;
            if (s.contains("DEPOSIT") || s.contains("IN"))
                return DEPOSIT;
            return null;
        }

        PumpMode next() {
            return this == DEPOSIT ? WITHDRAW : DEPOSIT;
        }
    }
}
