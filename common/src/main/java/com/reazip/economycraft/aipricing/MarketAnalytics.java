package com.reazip.economycraft.aipricing;

import com.reazip.economycraft.aipricing.AiPriceGuardrails.Bounds;
import com.reazip.economycraft.aipricing.AiPriceStore.AiPriceOverride;
import com.reazip.economycraft.aipricing.MarketHistoryAggregator.AnonymizedTrade;
import com.reazip.economycraft.aipricing.MarketHistoryAggregator.ItemMarketStats;
import com.reazip.economycraft.aipricing.MarketHistoryAggregator.MarketSnapshot;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Deterministic, read-only market analytics templates computed in memory over the full
 * {@link MarketSnapshot} so the pricing agent gets whole-picture signals (eligibility breakdown,
 * price gaps, shop imbalance, outlier resistance, trends, and exact integer bounds) without
 * dumping raw transaction logs or executing untrusted code.
 */
public final class MarketAnalytics {
    private MarketAnalytics() {}

    public record CatalogItem(
            String key,
            String category,
            long baseBuy,
            long baseSell,
            boolean dynamicEnabled,
            boolean dynamicActive,
            long effectiveBuy
    ) {}

    public record FeasibleBounds(
            @Nullable Long buyMin,
            @Nullable Long buyMax,
            @Nullable Long sellMin,
            @Nullable Long sellMax,
            boolean canBuyMove,
            boolean canSellMove,
            @Nullable Long maxSellAtBuyMin,
            @Nullable Long maxSellAtBuyMax
    ) {
        public boolean canMove() {
            return canBuyMove || canSellMove;
        }
    }

    public record ItemDiagnostic(
            String marketKey,
            String category,
            int p2pTrades,
            long p2pQuantity,
            int uniqueBuyers,
            int uniqueSellers,
            int uniqueTraders,
            double vwap,
            double medianUnit,
            double trimmedMean,
            double minUnit,
            double maxUnit,
            double q1,
            double q3,
            double iqr,
            int outlierCount,
            double volatilityPct,
            double trendPct,
            double recentHalfVwap,
            int uniquePairs,
            double topPairSharePct,
            long shopBuyQty,
            long shopSellQty,
            double shopImbalance,
            long currentBuy,
            long currentSell,
            double gapPct,
            boolean eligible,
            @Nullable String blockedReason,
            FeasibleBounds feasibleBounds
    ) {}

    public record Overview(
            int catalogItems,
            int tradedItems,
            int totalP2pTrades,
            long totalP2pQuantity,
            long totalShopBuyQty,
            long totalShopSellQty,
            Map<String, Integer> eligibilityBreakdown,
            List<ItemDiagnostic> topOverpricedInShop,
            List<ItemDiagnostic> topUnderpricedInShop,
            List<ItemDiagnostic> topShopImbalance
    ) {}

