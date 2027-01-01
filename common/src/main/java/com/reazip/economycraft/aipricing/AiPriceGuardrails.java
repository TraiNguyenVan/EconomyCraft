package com.reazip.economycraft.aipricing;

import com.reazip.economycraft.EconomyManager;
import com.reazip.economycraft.aipricing.AiPriceStore.AiPriceOverride;
import com.reazip.economycraft.aipricing.AiPriceStore.AuditOutcome;
import com.reazip.economycraft.aipricing.MarketHistoryAggregator.ItemMarketStats;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure, deterministic anti-manipulation guardrails applied to every AI price proposal.
 */
public final class AiPriceGuardrails {
    private AiPriceGuardrails() {}

    public static Evaluation evaluate(
            Proposal proposal,
            long baseBuy,
            long baseSell,
            boolean dynamicPriceEnabled,
            @Nullable AiPriceOverride existing,
            @Nullable ItemMarketStats stats,
            AiPricingConfig config,
            int acceptedChangesSoFar,
            long nowMs
    ) {
        if (!dynamicPriceEnabled) {
            return Evaluation.rejected("Dynamic pricing is disabled for this item/category.");
        }
        if (acceptedChangesSoFar >= config.maxChangesPerRun()) {
            return Evaluation.rejected("Run change limit reached (" + config.maxChangesPerRun() + ").");
        }
        if (baseBuy <= 0 && baseSell <= 0) {
            return Evaluation.rejected("Item has no configured base price in prices.json.");
        }
        if (stats == null || stats.p2pTradeCount() < config.minTradeCount()) {
            int count = stats == null ? 0 : stats.p2pTradeCount();
            return Evaluation.rejected("Insufficient P2P trades (" + count + " < min " + config.minTradeCount() + ").");
        }
        if (stats.uniqueTraders() < config.minUniqueTraders()) {
            return Evaluation.rejected("Insufficient unique traders (" + stats.uniqueTraders()
                    + " < min " + config.minUniqueTraders() + ") — wash-trading guard.");
        }
        long cooldownMs = config.itemCooldownMinutes() * 60L * 1000L;
        if (existing != null && cooldownMs > 0 && (nowMs - existing.updatedAt()) < cooldownMs) {
            long remainingSec = Math.max(1L, (cooldownMs - (nowMs - existing.updatedAt())) / 1000L);
            return Evaluation.rejected("Item is on cooldown (" + remainingSec + "s remaining).");
        }
        if (proposal.newBuy() == null && proposal.newSell() == null) {
            return Evaluation.rejected("Proposal must specify at least one of new_buy or new_sell.");
        }

        long currentBuy = existing != null && existing.buyPrice() != null ? existing.buyPrice() : baseBuy;
        long currentSell = existing != null && existing.sellPrice() != null ? existing.sellPrice() : baseSell;

        Bounds buyBounds = null;
        if (baseBuy > 0) {
            buyBounds = computeBounds("buy", currentBuy, baseBuy, config);
            if (buyBounds.error() != null) {
                return Evaluation.rejected(buyBounds.error());
            }
        }
        Bounds sellBounds = null;
        if (baseSell > 0) {
            sellBounds = computeBounds("sell", currentSell, baseSell, config);
            if (sellBounds.error() != null) {
                return Evaluation.rejected(sellBounds.error());
            }
        }

        List<String> notes = new ArrayList<>();
        boolean clamped = false;

        Long targetBuy = currentBuy > 0 ? currentBuy : null;
        if (proposal.newBuy() != null) {
            if (buyBounds == null) {
                return Evaluation.rejected("Item is not buyable in /shop (base buy price is 0).");
            }
            ClampResult r = clampToBounds("buy", proposal.newBuy(), buyBounds);
            targetBuy = r.value();
            if (r.note() != null) {
                clamped = true;
                notes.add(r.note());
            }
        }

        Long targetSell = currentSell > 0 ? currentSell : null;
        if (proposal.newSell() != null) {
            if (sellBounds == null) {
                return Evaluation.rejected("Item is not sellable in /sell (base sell price is 0).");
            }
            ClampResult r = clampToBounds("sell", proposal.newSell(), sellBounds);
            targetSell = r.value();
            if (r.note() != null) {
                clamped = true;
                notes.add(r.note());
            }
        }

        // Joint anti-arbitrage and bounds invariant:
        // sell <= floor(buy * (1 - min_buy_sell_spread)) while both stay within their valid bounds.
        if (targetBuy != null && targetBuy > 0 && targetSell != null && targetSell > 0 && sellBounds != null && buyBounds != null) {
            long maxAllowedSell = maxSellForBuy(targetBuy, config.minBuySellSpread());
            if (maxAllowedSell < 1L) {
                return Evaluation.rejected("Buy price " + targetBuy + " is too low to keep sell >= 1 with spread "
                        + config.minBuySellSpread() + ".");
            }
            if (targetSell > maxAllowedSell) {
                if (maxAllowedSell < sellBounds.minAllowed()) {
                    return Evaluation.rejected("Proposed pair (buy=" + targetBuy + ", sell=" + targetSell
                            + ") cannot satisfy spread " + Math.round(config.minBuySellSpread() * 100)
                            + "% without lowering sell below its allowed minimum (" + sellBounds.minAllowed() + ").");
                }
                notes.add("sell clamped from " + targetSell + " to " + maxAllowedSell
                        + " to enforce spread " + Math.round(config.minBuySellSpread() * 100) + "%");
                targetSell = maxAllowedSell;
                clamped = true;
            }
            // Final joint check: both values must satisfy their base bounds and spread.
            if (targetBuy < buyBounds.baseMin() || targetBuy > buyBounds.baseMax()
                    || targetSell < sellBounds.baseMin() || targetSell > sellBounds.baseMax()
                    || targetSell > maxSellForBuy(targetBuy, config.minBuySellSpread())) {
                return Evaluation.rejected("Final pair (buy=" + targetBuy + ", sell=" + targetSell
                        + ") violates base bounds or spread constraints.");
            }
        }

        boolean buyChanged = targetBuy != null && targetBuy != currentBuy;
        boolean sellChanged = targetSell != null && targetSell != currentSell;
        if (!buyChanged && !sellChanged) {
            return Evaluation.rejected("No effective price change after guardrails.");
        }

        Long finalOverrideBuy = baseBuy > 0 ? targetBuy : null;
        Long finalOverrideSell = baseSell > 0 ? targetSell : null;
        AuditOutcome outcome = config.dryRun()
                ? AuditOutcome.DRY_RUN
                : (clamped ? AuditOutcome.CLAMPED_AND_APPLIED : AuditOutcome.APPLIED);

        return new Evaluation(
                true,
                outcome,
                currentBuy > 0 ? currentBuy : null,
                finalOverrideBuy,
                currentSell > 0 ? currentSell : null,
                finalOverrideSell,
                notes.isEmpty() ? null : String.join("; ", notes)
        );
    }

