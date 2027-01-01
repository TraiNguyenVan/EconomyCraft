package com.reazip.economycraft.pi.reprice;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.reazip.economycraft.EconomyManager;
import com.reazip.economycraft.PriceRegistry;
import com.reazip.economycraft.pi.agent.PiAgentTool;
import com.reazip.economycraft.pi.ai.PiToolDefinition;
import net.minecraft.server.MinecraftServer;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal Pi-style toolset giving the repricing agent read access to shop/market state
 * and guarded server-thread write access to {@link PriceRegistry}.
 */
public final class RepricingTools {
    private static final Gson GSON = new Gson();

    public record PriceChange(
            String key,
            long oldBuy,
            long newBuy,
            long oldSell,
            long newSell,
            boolean applied,
            String reason
    ) {}

    private final MinecraftServer server;
    private final EconomyManager manager;
    private final RepricingGuardrails guardrails;
    private final boolean dryRun;
    private final AtomicInteger changedCount = new AtomicInteger(0);
    private final List<PriceChange> changes = new CopyOnWriteArrayList<>();

    public RepricingTools(
            MinecraftServer server,
            EconomyManager manager,
            RepricingGuardrails guardrails,
            boolean dryRun
    ) {
        this.server = server;
        this.manager = manager;
        this.guardrails = guardrails;
        this.dryRun = dryRun;
    }

    public List<PriceChange> changes() {
        return List.copyOf(changes);
    }

    public List<PiAgentTool> buildTools() {
        return List.of(
                listCategoriesTool(),
                getShopPricesTool(),
                getMarketSummaryTool(),
                setItemPriceTool()
        );
    }

    private PiAgentTool listCategoriesTool() {
        PiToolDefinition def = new PiToolDefinition(
                "list_categories",
                "List all shop categories and how many items each contains.",
                PiToolDefinition.emptyObjectSchema()
        );
        return new PiAgentTool() {
            @Override
            public PiToolDefinition definition() {
                return def;
            }

            @Override
            public ToolExecutionResult execute(JsonObject arguments) {
                PriceRegistry registry = manager.getPrices();
                JsonArray arr = new JsonArray();
                for (String top : registry.allTopCategories()) {
                    JsonObject obj = new JsonObject();
                    obj.addProperty("category", top);
                    obj.addProperty("item_count", registry.categoryItemCount(top));
                    obj.addProperty("dynamic_pricing_enabled", registry.isCategoryDynamicPricingEnabled(top));
                    JsonArray subs = new JsonArray();
                    for (String sub : registry.allSubcategories(top)) {
                        subs.add(top + "." + sub);
                    }
                    obj.add("subcategories", subs);
                    arr.add(obj);
                }
                return ToolExecutionResult.ok(GSON.toJson(arr));
            }
        };
    }

    private PiAgentTool getShopPricesTool() {
        JsonObject props = new JsonObject();
        props.add("category", PiToolDefinition.prop("string", "Optional category filter (e.g. 'ores' or 'blocks.wood')."));
        props.add("query", PiToolDefinition.prop("string", "Optional substring filter on item key or name."));
        props.add("limit", PiToolDefinition.prop("integer", "Maximum items to return (default 40, max 100)."));
        PiToolDefinition def = new PiToolDefinition(
                "get_shop_prices",
                "Inspect current base and effective buy/sell prices for shop items.",
                PiToolDefinition.objectSchema(props)
        );
        return new PiAgentTool() {
            @Override
            public PiToolDefinition definition() {
                return def;
            }

            @Override
            public ToolExecutionResult execute(JsonObject arguments) {
                String category = arguments.has("category") && !arguments.get("category").isJsonNull()
                        ? arguments.get("category").getAsString().trim() : null;
                String query = arguments.has("query") && !arguments.get("query").isJsonNull()
                        ? arguments.get("query").getAsString().trim() : "";
                int limit = arguments.has("limit") && !arguments.get("limit").isJsonNull()
                        ? Math.clamp(arguments.get("limit").getAsInt(), 1, 100) : 40;

                PriceRegistry registry = manager.getPrices();
                List<PriceRegistry.PriceEntry> entries = query.isEmpty()
                        ? (category == null || category.isEmpty() ? registry.allEntries() : registry.allByCategory(category))
                        : registry.searchAll(query, (category == null || category.isEmpty()) ? null : category);

                JsonArray arr = new JsonArray();
                int count = 0;
                for (PriceRegistry.PriceEntry e : entries) {
                    if (count >= limit) break;
                    JsonObject obj = new JsonObject();
                    obj.addProperty("key", e.key());
                    obj.addProperty("category", e.category());
                    obj.addProperty("unit_buy", e.unitBuy());
                    obj.addProperty("effective_buy", manager.getEffectiveBuyPrice(e));
                    obj.addProperty("unit_sell", e.unitSell());
                    obj.addProperty("dynamic_pricing_enabled", registry.isDynamicPricingEnabled(e));
                    arr.add(obj);
                    count++;
                }
                JsonObject out = new JsonObject();
                out.addProperty("total_matched", entries.size());
                out.addProperty("returned", count);
                out.add("items", arr);
                return ToolExecutionResult.ok(GSON.toJson(out));
            }
        };
    }