    public static ItemDiagnostic diagnose(
            CatalogItem item,
            @Nullable AiPriceOverride existing,
            @Nullable ItemMarketStats stats,
            AiPricingConfig config,
            long nowMs
    ) {
        long currentBuy = existing != null && existing.buyPrice() != null ? existing.buyPrice() : item.baseBuy();
        long currentSell = existing != null && existing.sellPrice() != null ? existing.sellPrice() : item.baseSell();

        int trades = stats == null ? 0 : stats.p2pTradeCount();
        long qty = stats == null ? 0L : stats.p2pTotalQuantity();
        int uBuyers = stats == null ? 0 : stats.uniqueBuyers();
        int uSellers = stats == null ? 0 : stats.uniqueSellers();
        int uTraders = stats == null ? 0 : stats.uniqueTraders();
        double vwap = stats == null ? 0.0 : stats.vwap();
        double median = stats == null ? 0.0 : stats.medianUnitPrice();
        double minUnit = stats == null ? 0.0 : stats.minUnitPrice();
        double maxUnit = stats == null ? 0.0 : stats.maxUnitPrice();
        long shopBuy = stats == null ? 0L : stats.shopBuyQuantity();
        long shopSell = stats == null ? 0L : stats.shopSellQuantity();

        double shopImbalance = (shopBuy + shopSell) > 0
                ? (double) (shopBuy - shopSell) / (shopBuy + shopSell)
                : 0.0;

        double refPrice = item.effectiveBuy() > 0 ? item.effectiveBuy() : (currentBuy > 0 ? currentBuy : currentSell);
        double gapPct = (refPrice > 0 && vwap > 0) ? ((vwap - refPrice) / refPrice) * 100.0 : 0.0;

        TradeDistribution dist = stats == null ? TradeDistribution.EMPTY : computeDistribution(stats.recentTrades());

        Bounds buyBounds = item.baseBuy() > 0
                ? AiPriceGuardrails.computeBounds("buy", currentBuy, item.baseBuy(), config)
                : null;
        Bounds sellBounds = item.baseSell() > 0
                ? AiPriceGuardrails.computeBounds("sell", currentSell, item.baseSell(), config)
                : null;

        boolean incompatible = (buyBounds != null && buyBounds.error() != null)
                || (sellBounds != null && sellBounds.error() != null);

        Long buyMin = buyBounds != null && buyBounds.error() == null ? buyBounds.minAllowed() : null;
        Long buyMax = buyBounds != null && buyBounds.error() == null ? buyBounds.maxAllowed() : null;
        Long sellMin = sellBounds != null && sellBounds.error() == null ? sellBounds.minAllowed() : null;
        Long sellMax = sellBounds != null && sellBounds.error() == null ? sellBounds.maxAllowed() : null;

        boolean canBuyMove = buyMin != null && buyMax != null && (buyMin < currentBuy || buyMax > currentBuy);
        boolean canSellMove = sellMin != null && sellMax != null && (sellMin < currentSell || sellMax > currentSell);

        Long maxSellAtBuyMin = (buyMin != null && sellBounds != null)
                ? AiPriceGuardrails.maxSellForBuy(buyMin, config.minBuySellSpread())
                : null;
        Long maxSellAtBuyMax = (buyMax != null && sellBounds != null)
                ? AiPriceGuardrails.maxSellForBuy(buyMax, config.minBuySellSpread())
                : null;

        // When both buy and sell exist, ensure at least one feasible changed pair satisfies min_buy_sell_spread.
        if (buyMin != null && buyMax != null && sellMin != null && sellMax != null && maxSellAtBuyMax != null) {
            if (maxSellAtBuyMax < sellMin || maxSellAtBuyMax < 1L) {
                canBuyMove = false;
                canSellMove = false;
            }
        }

        FeasibleBounds feasible = new FeasibleBounds(
                buyMin, buyMax, sellMin, sellMax, canBuyMove, canSellMove, maxSellAtBuyMin, maxSellAtBuyMax);

        String blockedReason = classifyBlock(item, existing, trades, uTraders, config, nowMs, incompatible, feasible);
        boolean eligible = blockedReason == null;

        return new ItemDiagnostic(
                item.key(),
                item.category(),
                trades,
                qty,
                uBuyers,
                uSellers,
                uTraders,
                vwap,
                median,
                dist.trimmedMean(),
                minUnit,
                maxUnit,
                dist.q1(),
                dist.q3(),
                dist.iqr(),
                dist.outlierCount(),
                dist.volatilityPct(),
                dist.trendPct(),
                dist.recentHalfVwap(),
                dist.uniquePairs(),
                dist.topPairSharePct(),
                shopBuy,
                shopSell,
                shopImbalance,
                currentBuy,
                currentSell,
                gapPct,
                eligible,
                blockedReason,
                feasible
        );
    }

    public static Overview overview(
            Map<String, CatalogItem> catalog,
            Map<String, AiPriceOverride> existingOverrides,
            MarketSnapshot market,
            AiPricingConfig config,
            long nowMs
    ) {
        Map<String, Integer> breakdown = new LinkedHashMap<>();
        breakdown.put("eligible", 0);
        breakdown.put("dynamic_price_disabled", 0);
        breakdown.put("insufficient_trades", 0);
        breakdown.put("insufficient_traders", 0);
        breakdown.put("on_cooldown", 0);
        breakdown.put("incompatible_bounds", 0);
        breakdown.put("integer_locked", 0);
        breakdown.put("no_base_price", 0);

        List<ItemDiagnostic> allTraded = new ArrayList<>();
        long totalP2pQty = 0L;
        long totalShopBuy = 0L;
        long totalShopSell = 0L;

        for (ItemMarketStats stats : market.items().values()) {
            CatalogItem item = catalog.get(stats.marketKey());
            if (item == null) continue;
            totalP2pQty += stats.p2pTotalQuantity();
            totalShopBuy += stats.shopBuyQuantity();
            totalShopSell += stats.shopSellQuantity();
            ItemDiagnostic diag = diagnose(item, existingOverrides.get(item.key()), stats, config, nowMs);
            allTraded.add(diag);
            String bucket = diag.eligible() ? "eligible" : diag.blockedReason();
            breakdown.merge(bucket, 1, Integer::sum);
        }

        List<ItemDiagnostic> overpriced = allTraded.stream()
                .filter(d -> d.eligible() && d.p2pTrades() > 0 && d.gapPct() < 0)
                .sorted(Comparator.comparingDouble(ItemDiagnostic::gapPct))
                .limit(5)
                .toList();

        List<ItemDiagnostic> underpriced = allTraded.stream()
                .filter(d -> d.eligible() && d.p2pTrades() > 0 && d.gapPct() > 0)
                .sorted(Comparator.comparingDouble(ItemDiagnostic::gapPct).reversed())
                .limit(5)
                .toList();

        List<ItemDiagnostic> imbalanced = allTraded.stream()
                .filter(d -> (d.shopBuyQty() + d.shopSellQty()) > 0)
                .sorted(Comparator.comparingDouble((ItemDiagnostic d) -> Math.abs(d.shopImbalance())).reversed()
                        .thenComparing(Comparator.comparingLong((ItemDiagnostic d) -> d.shopBuyQty() + d.shopSellQty()).reversed()))
                .limit(5)
                .toList();

        return new Overview(
                catalog.size(),
                allTraded.size(),
                market.totalP2pTrades(),
                totalP2pQty,
                totalShopBuy,
                totalShopSell,
                breakdown,
                overpriced,
                underpriced,
                imbalanced
        );
    }

