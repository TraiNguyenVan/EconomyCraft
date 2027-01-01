package com.reazip.economycraft.aipricing;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import com.reazip.economycraft.EconomyConfig;
import com.reazip.economycraft.EconomyManager;
import com.reazip.economycraft.PriceRegistry;
import com.reazip.economycraft.aipricing.AiPriceStore.AiPriceOverride;
import com.reazip.economycraft.aipricing.AiPriceStore.AuditEntry;
import com.reazip.economycraft.aipricing.AiPriceStore.AuditOutcome;
import com.reazip.economycraft.aipricing.AiPriceStore.RunRecord;
import com.reazip.economycraft.aipricing.AiPriceStore.RunStatus;
import com.reazip.economycraft.aipricing.AiPricingLlmClient.ConversationTurn;
import com.reazip.economycraft.aipricing.AiPricingLlmClient.ToolCall;
import com.reazip.economycraft.aipricing.AiPricingLlmClient.ToolSpec;
import com.reazip.economycraft.aipricing.MarketHistoryAggregator.AnonymizedTrade;
import com.reazip.economycraft.aipricing.MarketHistoryAggregator.ItemMarketStats;
import com.reazip.economycraft.aipricing.MarketHistoryAggregator.MarketSnapshot;
import com.reazip.economycraft.util.TransactionLogReader;
import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Orchestrates the multi-turn agentic market pricing loop.
 *
 * <p>Snapshots catalog prices and current AI overrides on the server thread, reads transaction
 * logs and drives LLM tool calls off-thread, then hops back to the server thread to commit the
 * run record, audit log, and (unless {@code dry_run}) updated overrides synchronously to SQLite.
 */
public final class AiPricingService {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int MAX_LOG_ENTRIES_PER_RUN = 50_000;
    private static final List<ToolSpec> TOOL_SPECS = buildToolSpecs();

    private final AiPriceStore store;
    private final AiPricingLlmClient llmClient;
    private final Path logsDir;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean abortRequested = new AtomicBoolean(false);
    private final AtomicBoolean retired = new AtomicBoolean(false);
    private volatile long lastScheduledCheckMs = 0L;
    private volatile long lastProcessedP2pMs = 0L;

    public AiPricingService(AiPriceStore store, Path logsDir) {
        this(store, new AiPricingLlmClient(), logsDir);
    }

    public AiPricingService(AiPriceStore store, AiPricingLlmClient llmClient, Path logsDir) {
        this.store = Objects.requireNonNull(store, "store");
        this.llmClient = Objects.requireNonNull(llmClient, "llmClient");
        this.logsDir = Objects.requireNonNull(logsDir, "logsDir");
    }

    public boolean isRunning() {
        return running.get();
    }

    /** Requests abort of the currently running loop (stops before the next step/tool execution). */
    public boolean requestAbort() {
        boolean wasRunning = running.get();
        abortRequested.set(true);
        return wasRunning;
    }

    /** Retires this service permanently when its owning manager detaches or reloads from disk. */
    public void retire() {
        retired.set(true);
        abortRequested.set(true);
    }

    public boolean isCircuitOpen() {
        return llmClient.isCircuitOpen();
    }

    public int getConsecutiveFailures() {
        return llmClient.getConsecutiveFailures();
    }

    public void maybeRunScheduled(MinecraftServer server, EconomyManager eco) {
        AiPricingConfig config = EconomyConfig.get().aiPricing;
        if (config == null || !config.enabled()) return;
        long now = System.currentTimeMillis();
        long intervalMs = TimeUnit.MINUTES.toMillis(config.intervalMinutes());
        if (now - lastScheduledCheckMs < intervalMs) return;
        lastScheduledCheckMs = now;
        runNow(server, eco, false, null);
    }

