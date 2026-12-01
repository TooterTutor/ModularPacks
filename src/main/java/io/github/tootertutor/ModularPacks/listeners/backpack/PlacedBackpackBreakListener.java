package io.github.tootertutor.ModularPacks.listeners.backpack;

import java.util.Iterator;

import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import io.github.tootertutor.ModularPacks.ModularPacksPlugin;
import io.github.tootertutor.ModularPacks.api.events.backpack.BackpackPickedUpEvent;
import io.github.tootertutor.ModularPacks.api.events.backpack.BackpackPickupCause;
import io.github.tootertutor.ModularPacks.api.events.backpack.BackpackPickupEvent;
import io.github.tootertutor.ModularPacks.config.BackpackTypeDef;
import io.github.tootertutor.ModularPacks.data.BackpackData;
import io.github.tootertutor.ModularPacks.data.PlacedBackpack;
import io.github.tootertutor.ModularPacks.item.BackpackItems;
import io.github.tootertutor.ModularPacks.item.CustomModelDataUtil;
import io.github.tootertutor.ModularPacks.util.Text;

/**
 * Handles breaking placed backpacks.
 * Returns the backpack item with all contents intact.
 */
public final class PlacedBackpackBreakListener implements Listener {

    private final ModularPacksPlugin plugin;
    private final BackpackItems backpackItems;