    public static List<ItemDiagnostic> query(
            Map<String, CatalogItem> catalog,
            Map<String, AiPriceOverride> existingOverrides,
            MarketSnapshot market,
            AiPricingConfig config,
            long nowMs,
            boolean eligibleOnly,
            @Nullable String category,
            int minTrades,
            double minGapPct,
            String direction,
            String sortBy,
            int limit
    ) {
        String catFilter = category == null || category.isBlank() ? null : category.trim().toLowerCase(Locale.ROOT);
        String dir = direction == null ? "any" : direction.trim().toLowerCase(Locale.ROOT);
        List<ItemDiagnostic> matched = new ArrayList<>();

        for (ItemMarketStats stats : market.items().values()) {
            CatalogItem item = catalog.get(stats.marketKey());
            if (item == null) continue;
            if (catFilter != null && (item.category() == null || !item.category().toLowerCase(Locale.ROOT).equals(catFilter))) {
                continue;
            }
            if (stats.p2pTradeCount() < minTrades) continue;

            ItemDiagnostic diag = diagnose(item, existingOverrides.get(item.key()), stats, config, nowMs);
            if (eligibleOnly && !diag.eligible()) continue;
            if (Math.abs(diag.gapPct()) < minGapPct) continue;
            if (dir.equals("overpriced") && diag.gapPct() >= 0) continue;
            if (dir.equals("underpriced") && diag.gapPct() <= 0) continue;
            matched.add(diag);
        }

        Comparator<ItemDiagnostic> cmp = switch (sortBy == null ? "gap_pct" : sortBy.trim().toLowerCase(Locale.ROOT)) {
            case "p2p_volume" -> Comparator.comparingLong(ItemDiagnostic::p2pQuantity).reversed();
            case "p2p_trades" -> Comparator.comparingInt(ItemDiagnostic::p2pTrades).reversed()
                    .thenComparing(Comparator.comparingLong(ItemDiagnostic::p2pQuantity).reversed());
            case "shop_imbalance" -> Comparator.comparingDouble((ItemDiagnostic d) -> Math.abs(d.shopImbalance())).reversed()
                    .thenComparing(Comparator.comparingLong((ItemDiagnostic d) -> d.shopBuyQty() + d.shopSellQty()).reversed());
            case "volatility" -> Comparator.comparingDouble(ItemDiagnostic::volatilityPct).reversed();
            default -> Comparator.comparingDouble((ItemDiagnostic d) -> Math.abs(d.gapPct())).reversed();
        };
        matched.sort(cmp);
        int cap = Math.clamp(limit, 1, 50);
        return matched.size() <= cap ? matched : matched.subList(0, cap);
    }

    @Nullable
    private static String classifyBlock(
            CatalogItem item,
            @Nullable AiPriceOverride existing,
            int trades,
            int uniqueTraders,
            AiPricingConfig config,
            long nowMs,
            boolean incompatible,
            FeasibleBounds feasible
    ) {
        if (!item.dynamicEnabled()) return "dynamic_price_disabled";
        if (item.baseBuy() <= 0 && item.baseSell() <= 0) return "no_base_price";
        if (trades < config.minTradeCount()) return "insufficient_trades";
        if (uniqueTraders < config.minUniqueTraders()) return "insufficient_traders";
        long cooldownMs = config.itemCooldownMinutes() * 60L * 1000L;
        if (existing != null && cooldownMs > 0 && (nowMs - existing.updatedAt()) < cooldownMs) {
            return "on_cooldown";
        }
        if (incompatible) return "incompatible_bounds";
        if (!feasible.canMove()) return "integer_locked";
        return null;
    }