    private PiAgentTool getMarketSummaryTool() {
        PiToolDefinition def = new PiToolDefinition(
                "get_market_summary",
                "Read macro economy indicators: dynamic price multiplier, median active player balance, online player count, and catalog size.",
                PiToolDefinition.emptyObjectSchema()
        );
        return new PiAgentTool() {
            @Override
            public PiToolDefinition definition() {
                return def;
            }

            @Override
            public ToolExecutionResult execute(JsonObject arguments) {
                JsonObject summary = new JsonObject();
                summary.addProperty("dynamic_price_multiplier", manager.getDynamicPriceMultiplier());
                summary.addProperty("median_active_balance", manager.getMedianBalance());
                summary.addProperty("online_players", server.getPlayerList().getPlayerCount());
                summary.addProperty("total_shop_items", manager.getPrices().allEntries().size());
                summary.addProperty("dry_run", dryRun);
                return ToolExecutionResult.ok(GSON.toJson(summary));
            }
        };
    }

    private PiAgentTool setItemPriceTool() {
        JsonObject props = new JsonObject();
        props.add("key", PiToolDefinition.prop("string", "Exact item key from get_shop_prices (e.g. 'minecraft:diamond')."));
        props.add("unit_buy", PiToolDefinition.prop("integer", "New unit_buy price (0 disables buying)."));
        props.add("unit_sell", PiToolDefinition.prop("integer", "New unit_sell price (0 disables selling; must be <= unit_buy if both > 0)."));
        props.add("reason", PiToolDefinition.prop("string", "Short justification for the price adjustment."));
        PiToolDefinition def = new PiToolDefinition(
                "set_item_price",
                "Update unit_buy and unit_sell for a single shop item subject to server guardrails.",
                PiToolDefinition.objectSchema(props, "key", "unit_buy", "unit_sell", "reason")
        );
        return new PiAgentTool() {
            @Override
            public PiToolDefinition definition() {
                return def;
            }

            @Override
            public ToolExecutionResult execute(JsonObject arguments) {
                String key = arguments.has("key") ? arguments.get("key").getAsString().trim() : "";
                if (key.isEmpty()) {
                    return ToolExecutionResult.error("Missing 'key'");
                }
                long proposedBuy = arguments.has("unit_buy") ? arguments.get("unit_buy").getAsLong() : -1L;
                long proposedSell = arguments.has("unit_sell") ? arguments.get("unit_sell").getAsLong() : -1L;
                String reason = arguments.has("reason") ? arguments.get("reason").getAsString().trim() : "";

                PriceRegistry registry = manager.getPrices();
                PriceRegistry.PriceEntry entry = registry.findByKey(key);
                if (entry == null) {
                    return ToolExecutionResult.error("Unknown shop item key: " + key);
                }

                RepricingGuardrails.ValidationResult check = guardrails.validate(
                        registry.isDynamicPricingEnabled(entry),
                        entry.unitBuy(),
                        entry.unitSell(),
                        proposedBuy,
                        proposedSell,
                        changedCount.get()
                );
                if (!check.allowed()) {
                    return ToolExecutionResult.error("Rejected for " + key + ": " + check.reason());
                }

                boolean applied = false;
                if (!dryRun) {
                    CompletableFuture<Boolean> writeFuture = new CompletableFuture<>();
                    server.execute(() -> {
                        try {
                            boolean ok = registry.upsert(
                                    entry.key(),
                                    entry.category(),
                                    entry.stack(),
                                    check.clampedBuy(),
                                    check.clampedSell(),
                                    entry.customItem(),
                                    entry.dynamicPriceEnabled()
                            );
                            writeFuture.complete(ok);
                        } catch (Exception ex) {
                            writeFuture.completeExceptionally(ex);
                        }
                    });
                    applied = writeFuture.join();
                    if (!applied) {
                        return ToolExecutionResult.error("PriceRegistry.upsert failed for " + key);
                    }
                }

                changedCount.incrementAndGet();
                changes.add(new PriceChange(
                        key, entry.unitBuy(), check.clampedBuy(), entry.unitSell(), check.clampedSell(), applied, reason
                ));

                JsonObject resp = new JsonObject();
                resp.addProperty("status", applied ? "applied" : "dry_run_proposed");
                resp.addProperty("key", key);
                resp.addProperty("unit_buy", check.clampedBuy());
                resp.addProperty("unit_sell", check.clampedSell());
                resp.addProperty("note", check.reason());
                return ToolExecutionResult.ok(GSON.toJson(resp));
            }
        };
    }
}