    public PlacedBackpackBreakListener(ModularPacksPlugin plugin) {
        this.plugin = plugin;
        this.backpackItems = new BackpackItems(plugin);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreakPlacedBackpack(BlockBreakEvent event) {
        Block block = event.getBlock();
        if (block.getType() != Material.PLAYER_HEAD)
            return;

        Location location = block.getLocation();
        PlacedBackpack placed = plugin.placedBackpacks().getAt(location);

        if (placed == null)
            return;

        // This is a placed backpack
        Player player = event.getPlayer();

        BackpackPickupEvent pickupEvent = new BackpackPickupEvent(
                player,
                placed.backpackId(),
                placed.backpackType(),
                location,
                BackpackPickupCause.BLOCK_BREAK,
                placed);
        plugin.getServer().getPluginManager().callEvent(pickupEvent);
        if (pickupEvent.isCancelled()) {
            event.setCancelled(true);
            return;
        }

        // Check if backpack is currently open
        if (plugin.sessions().lockedTo(placed.backpackId()) != null) {
            String lockedToName = plugin.sessions().lockedToName(placed.backpackId());
            player.sendMessage(Text.c(
                    plugin.lang()
                            .get(player, "backpack.break.in_use",
                                    "&cCannot break - backpack is being used by {player}.")
                            .replace("{player}", lockedToName != null ? lockedToName : "someone")));
            event.setCancelled(true);
            return;
        }

        // Load backpack data
        BackpackData data = plugin.repo().loadOrCreate(placed.backpackId(), placed.backpackType());
        if (data == null) {
            player.sendMessage(
                    Text.c(plugin.lang().get(player, "backpack.break.error", "&cFailed to load backpack data.")));
            event.setCancelled(true);
            return;
        }

        if (!placed.allowsAccess(player.getUniqueId(), data)) {
            player.sendMessage(Text.c(plugin.lang().get(player, "backpack.access.ownerOnly",
                    "&cOnly the player who placed this backpack can access it.")));
            event.setCancelled(true);
            return;
        }

        // Get backpack type definition
        BackpackTypeDef typeDef = plugin.cfg().findType(placed.backpackType());
        if (typeDef == null) {
            player.sendMessage(
                    Text.c(plugin.lang().get(player, "backpack.break.invalid_type", "&cInvalid backpack type.")));
            event.setCancelled(true);
            return;
        }

        // Cancel the default drop
        event.setDropItems(false);

        // Create the backpack item and restore any placement-time visual overrides.
        ItemStack backpackItem = createDroppedBackpackItem(placed);

        // Drop the backpack item
        if (player.getGameMode() != GameMode.CREATIVE) {
            block.getWorld().dropItemNaturally(location, backpackItem);
        }

        // Remove from placed backpacks manager
        plugin.placedBackpacks().remove(location);

        plugin.getServer().getPluginManager().callEvent(new BackpackPickedUpEvent(
                player,
                placed.backpackId(),
                placed.backpackType(),
                location,
                BackpackPickupCause.BLOCK_BREAK,
                backpackItem));

    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        // Protect placed backpacks from explosions
        Iterator<Block> iterator = event.blockList().iterator();
        while (iterator.hasNext()) {
            Block block = iterator.next();
            if (block.getType() != Material.PLAYER_HEAD)
                continue;

            PlacedBackpack placed = plugin.placedBackpacks().getAt(block.getLocation());
            if (placed != null) {
                // Remove from explosion list - don't destroy placed backpacks
                iterator.remove();

                // Optionally: drop the backpack item
                if (plugin.cfg().shouldDropPlacedBackpacksOnExplosion()) {
                    BackpackData data = plugin.repo().loadOrCreate(placed.backpackId(), placed.backpackType());
                    BackpackTypeDef typeDef = plugin.cfg().findType(placed.backpackType());

                    if (data != null && data.placedPublic() && typeDef != null) {
                        BackpackPickupEvent pickupEvent = new BackpackPickupEvent(
                                null,
                                placed.backpackId(),
                                placed.backpackType(),
                                block.getLocation(),
                                BackpackPickupCause.EXPLOSION,
                                placed);
                        plugin.getServer().getPluginManager().callEvent(pickupEvent);
                        if (pickupEvent.isCancelled()) {
                            continue;
                        }

                        ItemStack backpackItem = createDroppedBackpackItem(placed);
                        block.getWorld().dropItemNaturally(block.getLocation(), backpackItem);
                        block.setType(Material.AIR);
                        plugin.placedBackpacks().remove(placed.location());

                        plugin.getServer().getPluginManager().callEvent(new BackpackPickedUpEvent(
                                null,
                                placed.backpackId(),
                                placed.backpackType(),
                                block.getLocation(),
                                BackpackPickupCause.EXPLOSION,
                                backpackItem));
                    }
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        // Protect placed backpacks from block explosions (beds, respawn anchors, etc.)
        Iterator<Block> iterator = event.blockList().iterator();
        while (iterator.hasNext()) {
            Block block = iterator.next();
            if (block.getType() != Material.PLAYER_HEAD)
                continue;

            PlacedBackpack placed = plugin.placedBackpacks().getAt(block.getLocation());
            if (placed != null) {
                // Remove from explosion list - don't destroy placed backpacks
                iterator.remove();

                // Optionally: drop the backpack item
                if (plugin.cfg().shouldDropPlacedBackpacksOnExplosion()) {
                    BackpackData data = plugin.repo().loadOrCreate(placed.backpackId(), placed.backpackType());
                    BackpackTypeDef typeDef = plugin.cfg().findType(placed.backpackType());

                    if (data != null && data.placedPublic() && typeDef != null) {
                        BackpackPickupEvent pickupEvent = new BackpackPickupEvent(
                                null,
                                placed.backpackId(),
                                placed.backpackType(),
                                block.getLocation(),
                                BackpackPickupCause.EXPLOSION,
                                placed);
                        plugin.getServer().getPluginManager().callEvent(pickupEvent);
                        if (pickupEvent.isCancelled()) {
                            continue;
                        }

                        ItemStack backpackItem = createDroppedBackpackItem(placed);
                        block.getWorld().dropItemNaturally(block.getLocation(), backpackItem);
                        block.setType(Material.AIR);
                        plugin.placedBackpacks().remove(placed.location());

                        plugin.getServer().getPluginManager().callEvent(new BackpackPickedUpEvent(
                                null,
                                placed.backpackId(),
                                placed.backpackType(),
                                block.getLocation(),
                                BackpackPickupCause.EXPLOSION,
                                backpackItem));
                    }
                }
            }
        }
    }

    private ItemStack createDroppedBackpackItem(PlacedBackpack placed) {
        ItemStack backpackItem = backpackItems.createExisting(placed.backpackId(), placed.backpackType());
        if (placed.modelDataStrings().isEmpty() && placed.modelDataColors().isEmpty()) {
            return backpackItem;
        }

        ItemMeta meta = backpackItem.getItemMeta();
        if (meta == null) {
            return backpackItem;
        }

        CustomModelDataUtil.setCustomModelDataStrings(meta, placed.modelDataStrings());
        if (!placed.modelDataColors().isEmpty()) {
            java.util.List<Color> colors = new java.util.ArrayList<>(placed.modelDataColors().size());
            for (Integer rgb : placed.modelDataColors()) {
                int value = rgb == null ? 0xFFFFFF : (rgb & 0xFFFFFF);
                colors.add(Color.fromRGB((value >> 16) & 0xFF, (value >> 8) & 0xFF, value & 0xFF));
            }
            CustomModelDataUtil.setCustomModelDataColors(meta, colors);
        }

        backpackItem.setItemMeta(meta);
        return backpackItem;
    }
}
