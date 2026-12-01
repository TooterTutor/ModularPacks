package io.github.tootertutor.ModularPacks.listeners.backpack;

import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import io.github.tootertutor.ModularPacks.ModularPacksPlugin;
import io.github.tootertutor.ModularPacks.gui.BackpackMenuHolder;
import io.github.tootertutor.ModularPacks.gui.BackpackMenuRenderer;
import io.github.tootertutor.ModularPacks.util.Text;
import net.wesjd.anvilgui.AnvilGUI;

/**
 * Handles backpack sharing functionality for hosts.
 * Manages password dialogs and host-related share settings.
 */
public class BackpackSharingHost {

    private final ModularPacksPlugin plugin;
    private final BackpackMenuRenderer renderer;
    private final BackpackSaveManager saveManager;

    public BackpackSharingHost(ModularPacksPlugin plugin, BackpackMenuRenderer renderer,
            BackpackSaveManager saveManager) {
        this.plugin = plugin;
        this.renderer = renderer;
        this.saveManager = saveManager;
    }

    /**
     * Marks this backpack as hosted (shared) without requiring a password.
     * Password can be set later via {@link #openPasswordDialog}.
     */
    public void hostBackpack(Player player, BackpackMenuHolder holder) {
        if (!plugin.cfg().isSharedBackpacksEnabled()) {
            player.sendMessage(Text.c(plugin.lang().text(player, "gui.sharing.disabled")));
            return;
        }

        // Persist any in-flight UI state first to avoid dupes when toggling modes
        saveManager.flushSaveNow(player, holder, true);

        holder.data().setShared(true);
        holder.data().shareHostId(null);
        plugin.repo().saveShareMetadataOnly(holder.data());
        plugin.sessions().refreshLinkedBackpacksThrottled(holder.backpackId(), holder.data());

        player.sendMessage(Text.c(plugin.lang().text(player, "gui.sharing.started")));
        renderer.render(holder); // refresh mode button and visuals
    }

    /**
     * Stops hosting: disconnects joined backpacks, closes their UIs, releases
     * locks,
     * and persists the host backpack state.
     */
    public void stopHosting(Player player, BackpackMenuHolder holder) {
        // Persist current state before changing mode
        saveManager.flushSaveNow(player, holder, true);

        plugin.sessions().closeSession(holder.backpackId(), "gui.sharing.hostClosed", player.getUniqueId());
        closeAndDisconnectJoiners(holder, "gui.sharing.hostClosed");

        holder.data().setShared(false);
        holder.data().sharePassword("");
        holder.data().shareHostId(null);
        plugin.repo().saveShareMetadataOnly(holder.data());
        plugin.sessions().refreshLinkedBackpacksThrottled(holder.backpackId(), holder.data());

        player.sendMessage(Text.c(plugin.lang().text(player, "gui.sharing.stopped")));
        renderer.render(holder);
    }

    /**
     * Opens the password dialog for setting a share password on the host backpack.
     * If the password is changed, all joined backpacks are disconnected.
     *
     * @param player the player opening the dialog
     * @param holder the backpack menu holder
     */
    public void openPasswordDialog(Player player, BackpackMenuHolder holder) {
        String currentPassword = holder.data().sharePassword();

        new AnvilGUI.Builder()
                .onClick((slot, stateSnapshot) -> {
                    if (slot != AnvilGUI.Slot.OUTPUT) {
                        return java.util.Collections.emptyList();
                    }

                    String password = stateSnapshot.getText();
                    if (password == null) {
                        password = "";
                    }

                    // Check if password actually changed
                    boolean passwordChanged = !password.equals(currentPassword);

                    holder.data().sharePassword(password);
                    plugin.repo().saveShareMetadataOnly(holder.data());

                    // If password changed, disconnect all joined backpacks
                    if (passwordChanged) {
                        closeAndDisconnectJoiners(holder, "gui.sharing.disconnected");
                        player.sendMessage(Text.c(plugin.lang().text(player, "gui.sharing.passwordChanged")));
                    }

                    return java.util.Arrays.asList(
                            AnvilGUI.ResponseAction.close(),
                            AnvilGUI.ResponseAction.run(() -> {
                                Bukkit.getScheduler().runTask(plugin, () -> {
                                    renderer.openMenu(player, holder.backpackId(), holder.type().id(), holder.page(),
                                            holder.placedLocation());
                                });
                            }));
                })
                .text(currentPassword.isEmpty() ? plugin.lang().text(player, "gui.sharing.passwordPrompt")
                        : currentPassword)
                .title(plugin.lang().text(player, "gui.sharing.passwordTitle"))
                .plugin(plugin)
                .open(player);
    }

    private void closeAndDisconnectJoiners(BackpackMenuHolder host, String message) {
        UUID hostId = host.backpackId();
        for (UUID joinedId : plugin.repo().listJoinedBackpacks(hostId)) {
            // Complete close handlers while the original link is still valid.
            plugin.sessions().closeSession(joinedId, message);
        }
        plugin.repo().disconnectAllJoinedBackpacks(hostId);
    }
}
