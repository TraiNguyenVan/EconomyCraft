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
                "", "", "", 0.2, "");
    }

    private static ItemMarketStats stats(int trades, int uniqueTraders) {
        return new ItemMarketStats("minecraft:diamond", trades, trades * 2L,
                1, 1, uniqueTraders, 120.0, 120.0, 100.0, 140.0, 10, 5, 1_000L, List.of());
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
