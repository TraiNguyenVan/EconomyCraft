package com.reazip.economycraft.config;

import com.google.gson.annotations.SerializedName;
import com.mojang.logging.LogUtils;
import com.reazip.economycraft.ping.PingTier;
import org.slf4j.Logger;

/** Configuration for the tab-list ping suffix. */
public class PingSection {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final int DEFAULT_REFRESH_TICKS = 20;
    public static final int MIN_REFRESH_TICKS = 1;
    public static final int MAX_REFRESH_TICKS = 1200;
    public static final int DEFAULT_EXCELLENT_MAX_MS = 50;
    public static final int DEFAULT_GOOD_MAX_MS = 100;
    public static final int DEFAULT_FAIR_MAX_MS = 200;
    public static final int DEFAULT_POOR_MAX_MS = 300;
    public static final int DEFAULT_EXCELLENT_COLOR = 0x55FF55;
    public static final int DEFAULT_GOOD_COLOR = 0xFFFF55;
    public static final int DEFAULT_FAIR_COLOR = 0xFFAA00;
    public static final int DEFAULT_POOR_COLOR = 0xFF5555;
    public static final int DEFAULT_TERRIBLE_COLOR = 0xAA0000;

    @SerializedName("enabled")
    public boolean enabled = true;

    @SerializedName("refresh_ticks")
    public int refreshTicks = DEFAULT_REFRESH_TICKS;

    @SerializedName("accurate_sampling")
    public boolean accurateSampling = true;

    @SerializedName("thresholds")
    public Thresholds thresholds = new Thresholds();

    @SerializedName("colors")
    public Colors colors = new Colors();

    public static class Thresholds {
        @SerializedName("excellent_max_ms")
        public int excellentMaxMs = DEFAULT_EXCELLENT_MAX_MS;

        @SerializedName("good_max_ms")
        public int goodMaxMs = DEFAULT_GOOD_MAX_MS;

        @SerializedName("fair_max_ms")
        public int fairMaxMs = DEFAULT_FAIR_MAX_MS;

        @SerializedName("poor_max_ms")
        public int poorMaxMs = DEFAULT_POOR_MAX_MS;
    }

    public static class Colors {
        @SerializedName("excellent")
        public int excellent = DEFAULT_EXCELLENT_COLOR;

        @SerializedName("good")
        public int good = DEFAULT_GOOD_COLOR;

        @SerializedName("fair")
        public int fair = DEFAULT_FAIR_COLOR;

        @SerializedName("poor")
        public int poor = DEFAULT_POOR_COLOR;

        @SerializedName("terrible")
        public int terrible = DEFAULT_TERRIBLE_COLOR;
    }

    /**
     * The tier for a measured latency in milliseconds. The ranges are ordered cutoffs: anything above
     * {@code poor_max_ms} is terrible.
     */
    public PingTier tierFor(int pingMs) {
        Thresholds t = thresholds;
        if (pingMs <= t.excellentMaxMs) return PingTier.EXCELLENT;
        if (pingMs <= t.goodMaxMs) return PingTier.GOOD;
        if (pingMs <= t.fairMaxMs) return PingTier.FAIR;
        if (pingMs <= t.poorMaxMs) return PingTier.POOR;
        return PingTier.TERRIBLE;
    }

    public int colorFor(int pingMs) {
        return colorOf(tierFor(pingMs));
    }

    public int colorOf(PingTier tier) {
        Colors c = colors;
        return switch (tier) {
            case EXCELLENT -> c.excellent;
            case GOOD -> c.good;
            case FAIR -> c.fair;
            case POOR -> c.poor;
            case TERRIBLE -> c.terrible;
        };
    }

    public void clamp() {
        if (thresholds == null) thresholds = new Thresholds();
        if (colors == null) colors = new Colors();

        if (refreshTicks < MIN_REFRESH_TICKS || refreshTicks > MAX_REFRESH_TICKS) {
            int old = refreshTicks;
            refreshTicks = Math.clamp(refreshTicks, MIN_REFRESH_TICKS, MAX_REFRESH_TICKS);
            LOGGER.warn("[EconomyCraft] ping.refresh_ticks ({}) outside {}-{} range; clamping to {}.",
                    old, MIN_REFRESH_TICKS, MAX_REFRESH_TICKS, refreshTicks);
        }

        thresholds.excellentMaxMs = ConfigClamp.nonNegative(
                "ping.thresholds.excellent_max_ms", thresholds.excellentMaxMs);
        thresholds.goodMaxMs = ConfigClamp.nonNegative(
                "ping.thresholds.good_max_ms", thresholds.goodMaxMs);
        thresholds.fairMaxMs = ConfigClamp.nonNegative(
                "ping.thresholds.fair_max_ms", thresholds.fairMaxMs);
        thresholds.poorMaxMs = ConfigClamp.nonNegative(
                "ping.thresholds.poor_max_ms", thresholds.poorMaxMs);

        if (thresholds.goodMaxMs < thresholds.excellentMaxMs) {
            LOGGER.warn("[EconomyCraft] ping.thresholds.good_max_ms ({}) is below excellent_max_ms ({}); raising it to {}.",
                    thresholds.goodMaxMs, thresholds.excellentMaxMs, thresholds.excellentMaxMs);
            thresholds.goodMaxMs = thresholds.excellentMaxMs;
        }
        if (thresholds.fairMaxMs < thresholds.goodMaxMs) {
            LOGGER.warn("[EconomyCraft] ping.thresholds.fair_max_ms ({}) is below good_max_ms ({}); raising it to {}.",
                    thresholds.fairMaxMs, thresholds.goodMaxMs, thresholds.goodMaxMs);
            thresholds.fairMaxMs = thresholds.goodMaxMs;
        }
        if (thresholds.poorMaxMs < thresholds.fairMaxMs) {
            LOGGER.warn("[EconomyCraft] ping.thresholds.poor_max_ms ({}) is below fair_max_ms ({}); raising it to {}.",
                    thresholds.poorMaxMs, thresholds.fairMaxMs, thresholds.fairMaxMs);
            thresholds.poorMaxMs = thresholds.fairMaxMs;
        }

        colors.excellent = ConfigClamp.color("ping.colors.excellent", colors.excellent);
        colors.good = ConfigClamp.color("ping.colors.good", colors.good);
        colors.fair = ConfigClamp.color("ping.colors.fair", colors.fair);
        colors.poor = ConfigClamp.color("ping.colors.poor", colors.poor);
        colors.terrible = ConfigClamp.color("ping.colors.terrible", colors.terrible);
    }
}