    public boolean runNow(MinecraftServer server, EconomyManager eco, boolean force,
                          @Nullable Consumer<RunOutcome> onComplete) {
        if (retired.get()) {
            if (onComplete != null) {
                onComplete.accept(new RunOutcome(-1L, RunStatus.SKIPPED, false, 0, 0, 0, 0,
                        "AI pricing service is shutting down."));
            }
            return false;
        }
        if (!running.compareAndSet(false, true)) {
            if (onComplete != null) {
                onComplete.accept(new RunOutcome(-1L, RunStatus.SKIPPED, false, 0, 0, 0, 0,
                        "An AI pricing run is already in progress."));
            }
            return false;
        }
        abortRequested.set(false);

        long startedAt = System.currentTimeMillis();
        EconomyConfig rootConfig = EconomyConfig.get();
        AiPricingConfig config = rootConfig.aiPricing;
        AiPricingConfig.ResolvedEndpoint endpoint = config.resolveEndpoint(rootConfig.geminiGossip);

        if (!endpoint.hasCredentials()) {
            finishRun(server, eco, null, startedAt, config.dryRun(), RunStatus.ERROR, 0, 0, 0,
                    null, "No LLM endpoint/key/model configured (check ai_pricing or gemini_gossip).",
                    List.of(), List.of(), 0L, onComplete);
            return true;
        }
        if (llmClient.isCircuitOpen()) {
            finishRun(server, eco, null, startedAt, config.dryRun(), RunStatus.CIRCUIT_OPEN, 0, 0, 0,
                    null, "Circuit breaker is open after repeated LLM failures.",
                    List.of(), List.of(), 0L, onComplete);
            return true;
        }

        // Snapshot catalog prices, revision, and overrides on the server thread before entering async work.
        final long startCatalogRevision = eco.getPrices().revision();
        Map<String, MarketAnalytics.CatalogItem> catalog = new LinkedHashMap<>();
        for (PriceRegistry.PriceEntry entry : eco.getPrices().allEntries()) {
            boolean dynamicEnabled = eco.getPrices().isDynamicPricingEnabled(entry.category(), entry.dynamicPriceEnabled());
            boolean dynActive = eco.isDynamicPricingActive(entry.category(), entry.dynamicPriceEnabled());
            long effectiveBuy = eco.getEffectiveBuyPrice(entry);
            catalog.put(entry.key(), new MarketAnalytics.CatalogItem(
                    entry.key(), entry.category() != null ? entry.category() : "",
                    entry.unitBuy(), entry.unitSell(), dynamicEnabled, dynActive, effectiveBuy));
        }
        Map<String, AiPriceOverride> existingOverrides = store.snapshot();
        long cutoffMs = startedAt - TimeUnit.HOURS.toMillis(config.lookbackHours());

        TransactionLogReader.readSinceAsync(logsDir, cutoffMs, MAX_LOG_ENTRIES_PER_RUN)
                .thenCompose(entries -> {
                    if (abortRequested.get()) {
                        return CompletableFuture.completedFuture(new LoopState(
                                RunStatus.ABORTED, 0, 0, 0,
                                "Run aborted before starting.", null,
                                List.of(), List.of(), 0L));
                    }
                    MarketSnapshot market = MarketHistoryAggregator.aggregate(entries, cutoffMs);
                    if (!force && (market.totalP2pTrades() == 0 || market.latestP2pTimestampMs() <= lastProcessedP2pMs)) {
                        return CompletableFuture.completedFuture(new LoopState(
                                RunStatus.SKIPPED, 0, 0, 0,
                                "No new P2P trades since the last run.", null,
                                List.of(), List.of(), 0L));
                    }
                    LoopContext ctx = new LoopContext(config, endpoint, catalog, existingOverrides, market, startedAt);
                    List<ConversationTurn> history = new ArrayList<>();
                    history.add(ConversationTurn.user(buildInitialUserPrompt(config, market)));
                    return runStep(ctx, history, 0);
                })
                .whenComplete((state, error) -> {
                    if (error != null) {
                        Throwable cause = error.getCause() != null ? error.getCause() : error;
                        finishRun(server, eco, startCatalogRevision, startedAt, config.dryRun(), RunStatus.ERROR, 0, 0, 0,
                                null, cause.getMessage() != null ? cause.getMessage() : cause.toString(),
                                List.of(), List.of(), 0L, onComplete);
                        return;
                    }
                    finishRun(server, eco, startCatalogRevision, startedAt, config.dryRun(), state.status(), state.stepsUsed(),
                            state.inputTokens(), state.outputTokens(),
                            state.summary(), state.error(), state.audits(), state.updates(),
                            state.latestP2pMs(), onComplete);
                });
        return true;
    }

    private CompletableFuture<LoopState> runStep(LoopContext ctx, List<ConversationTurn> history, int stepIndex) {
        if (abortRequested.get()) {
            return CompletableFuture.completedFuture(abortedState(ctx, stepIndex));
        }
        if (stepIndex >= ctx.config.maxSteps()) {
            return CompletableFuture.completedFuture(new LoopState(
                    RunStatus.SUCCESS, stepIndex, ctx.inputTokens, ctx.outputTokens,
                    "Reached max_steps (" + ctx.config.maxSteps() + "). Accepted " + ctx.updates.size() + " change(s).",
                    null, List.copyOf(ctx.audits), List.copyOf(ctx.updates.values()),
                    ctx.market.latestP2pTimestampMs()));
        }

        return llmClient.sendTurn(ctx.endpoint, ctx.config.temperature(),
                        ctx.config.reasoningEffort(),
                        ctx.config.systemInstruction(), history, TOOL_SPECS)
                .thenCompose(turn -> {
                    ctx.inputTokens += turn.inputTokens();
                    ctx.outputTokens += turn.outputTokens();
                    if (abortRequested.get()) {
                        return CompletableFuture.completedFuture(abortedState(ctx, stepIndex + 1));
                    }
                    if (turn.error() != null) {
                        return CompletableFuture.completedFuture(new LoopState(
                                RunStatus.ERROR, stepIndex + 1, ctx.inputTokens, ctx.outputTokens,
                                null, turn.error(),
                                List.copyOf(ctx.audits), List.copyOf(ctx.updates.values()), 0L));
                    }
                    history.add(ConversationTurn.assistant(turn.text(), turn.toolCalls()));
                    if (turn.toolCalls().isEmpty()) {
                        String summary = (turn.text() != null && !turn.text().isBlank())
                                ? turn.text().trim()
                                : "Completed with " + ctx.updates.size() + " change(s).";
                        return CompletableFuture.completedFuture(new LoopState(
                                RunStatus.SUCCESS, stepIndex + 1, ctx.inputTokens, ctx.outputTokens,
                                summary, null,
                                List.copyOf(ctx.audits), List.copyOf(ctx.updates.values()),
                                ctx.market.latestP2pTimestampMs()));
                    }
                    for (ToolCall call : turn.toolCalls()) {
                        String resultJson = executeTool(ctx, call);
                        history.add(ConversationTurn.toolResult(call.id(), call.name(), resultJson));
                    }
                    return runStep(ctx, history, stepIndex + 1);
                });
    }