    private static Bounds computeBounds(String label, long current, long base, AiPricingConfig config) {
        BigDecimal bdBase = BigDecimal.valueOf(base);
        BigDecimal bdCurrent = BigDecimal.valueOf(current);
        BigDecimal bdMaxBalance = BigDecimal.valueOf(EconomyManager.ABSOLUTE_MAX_BALANCE);
        BigDecimal bdStep = BigDecimal.valueOf(config.maxPercentChangePerRun());

        // Round all lower bounds UP (CEILING) and upper bounds DOWN (FLOOR) so limits never widen outward.
        long baseMin = Math.max(1L, ceilLong(bdBase.multiply(BigDecimal.valueOf(config.minMultiplierVsBase()))));
        long baseMax = floorLong(bdBase.multiply(BigDecimal.valueOf(config.maxMultiplierVsBase())).min(bdMaxBalance));
        long stepMin = Math.max(1L, ceilLong(bdCurrent.multiply(BigDecimal.ONE.subtract(bdStep))));
        long stepMax = floorLong(bdCurrent.multiply(BigDecimal.ONE.add(bdStep)).min(bdMaxBalance));

        long minAllowed = Math.max(baseMin, stepMin);
        long maxAllowed = Math.min(baseMax, stepMax);
        if (minAllowed > maxAllowed) {
            return new Bounds(baseMin, baseMax, minAllowed, maxAllowed,
                    "Incompatible " + label + " bounds (current=" + current + ", base_bounds=" + baseMin + ".." + baseMax
                            + ", step_bounds=" + stepMin + ".." + stepMax
                            + "). Run /eco aiprice reset for this item to reconcile overrides.");
        }
        return new Bounds(baseMin, baseMax, minAllowed, maxAllowed, null);
    }

    private static ClampResult clampToBounds(String label, long requested, Bounds bounds) {
        long clamped = Math.clamp(requested, bounds.minAllowed(), bounds.maxAllowed());
        if (clamped != requested) {
            return new ClampResult(clamped, label + " clamped " + requested + " -> " + clamped
                    + " (bounds " + bounds.minAllowed() + ".." + bounds.maxAllowed() + ")");
        }
        return new ClampResult(clamped, null);
    }

    private static long maxSellForBuy(long buy, double minBuySellSpread) {
        BigDecimal factor = BigDecimal.ONE.subtract(BigDecimal.valueOf(minBuySellSpread));
        return floorLong(BigDecimal.valueOf(buy).multiply(factor));
    }

    private static long ceilLong(BigDecimal value) {
        BigDecimal rounded = value.setScale(0, RoundingMode.CEILING);
        if (rounded.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0) return Long.MAX_VALUE;
        if (rounded.compareTo(BigDecimal.valueOf(Long.MIN_VALUE)) < 0) return Long.MIN_VALUE;
        return rounded.longValueExact();
    }

    private static long floorLong(BigDecimal value) {
        BigDecimal rounded = value.setScale(0, RoundingMode.FLOOR);
        if (rounded.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0) return Long.MAX_VALUE;
        if (rounded.compareTo(BigDecimal.valueOf(Long.MIN_VALUE)) < 0) return Long.MIN_VALUE;
        return rounded.longValueExact();
    }

    private record Bounds(long baseMin, long baseMax, long minAllowed, long maxAllowed, @Nullable String error) {}

    private record ClampResult(long value, @Nullable String note) {}

    public record Proposal(
            String marketKey,
            @Nullable Long newBuy,
            @Nullable Long newSell,
            @Nullable String reason
    ) {}

    public record Evaluation(
            boolean accepted,
            AuditOutcome outcome,
            @Nullable Long oldBuy,
            @Nullable Long newBuy,
            @Nullable Long oldSell,
            @Nullable Long newSell,
            @Nullable String note
    ) {
        static Evaluation rejected(String reason) {
            return new Evaluation(false, AuditOutcome.REJECTED, null, null, null, null, reason);
        }
    }
}
