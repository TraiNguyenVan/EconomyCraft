package com.reazip.economycraft.ping;

import com.reazip.economycraft.EconomyConfig;
import com.reazip.economycraft.faction.FactionId;
import com.reazip.economycraft.profession.ProfessionId;
import com.reazip.economycraft.profession.ProfessionLevel;
import com.reazip.economycraft.tag.TagDisplayService;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PingTabTest {

    private static final long MS = 1_000_000L;
    private static final UUID PLAYER = UUID.nameUUIDFromBytes("ping-tab-test".getBytes());

    private static final class FakeSource implements TagDisplayService.TagSource {
        private FactionId faction;

        @Override
        public FactionId factionOf(UUID player) {
            return faction;
        }

        @Override
        public ProfessionId professionOf(UUID player) {
            return null;
        }

        @Override
        public ProfessionLevel levelOf(UUID player) {
            return ProfessionLevel.APPRENTICE;
        }
    }

    @TempDir
    Path world;

    private FakeSource source;
    private PingDisplayService service;

    @BeforeEach
    void setUp() {
        MinecraftServer server = mock(MinecraftServer.class);
        when(server.isDedicatedServer()).thenReturn(false);
        when(server.getWorldPath(LevelResource.ROOT)).thenReturn(world);
        EconomyConfig.load(server);

        source = new FakeSource();
        service = new PingDisplayService(new TagDisplayService(source));
    }

    private ServerPlayer player(int vanillaLatency) {
        ServerPlayer player = mock(ServerPlayer.class);
        ServerGamePacketListenerImpl connection = mock(ServerGamePacketListenerImpl.class);
        when(player.getUUID()).thenReturn(PLAYER);
        when(player.getName()).thenReturn(Component.literal("Steve"));
        when(player.getTeam()).thenReturn(null);
        player.connection = connection;
        when(connection.latency()).thenReturn(vanillaLatency);
        return player;
    }

    @Test
    void untaggedPlayerGetsPingSuffixWithVanillaFallback() {
        source.faction = null;

        Component row = service.tabDisplayName(player(77));

        assertEquals("Steve [77 ms]", row.getString());
        assertEquals(0xFFFF55, lastSiblingColor(row));
    }

    @Test
    void pingSuffixIsAppendedAfterTagRow() {
        source.faction = FactionId.COMMUNISM;
        Component tagRow = new TagDisplayService(source).tabDisplayName(player(0));

        Component row = service.tabDisplayName(player(35));

        assertEquals(tagRow.getString() + " [35 ms]", row.getString());
        assertEquals(0x55FF55, lastSiblingColor(row));
    }

    @Test
    void disabledPingLeavesTagRowUntouched() {
        EconomyConfig.get().ping.enabled = false;
        source.faction = null;
        assertNull(service.tabDisplayName(player(20)), "untagged players stay vanilla when ping is off");

        source.faction = FactionId.COMMUNISM;
        TagDisplayService tags = new TagDisplayService(source);
        PingDisplayService disabledService = new PingDisplayService(tags);
        Component tagRow = tags.tabDisplayName(player(0));
        assertEquals(tagRow.getString(), disabledService.tabDisplayName(player(20)).getString());
    }

    @Test
    void composePreservesTeamFormattingWhenThereIsNoTagRow() {
        PlayerTeam team = new PlayerTeam(new Scoreboard(), "test");
        team.setPlayerPrefix(Component.literal("[VIP] "));
        team.setPlayerSuffix(Component.literal("!"));

        Component row = PingDisplayService.compose(null, Component.literal("Steve"), team, 42, 0x55FF55);

        assertTrue(row.getString().endsWith(" [42 ms]"));
        assertTrue(row.getString().startsWith("[VIP] Steve"));
        assertEquals(0x55FF55, lastSiblingColor(row));
    }

    private static int lastSiblingColor(Component row) {
        return row.getSiblings().getLast().getStyle().getColor().getValue();
    }

    @Test
    void windowAveragesRecentSamplesAndExpiresWhenStale() {
        PingSampler.Window window = new PingSampler.Window();
        long now = 0;
        for (int rtt : new int[]{10, 20, 10}) {
            int id = window.send(now);
            window.receive(id, now + rtt * MS);
            now += 1000 * MS;
        }

        assertEquals(13, window.recentAvgMs(now).intValue());

        window.send(now);
        window.send(now + 6000 * MS);
        assertEquals(13, window.recentAvgMs(now + 6000 * MS).intValue(), "lost samples are skipped");
        assertNull(window.recentAvgMs(now + 60_000 * MS), "no fresh sample after the expiry window");
    }

    @Test
    void taggedIdsAreRecognisedAndNonTaggedRepliesAreIgnored() {
        PingSampler.Window window = new PingSampler.Window();
        int id = window.send(0);
        assertEquals(PingSampler.ID_TAG, id & PingSampler.ID_TAG_MASK);

        window.receive(1234, 10 * MS);
        assertNull(window.recentAvgMs(10 * MS), "an unrelated pong does not complete our ping");

        window.receive(id, 10 * MS);
        assertEquals(10, window.recentAvgMs(10 * MS).intValue());
    }
}