    private static LoopState abortedState(LoopContext ctx, int stepsUsed) {
        return new LoopState(
                RunStatus.ABORTED, stepsUsed, ctx.inputTokens, ctx.outputTokens,
                "Run aborted by request or shutdown (" + ctx.updates.size() + " uncommitted change(s) discarded).",
                null, List.copyOf(ctx.audits), List.of(), 0L);
    }

    private String executeTool(LoopContext ctx, ToolCall call) {
        return switch (call.name()) {
            case "get_market_overview" -> handleMarketOverview(ctx);
            case "query_market_stats" -> handleQueryMarketStats(ctx, call.arguments());
            case "analyze_items" -> handleAnalyzeItems(ctx, call.arguments());
            case "get_p2p_market_summary" -> handleMarketSummary(ctx, call.arguments());
            case "get_item_transactions" -> handleItemTransactions(ctx, call.arguments());
            case "get_current_prices" -> handleCurrentPrices(ctx, call.arguments());
            case "propose_price_change" -> handleProposePriceChange(ctx, call.arguments());
            default -> errorJson("Unknown tool: " + call.name());
        };
    }

    private String handleMarketOverview(LoopContext ctx) {
        MarketAnalytics.Overview ov = MarketAnalytics.overview(
                ctx.catalog, ctx.existingOverrides, ctx.market, ctx.config, ctx.nowMs);
        JsonObject out = new JsonObject();
        out.addProperty("catalog_items", ov.catalogItems());
        out.addProperty("traded_items", ov.tradedItems());
        out.addProperty("total_p2p_trades", ov.totalP2pTrades());
        out.addProperty("total_p2p_quantity", ov.totalP2pQuantity());
        out.addProperty("total_shop_buy_qty", ov.totalShopBuyQty());
        out.addProperty("total_shop_sell_qty", ov.totalShopSellQty());

        JsonObject breakdown = new JsonObject();
        for (Map.Entry<String, Integer> e : ov.eligibilityBreakdown().entrySet()) {
            if (e.getValue() > 0 || "eligible".equals(e.getKey())) {
                breakdown.addProperty(e.getKey(), e.getValue());
            }
        }
        out.add("eligibility_breakdown", breakdown);
        out.add("top_overpriced_in_shop", diagnosticsSummaryArray(ov.topOverpricedInShop()));
        out.add("top_underpriced_in_shop", diagnosticsSummaryArray(ov.topUnderpricedInShop()));
        out.add("top_shop_imbalance", diagnosticsSummaryArray(ov.topShopImbalance()));
        return out.toString();
    }

    private String handleQueryMarketStats(LoopContext ctx, JsonObject args) {
        boolean eligibleOnly = getBoolean(args, "eligible_only", false);
        String category = getString(args, "category", "");
        int minTrades = Math.max(0, getInt(args, "min_trades", 0));
        double minGapPct = Math.max(0.0, getDouble(args, "min_gap_pct", 0.0));
        String direction = getString(args, "direction", "any");
        String sortBy = getString(args, "sort_by", "gap_pct");
        int limit = getInt(args, "limit", 20);

        List<MarketAnalytics.ItemDiagnostic> rows = MarketAnalytics.query(
                ctx.catalog, ctx.existingOverrides, ctx.market, ctx.config, ctx.nowMs,
                eligibleOnly, category, minTrades, minGapPct, direction, sortBy, limit);
        JsonObject out = new JsonObject();
        out.addProperty("count", rows.size());
        out.add("items", diagnosticsSummaryArray(rows));
        return out.toString();
    }

