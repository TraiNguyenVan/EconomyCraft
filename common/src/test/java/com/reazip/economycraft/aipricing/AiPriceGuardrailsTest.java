package com.reazip.economycraft.aipricing;

import com.reazip.economycraft.aipricing.AiPriceStore.AiPriceOverride;
import com.reazip.economycraft.aipricing.AiPriceStore.AuditOutcome;
import com.reazip.economycraft.aipricing.MarketHistoryAggregator.ItemMarketStats;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AiPriceGuardrailsTest {

    private static AiPricingConfig liveConfig() {
        return new AiPricingConfig(
                true, false, 60, 24, 8, 2, 0.15, 0.5, 3.0, 2, 3, 0.10, 60,
                "", "", "", 0.2, "medium", "");
    }

    private static ItemMarketStats stats(int trades, int uniqueTraders) {
        return new ItemMarketStats("minecraft:diamond", trades, trades * 2L,
                1, 1, uniqueTraders, 120.0, 120.0, 100.0, 140.0, 10, 5, 1_000L, List.of());
    }

    @Test
    void rejectsSpreadEnforcementBelowSellBaseMinimum() {
        var current = new AiPriceOverride("minecraft:diamond", 60L, 54L, 1_000L, "prev");
        var eval = AiPriceGuardrails.evaluate(
                new AiPriceGuardrails.Proposal("minecraft:diamond", 51L, null, "drop"),
                100L, 100L, true, current, stats(6, 3), liveConfig(), 0, 10_000_000L);
        assertFalse(eval.accepted());
        assertEquals(AuditOutcome.REJECTED, eval.outcome());
        assertTrue(eval.note().contains("minimum"));
    }

    @Test
    void roundsPriceLimitsInwardForLowPricedItems() {
        // Current=1, max step=15%: exact upper is 1.15 -> floored to 1, so raising to 2 must be rejected.
        var eval = AiPriceGuardrails.evaluate(
                new AiPriceGuardrails.Proposal("minecraft:cobblestone", 2L, null, "raise"),
                1L, 0L, true, null, stats(6, 3), liveConfig(), 0, 10_000L);
        assertFalse(eval.accepted());
        assertEquals(AuditOutcome.REJECTED, eval.outcome());
    }

    @Test
    void rejectsIncompatibleBoundsInsteadOfDiscardingStepLimit() {
        AiPricingConfig tightened = new AiPricingConfig(
                true, false, 60, 24, 8, 2, 0.15, 0.5, 1.0, 2, 3, 0.10, 60,
                "", "", "", 0.2, "medium", "");
        var current = new AiPriceOverride("minecraft:diamond", 300L, null, 1_000L, "old");
        var eval = AiPriceGuardrails.evaluate(
                new AiPriceGuardrails.Proposal("minecraft:diamond", 50L, null, "drop"),
                100L, 0L, true, current, stats(6, 3), tightened, 0, 10_000_000L);
        assertFalse(eval.accepted());
        assertEquals(AuditOutcome.REJECTED, eval.outcome());
        assertTrue(eval.note().contains("Incompatible"));
    }

    @Test
    void exactIntegerParsingAndNonSaturatingRound2() {
        com.google.gson.JsonObject exact = new com.google.gson.JsonObject();
        exact.addProperty("new_buy", 9007199254740993L);
        assertEquals(9007199254740993L, AiPricingService.getExactNullableLong(exact, "new_buy"));

        com.google.gson.JsonObject frac = new com.google.gson.JsonObject();
        frac.addProperty("new_buy", 10.5);
        assertThrows(IllegalArgumentException.class, () -> AiPricingService.getExactNullableLong(frac, "new_buy"));

        assertEquals(1e18, AiPricingService.round2(1e18));
    }

    @Test
    void rejectsItemWithDynamicPricingDisabled() {
        var eval = AiPriceGuardrails.evaluate(
                new AiPriceGuardrails.Proposal("minecraft:diamond", 110L, null, "pinned"),
                100L, 50L, false, null, stats(5, 3), liveConfig(), 0, 10_000L);
        assertFalse(eval.accepted());
        assertEquals(AuditOutcome.REJECTED, eval.outcome());
        assertTrue(eval.note().contains("Dynamic pricing is disabled"));
    }

    @Test
    void rejectsWashTradingBelowMinUniqueTraders() {
        var eval = AiPriceGuardrails.evaluate(
                new AiPriceGuardrails.Proposal("minecraft:diamond", 110L, null, "spike"),
                100L, 50L, true, null, stats(5, 1), liveConfig(), 0, 10_000L);
        assertFalse(eval.accepted());
        assertEquals(AuditOutcome.REJECTED, eval.outcome());
        assertTrue(eval.note().contains("unique traders"));
    }

    @Test
    void rejectsInsufficientTradeCount() {
        var eval = AiPriceGuardrails.evaluate(
                new AiPriceGuardrails.Proposal("minecraft:diamond", 110L, null, "few"),
                100L, 50L, true, null, stats(2, 2), liveConfig(), 0, 10_000L);
        assertFalse(eval.accepted());
        assertEquals(AuditOutcome.REJECTED, eval.outcome());
    }

    @Test
    void rejectsItemOnCooldownAndWhenRunCapReached() {
        var recent = new AiPriceOverride("minecraft:diamond", 105L, 50L, 100_000L, "prev");
        var onCooldown = AiPriceGuardrails.evaluate(
                new AiPriceGuardrails.Proposal("minecraft:diamond", 110L, null, "soon"),
                100L, 50L, true, recent, stats(5, 3), liveConfig(), 0, 100_000L + 60_000L);
        assertFalse(onCooldown.accepted());
        assertTrue(onCooldown.note().contains("cooldown"));

        var capped = AiPriceGuardrails.evaluate(
                new AiPriceGuardrails.Proposal("minecraft:diamond", 110L, null, "cap"),
                100L, 50L, true, null, stats(5, 3), liveConfig(), 2, 100_000L);
        assertFalse(capped.accepted());
        assertTrue(capped.note().contains("limit"));
    }

    @Test
    void clampsPercentStepAndEnforcesSellSpread() {
        var eval = AiPriceGuardrails.evaluate(
                new AiPriceGuardrails.Proposal("minecraft:diamond", 200L, 115L, "high demand"),
                100L, 100L, true, null, stats(6, 3), liveConfig(), 0, 10_000L);
        assertTrue(eval.accepted());
        assertEquals(AuditOutcome.CLAMPED_AND_APPLIED, eval.outcome());
        // 100 * 1.15 = 115 max buy step; max sell = floor(115 * 0.90) = 103
        assertEquals(115L, eval.newBuy());
        assertEquals(103L, eval.newSell());
    }

    @Test
    void dryRunReturnsDryRunOutcome() {
        AiPricingConfig dry = AiPricingConfig.createDefault();
        var eval = AiPriceGuardrails.evaluate(
                new AiPriceGuardrails.Proposal("minecraft:diamond", 110L, null, "test"),
                100L, 50L, true, null, stats(5, 3), dry, 0, 10_000L);
        assertTrue(eval.accepted());
        assertEquals(AuditOutcome.DRY_RUN, eval.outcome());
        assertEquals(110L, eval.newBuy());
    }
}
