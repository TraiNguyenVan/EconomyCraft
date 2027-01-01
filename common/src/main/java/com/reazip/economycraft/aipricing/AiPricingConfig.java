package com.reazip.economycraft.aipricing;

import com.google.gson.TypeAdapter;
import com.google.gson.annotations.JsonAdapter;
import com.google.gson.annotations.SerializedName;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import com.mojang.logging.LogUtils;
import com.reazip.economycraft.gossip.GossipConfig;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.function.Function;

/**
 * Configuration for the AI-driven agentic market pricing loop.
 *
 * <p>Maps to the {@code "ai_pricing"} section in {@code config.json}. When {@code base_url},
 * {@code api_key}, or {@code model} are left blank, the loop inherits them from
 * {@code gemini_gossip}.
 */
@JsonAdapter(AiPricingConfig.Adapter.class)
public record AiPricingConfig(
        @SerializedName("enabled") boolean enabled,
        @SerializedName("dry_run") boolean dryRun,
        @SerializedName("interval_minutes") int intervalMinutes,
        @SerializedName("lookback_hours") int lookbackHours,
        @SerializedName("max_steps") int maxSteps,
        @SerializedName("max_changes_per_run") int maxChangesPerRun,
        @SerializedName("max_percent_change_per_run") double maxPercentChangePerRun,
        @SerializedName("min_multiplier_vs_base") double minMultiplierVsBase,
        @SerializedName("max_multiplier_vs_base") double maxMultiplierVsBase,
        @SerializedName("min_unique_traders") int minUniqueTraders,
        @SerializedName("min_trade_count") int minTradeCount,
        @SerializedName("min_buy_sell_spread") double minBuySellSpread,
        @SerializedName("item_cooldown_minutes") int itemCooldownMinutes,
        @SerializedName("base_url") String baseUrl,
        @SerializedName("api_key") String apiKey,
        @SerializedName("model") String model,
        @SerializedName("temperature") double temperature,
        @SerializedName("reasoning_effort") String reasoningEffort,
        @SerializedName("system_instruction") String systemInstruction
) {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final boolean DEFAULT_ENABLED = false;
    public static final boolean DEFAULT_DRY_RUN = true;
    public static final int DEFAULT_INTERVAL_MINUTES = 60;
    public static final int DEFAULT_LOOKBACK_HOURS = 24;
    public static final int DEFAULT_MAX_STEPS = 8;
    public static final int DEFAULT_MAX_CHANGES_PER_RUN = 15;
    public static final double DEFAULT_MAX_PERCENT_CHANGE_PER_RUN = 0.15;
    public static final double DEFAULT_MIN_MULTIPLIER_VS_BASE = 0.50;
    public static final double DEFAULT_MAX_MULTIPLIER_VS_BASE = 3.00;
    public static final int DEFAULT_MIN_UNIQUE_TRADERS = 2;
    public static final int DEFAULT_MIN_TRADE_COUNT = 3;
    public static final double DEFAULT_MIN_BUY_SELL_SPREAD = 0.10;
    public static final int DEFAULT_ITEM_COOLDOWN_MINUTES = 60;
    public static final String DEFAULT_BASE_URL = "";
    public static final String DEFAULT_API_KEY = "";
    public static final String DEFAULT_MODEL = "";
    public static final double DEFAULT_TEMPERATURE = 0.2;
    public static final String DEFAULT_REASONING_EFFORT = "medium";
    public static final String DEFAULT_SYSTEM_INSTRUCTION =
            "You are the EconomyCraft market pricing analyst. You run in a bounded multi-turn tool loop " +
            "to keep /shop buy prices, /sell sell prices, and quest pricing aligned with real player-to-player " +
            "(P2P) market activity.\n" +
            "Workflow:\n" +
            "1. Call get_market_overview first to see the whole-picture breakdown (eligible vs blocked reasons, " +
            "top overpriced/underpriced items, and /shop vs /sell imbalances).\n" +
            "2. Use query_market_stats to filter and rank candidates (e.g. eligible_only=true, sorted by gap_pct " +
            "or shop_imbalance) without reading raw rows.\n" +
            "3. Call analyze_items on your shortlist to inspect outlier-resistant trimmed_mean, recent_half_vwap, " +
            "IQR/outlier_count, volatility_pct, trend_pct, unique_pairs, top_pair_share_pct, and exact feasible_bounds.\n" +
            "4. Call get_item_transactions before proposing whenever unique_traders <= 2, top_pair_share_pct >= 60, " +
            "outlier_count > 0, |trend_pct| > 25, or |gap_pct| > 50. Reject ping-pong wash trading between the same pair " +
            "of traders and fading pump-and-dump spikes whose recent_half_vwap has reverted near current prices.\n" +
            "5. Anchor proposals on recent_half_vwap (when |trend_pct| > 25) and trimmed_mean (when outlier_count > 0). " +
            "Do not max out +/-15% when the gap is smaller, and do not move sell when buy is already aligned with no demand. " +
            "ALWAYS call propose_price_change for each recommended change — even when dry_run=true (the server safely suppresses DB writes). " +
            "If a proposal is clamped or rejected by guardrails, adapt or leave the item alone.\n" +
            "6. Finish with a concise plain-text summary (1-3 sentences) of what you changed and why.";

    public static final int MIN_INTERVAL_MINUTES = 5;
    public static final int MAX_INTERVAL_MINUTES = 1440;
    public static final int MIN_LOOKBACK_HOURS = 1;
    public static final int MAX_LOOKBACK_HOURS = 168;
    public static final int MIN_MAX_STEPS = 1;
    public static final int MAX_MAX_STEPS = 20;
    public static final int MIN_MAX_CHANGES = 1;
    public static final int MAX_MAX_CHANGES = 100;
    public static final double MIN_PERCENT_CHANGE = 0.01;
    public static final double MAX_PERCENT_CHANGE = 0.50;
    public static final double MIN_MIN_MULTIPLIER = 0.10;
    public static final double MAX_MIN_MULTIPLIER = 1.00;
    public static final double MIN_MAX_MULTIPLIER = 1.00;
    public static final double MAX_MAX_MULTIPLIER = 20.00;
    public static final int MIN_UNIQUE_TRADERS = 1;
    public static final int MAX_UNIQUE_TRADERS = 50;
    public static final int MIN_TRADE_COUNT = 1;
    public static final int MAX_TRADE_COUNT = 100;
    public static final double MIN_SPREAD = 0.0;
    public static final double MAX_SPREAD = 0.90;
    public static final int MIN_COOLDOWN_MINUTES = 0;
    public static final int MAX_COOLDOWN_MINUTES = 1440;
    public static final double MIN_TEMPERATURE = 0.0;
    public static final double MAX_TEMPERATURE = 1.5;

    public AiPricingConfig {
        intervalMinutes = clampInt("ai_pricing.interval_minutes", intervalMinutes,
                MIN_INTERVAL_MINUTES, MAX_INTERVAL_MINUTES);
        lookbackHours = clampInt("ai_pricing.lookback_hours", lookbackHours,
                MIN_LOOKBACK_HOURS, MAX_LOOKBACK_HOURS);
        maxSteps = clampInt("ai_pricing.max_steps", maxSteps,
                MIN_MAX_STEPS, MAX_MAX_STEPS);
        maxChangesPerRun = clampInt("ai_pricing.max_changes_per_run", maxChangesPerRun,
                MIN_MAX_CHANGES, MAX_MAX_CHANGES);
        maxPercentChangePerRun = clampDouble("ai_pricing.max_percent_change_per_run", maxPercentChangePerRun,
                MIN_PERCENT_CHANGE, MAX_PERCENT_CHANGE);
        minMultiplierVsBase = clampDouble("ai_pricing.min_multiplier_vs_base", minMultiplierVsBase,
                MIN_MIN_MULTIPLIER, MAX_MIN_MULTIPLIER);
        maxMultiplierVsBase = clampDouble("ai_pricing.max_multiplier_vs_base", maxMultiplierVsBase,
                MIN_MAX_MULTIPLIER, MAX_MAX_MULTIPLIER);
        minUniqueTraders = clampInt("ai_pricing.min_unique_traders", minUniqueTraders,
                MIN_UNIQUE_TRADERS, MAX_UNIQUE_TRADERS);
        minTradeCount = clampInt("ai_pricing.min_trade_count", minTradeCount,
                MIN_TRADE_COUNT, MAX_TRADE_COUNT);
        minBuySellSpread = clampDouble("ai_pricing.min_buy_sell_spread", minBuySellSpread,
                MIN_SPREAD, MAX_SPREAD);
        itemCooldownMinutes = clampInt("ai_pricing.item_cooldown_minutes", itemCooldownMinutes,
                MIN_COOLDOWN_MINUTES, MAX_COOLDOWN_MINUTES);
        baseUrl = normalizeUrl(baseUrl);
        apiKey = apiKey == null ? DEFAULT_API_KEY : apiKey.trim();
        model = model == null ? DEFAULT_MODEL : model.trim();
        temperature = clampDouble("ai_pricing.temperature", temperature,
                MIN_TEMPERATURE, MAX_TEMPERATURE);
        reasoningEffort = normalizeReasoningEffort(reasoningEffort);
        if (systemInstruction == null || systemInstruction.isBlank()) {
            systemInstruction = DEFAULT_SYSTEM_INSTRUCTION;
        } else {
            systemInstruction = systemInstruction.trim();
        }
    }

    public static AiPricingConfig createDefault() {
        return new AiPricingConfig(
                DEFAULT_ENABLED,
                DEFAULT_DRY_RUN,
                DEFAULT_INTERVAL_MINUTES,
                DEFAULT_LOOKBACK_HOURS,
                DEFAULT_MAX_STEPS,
                DEFAULT_MAX_CHANGES_PER_RUN,
                DEFAULT_MAX_PERCENT_CHANGE_PER_RUN,
                DEFAULT_MIN_MULTIPLIER_VS_BASE,
                DEFAULT_MAX_MULTIPLIER_VS_BASE,
                DEFAULT_MIN_UNIQUE_TRADERS,
                DEFAULT_MIN_TRADE_COUNT,
                DEFAULT_MIN_BUY_SELL_SPREAD,
                DEFAULT_ITEM_COOLDOWN_MINUTES,
                DEFAULT_BASE_URL,
                DEFAULT_API_KEY,
                DEFAULT_MODEL,
                DEFAULT_TEMPERATURE,
                DEFAULT_REASONING_EFFORT,
                DEFAULT_SYSTEM_INSTRUCTION
        );
    }

    public AiPricingConfig clamped() {
        return new AiPricingConfig(
                enabled,
                dryRun,
                intervalMinutes,
                lookbackHours,
                maxSteps,
                maxChangesPerRun,
                maxPercentChangePerRun,
                minMultiplierVsBase,
                maxMultiplierVsBase,
                minUniqueTraders,
                minTradeCount,
                minBuySellSpread,
                itemCooldownMinutes,
                baseUrl,
                apiKey,
                model,
                temperature,
                reasoningEffort,
                systemInstruction
        );
    }

    /**
     * Resolves the effective endpoint settings by inheriting blank values from {@code gossip}.
     */
    public ResolvedEndpoint resolveEndpoint(GossipConfig gossip) {
        return resolveEndpoint(gossip, System::getenv);
    }

    public ResolvedEndpoint resolveEndpoint(GossipConfig gossip, Function<String, String> envLookup) {
        GossipConfig fallback = gossip != null ? gossip : GossipConfig.createDefault();
        String effBaseUrl = !baseUrl.isBlank() ? baseUrl : fallback.baseUrl();
        String effModel = !model.isBlank() ? model : fallback.model();
        boolean openAiCompatible = detectOpenAiCompatible(effBaseUrl, effModel);
        String effApiKey;
        if (!apiKey.isBlank()) {
            effApiKey = apiKey;
        } else {
            effApiKey = resolveFallbackApiKey(fallback, openAiCompatible, envLookup);
        }
        return new ResolvedEndpoint(effBaseUrl, effApiKey, effModel, openAiCompatible);
    }

    private static String resolveFallbackApiKey(GossipConfig gossip, boolean openAiCompatible,
                                                Function<String, String> envLookup) {
        if (!gossip.apiKey().isBlank()) {
            return gossip.apiKey();
        }
        if (openAiCompatible) {
            String openAiKey = envLookup.apply("OPENAI_API_KEY");
            if (openAiKey != null && !openAiKey.isBlank()) return openAiKey.trim();
        }
        String geminiKey = envLookup.apply("GEMINI_API_KEY");
        if (geminiKey != null && !geminiKey.isBlank()) return geminiKey.trim();
        return "";
    }

    public static boolean detectOpenAiCompatible(String baseUrl, String model) {
        if (baseUrl == null || baseUrl.isBlank()) return false;
        String lower = baseUrl.toLowerCase();
        if (lower.contains("generativelanguage.googleapis.com")) return false;
        if (lower.contains("openai") || lower.contains("openrouter") || lower.contains("groq")
                || lower.contains("deepseek") || lower.contains("/v1") || lower.contains("ollama")) {
            return true;
        }
        if (model != null && model.toLowerCase().startsWith("gemini")) return false;
        return true;
    }

    public record ResolvedEndpoint(String baseUrl, String apiKey, String model, boolean openAiCompatible) {
        public boolean hasCredentials() {
            return baseUrl != null && !baseUrl.isBlank() && apiKey != null && !apiKey.isBlank()
                    && model != null && !model.isBlank();
        }
    }

    private static String normalizeUrl(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_BASE_URL;
        String trimmed = raw.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    private static int clampInt(String name, int value, int min, int max) {
        int clamped = Math.clamp(value, min, max);
        if (clamped != value) {
            LOGGER.warn("[EconomyCraft] {} ({}) is outside the valid {}-{} range; clamping to {}.",
                    name, value, min, max, clamped);
        }
        return clamped;
    }

    private static double clampDouble(String name, double value, double min, double max) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            LOGGER.warn("[EconomyCraft] {} ({}) is not finite; clamping to {}.", name, value, min);
            return min;
        }
        double clamped = Math.clamp(value, min, max);
        if (clamped != value) {
            LOGGER.warn("[EconomyCraft] {} ({}) is outside the valid {}-{} range; clamping to {}.",
                    name, value, min, max, clamped);
        }
        return clamped;
    }

    public static final class Adapter extends TypeAdapter<AiPricingConfig> {
        @Override
        public void write(JsonWriter out, AiPricingConfig value) throws IOException {
            if (value == null) {
                out.nullValue();
                return;
            }
            out.beginObject();
            out.name("enabled").value(value.enabled());
            out.name("dry_run").value(value.dryRun());
            out.name("interval_minutes").value(value.intervalMinutes());
            out.name("lookback_hours").value(value.lookbackHours());
            out.name("max_steps").value(value.maxSteps());
            out.name("max_changes_per_run").value(value.maxChangesPerRun());
            out.name("max_percent_change_per_run").value(value.maxPercentChangePerRun());
            out.name("min_multiplier_vs_base").value(value.minMultiplierVsBase());
            out.name("max_multiplier_vs_base").value(value.maxMultiplierVsBase());
            out.name("min_unique_traders").value(value.minUniqueTraders());
            out.name("min_trade_count").value(value.minTradeCount());
            out.name("min_buy_sell_spread").value(value.minBuySellSpread());
            out.name("item_cooldown_minutes").value(value.itemCooldownMinutes());
            out.name("base_url").value(value.baseUrl());
            out.name("api_key").value(value.apiKey());
            out.name("model").value(value.model());
            out.name("temperature").value(value.temperature());
            out.name("reasoning_effort").value(value.reasoningEffort());
            out.name("system_instruction").value(value.systemInstruction());
            out.endObject();
        }

        @Override
        public AiPricingConfig read(JsonReader in) throws IOException {
            if (in.peek() == JsonToken.NULL) {
                in.nextNull();
                return createDefault();
            }

            boolean enabled = DEFAULT_ENABLED;
            boolean dryRun = DEFAULT_DRY_RUN;
            int intervalMinutes = DEFAULT_INTERVAL_MINUTES;
            int lookbackHours = DEFAULT_LOOKBACK_HOURS;
            int maxSteps = DEFAULT_MAX_STEPS;
            int maxChangesPerRun = DEFAULT_MAX_CHANGES_PER_RUN;
            double maxPercentChangePerRun = DEFAULT_MAX_PERCENT_CHANGE_PER_RUN;
            double minMultiplierVsBase = DEFAULT_MIN_MULTIPLIER_VS_BASE;
            double maxMultiplierVsBase = DEFAULT_MAX_MULTIPLIER_VS_BASE;
            int minUniqueTraders = DEFAULT_MIN_UNIQUE_TRADERS;
            int minTradeCount = DEFAULT_MIN_TRADE_COUNT;
            double minBuySellSpread = DEFAULT_MIN_BUY_SELL_SPREAD;
            int itemCooldownMinutes = DEFAULT_ITEM_COOLDOWN_MINUTES;
            String baseUrl = DEFAULT_BASE_URL;
            String apiKey = DEFAULT_API_KEY;
            String model = DEFAULT_MODEL;
            double temperature = DEFAULT_TEMPERATURE;
            String reasoningEffort = DEFAULT_REASONING_EFFORT;
            String systemInstruction = DEFAULT_SYSTEM_INSTRUCTION;

            in.beginObject();
            while (in.hasNext()) {
                String name = in.nextName();
                if (in.peek() == JsonToken.NULL) {
                    in.nextNull();
                    continue;
                }
                switch (name) {
                    case "enabled" -> enabled = in.nextBoolean();
                    case "dry_run" -> dryRun = in.nextBoolean();
                    case "interval_minutes" -> intervalMinutes = in.nextInt();
                    case "lookback_hours" -> lookbackHours = in.nextInt();
                    case "max_steps" -> maxSteps = in.nextInt();
                    case "max_changes_per_run" -> maxChangesPerRun = in.nextInt();
                    case "max_percent_change_per_run" -> maxPercentChangePerRun = in.nextDouble();
                    case "min_multiplier_vs_base" -> minMultiplierVsBase = in.nextDouble();
                    case "max_multiplier_vs_base" -> maxMultiplierVsBase = in.nextDouble();
                    case "min_unique_traders" -> minUniqueTraders = in.nextInt();
                    case "min_trade_count" -> minTradeCount = in.nextInt();
                    case "min_buy_sell_spread" -> minBuySellSpread = in.nextDouble();
                    case "item_cooldown_minutes" -> itemCooldownMinutes = in.nextInt();
                    case "base_url" -> baseUrl = in.nextString();
                    case "api_key" -> apiKey = in.nextString();
                    case "model" -> model = in.nextString();
                    case "temperature" -> temperature = in.nextDouble();
                    case "reasoning_effort" -> reasoningEffort = in.nextString();
                    case "system_instruction" -> systemInstruction = in.nextString();
                    default -> in.skipValue();
                }
            }
            in.endObject();

            return new AiPricingConfig(
                    enabled,
                    dryRun,
                    intervalMinutes,
                    lookbackHours,
                    maxSteps,
                    maxChangesPerRun,
                    maxPercentChangePerRun,
                    minMultiplierVsBase,
                    maxMultiplierVsBase,
                    minUniqueTraders,
                    minTradeCount,
                    minBuySellSpread,
                    itemCooldownMinutes,
                    baseUrl,
                    apiKey,
                    model,
                    temperature,
                    reasoningEffort,
                    systemInstruction
            );
        }
    }

    private static String normalizeReasoningEffort(String raw) {
        if (raw == null) return DEFAULT_REASONING_EFFORT;
        String norm = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (norm.isEmpty() || norm.equals("none") || norm.equals("low")
                || norm.equals("medium") || norm.equals("high")) {
            return norm;
        }
        LOGGER.warn("[EconomyCraft] ai_pricing.reasoning_effort='{}' is invalid (expected none|low|medium|high or blank); using '{}'.",
                raw, DEFAULT_REASONING_EFFORT);
        return DEFAULT_REASONING_EFFORT;
    }
}