    private String handleAnalyzeItems(LoopContext ctx, JsonObject args) {
        JsonArray arr = new JsonArray();
        if (args != null && args.has("market_keys") && args.get("market_keys").isJsonArray()) {
            int count = 0;
            for (JsonElement el : args.getAsJsonArray("market_keys")) {
                if (!el.isJsonPrimitive() || count >= 15) continue;
                String key = el.getAsString().trim();
                MarketAnalytics.CatalogItem info = ctx.catalog.get(key);
                if (info == null) continue;
                count++;
                MarketAnalytics.ItemDiagnostic d = MarketAnalytics.diagnose(
                        info, ctx.existingOverrides.get(key), ctx.market.items().get(key), ctx.config, ctx.nowMs);
                arr.add(diagnosticFullJson(d));
            }
        }
        JsonObject out = new JsonObject();
        out.add("analyses", arr);
        return out.toString();
    }

    private static JsonArray diagnosticsSummaryArray(List<MarketAnalytics.ItemDiagnostic> rows) {
        JsonArray arr = new JsonArray();
        for (MarketAnalytics.ItemDiagnostic d : rows) {
            JsonObject obj = new JsonObject();
            obj.addProperty("market_key", d.marketKey());
            obj.addProperty("category", d.category());
            obj.addProperty("p2p_trades", d.p2pTrades());
            obj.addProperty("p2p_quantity", d.p2pQuantity());
            obj.addProperty("unique_traders", d.uniqueTraders());
            obj.addProperty("vwap", round2(d.vwap()));
            obj.addProperty("median_unit", round2(d.medianUnit()));
            obj.addProperty("current_buy", d.currentBuy());
            obj.addProperty("current_sell", d.currentSell());
            obj.addProperty("gap_pct", round2(d.gapPct()));
            obj.addProperty("shop_imbalance", round2(d.shopImbalance()));
            obj.addProperty("volatility_pct", round2(d.volatilityPct()));
            obj.addProperty("eligible", d.eligible());
            if (d.blockedReason() != null) obj.addProperty("blocked_reason", d.blockedReason());
            arr.add(obj);
        }
        return arr;
    }

    private static JsonObject diagnosticFullJson(MarketAnalytics.ItemDiagnostic d) {
        JsonObject obj = new JsonObject();
        obj.addProperty("market_key", d.marketKey());
        obj.addProperty("category", d.category());
        obj.addProperty("p2p_trades", d.p2pTrades());
        obj.addProperty("p2p_quantity", d.p2pQuantity());
        obj.addProperty("unique_buyers", d.uniqueBuyers());
        obj.addProperty("unique_sellers", d.uniqueSellers());
        obj.addProperty("unique_traders", d.uniqueTraders());
        obj.addProperty("vwap", round2(d.vwap()));
        obj.addProperty("median_unit", round2(d.medianUnit()));
        obj.addProperty("trimmed_mean", round2(d.trimmedMean()));
        obj.addProperty("min_unit", round2(d.minUnit()));
        obj.addProperty("max_unit", round2(d.maxUnit()));
        obj.addProperty("q1", round2(d.q1()));
        obj.addProperty("q3", round2(d.q3()));
        obj.addProperty("iqr", round2(d.iqr()));
        obj.addProperty("outlier_count", d.outlierCount());
        obj.addProperty("volatility_pct", round2(d.volatilityPct()));
        obj.addProperty("trend_pct", round2(d.trendPct()));
        obj.addProperty("recent_half_vwap", round2(d.recentHalfVwap()));
        obj.addProperty("unique_pairs", d.uniquePairs());
        obj.addProperty("top_pair_share_pct", round2(d.topPairSharePct()));
        obj.addProperty("shop_buy_qty", d.shopBuyQty());
        obj.addProperty("shop_sell_qty", d.shopSellQty());
        obj.addProperty("shop_imbalance", round2(d.shopImbalance()));
        obj.addProperty("current_buy", d.currentBuy());
        obj.addProperty("current_sell", d.currentSell());
        obj.addProperty("gap_pct", round2(d.gapPct()));
        obj.addProperty("eligible", d.eligible());
        if (d.blockedReason() != null) obj.addProperty("blocked_reason", d.blockedReason());

        MarketAnalytics.FeasibleBounds fb = d.feasibleBounds();
        JsonObject bounds = new JsonObject();
        if (fb.buyMin() != null) bounds.addProperty("buy_min", fb.buyMin());
        if (fb.buyMax() != null) bounds.addProperty("buy_max", fb.buyMax());
        if (fb.sellMin() != null) bounds.addProperty("sell_min", fb.sellMin());
        if (fb.sellMax() != null) bounds.addProperty("sell_max", fb.sellMax());
        bounds.addProperty("can_buy_move", fb.canBuyMove());
        bounds.addProperty("can_sell_move", fb.canSellMove());
        if (fb.maxSellAtBuyMin() != null) bounds.addProperty("max_sell_at_buy_min", fb.maxSellAtBuyMin());
        if (fb.maxSellAtBuyMax() != null) bounds.addProperty("max_sell_at_buy_max", fb.maxSellAtBuyMax());
        obj.add("feasible_bounds", bounds);
        return obj;
    }

