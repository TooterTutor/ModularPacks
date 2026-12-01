package io.github.tootertutor.ModularPacks.modules;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;

import io.github.tootertutor.ModularPacks.ModularPacksPlugin;
import io.github.tootertutor.ModularPacks.config.BackpackTypeDef;
import io.github.tootertutor.ModularPacks.config.ScreenType;
import io.github.tootertutor.ModularPacks.data.BackpackData;
import io.github.tootertutor.ModularPacks.data.ItemStackCodec;
import io.github.tootertutor.ModularPacks.data.ModuleTickEligibilityCache.TickWork;
import io.github.tootertutor.ModularPacks.gui.BackpackMenuHolder;
import io.github.tootertutor.ModularPacks.gui.ModuleScreenHolder;
import io.github.tootertutor.ModularPacks.gui.ScreenRouter;
import io.github.tootertutor.ModularPacks.item.BackpackItems;
import io.github.tootertutor.ModularPacks.item.Keys;
import io.github.tootertutor.ModularPacks.modules.crafting.AutocraftingStateCodec;
import io.github.tootertutor.ModularPacks.modules.crafting.CraftingModuleLogic;
import io.github.tootertutor.ModularPacks.modules.feeding.FeedingEngine;
import io.github.tootertutor.ModularPacks.modules.furnace.FurnaceEngine;
import io.github.tootertutor.ModularPacks.modules.furnace.FurnaceModule;
import io.github.tootertutor.ModularPacks.modules.jukebox.JukeboxEngine;
import io.github.tootertutor.ModularPacks.modules.magnet.MagnetVoidEngine;
import io.github.tootertutor.ModularPacks.modules.restock.RestockEngine;
import io.github.tootertutor.ModularPacks.modules.tank.TankExperience;
import io.github.tootertutor.ModularPacks.modules.tank.TankModuleLogic;
import io.github.tootertutor.ModularPacks.modules.tank.TankStateCodec;
import io.github.tootertutor.ModularPacks.storage.BackpackStorage;
import io.github.tootertutor.ModularPacks.util.ItemStacks;

/**
 * Periodically ticks open module screens and passive backpack modules.
 * Mutation-sensitive logic is skipped while the affected backpack GUI is open.
 */
public final class ModuleEngineService {

    private static final long ENGINE_PERIOD_TICKS = 10L;
    private static final int ENGINE_DT_TICKS = 10;
    private static final int MAX_EXP_PUMP_TARGET_LEVEL = 100;

    private static final int MAX_CACHED_MODULE_SNAPSHOTS = 512;
    private static final int MAX_AUTOCRAFT_COOLDOWNS = 1024;

    private record DecodedSnapshot(byte[] payload, ItemStack item) {
    }

    private final LinkedHashMap<UUID, DecodedSnapshot> decodedSnapshots = new LinkedHashMap<>(16, 0.75f, true);
    private final ModularPacksPlugin plugin;
    private final BackpackItems backpackItems;
    private final FeedingEngine feedingEngine;
    private final JukeboxEngine jukeboxEngine;
    private final MagnetVoidEngine magnetVoidEngine;
    private final FurnaceEngine furnaceEngine;
    private final RestockEngine restockEngine;
    private final ScreenRouter screenRouter;

    private record AutocraftingKey(UUID storageId, UUID moduleId) {
    }

    private final LinkedHashMap<AutocraftingKey, Integer> autocraftingCooldownTicks = new LinkedHashMap<>(16, 0.75f,
            true);
    private final SharedPumpSchedule pumpSchedule = new SharedPumpSchedule();

    private record PumpCarrier(Player player, UUID backpackId, String backpackType) {
    }

    private static final class PumpPass {
        private final Map<SharedPumpSchedule.Key, NavigableMap<UUID, PumpCarrier>> candidates = new LinkedHashMap<>();

        void add(SharedPumpSchedule.Key key, PumpCarrier carrier) {
            candidates.computeIfAbsent(key, ignored -> new TreeMap<>())
                    .putIfAbsent(carrier.player().getUniqueId(), carrier);
        }
    }

    private BukkitTask task;

    public ModuleEngineService(ModularPacksPlugin plugin, ScreenRouter screenRouter) {
        this.plugin = plugin;
        this.screenRouter = screenRouter;
        this.backpackItems = new BackpackItems(plugin);
        this.feedingEngine = new FeedingEngine(plugin);
        this.jukeboxEngine = new JukeboxEngine(plugin);
        this.magnetVoidEngine = new MagnetVoidEngine(plugin);
        this.furnaceEngine = new FurnaceEngine(plugin);
        this.restockEngine = new RestockEngine(plugin);
    }

