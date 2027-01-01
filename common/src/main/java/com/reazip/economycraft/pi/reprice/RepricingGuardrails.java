package com.reazip.economycraft.pi.reprice;

/**
 * Safety bounds enforced on every price change proposed by the Pi repricing agent.
 */
public final class RepricingGuardrails {
    private final double maxPercentChange;
    private final long minUnitPrice;
    private final long maxUnitPrice;
    private final int maxItemsPerRun;

    public RepricingGuardrails(double maxPercentChange, long minUnitPrice, long maxUnitPrice, int maxItemsPerRun) {
        this.maxPercentChange = maxPercentChange;
        this.minUnitPrice = minUnitPrice;
        this.maxUnitPrice = maxUnitPrice;
        this.maxItemsPerRun = maxItemsPerRun;
    }

    public static RepricingGuardrails fromConfig(PricingAgentConfig cfg) {
        return new RepricingGuardrails(
                cfg.maxPercentChange,
                cfg.minUnitPrice,
                cfg.maxUnitPrice,
                cfg.maxItemsPerRun
        );
    }

    public record ValidationResult(boolean allowed, long clampedBuy, long clampedSell, String reason) {
        public static ValidationResult allow(long buy, long sell, String note) {
            return new ValidationResult(true, buy, sell, note);
        }

        public static ValidationResult reject(String reason) {
            return new ValidationResult(false, 0L, 0L, reason);
        }
    }

    public ValidationResult validate(
            boolean dynamicPricingEnabled,
            long currentBuy,
            long currentSell,
            long proposedBuy,
            long proposedSell,
            int alreadyChangedCount
    ) {
        if (!dynamicPricingEnabled) {
            return ValidationResult.reject("Item or category is excluded from dynamic pricing");
        }
        if (alreadyChangedCount >= maxItemsPerRun) {
            return ValidationResult.reject("Reached max_items_per_run limit (" + maxItemsPerRun + ")");
        }
        if (proposedBuy < 0 || proposedSell < 0) {
            return ValidationResult.reject("Prices cannot be negative");
        }

        long buy = clampPrice(currentBuy, proposedBuy);
        long sell = clampPrice(currentSell, proposedSell);

        // Prevent infinite buy->sell arbitrage loops when both directions are enabled.
        if (buy > 0 && sell > buy) {
            sell = buy;
        }

        if (buy == currentBuy && sell == currentSell) {
            return ValidationResult.reject("No effective price change after clamping");
        }

        String note = (buy != proposedBuy || sell != proposedSell)
                ? "clamped to safety bounds"
                : "accepted";
        return ValidationResult.allow(buy, sell, note);
    }

    private long clampPrice(long current, long proposed) {
        if (proposed == 0L) {
            return 0L;
        }
        long bounded = Math.clamp(proposed, minUnitPrice, maxUnitPrice);
        if (current > 0L) {
            long minStep = Math.max(minUnitPrice, Math.round(current * (1.0 - maxPercentChange)));
            long maxStep = Math.min(maxUnitPrice, Math.max(minStep, Math.round(current * (1.0 + maxPercentChange))));
            bounded = Math.clamp(bounded, minStep, maxStep);
        }
        return bounded;
    }
}