    private String handleMarketSummary(LoopContext ctx, JsonObject args) {
        int limit = getInt(args, "limit", 20);
        String sortBy = getString(args, "sort_by", "p2p_trades");
        JsonArray arr = new JsonArray();
        for (ItemMarketStats s : ctx.market.topItems(limit, sortBy)) {
            MarketAnalytics.CatalogItem info = ctx.catalog.get(s.marketKey());
            if (info == null) continue;
            JsonObject obj = new JsonObject();
            obj.addProperty("market_key", s.marketKey());
            obj.addProperty("p2p_trades", s.p2pTradeCount());
            obj.addProperty("p2p_quantity", s.p2pTotalQuantity());
            obj.addProperty("unique_buyers", s.uniqueBuyers());
            obj.addProperty("unique_sellers", s.uniqueSellers());
            obj.addProperty("unique_traders", s.uniqueTraders());
            obj.addProperty("vwap", round2(s.vwap()));
            obj.addProperty("median_unit", round2(s.medianUnitPrice()));
            obj.addProperty("min_unit", round2(s.minUnitPrice()));
            obj.addProperty("max_unit", round2(s.maxUnitPrice()));
            obj.addProperty("shop_buy_qty", s.shopBuyQuantity());
            obj.addProperty("shop_sell_qty", s.shopSellQuantity());
            obj.addProperty("base_buy", info.baseBuy());
            obj.addProperty("base_sell", info.baseSell());
            obj.addProperty("dynamic_price_enabled", info.dynamicEnabled());
            arr.add(obj);
        }
        JsonObject out = new JsonObject();
        out.addProperty("total_p2p_trades", ctx.market.totalP2pTrades());
        out.add("items", arr);
        return out.toString();
    }

    private String handleItemTransactions(LoopContext ctx, JsonObject args) {
        String key = getString(args, "market_key", "");
        int limit = Math.clamp(getInt(args, "limit", 15), 1, 40);
        ItemMarketStats stats = ctx.market.items().get(key);
        if (stats == null) {
            return errorJson("No transactions found in lookback window for " + key);
        }
        JsonArray arr = new JsonArray();
        int count = 0;
        for (AnonymizedTrade t : stats.recentTrades()) {
            if (count++ >= limit) break;
            JsonObject obj = new JsonObject();
            obj.addProperty("timestamp_ms", t.timestampMs());
            obj.addProperty("kind", t.kind());
            obj.addProperty("source", t.source());
            obj.addProperty("quantity", t.quantity());
            obj.addProperty("total_amount", t.totalAmount());
            obj.addProperty("unit_price", round2(t.unitPrice()));
            obj.addProperty("actor", t.actor());
            obj.addProperty("counterparty", t.counterparty());
            arr.add(obj);
        }
        JsonObject out = new JsonObject();
        out.addProperty("market_key", key);
        out.add("trades", arr);
        return out.toString();
    }

    private String handleCurrentPrices(LoopContext ctx, JsonObject args) {
        JsonArray arr = new JsonArray();
        if (args.has("market_keys") && args.get("market_keys").isJsonArray()) {
            for (JsonElement el : args.getAsJsonArray("market_keys")) {
                if (!el.isJsonPrimitive()) continue;
                String key = el.getAsString();
                MarketAnalytics.CatalogItem info = ctx.catalog.get(key);
                if (info == null) continue;
                AiPriceOverride ov = ctx.updates.getOrDefault(key, ctx.existingOverrides.get(key));
                JsonObject obj = new JsonObject();
                obj.addProperty("market_key", key);
                obj.addProperty("base_buy", info.baseBuy());
                obj.addProperty("base_sell", info.baseSell());
                if (ov != null && ov.buyPrice() != null) obj.addProperty("ai_buy_override", ov.buyPrice());
                if (ov != null && ov.sellPrice() != null) obj.addProperty("ai_sell_override", ov.sellPrice());
                obj.addProperty("current_effective_buy", info.effectiveBuy());
                obj.addProperty("dynamic_price_enabled", info.dynamicEnabled());
                obj.addProperty("dynamic_pricing_active", info.dynamicActive());
                arr.add(obj);
            }
        }
        JsonObject out = new JsonObject();
        out.add("prices", arr);
        return out.toString();
    }

