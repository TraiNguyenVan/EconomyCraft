package com.reazip.economycraft.aipricing;

import com.reazip.economycraft.aipricing.MarketAnalytics.CatalogItem;
import com.reazip.economycraft.aipricing.MarketHistoryAggregator.AnonymizedTrade;
import com.reazip.economycraft.aipricing.MarketHistoryAggregator.ItemMarketStats;
import com.reazip.economycraft.aipricing.MarketHistoryAggregator.MarketSnapshot;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MarketAnalyticsTest {

    private static AiPricingConfig cfg() {
        return new AiPricingConfig(
                true, true, 60, 24, 8, 10, 0.15, 0.5, 3.0, 2, 3, 0.10, 60,
                "", "", "", 0.2, "medium", "");
    }

    @Test
    void overviewCountsEligibilityBreakdownAndTopGaps() {
        Map<String, CatalogItem> catalog = Map.of(
                "minecraft:diamond", new CatalogItem("minecraft:diamond", "ores", 100, 50, true, true, 100),
                "minecraft:cobblestone", new CatalogItem("minecraft:cobblestone", "blocks", 2, 1, true, true, 2),
                "minecraft:netherite_ingot", new CatalogItem("minecraft:netherite_ingot", "ores", 1000, 500, false, false, 1000),
                "minecraft:emerald", new CatalogItem("minecraft:emerald", "ores", 60, 30, true, true, 60),
                "minecraft:gold_ingot", new CatalogItem("minecraft:gold_ingot", "ores", 40, 20, true, true, 40)
        );
        Map<String, ItemMarketStats> items = new LinkedHashMap<>();
        items.put("minecraft:diamond", new ItemMarketStats("minecraft:diamond", 4, 10, 2, 3, 5, 140, 140, 130, 150, 8, 0, 1000L, List.of()));
        items.put("minecraft:cobblestone", new ItemMarketStats("minecraft:cobblestone", 4, 100, 1, 1, 2, 0.2, 0.2, 0.1, 0.3, 0, 50, 1000L, List.of()));
        items.put("minecraft:netherite_ingot", new ItemMarketStats("minecraft:netherite_ingot", 3, 3, 2, 2, 4, 1700, 1700, 1600, 1800, 0, 0, 1000L, List.of()));
        items.put("minecraft:emerald", new ItemMarketStats("minecraft:emerald", 2, 4, 2, 2, 4, 90, 90, 90, 90, 0, 0, 1000L, List.of()));
        items.put("minecraft:gold_ingot", new ItemMarketStats("minecraft:gold_ingot", 3, 3, 1, 1, 1, 900, 900, 900, 900, 0, 0, 1000L, List.of()));

        MarketSnapshot snap = new MarketSnapshot(items, 1000L, 16);
        var ov = MarketAnalytics.overview(catalog, Map.of(), snap, cfg(), 2000L);

        assertEquals(5, ov.catalogItems());
        assertEquals(5, ov.tradedItems());
        assertEquals(1, ov.eligibilityBreakdown().get("eligible"));
        assertEquals(1, ov.eligibilityBreakdown().get("integer_locked"));
        assertEquals(1, ov.eligibilityBreakdown().get("dynamic_price_disabled"));
        assertEquals(1, ov.eligibilityBreakdown().get("insufficient_trades"));
        assertEquals(1, ov.eligibilityBreakdown().get("insufficient_traders"));
        assertEquals(1, ov.topUnderpricedInShop().size());
        assertEquals("minecraft:diamond", ov.topUnderpricedInShop().get(0).marketKey());
        assertEquals(0, ov.topOverpricedInShop().size());
    }

    @Test
    void queryFiltersByEligibilityCategoryDirectionAndSorts() {
        Map<String, CatalogItem> catalog = Map.of(
                "minecraft:diamond", new CatalogItem("minecraft:diamond", "ores", 100, 50, true, true, 100),
                "minecraft:iron_ingot", new CatalogItem("minecraft:iron_ingot", "ores", 20, 10, true, true, 20),
                "minecraft:oak_log", new CatalogItem("minecraft:oak_log", "wood", 20, 10, true, true, 20)
        );
        Map<String, ItemMarketStats> items = new LinkedHashMap<>();
        items.put("minecraft:diamond", new ItemMarketStats("minecraft:diamond", 4, 10, 2, 2, 4, 150, 150, 140, 160, 10, 0, 1000L, List.of()));
        items.put("minecraft:iron_ingot", new ItemMarketStats("minecraft:iron_ingot", 4, 20, 2, 2, 4, 10, 10, 9, 11, 0, 20, 1000L, List.of()));
        items.put("minecraft:oak_log", new ItemMarketStats("minecraft:oak_log", 1, 2, 1, 1, 2, 40, 40, 40, 40, 0, 0, 1000L, List.of()));

        MarketSnapshot snap = new MarketSnapshot(items, 1000L, 9);
        var onlyUnder = MarketAnalytics.query(catalog, Map.of(), snap, cfg(), 2000L,
                true, "ores", 3, 10.0, "underpriced", "gap_pct", 10);
        assertEquals(1, onlyUnder.size());
        assertEquals("minecraft:diamond", onlyUnder.get(0).marketKey());

        var onlyOver = MarketAnalytics.query(catalog, Map.of(), snap, cfg(), 2000L,
                true, null, 3, 0.0, "overpriced", "gap_pct", 10);
        assertEquals(1, onlyOver.size());
        assertEquals("minecraft:iron_ingot", onlyOver.get(0).marketKey());
    }

    @Test
    void analyzeDetectsOutliersTrendAndIntegerLockedBounds() {
        List<AnonymizedTrade> trades = List.of(
                new AnonymizedTrade(1000L, "P2P", "auction", 1, 100, 100.0, "a", "b"),
                new AnonymizedTrade(2000L, "P2P", "auction", 1, 102, 102.0, "c", "d"),
                new AnonymizedTrade(3000L, "P2P", "auction", 1, 104, 104.0, "a", "d"),
                new AnonymizedTrade(4000L, "P2P", "auction", 1, 120, 120.0, "b", "c"),
                new AnonymizedTrade(5000L, "P2P", "auction", 1, 500, 500.0, "e", "f")
        );
        var item = new CatalogItem("minecraft:diamond", "ores", 100, 50, true, true, 100);
        var stats = new ItemMarketStats("minecraft:diamond", 5, 5, 3, 3, 6, 185.2, 104.0, 100.0, 500.0, 0, 0, 5000L, trades);
        var diag = MarketAnalytics.diagnose(item, null, stats, cfg(), 6000L);

        assertTrue(diag.eligible());
        assertEquals(1, diag.outlierCount());
        assertTrue(diag.trimmedMean() < 120.0);
        assertTrue(diag.trendPct() > 0.0);
        assertEquals(85L, diag.feasibleBounds().buyMin());
        assertEquals(115L, diag.feasibleBounds().buyMax());
        assertTrue(diag.feasibleBounds().canBuyMove());

        var cobble = new CatalogItem("minecraft:cobblestone", "blocks", 2, 1, true, true, 2);
        var cStats = new ItemMarketStats("minecraft:cobblestone", 4, 100, 1, 1, 2, 0.2, 0.2, 0.1, 0.3, 0, 0, 5000L, List.of());
        var cDiag = MarketAnalytics.diagnose(cobble, null, cStats, cfg(), 6000L);
        assertFalse(cDiag.eligible());
        assertEquals("integer_locked", cDiag.blockedReason());
        assertFalse(cDiag.feasibleBounds().canBuyMove());
        assertFalse(cDiag.feasibleBounds().canSellMove());
    }

    @Test
    void detectsOutliersEvenWhenIqrIsZero() {
        List<AnonymizedTrade> flatWithSpike = List.of(
                new AnonymizedTrade(1000L, "P2P", "auction", 1, 100, 100.0, "a", "b"),
                new AnonymizedTrade(2000L, "P2P", "auction", 1, 100, 100.0, "c", "d"),
                new AnonymizedTrade(3000L, "P2P", "auction", 1, 100, 100.0, "a", "d"),
                new AnonymizedTrade(4000L, "P2P", "auction", 1, 100, 100.0, "b", "c"),
                new AnonymizedTrade(5000L, "P2P", "auction", 1, 1000, 1000.0, "e", "f")
        );
        var item = new CatalogItem("minecraft:diamond", "ores", 100, 50, true, true, 100);
        var stats = new ItemMarketStats("minecraft:diamond", 5, 5, 3, 3, 6, 280.0, 100.0, 100.0, 1000.0, 0, 0, 5000L, flatWithSpike);
        var diag = MarketAnalytics.diagnose(item, null, stats, cfg(), 6000L);
        assertEquals(0.0, diag.iqr(), 1e-9);
        assertEquals(1, diag.outlierCount());
        assertEquals(5, diag.uniquePairs());
        assertEquals(20.0, diag.topPairSharePct(), 1e-6);
        assertTrue(diag.recentHalfVwap() > 200.0);
    }

    @Test
    void detectsTwoPlayerPingPongWashTradingConcentration() {
        List<AnonymizedTrade> pingPong = List.of(
                new AnonymizedTrade(1000L, "P2P", "auction", 1, 400, 400.0, "trader_1", "trader_2"),
                new AnonymizedTrade(2000L, "P2P", "auction", 1, 400, 400.0, "trader_2", "trader_1"),
                new AnonymizedTrade(3000L, "P2P", "auction", 1, 400, 400.0, "trader_1", "trader_2"),
                new AnonymizedTrade(4000L, "P2P", "auction", 1, 400, 400.0, "trader_2", "trader_1")
        );
        var item = new CatalogItem("minecraft:gold_ingot", "ores", 40, 20, true, true, 40);
        var stats = new ItemMarketStats("minecraft:gold_ingot", 4, 4, 2, 2, 2, 400.0, 400.0, 400.0, 400.0, 0, 0, 4000L, pingPong);
        var diag = MarketAnalytics.diagnose(item, null, stats, cfg(), 5000L);
        assertEquals(1, diag.uniquePairs());
        assertEquals(100.0, diag.topPairSharePct(), 1e-6);
        assertEquals(400.0, diag.recentHalfVwap(), 1e-6);
    }
}
