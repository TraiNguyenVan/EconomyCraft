package com.reazip.economycraft.ping;

import com.reazip.economycraft.EconomyConfig;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Measures each online player's round-trip latency with tagged ping/pong packets.
 *
 * <p>A ping packet's integer id is otherwise unused by vanilla for anything the server reads back, so a
 * high-byte tag separates our replies from pongs sent for other mods or vanilla. The sampler keeps a
 * rolling window of outcomes and prefers the average of the most recent received samples; when no fresh
 * sample exists, callers fall back to the connection's vanilla latency.
 *
 * <p>Sampling runs on the server thread, while pongs arrive on the network thread, so each player's window
 * synchronises its own state and the window map is concurrent.
 */
public final class PingSampler {
    static final int SAMPLE_INTERVAL_TICKS = 20;
    static final int WINDOW = 30;
    static final int RECENT = 5;
    static final long LOSS_AFTER_NANOS = 5_000_000_000L;
    static final long FRESH_NANOS = 10_000_000_000L;
    static final int LOST = -1;

    // Tagged id range so pongs sent for other mods or vanilla are ignored.
    static final int ID_TAG = 0x50500000;
    static final int ID_TAG_MASK = 0xFFFF0000;

    /** One player's rolling latency window. Methods take the clock so tests can drive it deterministically. */
    static final class Window {
        private final long[] outcomes = new long[WINDOW];
        private final Map<Integer, Long> pending = new HashMap<>();
        private int count;
        private int next;
        private int seq;
        private long lastReceivedAt;

        synchronized int send(long now) {
            for (Iterator<Map.Entry<Integer, Long>> it = pending.entrySet().iterator(); it.hasNext(); ) {
                if (now - it.next().getValue() > LOSS_AFTER_NANOS) {
                    it.remove();
                    add(LOST);
                }
            }
            int id = ID_TAG | (seq++ & 0xFFFF);
            pending.put(id, now);
            return id;
        }

        synchronized void receive(int id, long now) {
            Long sentAt = pending.remove(id);
            if (sentAt != null) {
                add(now - sentAt);
                lastReceivedAt = now;
            }
        }

        private void add(long outcome) {
            outcomes[next] = outcome;
            next = (next + 1) % WINDOW;
            count = Math.min(count + 1, WINDOW);
        }

        synchronized Integer recentAvgMs(long now) {
            if (count == 0 || now - lastReceivedAt > FRESH_NANOS) {
                return null;
            }
            long sum = 0;
            int taken = 0;
            for (int i = 1; i <= count && taken < RECENT; i++) {
                long value = outcomes[(next - i + WINDOW) % WINDOW];
                if (value != LOST) {
                    sum += value;
                    taken++;
                }
            }
            return taken == 0 ? null : toMs(sum / (double) taken);
        }
    }

    private static final Map<UUID, Window> WINDOWS = new ConcurrentHashMap<>();

    private PingSampler() {
    }

    private static int toMs(double nanos) {
        return (int) Math.round(nanos / 1_000_000.0);
    }

    /** Sends one tagged ping to every online player when sampling is due. */
    public static void onTick(MinecraftServer server) {
        var ping = EconomyConfig.get().ping;
        if (ping == null || !ping.enabled || !ping.accurateSampling) return;
        if (server.getTickCount() % SAMPLE_INTERVAL_TICKS != 0) return;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            Window window = WINDOWS.computeIfAbsent(player.getUUID(), id -> new Window());
            player.connection.send(new ClientboundPingPacket(window.send(System.nanoTime())));
        }
    }

    /** Records a pong reply; replies outside our tagged id range are ignored. */
    public static void onPong(UUID player, int id, long now) {
        if ((id & ID_TAG_MASK) != ID_TAG) return;
        Window window = WINDOWS.get(player);
        if (window != null) {
            window.receive(id, now);
        }
    }

    public static void remove(UUID player) {
        WINDOWS.remove(player);
    }

    public static void clear() {
        WINDOWS.clear();
    }

    /** The recent sampled average in milliseconds, or {@code null} when there is no fresh sample. */
    public static Integer currentMs(UUID player) {
        Window window = WINDOWS.get(player);
        return window == null ? null : window.recentAvgMs(System.nanoTime());
    }

    /** The player's displayed ping: the fresh sampled average, or vanilla's connection latency. */
    public static int currentPing(ServerPlayer player) {
        Integer sampled = currentMs(player.getUUID());
        return sampled != null ? sampled : player.connection.latency();
    }
}
