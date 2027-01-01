package com.reazip.economycraft.aipricing;

import com.reazip.economycraft.EconomySources;
import com.reazip.economycraft.api.v1.BalanceMutationType;
import com.reazip.economycraft.quests.QuestManager;
import com.reazip.economycraft.util.TransactionEntry;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Aggregates item-bearing P2P trades and server /shop + /sell volume from transaction logs
 * into compact, anonymized per-item statistics for the AI pricing agent.
 */
public final class MarketHistoryAggregator {
    private static final Pattern LEADING_QTY = Pattern.compile("^\\s*(\\d+)x\\s+");
    private static final int MAX_RECENT_PER_ITEM = 200;

    private MarketHistoryAggregator() {}

    public static MarketSnapshot aggregate(List<TransactionEntry> entries, long cutoffMillis) {
        Map<String, ItemAccumulator> items = new LinkedHashMap<>();
        long latestP2pMs = 0L;
        int totalP2pTrades = 0;

        // Deterministic anonymous trader labels scoped to this snapshot.
        Map<UUID, String> traderLabels = new HashMap<>();

        for (TransactionEntry entry : entries) {
            if (entry == null || entry.time() == null) continue;
            long ts = entry.time().toEpochMilli();
            if (ts < cutoffMillis) continue;
            if (entry.amount() == 0L) continue;

            String source = entry.source();
            if (source == null || source.isBlank()) continue;

            TradeKind kind = classify(source, entry.type(), entry.counterparty());
            if (kind == null) continue;

            String key = resolveMarketKey(entry);
            if (key == null) continue;

            int qty = resolveQuantity(entry);
            if (qty <= 0) continue;

            long absAmount = Math.abs(entry.amount());
            double unitPrice = (double) absAmount / qty;
            ItemAccumulator acc = items.computeIfAbsent(key, ItemAccumulator::new);

            switch (kind) {
                case P2P -> {
                    acc.p2pTradeCount++;
                    acc.p2pTotalQuantity += qty;
                    acc.p2pTotalValue = acc.p2pTotalValue.add(BigInteger.valueOf(absAmount));
                    acc.unitPrices.add(unitPrice);
                    acc.minUnitPrice = Math.min(acc.minUnitPrice, unitPrice);
                    acc.maxUnitPrice = Math.max(acc.maxUnitPrice, unitPrice);
                    acc.latestP2pMs = Math.max(acc.latestP2pMs, ts);
                    if (entry.player() != null) {
                        acc.sellers.add(entry.player());
                        acc.traders.add(entry.player());
                    }
                    if (entry.counterparty() != null) {
                        acc.buyers.add(entry.counterparty());
                        acc.traders.add(entry.counterparty());
                    }
                    latestP2pMs = Math.max(latestP2pMs, ts);
                    totalP2pTrades++;
                    acc.addRecent(new AnonymizedTrade(
                            ts,
                            "P2P",
                            source,
                            qty,
                            absAmount,
                            unitPrice,
                            labelFor(traderLabels, entry.player()),
                            labelFor(traderLabels, entry.counterparty())
                    ));
                }
                case SHOP_BUY -> {
                    acc.shopBuyQuantity += qty;
                    acc.shopBuyValue = acc.shopBuyValue.add(BigInteger.valueOf(absAmount));
                    acc.addRecent(new AnonymizedTrade(
                            ts,
                            "SHOP_BUY",
                            source,
                            qty,
                            absAmount,
                            unitPrice,
                            labelFor(traderLabels, entry.player()),
                            "server"
                    ));
                }
                case SHOP_SELL -> {
                    acc.shopSellQuantity += qty;
                    acc.shopSellValue = acc.shopSellValue.add(BigInteger.valueOf(absAmount));
                    acc.addRecent(new AnonymizedTrade(
                            ts,
                            "SHOP_SELL",
                            source,
                            qty,
                            absAmount,
                            unitPrice,
                            labelFor(traderLabels, entry.player()),
                            "server"
                    ));
                }
            }
        }

        Map<String, ItemMarketStats> statsMap = new LinkedHashMap<>();
        for (ItemAccumulator acc : items.values()) {
            statsMap.put(acc.marketKey, acc.toStats());
        }
        return new MarketSnapshot(statsMap, latestP2pMs, totalP2pTrades);
    }

    @Nullable
    static TradeKind classify(String source, BalanceMutationType type, @Nullable UUID counterparty) {
        if (source.equals(EconomySources.ORDER_FULFILLMENT.asString())) {
            if (counterparty != null && QuestManager.BOT_UUID.equals(counterparty)) {
                return null;
            }
            if (type == BalanceMutationType.PAYMENT_RECEIVED) return TradeKind.P2P;
            // Fully escrowed player orders credit via ADD with the requester as counterparty.
            if (type == BalanceMutationType.ADD && counterparty != null) return TradeKind.P2P;
            return null;
        }
        if (source.equals(EconomySources.AUCTION_PURCHASE.asString())
                || source.equals(EconomySources.CONTRACT_PAYOUT.asString())
                || source.startsWith("shopguard:")) {
            // Count the seller-side receipt row once to avoid double-counting buyer + seller rows.
            return type == BalanceMutationType.PAYMENT_RECEIVED ? TradeKind.P2P : null;
        }
        if (source.equals(EconomySources.SHOP_PURCHASE.asString())
                || source.equals(EconomySources.PLAYER_STOCK_PURCHASE.asString())
                || source.equals(EconomySources.QUEST_BUYBACK.asString())) {
            return (type == BalanceMutationType.REMOVE || type == BalanceMutationType.PAYMENT_SENT)
                    ? TradeKind.SHOP_BUY : null;
        }
        if (source.equals(EconomySources.SHOP_SALE.asString())) {
            return (type == BalanceMutationType.ADD || type == BalanceMutationType.PAYMENT_RECEIVED)
                    ? TradeKind.SHOP_SELL : null;
        }
        // Any other item-bearing player-to-player transfer with a distinct counterparty counts as P2P.
        if (counterparty != null && type == BalanceMutationType.PAYMENT_RECEIVED) {
            return TradeKind.P2P;
        }
        return null;
    }