    private String handleProposePriceChange(LoopContext ctx, JsonObject args) {
        String key = getString(args, "market_key", "").trim();
        Long newBuy;
        Long newSell;
        try {
            newBuy = getExactNullableLong(args, "new_buy");
            newSell = getExactNullableLong(args, "new_sell");
        } catch (IllegalArgumentException ex) {
            return errorJson(ex.getMessage());
        }
        String reason = getString(args, "reason", "");

        MarketAnalytics.CatalogItem info = ctx.catalog.get(key);
        if (info == null) {
            ctx.audits.add(new AuditEntry(key, null, newBuy, null, newSell,
                    AuditOutcome.REJECTED, reason, "Unknown market_key."));
            return errorJson("Unknown market_key: " + key);
        }
        if (ctx.updates.containsKey(key)) {
            return errorJson("Already updated " + key + " during this run.");
        }

        AiPriceOverride existing = ctx.existingOverrides.get(key);
        ItemMarketStats stats = ctx.market.items().get(key);
        AiPriceGuardrails.Proposal proposal = new AiPriceGuardrails.Proposal(key, newBuy, newSell, reason);
        AiPriceGuardrails.Evaluation eval = AiPriceGuardrails.evaluate(
                proposal, info.baseBuy(), info.baseSell(), info.dynamicEnabled(), existing, stats,
                ctx.config, ctx.updates.size(), ctx.nowMs);

        ctx.audits.add(new AuditEntry(
                key,
                eval.oldBuy() != null ? eval.oldBuy() : (info.baseBuy() > 0 ? info.baseBuy() : null),
                eval.accepted() ? eval.newBuy() : newBuy,
                eval.oldSell() != null ? eval.oldSell() : (info.baseSell() > 0 ? info.baseSell() : null),
                eval.accepted() ? eval.newSell() : newSell,
                eval.outcome(),
                reason,
                eval.note()
        ));

        JsonObject res = new JsonObject();
        res.addProperty("market_key", key);
        res.addProperty("accepted", eval.accepted());
        res.addProperty("outcome", eval.outcome().name());
        if (eval.newBuy() != null) res.addProperty("applied_buy", eval.newBuy());
        if (eval.newSell() != null) res.addProperty("applied_sell", eval.newSell());
        if (eval.note() != null) res.addProperty("note", eval.note());

        if (eval.accepted()) {
            ctx.updates.put(key, new AiPriceOverride(
                    key, eval.newBuy(), eval.newSell(), ctx.nowMs, reason));
        }
        return res.toString();
    }

    private void finishRun(
            MinecraftServer server,
            EconomyManager eco,
            @Nullable Long expectedCatalogRevision,
            long startedAt,
            boolean dryRun,
            RunStatus status,
            int stepsUsed,
            int inputTokens,
            int outputTokens,
            @Nullable String summary,
            @Nullable String error,
            List<AuditEntry> audits,
            List<AiPriceOverride> updates,
            long latestP2pMs,
            @Nullable Consumer<RunOutcome> onComplete
    ) {
        server.execute(() -> {
            try {
                if (retired.get()) {
                    LOGGER.info("[EconomyCraft-AiPricing] Discarding completion from retired pricing service.");
                    return;
                }
                RunStatus finalStatus = status;
                String finalSummary = summary;
                String finalError = error;
                if (finalStatus == RunStatus.SUCCESS && abortRequested.get()) {
                    finalStatus = RunStatus.ABORTED;
                    finalSummary = "Run aborted before committing updates.";
                } else if (finalStatus == RunStatus.SUCCESS
                        && expectedCatalogRevision != null
                        && eco.getPrices().revision() != expectedCatalogRevision) {
                    finalStatus = RunStatus.ABORTED;
                    finalSummary = "Catalog prices changed while run was in flight; pending updates discarded.";
                }
                long finishedAt = System.currentTimeMillis();
                List<AiPriceOverride> toCommit = (!dryRun && finalStatus == RunStatus.SUCCESS) ? updates : List.of();
                List<AuditEntry> persistedAudits = (toCommit.isEmpty() && !dryRun)
                        ? downgradeUncommittedAudits(audits, finalStatus)
                        : audits;
                RunRecord record = new RunRecord(startedAt, finishedAt, dryRun, finalStatus, stepsUsed,
                        inputTokens, outputTokens, finalSummary, finalError);
                long runId = store.recordRunAndApply(record, persistedAudits, toCommit);
                if (finalStatus == RunStatus.SUCCESS && latestP2pMs > lastProcessedP2pMs) {
                    lastProcessedP2pMs = latestP2pMs;
                }
                if (finalStatus == RunStatus.ERROR || finalStatus == RunStatus.CIRCUIT_OPEN) {
                    LOGGER.warn("[EconomyCraft-AiPricing] Run #{} finished with {} (tokens={}/{}): {}",
                            runId, finalStatus, inputTokens, outputTokens, finalError);
                } else {
                    LOGGER.info("[EconomyCraft-AiPricing] Run #{} finished ({}, dry_run={}, steps={}, tokens={}/{}, proposals={}, applied={}): {}",
                            runId, finalStatus, dryRun, stepsUsed, inputTokens, outputTokens, persistedAudits.size(), toCommit.size(), finalSummary);
                }
                if (onComplete != null) {
                    String msg = finalStatus == RunStatus.ERROR || finalStatus == RunStatus.CIRCUIT_OPEN
                            ? (finalError != null ? finalError : finalStatus.name())
                            : (finalSummary != null ? finalSummary : finalStatus.name());
                    onComplete.accept(new RunOutcome(runId, finalStatus, dryRun, stepsUsed,
                            inputTokens, outputTokens, toCommit.size(), msg));
                }
            } catch (IllegalStateException e) {
                LOGGER.warn("[EconomyCraft-AiPricing] Skipping final record write (database closed during shutdown?): {}",
                        e.getMessage());
            } finally {
                running.set(false);
            }
        });
    }

