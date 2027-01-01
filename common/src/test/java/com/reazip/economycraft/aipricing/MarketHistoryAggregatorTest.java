package com.reazip.economycraft.aipricing;

import com.reazip.economycraft.EconomySources;
import com.reazip.economycraft.api.v1.BalanceMutationType;
import com.reazip.economycraft.util.TransactionEntry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MarketHistoryAggregatorTest {

    @Test
    void aggregatesP2pTradesAndShopVolumeWithoutDoubleCounting() {
        UUID seller = UUID.randomUUID();
        UUID buyer1 = UUID.randomUUID();
        UUID buyer2 = UUID.randomUUID();
        Instant t1 = Instant.ofEpochMilli(10_000L);
        Instant t2 = Instant.ofEpochMilli(20_000L);
        Instant t3 = Instant.ofEpochMilli(30_000L);

        List<TransactionEntry> entries = List.of(
                // Auction purchase: seller receipt (counted) + buyer debit (ignored)
                new TransactionEntry(t1, BalanceMutationType.PAYMENT_RECEIVED, seller, "Seller", buyer1, "Buyer1",
                        200, 0, 200, EconomySources.AUCTION_PURCHASE.asString(), "2x Diamond", "minecraft:diamond", 2, "minecraft:diamond"),
                new TransactionEntry(t1, BalanceMutationType.PAYMENT_SENT, buyer1, "Buyer1", seller, "Seller",
                        -200, 200, 0, EconomySources.AUCTION_PURCHASE.asString(), "2x Diamond", "minecraft:diamond", 2, "minecraft:diamond"),
                // ShopGuard P2P trade
                new TransactionEntry(t2, BalanceMutationType.PAYMENT_RECEIVED, seller, "Seller", buyer2, "Buyer2",
                        600, 200, 800, "shopguard:player_shop", "4x Diamond", "minecraft:diamond", 4, "minecraft:diamond"),
                // Shop buy & shop sell (legacy row without quantity field, parsed from detail)
                new TransactionEntry(t3, BalanceMutationType.REMOVE, buyer1, "Buyer1", null, null,
                        -500, 500, 0, EconomySources.SHOP_PURCHASE.asString(), "5x Diamond", "minecraft:diamond", 5, "minecraft:diamond"),
                new TransactionEntry(t3, BalanceMutationType.ADD, buyer2, "Buyer2", null, null,
                        150, 0, 150, EconomySources.SHOP_SALE.asString(), "3x Diamond", "minecraft:diamond", 0, "minecraft:diamond"),
                // Single-item shop sale with explicit quantity
                new TransactionEntry(t3, BalanceMutationType.ADD, buyer2, "Buyer2", null, null,
                        50, 150, 200, EconomySources.SHOP_SALE.asString(), "Diamond", "minecraft:diamond", 1, "minecraft:diamond"),
                // Custom item without marketKey must NOT pollute vanilla minecraft:diamond
                new TransactionEntry(t3, BalanceMutationType.PAYMENT_RECEIVED, seller, "Seller", buyer1, "Buyer1",
                        99999, 0, 99999, EconomySources.AUCTION_PURCHASE.asString(), "1x Special Diamond", "minecraft:diamond", 1, null)
        );

        var snapshot = MarketHistoryAggregator.aggregate(entries, 5_000L);
        assertEquals(2, snapshot.totalP2pTrades());
        assertEquals(20_000L, snapshot.latestP2pTimestampMs());

        var diamond = snapshot.items().get("minecraft:diamond");
        assertNotNull(diamond);
        assertEquals(2, diamond.p2pTradeCount());
        assertEquals(6L, diamond.p2pTotalQuantity());
        assertEquals(2, diamond.uniqueBuyers());
        assertEquals(1, diamond.uniqueSellers());
        assertEquals(3, diamond.uniqueTraders());
        // VWAP = (200 + 600) / (2 + 4) = 133.333...
        assertEquals(800.0 / 6.0, diamond.vwap(), 1e-4);
        // Unit prices: 100 and 150 -> median 125
        assertEquals(125.0, diamond.medianUnitPrice(), 1e-4);
        assertEquals(5L, diamond.shopBuyQuantity());
        assertEquals(4L, diamond.shopSellQuantity());

        // Trader names must never appear in anonymized recent trades
        for (var trade : diamond.recentTrades()) {
            assertFalse(trade.actor().contains("Seller"));
            assertFalse(trade.counterparty().contains("Buyer"));
        }
    }

    @Test
    void countsPlayerOrderEscrowAndIgnoresBotOrders() {
        UUID seller = UUID.randomUUID();
        UUID buyer = UUID.randomUUID();
        UUID bot = com.reazip.economycraft.quests.QuestManager.BOT_UUID;
        Instant t1 = Instant.ofEpochMilli(10_000L);
        List<TransactionEntry> entries = List.of(
                new TransactionEntry(t1, BalanceMutationType.ADD, seller, "Seller", buyer, "Buyer",
                        500, 0, 500, EconomySources.ORDER_FULFILLMENT.asString(), "5x Diamond", "minecraft:diamond", 5, "minecraft:diamond"),
                new TransactionEntry(t1, BalanceMutationType.ADD, seller, "Seller", bot, "Quest",
                        900, 0, 900, EconomySources.ORDER_FULFILLMENT.asString(), "5x Diamond", "minecraft:diamond", 5, "minecraft:diamond")
        );
        var snapshot = MarketHistoryAggregator.aggregate(entries, 5_000L);
        assertEquals(1, snapshot.totalP2pTrades());
        assertEquals(100.0, snapshot.items().get("minecraft:diamond").vwap(), 1e-4);
    }

    @Test
    void accumulatesLargeTradeValuesWithoutLongOverflow() {
        UUID seller = UUID.randomUUID();
        UUID buyer = UUID.randomUUID();
        Instant t1 = Instant.ofEpochMilli(10_000L);
        long big = 1_000_000_000_000_000_000L;
        List<TransactionEntry> entries = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) {
            entries.add(new TransactionEntry(t1, BalanceMutationType.PAYMENT_RECEIVED, seller, "S", buyer, "B",
                    big, 0, big, EconomySources.AUCTION_PURCHASE.asString(), "1x Diamond", "minecraft:diamond", 1, "minecraft:diamond"));
        }
        var snapshot = MarketHistoryAggregator.aggregate(entries, 5_000L);
        assertEquals((double) big, snapshot.items().get("minecraft:diamond").vwap(), 1e6);
    }
}
