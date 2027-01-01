package com.reazip.economycraft.aipricing;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.reazip.economycraft.gossip.GossipConfig;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AiPricingConfigTest {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    @Test
    void defaultsAreSafeAndOptIn() {
        AiPricingConfig cfg = AiPricingConfig.createDefault();
        assertFalse(cfg.enabled());
        assertTrue(cfg.dryRun());
        assertEquals(60, cfg.intervalMinutes());
        assertEquals(24, cfg.lookbackHours());
        assertEquals(8, cfg.maxSteps());
        assertEquals(15, cfg.maxChangesPerRun());
        assertEquals(0.15, cfg.maxPercentChangePerRun(), 1e-6);
        assertEquals(0.50, cfg.minMultiplierVsBase(), 1e-6);
        assertEquals(3.00, cfg.maxMultiplierVsBase(), 1e-6);
        assertEquals(2, cfg.minUniqueTraders());
        assertEquals(3, cfg.minTradeCount());
        assertEquals(0.10, cfg.minBuySellSpread(), 1e-6);
        assertEquals(60, cfg.itemCooldownMinutes());
    }

    @Test
    void partialJsonPopulatesDefaultsAndClampsOutOfRangeValues() {
        String json = """
                {
                  "enabled": true,
                  "interval_minutes": 1,
                  "max_steps": 999,
                  "max_percent_change_per_run": 0.99,
                  "min_multiplier_vs_base": 0.01,
                  "max_multiplier_vs_base": 99.0,
                  "min_unique_traders": 0,
                  "min_buy_sell_spread": 0.99,
                  "temperature": 5.0
                }
                """;
        AiPricingConfig cfg = GSON.fromJson(json, AiPricingConfig.class);
        assertTrue(cfg.enabled());
        assertTrue(cfg.dryRun());
        assertEquals(AiPricingConfig.MIN_INTERVAL_MINUTES, cfg.intervalMinutes());
        assertEquals(AiPricingConfig.MAX_MAX_STEPS, cfg.maxSteps());
        assertEquals(AiPricingConfig.MAX_PERCENT_CHANGE, cfg.maxPercentChangePerRun(), 1e-6);
        assertEquals(AiPricingConfig.MIN_MIN_MULTIPLIER, cfg.minMultiplierVsBase(), 1e-6);
        assertEquals(AiPricingConfig.MAX_MAX_MULTIPLIER, cfg.maxMultiplierVsBase(), 1e-6);
        assertEquals(AiPricingConfig.MIN_UNIQUE_TRADERS, cfg.minUniqueTraders());
        assertEquals(AiPricingConfig.MAX_SPREAD, cfg.minBuySellSpread(), 1e-6);
        assertEquals(AiPricingConfig.MAX_TEMPERATURE, cfg.temperature(), 1e-6);
    }

    @Test
    void inheritsEndpointFromGossipAndAllowsOverrides() {
        GossipConfig gossip = new GossipConfig(
                true, "gossip-key", "gemini-3.8-flash", 3, true, 0.85, 0.5,
                GossipConfig.DEFAULT_DIALOGUE_SYSTEM_INSTRUCTION,
                "https://generativelanguage.googleapis.com");

        AiPricingConfig inheriting = AiPricingConfig.createDefault();
        var ep1 = inheriting.resolveEndpoint(gossip, Map.<String, String>of()::get);
        assertEquals("https://generativelanguage.googleapis.com", ep1.baseUrl());
        assertEquals("gossip-key", ep1.apiKey());
        assertEquals("gemini-3.8-flash", ep1.model());
        assertFalse(ep1.openAiCompatible());
        assertTrue(ep1.hasCredentials());

        AiPricingConfig overriding = new AiPricingConfig(
                true, false, 60, 24, 8, 15, 0.15, 0.5, 3.0, 2, 3, 0.1, 60,
                "https://api.openai.com/v1/", "pricing-key", "gpt-4o-mini", 0.1, "high", "");
        var ep2 = overriding.resolveEndpoint(gossip, Map.<String, String>of()::get);
        assertEquals("https://api.openai.com/v1", ep2.baseUrl());
        assertEquals("pricing-key", ep2.apiKey());
        assertEquals("gpt-4o-mini", ep2.model());
        assertTrue(ep2.openAiCompatible());
    }
}