    private static List<AuditEntry> downgradeUncommittedAudits(List<AuditEntry> audits, RunStatus status) {
        if (audits.isEmpty()) return audits;
        String suffix = "run ended with " + status.name() + "; update not applied";
        List<AuditEntry> out = new ArrayList<>(audits.size());
        for (AuditEntry entry : audits) {
            if (entry.outcome() == AuditOutcome.APPLIED || entry.outcome() == AuditOutcome.CLAMPED_AND_APPLIED) {
                String note = entry.guardrailNote() == null || entry.guardrailNote().isBlank()
                        ? suffix
                        : entry.guardrailNote() + "; " + suffix;
                out.add(new AuditEntry(entry.marketKey(), entry.oldBuy(), entry.newBuy(),
                        entry.oldSell(), entry.newSell(), AuditOutcome.NOT_APPLIED, entry.reason(), note));
            } else {
                out.add(entry);
            }
        }
        return out;
    }

    private static String buildInitialUserPrompt(AiPricingConfig config, MarketSnapshot market) {
        return "Analyze the last " + config.lookbackHours() + " hour(s) of P2P and server shop activity "
                + "(" + market.totalP2pTrades() + " P2P trades across " + market.items().size() + " item(s)). "
                + "Constraints: max_changes_per_run=" + config.maxChangesPerRun()
                + ", max_percent_change=" + Math.round(config.maxPercentChangePerRun() * 100) + "%"
                + ", base_bounds=[" + config.minMultiplierVsBase() + "x, " + config.maxMultiplierVsBase() + "x]"
                + ", min_unique_traders=" + config.minUniqueTraders()
                + ", min_trade_count=" + config.minTradeCount()
                + ", min_buy_sell_spread=" + Math.round(config.minBuySellSpread() * 100) + "%"
                + ", dry_run=" + config.dryRun() + ". "
                + (config.dryRun()
                        ? "Even with dry_run=true, ALWAYS call propose_price_change for each change you recommend (the server logs simulated proposals without altering live prices). "
                        : "")
                + "Start by calling get_market_overview.";
    }

    private static List<ToolSpec> buildToolSpecs() {
        List<ToolSpec> specs = new ArrayList<>();

        specs.add(new ToolSpec("get_market_overview",
                "Whole-picture snapshot over the full dataset: volume totals, eligibility breakdown (eligible vs disabled/insufficient_trades/insufficient_traders/on_cooldown/integer_locked), top overpriced/underpriced eligible items, and top /shop vs /sell imbalances.",
                objectSchema(new JsonObject(), List.of())));

        JsonObject queryProps = new JsonObject();
        queryProps.add("eligible_only", schemaProp("boolean", "If true, return only items that can legally change right now."));
        queryProps.add("category", schemaProp("string", "Optional catalog category filter."));
        queryProps.add("min_trades", schemaProp("integer", "Minimum P2P trade count."));
        queryProps.add("min_gap_pct", schemaProp("number", "Minimum absolute percent gap between P2P VWAP and current shop price."));
        queryProps.add("direction", schemaProp("string", "Filter direction: overpriced, underpriced, or any."));
        queryProps.add("sort_by", schemaProp("string", "Sort order: gap_pct, p2p_volume, p2p_trades, shop_imbalance, or volatility."));
        queryProps.add("limit", schemaProp("integer", "Max items to return (1-50)."));
        specs.add(new ToolSpec("query_market_stats",
                "Preset filter/sort analytics template over all traded items (computed deterministically over the full snapshot).",
                objectSchema(queryProps, List.of())));

        JsonObject analyzeProps = new JsonObject();
        JsonObject analyzeKeys = new JsonObject();
        analyzeKeys.addProperty("type", "array");
        analyzeKeys.addProperty("description", "Up to 15 market keys to run full statistical diagnostics on.");
        JsonObject analyzeStr = new JsonObject();
        analyzeStr.addProperty("type", "string");
        analyzeKeys.add("items", analyzeStr);
        analyzeProps.add("market_keys", analyzeKeys);
        specs.add(new ToolSpec("analyze_items",
                "Deep statistical report per item: trimmed mean, quartiles/IQR, outlier count, volatility, price trend, shop imbalance, eligibility reason, and exact feasible integer bounds.",
                objectSchema(analyzeProps, List.of("market_keys"))));

        JsonObject summaryProps = new JsonObject();
        summaryProps.add("limit", schemaProp("integer", "Max items to return (1-50)."));
        summaryProps.add("sort_by", schemaProp("string", "Sort order: p2p_trades, p2p_volume, or shop_volume."));
        specs.add(new ToolSpec("get_p2p_market_summary",
                "Returns aggregated P2P trade stats (VWAP, median, unique traders) and /shop + /sell volume.",
                objectSchema(summaryProps, List.of())));

        JsonObject txProps = new JsonObject();
        txProps.add("market_key", schemaProp("string", "Catalog market key (e.g. minecraft:diamond)."));
        txProps.add("limit", schemaProp("integer", "Max recent trades to return (1-40)."));
        specs.add(new ToolSpec("get_item_transactions",
                "Returns anonymized recent P2P and server shop transactions for one item.",
                objectSchema(txProps, List.of("market_key"))));

        JsonObject priceProps = new JsonObject();
        JsonObject keyArr = new JsonObject();
        keyArr.addProperty("type", "array");
        keyArr.addProperty("description", "List of catalog market keys to inspect.");
        JsonObject strItems = new JsonObject();
        strItems.addProperty("type", "string");
        keyArr.add("items", strItems);
        priceProps.add("market_keys", keyArr);
        specs.add(new ToolSpec("get_current_prices",
                "Returns base prices.json values, active AI overrides, and current effective /shop buy prices.",
                objectSchema(priceProps, List.of("market_keys"))));

        JsonObject propProps = new JsonObject();
        propProps.add("market_key", schemaProp("string", "Catalog market key to adjust."));
        propProps.add("new_buy", schemaProp("integer", "Proposed new base /shop buy price (omit if unchanged)."));
        propProps.add("new_sell", schemaProp("integer", "Proposed new base /sell sell price (omit if unchanged)."));
        propProps.add("reason", schemaProp("string", "Concise evidence-based reason citing P2P stats."));
        specs.add(new ToolSpec("propose_price_change",
                "Submits a price adjustment for one item. Guardrails validate immediately and return accepted/clamped/rejected status.",
                objectSchema(propProps, List.of("market_key", "reason"))));

        return List.copyOf(specs);
    }