    @Nullable
    private static String resolveMarketKey(TransactionEntry entry) {
        // Require explicit catalog marketKey so unresolved custom items never pollute vanilla markets.
        if (entry.marketKey() != null && !entry.marketKey().isBlank()) {
            return entry.marketKey().trim();
        }
        return null;
    }

    static int resolveQuantity(TransactionEntry entry) {
        if (entry.quantity() > 0) return entry.quantity();
        String detail = entry.detail();
        if (detail == null || detail.isBlank()) return 0;
        Matcher m = LEADING_QTY.matcher(detail);
        if (!m.find()) return 0;
        try {
            int parsed = Integer.parseInt(m.group(1));
            return Math.max(0, parsed);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String labelFor(Map<UUID, String> labels, @Nullable UUID id) {
        if (id == null) return "unknown";
        return labels.computeIfAbsent(id, k -> "trader_" + (labels.size() + 1));
    }

    enum TradeKind {
        P2P,
        SHOP_BUY,
        SHOP_SELL
    }

    public record AnonymizedTrade(
            long timestampMs,
            String kind,
            String source,
            int quantity,
            long totalAmount,
            double unitPrice,
            String actor,
            String counterparty
    ) {}

    public record ItemMarketStats(
            String marketKey,
            int p2pTradeCount,
            long p2pTotalQuantity,
            int uniqueBuyers,
            int uniqueSellers,
            int uniqueTraders,
            double vwap,
            double medianUnitPrice,
            double minUnitPrice,
            double maxUnitPrice,
            long shopBuyQuantity,
            long shopSellQuantity,
            long latestP2pMs,
            List<AnonymizedTrade> recentTrades
    ) {}

    public record MarketSnapshot(
            Map<String, ItemMarketStats> items,
            long latestP2pTimestampMs,
            int totalP2pTrades
    ) {
        public List<ItemMarketStats> topItems(int limit, String sortBy) {
            List<ItemMarketStats> list = new ArrayList<>(items.values());
            Comparator<ItemMarketStats> comparator = switch (sortBy == null ? "p2p_trades" : sortBy.toLowerCase()) {
                case "p2p_volume" -> Comparator.comparingLong(ItemMarketStats::p2pTotalQuantity).reversed();
                case "shop_volume" -> Comparator.comparingLong(s -> -(s.shopBuyQuantity() + s.shopSellQuantity()));
                default -> Comparator.comparingInt(ItemMarketStats::p2pTradeCount).reversed()
                        .thenComparing(Comparator.comparingLong(ItemMarketStats::p2pTotalQuantity).reversed());
            };
            list.sort(comparator);
            int cap = Math.clamp(limit, 1, 50);
            return list.size() <= cap ? list : list.subList(0, cap);
        }
    }

    private static final class ItemAccumulator {
        final String marketKey;
        int p2pTradeCount;
        long p2pTotalQuantity;
        BigInteger p2pTotalValue = BigInteger.ZERO;
        final List<Double> unitPrices = new ArrayList<>();
        double minUnitPrice = Double.MAX_VALUE;
        double maxUnitPrice = 0.0;
        long latestP2pMs;
        final Set<UUID> buyers = new HashSet<>();
        final Set<UUID> sellers = new HashSet<>();
        final Set<UUID> traders = new HashSet<>();
        long shopBuyQuantity;
        BigInteger shopBuyValue = BigInteger.ZERO;
        long shopSellQuantity;
        BigInteger shopSellValue = BigInteger.ZERO;
        final List<AnonymizedTrade> recent = new ArrayList<>();

        ItemAccumulator(String marketKey) {
            this.marketKey = marketKey;
        }

        void addRecent(AnonymizedTrade trade) {
            if (recent.size() < MAX_RECENT_PER_ITEM) {
                recent.add(trade);
            }
        }

        ItemMarketStats toStats() {
            double vwap = p2pTotalQuantity > 0
                    ? new BigDecimal(p2pTotalValue).divide(BigDecimal.valueOf(p2pTotalQuantity), MathContext.DECIMAL128).doubleValue()
                    : 0.0;
            double median = computeMedian(unitPrices);
            double min = p2pTradeCount > 0 ? minUnitPrice : 0.0;
            double max = p2pTradeCount > 0 ? maxUnitPrice : 0.0;
            recent.sort(Comparator.comparingLong(AnonymizedTrade::timestampMs).reversed());
            return new ItemMarketStats(
                    marketKey,
                    p2pTradeCount,
                    p2pTotalQuantity,
                    buyers.size(),
                    sellers.size(),
                    traders.size(),
                    vwap,
                    median,
                    min,
                    max,
                    shopBuyQuantity,
                    shopSellQuantity,
                    latestP2pMs,
                    List.copyOf(recent)
            );
        }

        private static double computeMedian(List<Double> values) {
            if (values.isEmpty()) return 0.0;
            List<Double> sorted = new ArrayList<>(values);
            Collections.sort(sorted);
            int mid = sorted.size() / 2;
            if ((sorted.size() & 1) == 1) {
                return sorted.get(mid);
            }
            return (sorted.get(mid - 1) + sorted.get(mid)) / 2.0;
        }
    }
}