    private record TradeDistribution(
            double trimmedMean,
            double q1,
            double q3,
            double iqr,
            int outlierCount,
            double volatilityPct,
            double trendPct,
            double recentHalfVwap,
            int uniquePairs,
            double topPairSharePct
    ) {
        static final TradeDistribution EMPTY = new TradeDistribution(0.0, 0.0, 0.0, 0.0, 0, 0.0, 0.0, 0.0, 0, 0.0);
    }

    private static TradeDistribution computeDistribution(List<AnonymizedTrade> recentTrades) {
        List<AnonymizedTrade> p2p = new ArrayList<>();
        for (AnonymizedTrade t : recentTrades) {
            if ("P2P".equals(t.kind()) && Double.isFinite(t.unitPrice()) && t.unitPrice() > 0) {
                p2p.add(t);
            }
        }
        if (p2p.isEmpty()) return TradeDistribution.EMPTY;

        List<Double> sorted = p2p.stream().map(AnonymizedTrade::unitPrice).sorted().toList();
        int n = sorted.size();

        // Trimmed mean (drop lowest and highest 10% when sample is big enough).
        int trim = n >= 5 ? Math.max(1, n / 10) : 0;
        double sumTrimmed = 0.0;
        int countTrimmed = 0;
        for (int i = trim; i < n - trim; i++) {
            sumTrimmed += sorted.get(i);
            countTrimmed++;
        }
        double trimmedMean = countTrimmed > 0 ? sumTrimmed / countTrimmed : sorted.get(n / 2);

        double q1 = percentile(sorted, 0.25);
        double q3 = percentile(sorted, 0.75);
        double iqr = Math.max(0.0, q3 - q1);
        int outliers = 0;
        if (n >= 4) {
            double lo = q1 - 1.5 * iqr;
            double hi = q3 + 1.5 * iqr;
            for (double v : sorted) {
                if (v < lo || v > hi) outliers++;
            }
        }

        double mean = 0.0;
        for (double v : sorted) mean += v;
        mean /= n;
        double varSum = 0.0;
        for (double v : sorted) {
            double d = v - mean;
            varSum += d * d;
        }
        double stdDev = Math.sqrt(varSum / n);
        double volatilityPct = mean > 0.0 ? (stdDev / mean) * 100.0 : 0.0;

        // Trend & recent-half VWAP: compare newer half VWAP vs older half VWAP when >= 2 P2P trades exist.
        double trendPct = 0.0;
        double recentHalfVwap = 0.0;
        if (p2p.size() >= 2) {
            List<AnonymizedTrade> chrono = new ArrayList<>(p2p);
            chrono.sort(Comparator.comparingLong(AnonymizedTrade::timestampMs));
            int mid = chrono.size() / 2;
            double oldAvg = weightedMean(chrono.subList(0, mid));
            double newAvg = weightedMean(chrono.subList(mid, chrono.size()));
            recentHalfVwap = newAvg;
            if (oldAvg > 0.0) {
                trendPct = ((newAvg - oldAvg) / oldAvg) * 100.0;
            }
        } else {
            recentHalfVwap = p2p.get(0).unitPrice();
        }

        // Unordered trader-pair concentration detects A<->B ping-pong wash trading even when unique_traders == 2.
        Map<String, Integer> pairCounts = new HashMap<>();
        for (AnonymizedTrade t : p2p) {
            String a = t.actor() != null ? t.actor() : "unknown";
            String b = t.counterparty() != null ? t.counterparty() : "unknown";
            String pairKey = a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
            pairCounts.merge(pairKey, 1, Integer::sum);
        }
        int uniquePairs = pairCounts.size();
        int maxPair = 0;
        for (int c : pairCounts.values()) {
            if (c > maxPair) maxPair = c;
        }
        double topPairSharePct = p2p.isEmpty() ? 0.0 : ((double) maxPair / p2p.size()) * 100.0;

        return new TradeDistribution(trimmedMean, q1, q3, iqr, outliers, volatilityPct, trendPct,
                recentHalfVwap, uniquePairs, topPairSharePct);
    }

    private static double weightedMean(List<AnonymizedTrade> trades) {
        double value = 0.0;
        long qty = 0L;
        for (AnonymizedTrade t : trades) {
            if (t.quantity() <= 0) continue;
            value += t.unitPrice() * t.quantity();
            qty += t.quantity();
        }
        return qty > 0 ? value / qty : 0.0;
    }

    private static double percentile(List<Double> sorted, double p) {
        int n = sorted.size();
        if (n == 0) return 0.0;
        if (n == 1) return sorted.get(0);
        double pos = p * (n - 1);
        int lo = (int) Math.floor(pos);
        int hi = Math.min(n - 1, lo + 1);
        double frac = pos - lo;
        return sorted.get(lo) * (1.0 - frac) + sorted.get(hi) * frac;
    }
}
