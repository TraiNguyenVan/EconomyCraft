package com.reazip.economycraft.config;

import com.reazip.economycraft.ping.PingTier;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class PingConfigClampTest {

    @Test
    void defaultsMatchThePortedBehaviour() {
        PingSection ping = new PingSection();

        assertEquals(true, ping.enabled);
        assertEquals(20, ping.refreshTicks);
        assertEquals(true, ping.accurateSampling);
        assertEquals(50, ping.thresholds.excellentMaxMs);
        assertEquals(100, ping.thresholds.goodMaxMs);
        assertEquals(200, ping.thresholds.fairMaxMs);
        assertEquals(300, ping.thresholds.poorMaxMs);
        assertEquals(0x55FF55, ping.colors.excellent);
        assertEquals(0xFFFF55, ping.colors.good);
        assertEquals(0xFFAA00, ping.colors.fair);
        assertEquals(0xFF5555, ping.colors.poor);
        assertEquals(0xAA0000, ping.colors.terrible);
    }

    @Test
    void defaultTierBoundariesAndColors() {
        PingSection ping = new PingSection();

        assertEquals(PingTier.EXCELLENT, ping.tierFor(50));
        assertEquals(PingTier.GOOD, ping.tierFor(51));
        assertEquals(PingTier.GOOD, ping.tierFor(100));
        assertEquals(PingTier.FAIR, ping.tierFor(101));
        assertEquals(PingTier.FAIR, ping.tierFor(200));
        assertEquals(PingTier.POOR, ping.tierFor(201));
        assertEquals(PingTier.POOR, ping.tierFor(300));
        assertEquals(PingTier.TERRIBLE, ping.tierFor(301));
        assertEquals(0xFFFF55, ping.colorFor(75));
        assertEquals(0xAA0000, ping.colorFor(9999));
    }

    @Test
    void refreshTicksAreClamped() {
        PingSection low = new PingSection();
        low.refreshTicks = 0;
        low.clamp();
        assertEquals(PingSection.MIN_REFRESH_TICKS, low.refreshTicks);

        PingSection high = new PingSection();
        high.refreshTicks = 10_000;
        high.clamp();
        assertEquals(PingSection.MAX_REFRESH_TICKS, high.refreshTicks);
    }

    @Test
    void negativeThresholdsAreClampedAndOrderIsRepaired() {
        PingSection ping = new PingSection();
        ping.thresholds.excellentMaxMs = -5;
        ping.thresholds.goodMaxMs = 40;
        ping.thresholds.fairMaxMs = 10;
        ping.thresholds.poorMaxMs = 200;

        ping.clamp();

        assertEquals(0, ping.thresholds.excellentMaxMs);
        assertEquals(40, ping.thresholds.goodMaxMs);
        assertEquals(40, ping.thresholds.fairMaxMs, "fair is raised to the good bound");
        assertEquals(200, ping.thresholds.poorMaxMs);
    }

    @Test
    void colorsAreClampedTo24BitRgb() {
        PingSection ping = new PingSection();
        ping.colors.excellent = -1;
        ping.colors.good = 0x1234567;
        ping.colors.fair = 0xFFFFFF;

        ping.clamp();

        assertEquals(0, ping.colors.excellent);
        assertEquals(ConfigClamp.MAX_COLOR, ping.colors.good);
        assertEquals(0xFFFFFF, ping.colors.fair);
    }

    @Test
    void nullSectionsAreRebuilt() {
        PingSection ping = new PingSection();
        ping.thresholds = null;
        ping.colors = null;

        ping.clamp();

        assertNotNull(ping.thresholds);
        assertNotNull(ping.colors);
        assertEquals(PingSection.DEFAULT_POOR_MAX_MS, ping.thresholds.poorMaxMs);
        assertEquals(PingSection.DEFAULT_TERRIBLE_COLOR, ping.colors.terrible);
    }
}
