package io.github.tootertutor.ModularPacks.listeners.backpack;

import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import io.github.tootertutor.ModularPacks.ModularPacksPlugin;
import io.github.tootertutor.ModularPacks.api.events.backpack.BackpackOpenCause;
import io.github.tootertutor.ModularPacks.api.events.backpack.BackpackOpenEvent;
import io.github.tootertutor.ModularPacks.api.events.backpack.BackpackOpenedEvent;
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
 * Handles interactions with placed backpacks.
 * - Right-click to open
 * - Shift-right-click with both hands empty to pick up
 */
public final class PlacedBackpackInteractListener implements Listener {

    private final ModularPacksPlugin plugin;
    private final BackpackItems backpackItems;

    public PlacedBackpackInteractListener(ModularPacksPlugin plugin) {
        this.plugin = plugin;
        this.backpackItems = new BackpackItems(plugin);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteractWithPlacedBackpack(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK)
            return;

        if (event.getHand() != EquipmentSlot.HAND)
            return;

        Block block = event.getClickedBlock();
        if (block == null || block.getType() != Material.PLAYER_HEAD)
            return;

        Location location = block.getLocation();
        PlacedBackpack placed = plugin.placedBackpacks().getAt(location);

        if (placed == null)
            return;

        if (BackpackInteractionRouter.resolve(plugin, event) != BackpackInteractionPriority.Action.PLACED_BACKPACK)
            return;

        // This is a placed backpack - cancel default interaction
        event.setCancelled(true);

        Player player = event.getPlayer();

        // Shift-right-click with both hands empty to pick up
        if (player.isSneaking()) {
            pickupBackpack(player, placed, block);
            return;
        }

        // Regular right-click explicitly targets the placed backpack.
        openPlacedBackpack(player, placed);
    }

    private void openPlacedBackpack(Player player, PlacedBackpack placed) {
        BackpackOpenEvent openEvent = new BackpackOpenEvent(
                player,
                placed.backpackId(),
                placed.backpackType(),
                BackpackOpenCause.PLACED_INTERACT,
                placed.location());
        plugin.getServer().getPluginManager().callEvent(openEvent);
        if (openEvent.isCancelled()) {
            return;
        }

        // Check if player has permission to open
        if (!player.hasPermission("modularpacks.open")) {
            player.sendMessage(Text.c(plugin.lang().get(player, "backpack.open.no_permission",
                    "&cYou don't have permission to open backpacks.")));
            return;
        }

        // Load backpack data
        BackpackData data = plugin.repo().loadOrCreate(placed.backpackId(), placed.backpackType());
        if (data == null) {
            player.sendMessage(
                    Text.c(plugin.lang().get(player, "backpack.open.error", "&cFailed to load backpack data.")));
            return;
        }

        if (!placed.allowsAccess(player.getUniqueId(), data)) {
            sendOwnerOnly(player);
            return;
        }

        // Try to lock the backpack to this viewer
        boolean locked = plugin.sessions().tryLock(player, placed.backpackId(), false);
        if (!locked) {
            String lockedToName = plugin.sessions().lockedToName(placed.backpackId());
            if (lockedToName != null) {
                player.sendMessage(Text
                        .c(plugin.lang()
                                .get(player, "backpack.open.locked", "&cThis backpack is currently open by {player}.")
                                .replace("{player}", lockedToName)));
            } else {
                player.sendMessage(
                        Text.c(plugin.lang().get(player, "backpack.open.failed", "&cCannot open backpack.")));
            }
            return;
        }

        // Get backpack type definition
        BackpackTypeDef typeDef = plugin.cfg().findType(placed.backpackType());
        if (typeDef == null) {
            player.sendMessage(
                    Text.c(plugin.lang().get(player, "backpack.open.invalid_type", "&cInvalid backpack type.")));
            plugin.sessions().onRelatedInventoryClose(player, placed.backpackId());
            return;
        }

        // Open the backpack GUI (page 0 = first page)
        if (plugin.getBackpackMenuRenderer().openMenu(player, data, typeDef, 0, placed.location()) == null) {
            plugin.sessions().onRelatedInventoryClose(player, placed.backpackId());
            return;
        }
        plugin.getServer().getPluginManager().callEvent(new BackpackOpenedEvent(
                player,
                placed.backpackId(),
                placed.backpackType(),
                BackpackOpenCause.PLACED_INTERACT,
                placed.location()));

    }

