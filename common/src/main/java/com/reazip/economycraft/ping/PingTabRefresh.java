package com.reazip.economycraft.ping;

import com.reazip.economycraft.EconomyConfig;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.EnumSet;
import java.util.List;

/**
 * Re-broadcasts tab-list display names so ping suffixes stay current.
 *
 * <p>The display name itself is produced by the {@code ServerPlayer#getTabListDisplayName} hook each time
 * the server builds a {@code ClientboundPlayerInfoUpdatePacket}. Vanilla only sends that packet when a
 * player's name actually changes, so a latency-only change would never reach clients without this task.
 */
public final class PingTabRefresh {
    private PingTabRefresh() {
    }

    public static void onTick(MinecraftServer server) {
        var ping = EconomyConfig.get().ping;
        if (ping == null || !ping.enabled) return;
        int interval = Math.max(1, ping.refreshTicks);
        if (server.getTickCount() % interval != 0) return;
        refreshNow(server);
    }

    /**
     * Sends one display-name refresh for every online player, even when ping display is disabled, so a
     * reload that turns the suffix off removes it from clients immediately.
     */
    public static void refreshNow(MinecraftServer server) {
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) return;
        server.getPlayerList().broadcastAll(new ClientboundPlayerInfoUpdatePacket(
                EnumSet.of(ClientboundPlayerInfoUpdatePacket.Action.UPDATE_DISPLAY_NAME), players));
    }
}
