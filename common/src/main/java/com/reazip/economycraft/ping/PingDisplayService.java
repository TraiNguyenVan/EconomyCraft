package com.reazip.economycraft.ping;

import com.reazip.economycraft.EconomyConfig;
import com.reazip.economycraft.config.PingSection;
import com.reazip.economycraft.tag.TagDisplayService;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Team;

/**
 * Builds the tab-list row a client sees for a player: the EconomyCraft tag row plus the colored ping suffix.
 *
 * <p>Composition order matters. A tag row is already the complete display name for a tagged player — it is
 * built from the plain profile name on purpose, because the client does not apply team formatting once a
 * display name is present and the player's own tag team would print the tag twice. Only when there is no tag
 * row does the ping path fall back to {@link PlayerTeam#formatNameForTeam} so the vanilla team prefix and
 * colour survive; the ping suffix is then appended to whichever base won.
 *
 * <p>With ping display disabled this returns exactly what {@link TagDisplayService#tabDisplayName} returns,
 * including its {@code null} for a player with no tags.
 */
public final class PingDisplayService {
    private final TagDisplayService tags;

    public PingDisplayService(TagDisplayService tags) {
        this.tags = tags;
    }

    public Component tabDisplayName(ServerPlayer player) {
        Component tagRow = tags.tabDisplayName(player);
        PingSection ping = EconomyConfig.get().ping;
        if (ping == null || !ping.enabled) return tagRow;
        int ms = PingSampler.currentPing(player);
        return compose(tagRow, player.getName(), player.getTeam(), ms, ping.colorFor(ms));
    }

    /** Package-visible so the composition is testable without a live player. */
    static Component compose(Component tagRow, Component name, Team team, int pingMs, int color) {
        MutableComponent base = tagRow != null ? tagRow.copy() : PlayerTeam.formatNameForTeam(team, name);
        return base.append(Component.literal(" [" + pingMs + " ms]")
                .withStyle(style -> style.withColor(color)));
    }
}
