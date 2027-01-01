package com.reazip.economycraft.aipricing;

import com.reazip.economycraft.EconomyManager;
import com.reazip.economycraft.aipricing.AiPriceStore.AiPriceOverride;
import com.reazip.economycraft.aipricing.AiPriceStore.AuditOutcome;
import com.reazip.economycraft.aipricing.MarketHistoryAggregator.ItemMarketStats;
import org.jetbrains.annotations.Nullable;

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

        List<String> notes = new ArrayList<>();
        boolean clamped = false;

        Long targetBuy = currentBuy > 0 ? currentBuy : null;
        if (proposal.newBuy() != null) {
            if (baseBuy <= 0) {
                return Evaluation.rejected("Item is not buyable in /shop (base buy price is 0).");
            }
            ClampResult r = clampPrice("buy", proposal.newBuy(), currentBuy, baseBuy, config);
            targetBuy = r.value();
            if (r.note() != null) {
                clamped = true;
                notes.add(r.note());
            }
        }

        Long targetSell = currentSell > 0 ? currentSell : null;
        if (proposal.newSell() != null) {
            if (baseSell <= 0) {
                return Evaluation.rejected("Item is not sellable in /sell (base sell price is 0).");
            }
            ClampResult r = clampPrice("sell", proposal.newSell(), currentSell, baseSell, config);
            targetSell = r.value();
            if (r.note() != null) {
                clamped = true;
                notes.add(r.note());
            }
        }

        // Anti-arbitrage invariant: sell <= floor(buy * (1 - min_buy_sell_spread)) when both exist.
        if (targetBuy != null && targetBuy > 0 && targetSell != null && targetSell > 0) {
            long maxAllowedSell = (long) Math.floor(targetBuy * (1.0 - config.minBuySellSpread()));
            if (maxAllowedSell < 1L) {
                return Evaluation.rejected("Buy price " + targetBuy + " is too low to keep sell >= 1 with spread "
                        + config.minBuySellSpread() + ".");
            }
            if (targetSell > maxAllowedSell) {
                notes.add("sell clamped from " + targetSell + " to " + maxAllowedSell
                        + " to enforce spread " + Math.round(config.minBuySellSpread() * 100) + "%");
                targetSell = maxAllowedSell;
                clamped = true;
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

    private static ClampResult clampPrice(String label, long requested, long current, long base, AiPricingConfig config) {
        long safeMinBase = Math.max(1L, (long) Math.floor(base * config.minMultiplierVsBase()));
        long safeMaxBase = Math.min(EconomyManager.ABSOLUTE_MAX_BALANCE,
                Math.max(safeMinBase, (long) Math.ceil(base * config.maxMultiplierVsBase())));

        long stepMin = Math.max(1L, (long) Math.floor(current * (1.0 - config.maxPercentChangePerRun())));
        long stepMax = Math.min(EconomyManager.ABSOLUTE_MAX_BALANCE,
                Math.max(stepMin, (long) Math.ceil(current * (1.0 + config.maxPercentChangePerRun()))));

        long minAllowed = Math.max(safeMinBase, stepMin);
        long maxAllowed = Math.min(safeMaxBase, stepMax);
        if (minAllowed > maxAllowed) {
            // Fall back to base bounds if step window drifted outside base bounds.
            minAllowed = safeMinBase;
            maxAllowed = safeMaxBase;
        }

        long clamped = Math.clamp(requested, minAllowed, maxAllowed);
        if (clamped != requested) {
            return new ClampResult(clamped, label + " clamped " + requested + " -> " + clamped
                    + " (bounds " + minAllowed + ".." + maxAllowed + ")");
        }
        return new ClampResult(clamped, null);
    }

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