    public void start() {
        if (task != null)
            return;
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tickOpenScreens, ENGINE_PERIOD_TICKS,
                ENGINE_PERIOD_TICKS);
    }

    public void stop() {
        if (task != null)
            task.cancel();
        task = null;
        decodedSnapshots.clear();
        autocraftingCooldownTicks.clear();
        pumpSchedule.clear();
    }

    private void tickOpenScreens() {
        ModuleTickPass pass = new ModuleTickPass();
        Set<UUID> openModuleIds = new HashSet<>();
        Set<UUID> openBackpackIds = new HashSet<>();

        for (Player player : Bukkit.getOnlinePlayers()) {
            Inventory top = player.getOpenInventory().getTopInventory();
            if (top.getHolder() instanceof BackpackMenuHolder bmh) {
                openBackpackIds.add(bmh.backpackId());
                if (bmh.data().shareHostId() != null) {
                    openBackpackIds.add(bmh.data().shareHostId());
                }
            }
            var craftingModule = screenRouter.getCraftingModule();
            if (craftingModule != null && top.getType() == InventoryType.WORKBENCH
                    && craftingModule.isAutocraftingSession(player)) {
                UUID moduleId = craftingModule.getSessionModuleId(player);
                if (moduleId != null)
                    openModuleIds.add(moduleId);
            }

            // Check FurnaceModule instance from ScreenRouter
            FurnaceModule furnaceModule = screenRouter.getFurnaceModule();
            if (furnaceModule != null && furnaceModule.hasSession(player)) {
                UUID backpackId = furnaceModule.getSessionBackpackId(player);
                UUID moduleId = furnaceModule.getSessionModuleId(player);
                String backpackType = furnaceModule.getSessionBackpackType(player);
                ScreenType st = furnaceModule.getSessionScreenType(player);
                if (moduleId != null && backpackId != null && backpackType != null && st != null) {
                    openModuleIds.add(moduleId);
                    if (st == ScreenType.SMELTING || st == ScreenType.BLASTING || st == ScreenType.SMOKING) {
                        furnaceEngine.tickFurnaceScreen(player, backpackId, backpackType,
                                moduleId, st, top, ENGINE_DT_TICKS, pass);
                    }
                }
                continue;
            }

            if (!(top.getHolder() instanceof ModuleScreenHolder msh))
                continue;

            openModuleIds.add(msh.moduleId());

            ScreenType st = msh.screenType();
            if (st == ScreenType.SMELTING || st == ScreenType.BLASTING || st == ScreenType.SMOKING) {
                furnaceEngine.tickFurnaceScreen(player, msh.backpackId(), msh.backpackType(), msh.moduleId(), st, top,
                        ENGINE_DT_TICKS, pass);
            }

            // Later: add other engines here (stonecutter, smithing, etc.)
        }

        var pumps = new PumpPass();
        tickCarriedBackpacks(openModuleIds, openBackpackIds, pass, pumps);
        tickPlacedBackpacks(openModuleIds, openBackpackIds, pass);
        tickPumps(pumps);
    }

    private void tickCarriedBackpacks(Set<UUID> openModuleIds, Set<UUID> openBackpackIds,
            ModuleTickPass pass, PumpPass pumps) {
        Keys keys = plugin.keys();

        for (Player player : Bukkit.getOnlinePlayers()) {
            Set<UUID> processedBackpacks = new HashSet<>();
            ItemStack[] contents = plugin.modelManager().backSlot().carriedItems(player);
            if (contents == null || contents.length == 0)
                continue;

            // If the backpack that was providing music is no longer in the player's
            // inventory, stop the track.
            jukeboxEngine.stopIfActiveBackpackMissing(player, contents);

            for (ItemStack item : contents) {
                UUID backpackId = readBackpackId(keys, item);
                if (backpackId == null)
                    continue;
                if (!processedBackpacks.add(backpackId))
                    continue;

                String backpackType = readBackpackType(keys, item);
                if (backpackType == null || backpackType.isBlank())
                    continue;

                tickBackpack(player, null, backpackId, backpackType, openModuleIds, openBackpackIds, pass, pumps);
            }
        }

        // Cleanup stale entries for offline players
        jukeboxEngine.cleanupOfflinePlayers();
    }

    private void tickPlacedBackpacks(Set<UUID> openModuleIds, Set<UUID> openBackpackIds,
            ModuleTickPass pass) {
        // Keep block/render tracking in sync with world physics (water flow, support
        // loss, etc.) and clean up/drop items when placements break outside player
        // interactions.
        plugin.placedBackpacks().tickPlacedBackpacks(openModuleIds, openBackpackIds);

        // Tick placed backpacks with special module logic for block-form backpacks
        var placedBackpacks = plugin.placedBackpacks().getAllPlaced();

        for (var placed : placedBackpacks.values()) {
            Location location = placed.location();
            if (!canTickPlacedModules(location)) {
                continue;
            }

            tickBackpack(null, location, placed.backpackId(), placed.backpackType(), openModuleIds, openBackpackIds,
                    pass, null);
        }
    }

    private static boolean canTickPlacedModules(Location location) {
        if (location == null)
            return false;
        World world = location.getWorld();
        if (world == null)
            return false;
        return canTickPlacedModules(world, location.getBlockX() >> 4, location.getBlockZ() >> 4);
    }

    static boolean canTickPlacedModules(World world, int chunkX, int chunkZ) {
        // Check before obtaining a chunk reference. Neither check should load the
        // placement's chunk just to see whether its modules can run.
        if (!world.isChunkLoaded(chunkX, chunkZ))
            return false;

        Chunk.LoadLevel level = world.getChunkAt(chunkX, chunkZ, false).getLoadLevel();
        return level == Chunk.LoadLevel.TICKING || level == Chunk.LoadLevel.ENTITY_TICKING;
    }

    private void tickBackpack(
            Player player,
            Location placement,
            UUID backpackId,
            String backpackType,
            Set<UUID> openModuleIds,
            Set<UUID> openBackpackIds,
            ModuleTickPass pass,
            PumpPass pumps) {

        var typeDef = plugin.cfg().findType(backpackType);
        if (typeDef == null)
            return;

        var repo = plugin.repo();
        var eligibility = repo.moduleTickEligibility();
        boolean carried = player != null;
        TickWork work = eligibility.find(backpackId);
        if (work != null && work.canSkip(carried)) {
            if (carried)
                jukeboxEngine.stopIfPlayingFromBackpack(player, backpackId);
            return;
        }

        long observedRevision = work == null ? eligibility.revision() : 0;
        BackpackData data = repo.loadModuleTickData(backpackId, backpackType);
        Function<UUID, ItemStack> snapshots = moduleId -> resolveModuleSnapshotItem(data, moduleId);

        if (work == null) {
            work = classifyTickWork(data, snapshots);
            eligibility.remember(data, work, observedRevision);
            if (work.canSkip(carried)) {
                if (carried)
                    jukeboxEngine.stopIfPlayingFromBackpack(player, backpackId);
                return;
            }
        }

        UUID storageId = data.shareHostId() == null ? backpackId : data.shareHostId();
        boolean allowContentsMutations = openBackpackIds == null
                || (!openBackpackIds.contains(backpackId) && !openBackpackIds.contains(storageId));

        Set<UUID> changedModuleIds = new HashSet<>();
        boolean contentsChanged = false;

        // Passive modules that mutate backpack contents (skip while that backpack GUI
        // is open)
        if (allowContentsMutations) {
            UUID feedingId = player == null ? null : findInstalledModuleId(data, snapshots, "Feeding");
            UUID magnetId = findInstalledModuleId(data, snapshots, "Magnet");
            UUID restockId = player == null ? null : findInstalledModuleId(data, snapshots, "Restock");
            UUID autocraftingId = findInstalledModuleId(data, snapshots, "Autocrafting");
            boolean tickAutocrafting = autocraftingId != null
                    && (openModuleIds == null || !openModuleIds.contains(autocraftingId))
                    && pass.claimAutocrafting(storageId);

            BackpackStorage logical = null;
            if (feedingId != null || magnetId != null || restockId != null || tickAutocrafting) {
                plugin.repo().loadModuleTickContents(data);
                logical = plugin.backpackStorage().load(data, typeDef.rows() * 9);
            }

            if (feedingId != null) {
                ItemStack feedingSnapshot = snapshots.apply(feedingId);
                List<Material> orderedWhitelist = readWhitelistOrderedFromState(data, feedingId);
                contentsChanged |= feedingEngine.applyFeeding(player, data, logical, feedingSnapshot, orderedWhitelist);
            }

            // Magnet module works differently for placed vs carried backpacks
            if (magnetId != null) {
                UUID voidId = findInstalledModuleId(data, snapshots, "Void");
                Set<Material> voidWhitelist = readWhitelistFromState(data, voidId);
                ItemStack magnetSnapshot = snapshots.apply(magnetId);
                ItemStack voidSnapshot = (voidId == null) ? null : snapshots.apply(voidId);

                if (player != null) {
                    // Carried backpack: use player location
                    contentsChanged |= magnetVoidEngine.applyMagnet(player, data, logical,
                            readWhitelistFromState(data, magnetId),
                            magnetSnapshot, backpackId, backpackType, voidId, voidWhitelist, voidSnapshot);
                } else if (placement != null) {
                    // Use the eligible placement that triggered this pass, not another
                    // location that happens to have the same backpack ID.
                    contentsChanged |= magnetVoidEngine.applyMagnetAtLocation(placement, data, logical,
                            readWhitelistFromState(data, magnetId),
                            magnetSnapshot, backpackId, data.backpackType(), voidId, voidWhitelist, voidSnapshot);
                }
            }

            if (restockId != null) {
                int threshold = readRestockThresholdFromState(data, restockId);
                List<ItemStack> whitelist = readRestockWhitelistFromState(data, restockId);
                contentsChanged |= restockEngine.applyRestock(player, logical, threshold, whitelist);
            }

            if (player != null && pumps != null) {
                collectPumps(pumps, player, backpackId, backpackType, data, snapshots);
            }

            if (tickAutocrafting) {
                contentsChanged |= applyAutocrafting(data, autocraftingId, logical);
            }

            if (contentsChanged) {
                plugin.backpackStorage().save(data, logical);
            }
        }

        // Ticking module states (furnace-like) is safe even if backpack GUI is open.
        furnaceEngine.tickInstalledFurnaces(data, openModuleIds, ENGINE_DT_TICKS, snapshots, changedModuleIds,
                pass);

        // Jukebox only works when player is present (carried backpacks)
        if (player != null) {
            UUID jukeboxId = findInstalledModuleId(data, snapshots, "Jukebox");
            ItemStack jukeboxSnapshot = jukeboxId == null ? null : snapshots.apply(jukeboxId);
            jukeboxEngine.tickJukebox(player, backpackId, data, jukeboxId, jukeboxSnapshot);
        }

        if (contentsChanged) {
            plugin.repo().saveBackpack(data);
        } else {
            plugin.repo().saveChangedModules(data, changedModuleIds);
        }

        // Furnace progress does not affect backpack item lore or models.
        if (contentsChanged) {
            if (player != null) {
                refreshBackpackItemsFor(player, backpackId, typeDef, data);
            }
            plugin.sessions().refreshLinkedBackpacksThrottled(backpackId, data);
        }
    }

    private void collectPumps(PumpPass pass, Player player, UUID backpackId, String backpackType, BackpackData data,
            Function<UUID, ItemStack> snapshots) {
        UUID fluid = findInstalledModuleId(data, snapshots, SharedPumpSchedule.Kind.FLUID.upgradeId());
        UUID experience = findInstalledModuleId(data, snapshots, SharedPumpSchedule.Kind.EXPERIENCE.upgradeId());
        if (fluid == null && experience == null)
            return;

        UUID storageId = data.getEffectiveBackpackId();
        PumpCarrier carrier = new PumpCarrier(player, backpackId, backpackType);
        if (fluid != null) {
            pass.add(new SharedPumpSchedule.Key(storageId, fluid, SharedPumpSchedule.Kind.FLUID), carrier);
        }
        if (experience != null) {
            pass.add(new SharedPumpSchedule.Key(storageId, experience, SharedPumpSchedule.Kind.EXPERIENCE), carrier);
        }
    }

    private void tickPumps(PumpPass pass) {
        int now = Bukkit.getCurrentTick();
        pumpSchedule.prune(now);
        for (var group : pass.candidates.entrySet()) {
            var key = group.getKey();
            int interval = Math.max(10, plugin.cfg()
                    .getInt("Upgrades." + key.kind().upgradeId() + ".IntervalTicks", 40));
            pumpSchedule.run(key, group.getValue(), now, ENGINE_DT_TICKS, interval,
                    carrier -> transferPump(key, carrier));
        }
    }

    private boolean transferPump(SharedPumpSchedule.Key key, PumpCarrier carrier) {
        Player player = carrier.player();
        if (!player.isOnline() || !stillCarrying(player, carrier.backpackId()))
            return false;

        // Earlier module work may have written to the same tank or another module.
        // Read the latest committed data, not the candidate's old tick snapshot.
        var repo = plugin.repo();
        BackpackData data = repo.loadModuleTickData(carrier.backpackId(), carrier.backpackType());
        if (!key.storageId().equals(data.getEffectiveBackpackId()))
            return false;
        Function<UUID, ItemStack> snapshots = id -> resolveModuleSnapshotItem(data, id);
        if (!key.moduleId().equals(findInstalledModuleId(data, snapshots, key.kind().upgradeId())))
            return false;

        Set<UUID> changedIds = new HashSet<>();
        boolean transferred = switch (key.kind()) {
            case FLUID -> applyFluidPump(player, data, snapshots, key.moduleId(), changedIds);
            case EXPERIENCE -> applyExpPump(player, data, snapshots, key.moduleId(), changedIds);
        };
        if (!transferred)
            return false;

        repo.saveChangedModules(data, changedIds);
        repo.loadModuleTickContents(data);
        var type = plugin.cfg().findType(carrier.backpackType());
        if (type != null) {
            refreshBackpackItemsFor(player, carrier.backpackId(), type, data);
        }
        plugin.sessions().refreshLinkedBackpacksThrottled(carrier.backpackId(), data);
        return true;
    }

    private boolean stillCarrying(Player player, UUID backpackId) {
        ItemStack[] carried = plugin.modelManager().backSlot().carriedItems(player);
        if (carried == null)
            return false;
        for (ItemStack item : carried) {
            if (backpackId.equals(readBackpackId(plugin.keys(), item)))
                return true;
        }
        return false;
    }

    public void tickBackpackFromBridge(
            Player player,
            UUID backpackId,
            String backpackType,
            Set<UUID> openModuleIds,
            Set<UUID> openBackpackIds) {
        Location placement = null;
        if (player == null) {
            placement = plugin.placedBackpacks().getPlacementLocations(backpackId).stream()
                    .filter(ModuleEngineService::canTickPlacedModules)
                    .findFirst().orElse(null);
            if (placement == null)
                return;
        }

        var pumps = new PumpPass();
        tickBackpack(player, placement, backpackId, backpackType, openModuleIds, openBackpackIds,
                new ModuleTickPass(), pumps);
        tickPumps(pumps);
    }

    private boolean applyAutocrafting(BackpackData data, UUID moduleId, BackpackStorage logical) {
        if (data == null || moduleId == null || logical == null)
            return false;

        byte[] rawState = data.moduleStates().get(moduleId);
        AutocraftingStateCodec.State state = AutocraftingStateCodec.decode(rawState);

        int intervalTicks = Math.max(10, plugin.cfg().getInt("Upgrades.Autocrafting.CraftingIntervalTicks", 120));
        int persistedCooldown = Math.max(0, state.cooldownTicks());
        var key = new AutocraftingKey(data.getEffectiveBackpackId(), moduleId);
        int cooldown = Math.max(0,
                autocraftingCooldownTicks.getOrDefault(key, persistedCooldown) - ENGINE_DT_TICKS);

        boolean changed = state.inventoryItems() != null && state.inventoryItems().length != 10;
        ItemStack[] moduleInv = ensureCraftingInventorySize(state.inventoryItems());

        if (cooldown <= 0) {
            int desired = AutocraftingStateCodec.clampDesiredAmount(state.desiredAmount());
            int craftedItems = craftAutocraftingBatch(data, moduleInv, logical, desired);
            if (craftedItems > 0) {
                changed = true;
                cooldown = intervalTicks;
            }
        }

        if (cooldown > 0 || persistedCooldown > 0) {
            // A finished timer must not be reset from the last saved batch just
            // because ingredients or space were unavailable on this pass.
            autocraftingCooldownTicks.put(key, cooldown);
            if (autocraftingCooldownTicks.size() > MAX_AUTOCRAFT_COOLDOWNS)
                autocraftingCooldownTicks.pollFirstEntry();
        } else {
            autocraftingCooldownTicks.remove(key);
        }

        if (changed) {
            data.moduleStates().put(moduleId,
                    AutocraftingStateCodec.encode(
                            new AutocraftingStateCodec.State(moduleInv,
                                    AutocraftingStateCodec.clampDesiredAmount(state.desiredAmount()),
                                    Math.max(0, cooldown))));
        }

        return changed;
    }

    private boolean applyFluidPump(Player player, BackpackData data,
            Function<UUID, ItemStack> snapshots, UUID pumpModuleId, Set<UUID> changedModuleIds) {
        if (player == null || data == null || pumpModuleId == null)
            return false;

        UUID tankModuleId = findFluidTankModuleId(data, snapshots);
        if (tankModuleId == null)
            return false;

        TankStateCodec.State state = TankStateCodec.decode(data.moduleStates().get(tankModuleId));
        if (state == null)
            return false;

        // Legacy mixed tank cannot be pumped as fluid while currently in EXP mode.
        if (state.expMode || state.expTotalPoints > 0)
            return false;

        String mode = resolvePumpMode(snapshots.apply(pumpModuleId), "Pump", false);
        boolean changed = false;
        if ("WITHDRAW".equals(mode)) {
            changed = withdrawFluidToInventory(player, state);
        } else {
            changed = depositFluidFromInventory(player, state);
        }

        if (!changed)
            return false;

        state.fluidBuckets = Math.max(0, Math.min(TankModuleLogic.MAX_FLUID_BUCKETS, state.fluidBuckets));
        if (state.fluidBuckets <= 0) {
            state.fluidBuckets = 0;
            state.fluidBucketMaterial = null;
        }
        state.expMode = false;
        state.expTotalPoints = 0;

        data.moduleStates().put(tankModuleId, TankStateCodec.encode(state));
        updateTankSnapshot(data, tankModuleId, state);
        changedModuleIds.add(tankModuleId);

        return true;
    }

    private boolean applyExpPump(Player player, BackpackData data,
            Function<UUID, ItemStack> snapshots, UUID expPumpModuleId, Set<UUID> changedModuleIds) {
        if (player == null || data == null || expPumpModuleId == null)
            return false;

        UUID tankModuleId = findExperienceTankModuleId(data, snapshots);
        if (tankModuleId == null)
            return false;

        TankStateCodec.State state = TankStateCodec.decode(data.moduleStates().get(tankModuleId));
        if (state == null)
            return false;

        ItemStack pumpSnapshot = snapshots.apply(expPumpModuleId);
        String mode = resolvePumpMode(pumpSnapshot, "ExpPump", true);
        boolean changed = false;
        if ("WITHDRAW".equals(mode)) {
            int pointsForOneLevel = pointsForOneDisplayedLevelGain(player);
            if (pointsForOneLevel > 0 && state.expTotalPoints > 0) {
                int granted = Math.min(pointsForOneLevel, state.expTotalPoints);
                if (granted > 0) {
                    state.expTotalPoints -= granted;
                    int remaining = granted;
                    if (isExpPumpMendingEnabled(pumpSnapshot)) {
                        int mendingBudget = Math.min(granted, resolveExpPumpMendingBudgetPerCycle());
                        int mendingLeftover = applyMendingToEquippedItems(player, mendingBudget);
                        remaining = (granted - mendingBudget) + mendingLeftover;
                    }
                    if (remaining > 0) {
                        player.giveExp(remaining);
                    }
                    changed = true;
                }
            }
        } else if ("KEEP_LEVEL".equals(mode)) {
            changed = maintainPlayerLevel(player, pumpSnapshot, state);
        } else {
            int pointsForOneLevel = pointsForOneDisplayedLevelLoss(player);
            if (pointsForOneLevel > 0 && state.expTotalPoints < TankModuleLogic.MAX_EXP_POINTS) {
                int room = TankModuleLogic.MAX_EXP_POINTS - state.expTotalPoints;
                int moved = Math.min(room, pointsForOneLevel);
                if (moved > 0) {
                    state.expTotalPoints += moved;
                    player.giveExp(-moved);
                    changed = true;
                }
            }
        }

        if (!changed)
            return false;

        state.expTotalPoints = Math.max(0, Math.min(TankModuleLogic.MAX_EXP_POINTS, state.expTotalPoints));
        state.expMode = true;
        state.fluidBuckets = 0;
        state.fluidBucketMaterial = null;

        data.moduleStates().put(tankModuleId, TankStateCodec.encode(state));
        updateTankSnapshot(data, tankModuleId, state);
        changedModuleIds.add(tankModuleId);

        return true;
    }

    private boolean isExpPumpMendingEnabled(ItemStack moduleItem) {
        boolean fallback = plugin.cfg().getBoolean("Upgrades.ExpPump.MendEquippedItems", false);
        if (moduleItem == null || !moduleItem.hasItemMeta())
            return fallback;

        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return fallback;

        Byte b = meta.getPersistentDataContainer().get(plugin.keys().MODULE_EXP_PUMP_MENDING,
                PersistentDataType.BYTE);
        if (b == null)
            return fallback;
        return b == 1;
    }

    private int applyMendingToEquippedItems(Player player, int xpPoints) {
        if (player == null || xpPoints <= 0)
            return Math.max(0, xpPoints);

        int remaining = xpPoints;
        PlayerInventory inv = player.getInventory();

        remaining = mendEquippedSlot(inv, inv.getItemInMainHand(), remaining, slot -> inv.setItemInMainHand(slot));
        if (remaining <= 0)
            return 0;

        remaining = mendEquippedSlot(inv, inv.getItemInOffHand(), remaining, slot -> inv.setItemInOffHand(slot));
        if (remaining <= 0)
            return 0;

        ItemStack[] armor = inv.getArmorContents();
        for (int i = 0; i < armor.length && remaining > 0; i++) {
            final int idx = i;
            remaining = mendEquippedSlot(inv, armor[i], remaining, repaired -> {
                ItemStack[] updated = inv.getArmorContents();
                if (idx >= 0 && idx < updated.length) {
                    updated[idx] = repaired;
                    inv.setArmorContents(updated);
                }
            });
        }

        return Math.max(0, remaining);
    }

    private int mendEquippedSlot(PlayerInventory inv, ItemStack item, int xpPoints,
            java.util.function.Consumer<ItemStack> applySlot) {
        if (xpPoints <= 0 || ItemStacks.isAir(item) || applySlot == null)
            return xpPoints;

        ItemMeta meta = item.getItemMeta();
        if (!(meta instanceof Damageable dmg))
            return xpPoints;
        if (!meta.hasEnchant(Enchantment.MENDING))
            return xpPoints;

        int damage = Math.max(0, dmg.getDamage());
        if (!shouldExpPumpMendDamage(damage))
            return xpPoints;

        int maxRepair = xpPoints * 2;
        int repairedDurability = Math.min(damage, maxRepair);
        if (repairedDurability <= 0)
            return xpPoints;

        int xpUsed = (repairedDurability + 1) / 2;
        dmg.setDamage(damage - repairedDurability);

        ItemStack clone = item.clone();
        clone.setItemMeta((ItemMeta) dmg);
        applySlot.accept(clone);

        return Math.max(0, xpPoints - xpUsed);
    }

    private String resolvePumpMode(ItemStack moduleItem, String upgradeId, boolean allowKeepLevel) {
        String fallback = plugin.cfg().getString("Upgrades." + upgradeId + ".Mode", "Deposit");
        if (moduleItem == null || !moduleItem.hasItemMeta())
            return normalizePumpMode(fallback, allowKeepLevel);

        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return normalizePumpMode(fallback, allowKeepLevel);

        String raw = meta.getPersistentDataContainer().get(plugin.keys().MODULE_PUMP_MODE, PersistentDataType.STRING);
        return normalizePumpMode(raw == null || raw.isBlank() ? fallback : raw, allowKeepLevel);
    }

    private String normalizePumpMode(String raw, boolean allowKeepLevel) {
        if (raw == null)
            return "DEPOSIT";
        String s = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (allowKeepLevel && (s.contains("KEEP") || s.contains("LEVEL")))
            return "KEEP_LEVEL";
        if (s.contains("WITHDRAW") || s.contains("OUT"))
            return "WITHDRAW";
        return "DEPOSIT";
    }

    private boolean maintainPlayerLevel(Player player, ItemStack pumpSnapshot, TankStateCodec.State state) {
        int targetLevel = resolveExpPumpTargetLevel(pumpSnapshot);
        int keepLevelStepBudget = resolveExpPumpKeepLevelStepBudgetPerCycle();
        if (keepLevelStepBudget <= 0)
            return false;

        // Move the player's displayed level toward target in discrete level steps.
        if (player.getLevel() > targetLevel) {
            int room = TankModuleLogic.MAX_EXP_POINTS - state.expTotalPoints;
            if (room <= 0)
                return false;

            int movedTotal = 0;
            for (int i = 0; i < keepLevelStepBudget && player.getLevel() > targetLevel; i++) {
                int pointsForOneLevel = pointsForOneDisplayedLevelLoss(player);
                if (pointsForOneLevel <= 0 || pointsForOneLevel > room)
                    break;

                player.giveExp(-pointsForOneLevel);
                state.expTotalPoints += pointsForOneLevel;
                room -= pointsForOneLevel;
                movedTotal += pointsForOneLevel;
            }

            return movedTotal > 0;
        }

        if (player.getLevel() < targetLevel) {
            int grantedTotal = 0;
            int available = state.expTotalPoints;
            for (int i = 0; i < keepLevelStepBudget && player.getLevel() < targetLevel; i++) {
                int pointsForOneLevel = pointsForOneDisplayedLevelGain(player);
                if (pointsForOneLevel <= 0 || pointsForOneLevel > available)
                    break;

                player.giveExp(pointsForOneLevel);
                available -= pointsForOneLevel;
                grantedTotal += pointsForOneLevel;
            }

            if (grantedTotal <= 0)
                return false;

            state.expTotalPoints -= grantedTotal;
            return true;
        }

        // When exactly at target level, optionally consume a small budget for passive
        // mending.
        if (!isExpPumpMendingEnabled(pumpSnapshot))
            return false;

        int repairDemand = estimateMendingXpDemand(player);
        if (repairDemand <= 0 || state.expTotalPoints <= 0)
            return false;

        int toMend = Math.min(repairDemand, Math.min(resolveExpPumpMendingBudgetPerCycle(), state.expTotalPoints));
        if (toMend <= 0)
            return false;

        int leftover = applyMendingToEquippedItems(player, toMend);
        int used = Math.max(0, toMend - leftover);
        if (used <= 0)
            return false;

        state.expTotalPoints -= used;

        return true;
    }

    private int resolveExpPumpTargetLevel(ItemStack moduleItem) {
        int fallback = plugin.cfg().getInt("Upgrades.ExpPump.TargetLevel", 30);
        if (moduleItem == null || !moduleItem.hasItemMeta())
            return clampExpPumpTargetLevel(fallback);

        ItemMeta meta = moduleItem.getItemMeta();
        if (meta == null)
            return clampExpPumpTargetLevel(fallback);

        Integer stored = meta.getPersistentDataContainer().get(plugin.keys().MODULE_EXP_PUMP_TARGET_LEVEL,
                PersistentDataType.INTEGER);
        return clampExpPumpTargetLevel(stored == null ? fallback : stored.intValue());
    }

    private int clampExpPumpTargetLevel(int level) {
        return Math.max(0, Math.min(MAX_EXP_PUMP_TARGET_LEVEL, level));
    }

    private int estimateMendingXpDemand(Player player) {
        if (player == null)
            return 0;

        int total = 0;
        PlayerInventory inv = player.getInventory();
        total += estimateMendingXpDemand(inv.getItemInMainHand());
        total += estimateMendingXpDemand(inv.getItemInOffHand());
        for (ItemStack armor : inv.getArmorContents()) {
            total += estimateMendingXpDemand(armor);
        }
        return Math.max(0, total);
    }

    private int resolveExpPumpMendingBudgetPerCycle() {
        int fallback = 2;
        int configured = plugin.cfg().getInt("Upgrades.ExpPump.MendingXpPerTick", fallback);
        return Math.max(1, Math.min(100, configured));
    }

    private int resolveExpPumpKeepLevelStepBudgetPerCycle() {
        int fallback = 1;
        int configured = plugin.cfg().getInt("Upgrades.ExpPump.KeepLevelLevelsPerTick",
                plugin.cfg().getInt("Upgrades.ExpPump.KeepLevelXpPerTick", fallback));
        return Math.max(1, Math.min(10, configured));
    }

    private int estimateMendingXpDemand(ItemStack item) {
        if (ItemStacks.isAir(item))
            return 0;

        ItemMeta meta = item.getItemMeta();
        if (!(meta instanceof Damageable dmg))
            return 0;
        if (!meta.hasEnchant(Enchantment.MENDING))
            return 0;

        int damage = Math.max(0, dmg.getDamage());
        if (!shouldExpPumpMendDamage(damage))
            return 0;

        return (damage + 1) / 2;
    }

    private boolean shouldExpPumpMendDamage(int damage) {
        return damage > 2;
    }

    private UUID findFluidTankModuleId(BackpackData data, Function<UUID, ItemStack> snapshots) {
        UUID fluid = findInstalledModuleId(data, snapshots, "FluidTank");
        if (fluid != null)
            return fluid;
        return findInstalledModuleId(data, snapshots, "Tank");
    }

    private UUID findExperienceTankModuleId(BackpackData data, Function<UUID, ItemStack> snapshots) {
        UUID exp = findInstalledModuleId(data, snapshots, "ExperienceTank");
        if (exp != null)
            return exp;
        return findInstalledModuleId(data, snapshots, "Tank");
    }

    private boolean depositFluidFromInventory(Player player, TankStateCodec.State state) {
        if (player == null || state == null)
            return false;
        if (state.fluidBuckets >= TankModuleLogic.MAX_FLUID_BUCKETS)
            return false;

        ItemStack[] contents = player.getInventory().getContents();
        if (contents == null)
            return false;

        for (int slot = 0; slot < contents.length; slot++) {
            ItemStack stack = contents[slot];
            if (ItemStacks.isAir(stack))
                continue;
            Material mat = stack.getType();
            if (!TankModuleLogic.isSupportedFluidBucket(mat))
                continue;
            if (state.fluidBuckets > 0 && state.fluidBucketMaterial != null
                    && !state.fluidBucketMaterial.equalsIgnoreCase(mat.name())) {
                continue;
            }

            ItemStack newStack = stack.clone();
            if (newStack.getAmount() <= 1) {
                player.getInventory().setItem(slot, new ItemStack(Material.BUCKET, 1));
            } else {
                newStack.setAmount(newStack.getAmount() - 1);
                player.getInventory().setItem(slot, newStack);
                var leftovers = player.getInventory().addItem(new ItemStack(Material.BUCKET, 1));
                if (!leftovers.isEmpty()) {
                    player.getWorld().dropItemNaturally(player.getLocation(), new ItemStack(Material.BUCKET, 1));
                }
            }

            state.fluidBucketMaterial = mat.name();
            state.fluidBuckets++;
            return true;
        }

        return false;
    }

    private boolean withdrawFluidToInventory(Player player, TankStateCodec.State state) {
        if (player == null || state == null)
            return false;
        if (state.fluidBuckets <= 0 || state.fluidBucketMaterial == null)
            return false;

        Material fluidBucket = Material.matchMaterial(state.fluidBucketMaterial);
        if (fluidBucket == null || !TankModuleLogic.isSupportedFluidBucket(fluidBucket))
            return false;

        ItemStack[] contents = player.getInventory().getContents();
        if (contents == null)
            return false;

        for (int slot = 0; slot < contents.length; slot++) {
            ItemStack stack = contents[slot];
            if (ItemStacks.isAir(stack) || stack.getType() != Material.BUCKET)
                continue;

            ItemStack newStack = stack.clone();
            if (newStack.getAmount() <= 1) {
                player.getInventory().setItem(slot, new ItemStack(fluidBucket, 1));
            } else {
                newStack.setAmount(newStack.getAmount() - 1);
                player.getInventory().setItem(slot, newStack);
                var leftovers = player.getInventory().addItem(new ItemStack(fluidBucket, 1));
                if (!leftovers.isEmpty()) {
                    player.getWorld().dropItemNaturally(player.getLocation(), new ItemStack(fluidBucket, 1));
                }
            }

            state.fluidBuckets--;
            if (state.fluidBuckets <= 0) {
                state.fluidBuckets = 0;
                state.fluidBucketMaterial = null;
            }
            return true;
        }

        return false;
    }

    private void updateTankSnapshot(BackpackData data, UUID moduleId, TankStateCodec.State state) {
        ItemStack snapshot = resolveModuleSnapshotItem(data, moduleId);
        if (snapshot == null)
            return;

        snapshot = snapshot.clone();
        byte[] encoded = TankStateCodec.encode(state);
        ItemMeta meta = snapshot.getItemMeta();
        if (meta != null) {
            meta.getPersistentDataContainer().set(plugin.keys().MODULE_STATE_B64,
                    PersistentDataType.STRING,
                    java.util.Base64.getEncoder().encodeToString(encoded));
            snapshot.setItemMeta(meta);
        }

        ItemStack updated = TankModuleLogic.applyVisuals(plugin, snapshot, state);
        data.installedSnapshots().put(moduleId, ItemStackCodec.toBytes(new ItemStack[] { updated }));
    }

    private int pointsForOneDisplayedLevelGain(Player player) {
        if (player == null)
            return 0;

        int oldTotal = TankExperience.totalFromLevelAndProgress(player.getLevel(), player.getExp());
        int newTotal = TankExperience.totalFromLevelAndProgress(player.getLevel() + 1, player.getExp());
        return Math.max(0, newTotal - oldTotal);
    }

    private int pointsForOneDisplayedLevelLoss(Player player) {
        if (player == null || player.getLevel() <= 0)
            return 0;

        int oldTotal = TankExperience.totalFromLevelAndProgress(player.getLevel(), player.getExp());
        int newTotal = TankExperience.totalFromLevelAndProgress(player.getLevel() - 1, player.getExp());
        return Math.max(0, oldTotal - newTotal);
    }

    private ItemStack[] ensureCraftingInventorySize(ItemStack[] items) {
        int size = 10;
        if (items != null && items.length == size) {
            return items;
        }

        ItemStack[] normalized = new ItemStack[size];
        if (items != null && items.length > 0) {
            System.arraycopy(items, 0, normalized, 0, Math.min(items.length, size));
        }
        return normalized;
    }

    private int craftAutocraftingBatch(BackpackData data, ItemStack[] moduleInv, BackpackStorage logical,
            int desiredAmount) {
        if (moduleInv == null || moduleInv.length < 10 || logical == null || desiredAmount <= 0) {
            return 0;
        }

        ItemStack[] template = buildAutocraftingTemplate(moduleInv);
        if (template == null) {
            return 0;
        }

        Inventory virtual = Bukkit.createInventory(null, 18);

        int completedOperations = 0;
        for (int operations = 0; operations < 64 && operations < desiredAmount; operations++) {
            virtual.clear();
            // A failed recipe or a full backpack must not consume ingredients,
            // remainders, or a partial output from the shared inventory.
            BackpackStorage attempt = logical.copy();
            if (!hydrateAutocraftingMatrixFromLogical(template, attempt, virtual))
                break;

            ItemStack crafted = CraftingModuleLogic.craftOnceAutomated(plugin.recipes(), virtual,
                    candidate -> canInsertIntoLogical(data, attempt, candidate));
            if (ItemStacks.isAir(crafted) || !storeMatrixRemaindersInLogical(data, virtual, attempt)
                    || ItemStacks.isNotAir(insertIntoLogical(data, attempt, crafted))) {
                break;
            }

            for (int slot = 0; slot < logical.size(); slot++) {
                logical.set(slot, attempt.get(slot));
            }
            completedOperations++;
        }

        return completedOperations;
    }

    private ItemStack[] buildAutocraftingTemplate(ItemStack[] moduleInv) {
        if (moduleInv == null || moduleInv.length < 10) {
            return null;
        }

        ItemStack[] template = new ItemStack[9];
        boolean hasAny = false;
        for (int i = 0; i < 9; i++) {
            ItemStack src = moduleInv[i + 1];
            if (ItemStacks.isAir(src)) {
                continue;
            }

            ItemStack marker = src.clone();
            marker.setAmount(1);
            template[i] = marker;
            hasAny = true;
        }

        return hasAny ? template : null;
    }

    private boolean hydrateAutocraftingMatrixFromLogical(ItemStack[] template,
            BackpackStorage logical,
            Inventory working) {
        if (template == null || logical == null || working == null) {
            return false;
        }

        for (int i = 0; i < template.length; i++) {
            ItemStack marker = template[i];
            if (ItemStacks.isAir(marker)) {
                working.setItem(i + 1, null);
                continue;
            }

            ItemStack one = takeOneMatchingFromLogical(logical, marker);
            if (ItemStacks.isAir(one))
                return false;
            working.setItem(i + 1, one);
        }

        working.setItem(0, null);
        return true;
    }

    private ItemStack takeOneMatchingFromLogical(BackpackStorage logical, ItemStack marker) {
        if (logical == null || ItemStacks.isAir(marker)) {
            return null;
        }
        return plugin.backpackStorage().extractMatchingItem(logical, marker, 1);
    }

    private boolean storeMatrixRemaindersInLogical(BackpackData data, Inventory working, BackpackStorage logical) {
        if (working == null || logical == null) {
            return false;
        }

        for (int i = 1; i <= 9; i++) {
            ItemStack slot = working.getItem(i);
            if (ItemStacks.isAir(slot)) {
                continue;
            }

            long inserted = data == null
                    ? plugin.backpackStorage().insert(logical, slot)
                    : plugin.backpackStorage().insert(data, logical, slot);
            if (inserted != slot.getAmount()) {
                return false;
            }
            working.setItem(i, null);
        }

        working.setItem(0, null);
        return true;
    }

    private boolean canInsertIntoLogical(BackpackData data, BackpackStorage logical, ItemStack stack) {
        if (ItemStacks.isAir(stack) || logical == null) {
            return true;
        }
        var meta = stack.getItemMeta();
        if (meta != null && meta.getPersistentDataContainer().has(plugin.keys().BACKPACK_ID, PersistentDataType.STRING))
            return false;
        return plugin.backpackStorage().canAccept(data, logical, stack, stack.getAmount());
    }

    private ItemStack insertIntoLogical(BackpackData data, BackpackStorage logical, ItemStack stack) {
        if (ItemStacks.isAir(stack) || logical == null) {
            return null;
        }
        long inserted = plugin.backpackStorage().insert(data, logical, stack);
        long remaining = stack.getAmount() - inserted;
        return remaining == 0 ? null
                : plugin.backpackStorage().materialize(stack, Math.toIntExact(remaining));
    }

    private void refreshBackpackItemsFor(Player player, UUID backpackId, BackpackTypeDef typeDef,
            BackpackData data) {
        if (player == null || backpackId == null || typeDef == null || data == null)
            return;

        ItemStack[] contents = player.getInventory().getContents();
        if (contents == null || contents.length == 0)
            return;

        Keys keys = plugin.keys();
        int totalSlots = typeDef.rows() * 9;

        ItemStack equipped = plugin.modelManager().equippedBackpack(player);
        if (plugin.modelManager().backSlot().matches(equipped, backpackId)
                && backpackItems.refreshInPlace(equipped, typeDef, backpackId, data, totalSlots)) {
            plugin.modelManager().backSlot().update(player, equipped);
        }

        for (int i = 0; i < contents.length; i++) {
            ItemStack it = contents[i];
            UUID id = readBackpackId(keys, it);
            if (id == null || !id.equals(backpackId))
                continue;

            if (backpackItems.refreshInPlace(it, typeDef, backpackId, data, totalSlots)) {
                player.getInventory().setItem(i, it);
            }
        }

        // setItem() sends slot updates; avoid updateInventory() here (engine runs
        // often)
    }

    private TickWork classifyTickWork(BackpackData data, Function<UUID, ItemStack> snapshots) {
        TickWork work = TickWork.NONE;
        for (UUID moduleId : data.installedModules().values()) {
            ItemStack snapshot = snapshots.apply(moduleId);
            if (snapshot == null || !snapshot.hasItemMeta())
                continue;

            var meta = snapshot.getItemMeta();
            if (meta == null)
                continue;
            var pdc = meta.getPersistentDataContainer();
            String moduleType = pdc.get(plugin.keys().MODULE_TYPE, PersistentDataType.STRING);
            if (moduleType == null)
                continue;

            var def = plugin.cfg().findUpgrade(moduleType);
            if (def == null || !def.enabled())
                continue;
            if (def.toggleable()) {
                Byte enabled = pdc.get(plugin.keys().MODULE_ENABLED, PersistentDataType.BYTE);
                if (enabled != null && enabled == 0)
                    continue;
            }

            TickWork candidate = tickWorkFor(moduleType, def.screenType());
            if (candidate == TickWork.PLACED_OR_CARRIED)
                return candidate;
            if (candidate == TickWork.CARRIED_ONLY)
                work = candidate;
        }
        return work;
    }

    // Keep this aligned with the periodic engines in tickBackpack.
    static TickWork tickWorkFor(String moduleType, ScreenType screen) {
        if (screen == ScreenType.SMELTING || screen == ScreenType.BLASTING || screen == ScreenType.SMOKING)
            return TickWork.PLACED_OR_CARRIED;

        return switch (moduleType.toLowerCase(Locale.ROOT)) {
            case "magnet", "autocrafting" -> TickWork.PLACED_OR_CARRIED;
            case "feeding", "restock", "pump", "exppump", "jukebox" -> TickWork.CARRIED_ONLY;
            default -> TickWork.NONE;
        };
    }

    private UUID findInstalledModuleId(BackpackData data, Function<UUID, ItemStack> snapshots,
            String targetModuleType) {
        if (data == null || targetModuleType == null)
            return null;

        for (UUID moduleId : data.installedModules().values()) {
            if (moduleId == null)
                continue;
            ItemStack moduleItem = snapshots.apply(moduleId);
            if (moduleItem == null || !moduleItem.hasItemMeta())
                continue;

            ItemMeta meta = moduleItem.getItemMeta();
            if (meta == null)
                continue;

            String moduleType = meta.getPersistentDataContainer().get(plugin.keys().MODULE_TYPE,
                    PersistentDataType.STRING);
            if (moduleType == null || !moduleType.equalsIgnoreCase(targetModuleType))
                continue;

            var def = plugin.cfg().findUpgrade(moduleType);
            if (def == null || !def.enabled())
                continue;

            if (def.toggleable()) {
                Byte enabled = meta.getPersistentDataContainer().get(plugin.keys().MODULE_ENABLED,
                        PersistentDataType.BYTE);
                if (enabled != null && enabled == 0)
                    continue;
            }

            return moduleId;
        }
        return null;
    }

    private ItemStack resolveModuleSnapshotItem(BackpackData data, UUID moduleId) {
        byte[] payload = data.installedSnapshots().get(moduleId);
        if (payload == null)
            return null;

        DecodedSnapshot cached = decodedSnapshots.get(moduleId);
        if (cached != null && Arrays.equals(cached.payload(), payload))
            return cached.item();

        ItemStack decoded = decodeModuleSnapshot(payload);
        // SQLite returns new arrays on each load. Keep a copy to detect edits by value.
        decodedSnapshots.put(moduleId, new DecodedSnapshot(payload.clone(), decoded));
        if (decodedSnapshots.size() > MAX_CACHED_MODULE_SNAPSHOTS) {
            decodedSnapshots.pollFirstEntry();
        }
        return decoded;
    }

    private static ItemStack decodeModuleSnapshot(byte[] snap) {
        if (snap == null)
            return null;
        ItemStack[] arr;
        try {
            arr = ItemStackCodec.fromBytes(snap);
        } catch (Exception ignored) {
            return null;
        }
        if (arr.length == 0)
            return null;
        return arr[0];
    }

    private Set<Material> readWhitelistFromState(BackpackData data, UUID moduleId) {
        if (data == null || moduleId == null)
            return Set.of();
        byte[] bytes = data.moduleStates().get(moduleId);
        if (bytes == null || bytes.length == 0)
            return Set.of();

        ItemStack[] arr = ItemStackCodec.fromBytes(bytes);
        if (arr == null || arr.length == 0)
            return Set.of();

        Set<Material> out = new LinkedHashSet<>();
        for (ItemStack it : arr) {
            if (ItemStacks.isAir(it))
                continue;
            out.add(it.getType());
        }
        return out;
    }

    private List<Material> readWhitelistOrderedFromState(BackpackData data, UUID moduleId) {
        if (data == null || moduleId == null)
            return java.util.Collections.emptyList();
        byte[] bytes = data.moduleStates().get(moduleId);
        if (bytes == null || bytes.length == 0)
            return java.util.Collections.emptyList();

        ItemStack[] arr = ItemStackCodec.fromBytes(bytes);
        if (arr == null || arr.length == 0)
            return java.util.Collections.emptyList();

        java.util.LinkedHashSet<Material> seen = new java.util.LinkedHashSet<>();
        for (ItemStack it : arr) {
            if (ItemStacks.isAir(it))
                continue;
            seen.add(it.getType());
        }
        return new java.util.ArrayList<>(seen);
    }

    private int readRestockThresholdFromState(BackpackData data, UUID moduleId) {
        if (data == null || moduleId == null)
            return RestockEngine.clampThreshold(0);
        byte[] bytes = data.moduleStates().get(moduleId);
        if (bytes == null || bytes.length == 0)
            return RestockEngine.clampThreshold(0);

        ItemStack[] arr = ItemStackCodec.fromBytes(bytes);
        if (arr == null || arr.length == 0)
            return RestockEngine.clampThreshold(0);

        // Prefer merged-state index 9 (whitelist[0..8] + threshold[9]).
        if (arr.length > 9 && ItemStacks.isNotAir(arr[9])) {
            return RestockEngine.clampThreshold(arr[9].getAmount());
        }

        // Back-compat (old hopper-only): slot 2 is the center.
        if (arr.length > 2 && ItemStacks.isNotAir(arr[2])) {
            return RestockEngine.clampThreshold(arr[2].getAmount());
        }

        return RestockEngine.clampThreshold(0);
    }

    private java.util.List<ItemStack> readRestockWhitelistFromState(BackpackData data, UUID moduleId) {
        if (data == null || moduleId == null)
            return java.util.Collections.emptyList();
        byte[] bytes = data.moduleStates().get(moduleId);
        if (bytes == null || bytes.length == 0)
            return java.util.Collections.emptyList();

        ItemStack[] arr;
        try {
            arr = ItemStackCodec.fromBytes(bytes);
        } catch (Exception ex) {
            return java.util.Collections.emptyList();
        }
        if (arr == null || arr.length == 0)
            return java.util.Collections.emptyList();

        int limit = Math.min(9, arr.length);
        java.util.ArrayList<ItemStack> out = new java.util.ArrayList<>();
        for (int i = 0; i < limit; i++) {
            ItemStack it = arr[i];
            if (ItemStacks.isAir(it))
                continue;
            ItemStack s = it.clone();
            s.setAmount(1);
            out.add(s);
        }
        return out;
    }

    private static UUID readBackpackId(Keys keys, ItemStack item) {
        if (ItemStacks.isAir(item) || !item.hasItemMeta())
            return null;
        ItemMeta meta = item.getItemMeta();
        if (meta == null)
            return null;
        String idStr = meta.getPersistentDataContainer().get(keys.BACKPACK_ID, PersistentDataType.STRING);
        if (idStr == null || idStr.isBlank())
            return null;
        try {
            return UUID.fromString(idStr);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String readBackpackType(Keys keys, ItemStack item) {
        if (ItemStacks.isAir(item) || !item.hasItemMeta())
            return null;
        ItemMeta meta = item.getItemMeta();
        if (meta == null)
            return null;
        return meta.getPersistentDataContainer().get(keys.BACKPACK_TYPE, PersistentDataType.STRING);
    }
}