    private static JsonObject objectSchema(JsonObject properties, List<String> required) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        if (!required.isEmpty()) {
            JsonArray req = new JsonArray();
            for (String r : required) req.add(r);
            schema.add("required", req);
        }
        return schema;
    }

    private static JsonObject schemaProp(String type, String description) {
        JsonObject prop = new JsonObject();
        prop.addProperty("type", type);
        prop.addProperty("description", description);
        return prop;
    }

    private static String errorJson(String message) {
        JsonObject obj = new JsonObject();
        obj.addProperty("error", message);
        return obj.toString();
    }

    private static String getString(JsonObject obj, String key, String fallback) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return fallback;
        return obj.get(key).getAsString();
    }

    private static int getInt(JsonObject obj, String key, int fallback) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return fallback;
        try {
            return obj.get(key).getAsInt();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static boolean getBoolean(JsonObject obj, String key, boolean fallback) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return fallback;
        try {
            return obj.get(key).getAsBoolean();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static double getDouble(JsonObject obj, String key, double fallback) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return fallback;
        try {
            double v = obj.get(key).getAsDouble();
            return Double.isFinite(v) ? v : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    @Nullable
    static Long getExactNullableLong(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return null;
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException(key + " must be an exact integer.");
        }
        try {
            BigDecimal bd = new BigDecimal(el.getAsString());
            return bd.longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be an exact integer within 64-bit range.");
        }
    }

    static double round2(double value) {
        if (!Double.isFinite(value)) return 0.0;
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private static final class LoopContext {
        final AiPricingConfig config;
        final AiPricingConfig.ResolvedEndpoint endpoint;
        final Map<String, MarketAnalytics.CatalogItem> catalog;
        final Map<String, AiPriceOverride> existingOverrides;
        final MarketSnapshot market;
        final long nowMs;
        final List<AuditEntry> audits = new ArrayList<>();
        final Map<String, AiPriceOverride> updates = new LinkedHashMap<>();
        int inputTokens = 0;
        int outputTokens = 0;

        LoopContext(AiPricingConfig config, AiPricingConfig.ResolvedEndpoint endpoint,
                    Map<String, MarketAnalytics.CatalogItem> catalog, Map<String, AiPriceOverride> existingOverrides,
                    MarketSnapshot market, long nowMs) {
            this.config = config;
            this.endpoint = endpoint;
            this.catalog = catalog;
            this.existingOverrides = existingOverrides;
            this.market = market;
            this.nowMs = nowMs;
        }
    }

    private record LoopState(
            RunStatus status,
            int stepsUsed,
            int inputTokens,
            int outputTokens,
            @Nullable String summary,
            @Nullable String error,
            List<AuditEntry> audits,
            List<AiPriceOverride> updates,
            long latestP2pMs
    ) {}

    public record RunOutcome(
            long runId,
            RunStatus status,
            boolean dryRun,
            int stepsUsed,
            int inputTokens,
            int outputTokens,
            int proposedChanges,
            String message
    ) {}
}