    private void pickupBackpack(Player player, PlacedBackpack placed, Block block) {
        BackpackPickupEvent pickupEvent = new BackpackPickupEvent(
                player,
                placed.backpackId(),
                placed.backpackType(),
                placed.location(),
                BackpackPickupCause.SHIFT_INTERACT,
                placed);
        plugin.getServer().getPluginManager().callEvent(pickupEvent);
        if (pickupEvent.isCancelled()) {
            return;
        }

        // Check if player has permission to pick up
        if (!player.hasPermission("modularpacks.pickup")) {
            player.sendMessage(Text.c(plugin.lang().get(player, "backpack.pickup.no_permission",
                    "&cYou don't have permission to pick up backpacks.")));
            return;
        }

        // Check if backpack is currently open
        if (plugin.sessions().lockedTo(placed.backpackId()) != null) {
            String lockedToName = plugin.sessions().lockedToName(placed.backpackId());
            player.sendMessage(Text.c(plugin.lang()
                    .get(player, "backpack.pickup.in_use", "&cCannot pick up - backpack is being used by {player}.")
                    .replace("{player}", lockedToName != null ? lockedToName : "someone")));
            return;
        }

        // Load backpack data
        BackpackData data = plugin.repo().loadOrCreate(placed.backpackId(), placed.backpackType());
        if (data == null) {
            player.sendMessage(
                    Text.c(plugin.lang().get(player, "backpack.pickup.error", "&cFailed to load backpack data.")));
            return;
        }

        if (!placed.allowsAccess(player.getUniqueId(), data)) {
            sendOwnerOnly(player);
            return;
        }

        // Get backpack type definition
        BackpackTypeDef typeDef = plugin.cfg().findType(placed.backpackType());
        if (typeDef == null) {
            player.sendMessage(
                    Text.c(plugin.lang().get(player, "backpack.pickup.invalid_type", "&cInvalid backpack type.")));
            return;
        }

        // Create the backpack item
        // Module strings will be regenerated fresh from current installed modules
        ItemStack backpackItem = backpackItems.createExisting(placed.backpackId(), placed.backpackType());

        // Restore color customizations captured at placement time
        // (Module strings are regenerated fresh by createExisting())
        if (!placed.modelDataColors().isEmpty()) {
            ItemMeta meta = backpackItem.getItemMeta();
            if (meta != null) {
                java.util.List<Color> colors = new java.util.ArrayList<>(placed.modelDataColors().size());
                for (Integer rgb : placed.modelDataColors()) {
                    int value = rgb == null ? 0xFFFFFF : (rgb & 0xFFFFFF);
                    colors.add(Color.fromRGB((value >> 16) & 0xFF, (value >> 8) & 0xFF, value & 0xFF));
                }
                CustomModelDataUtil.setCustomModelDataColors(meta, colors);
                backpackItem.setItemMeta(meta);
            }
        }

        // Give the item to the player
        if (!player.getInventory().addItem(backpackItem).isEmpty()) {
            // Inventory full - drop at player's location
            player.getWorld().dropItemNaturally(player.getLocation(), backpackItem);
            player.sendMessage(
                    Text.c(plugin.lang().get(player, "backpack.pickup.inventory_full", "&eInventory full!")));
        }

        // Remove the block
        block.setType(Material.AIR);

        // Remove from placed backpacks manager
        plugin.placedBackpacks().remove(placed.location());

        plugin.getServer().getPluginManager().callEvent(new BackpackPickedUpEvent(
                player,
                placed.backpackId(),
                placed.backpackType(),
                placed.location(),
                BackpackPickupCause.SHIFT_INTERACT,
                backpackItem));

    }
    private void sendOwnerOnly(Player player) {
        player.sendMessage(Text.c(plugin.lang().get(player, "backpack.access.ownerOnly",
                "&cOnly the player who placed this backpack can access it.")));
    }
}
