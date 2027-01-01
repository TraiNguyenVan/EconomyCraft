package com.reazip.economycraft.pi.reprice;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.annotations.SerializedName;
import com.mojang.logging.LogUtils;
import com.reazip.economycraft.EconomyManager;
import com.reazip.economycraft.util.EconomyPaths;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Standalone configuration file ({@code pricing_agent.json}) for the Pi repricing agent,
 * mirroring {@link com.reazip.economycraft.WebhookConfig}.
 */
public class PricingAgentConfig {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static final String DEFAULT_SYSTEM_PROMPT =
            "You are EconomyCraft's shop repricing agent. Inspect categories, current prices, and market "
            + "summary using tools before changing any prices. Keep changes conservative, respect dynamic "
            + "pricing exclusions, never set unit_sell above unit_buy when both are positive, and finish "
            + "with a concise summary of every change made or proposed.";

    @SerializedName("enabled")
    public boolean enabled = false;

    @SerializedName("dry_run")
    public boolean dryRun = true;

    @SerializedName("provider")
    public String provider = "auto";

    @SerializedName("base_url")
    public String baseUrl = "";

    @SerializedName("model")
    public String model = "";

    @SerializedName("api_key")
    public String apiKey = "";

    @SerializedName("temperature")
    public double temperature = 0.2;

    @SerializedName("max_tokens")
    public int maxTokens = 2048;

    @SerializedName("max_turns")
    public int maxTurns = 8;

    @SerializedName("max_items_per_run")
    public int maxItemsPerRun = 25;

    @SerializedName("max_percent_change")
    public double maxPercentChange = 0.25;

    @SerializedName("min_unit_price")
    public long minUnitPrice = 1L;

    @SerializedName("max_unit_price")
    public long maxUnitPrice = 10_000_000L;

    @SerializedName("timeout_seconds")
    public int timeoutSeconds = 30;

    @SerializedName("system_prompt")
    public String systemPrompt = DEFAULT_SYSTEM_PROMPT;

    private static volatile PricingAgentConfig INSTANCE = new PricingAgentConfig();

    public static PricingAgentConfig get() {
        return INSTANCE;
    }

    public static void load(MinecraftServer server) {
        Path file = EconomyPaths.configDir(server).resolve("pricing_agent.json");
        try {
            if (Files.notExists(file)) {
                PricingAgentConfig defaults = new PricingAgentConfig();
                Files.createDirectories(file.getParent());
                Files.writeString(file, GSON.toJson(defaults), StandardCharsets.UTF_8);
                INSTANCE = defaults;
                return;
            }
            String json = Files.readString(file, StandardCharsets.UTF_8);
            PricingAgentConfig parsed = GSON.fromJson(json, PricingAgentConfig.class);
            if (parsed == null) parsed = new PricingAgentConfig();
            parsed.clamp();
            INSTANCE = parsed;
        } catch (Exception e) {
            LOGGER.warn("[EconomyCraft-Pi] Failed to load pricing_agent.json, using defaults: {}", e.getMessage());
            INSTANCE = new PricingAgentConfig();
        }
    }

    public void clamp() {
        provider = (provider == null || provider.isBlank()) ? "auto" : provider.trim().toLowerCase();
        if (!provider.equals("auto") && !provider.equals("openai")
                && !provider.equals("anthropic") && !provider.equals("gemini")) {
            provider = "auto";
        }
        baseUrl = (baseUrl == null) ? "" : baseUrl.trim();
        if (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        model = (model == null) ? "" : model.trim();
        apiKey = (apiKey == null) ? "" : apiKey.trim();
        if (systemPrompt == null || systemPrompt.isBlank()) systemPrompt = DEFAULT_SYSTEM_PROMPT;
        temperature = Double.isNaN(temperature) ? 0.2 : Math.clamp(temperature, 0.0, 2.0);
        maxTokens = Math.clamp(maxTokens, 256, 16384);
        maxTurns = Math.clamp(maxTurns, 1, 24);
        maxItemsPerRun = Math.clamp(maxItemsPerRun, 1, 200);
        maxPercentChange = Double.isNaN(maxPercentChange) ? 0.25 : Math.clamp(maxPercentChange, 0.01, 1.0);
        minUnitPrice = Math.clamp(minUnitPrice, 1L, EconomyManager.ABSOLUTE_MAX_BALANCE);
        maxUnitPrice = Math.clamp(maxUnitPrice, minUnitPrice, EconomyManager.ABSOLUTE_MAX_BALANCE);
        timeoutSeconds = Math.clamp(timeoutSeconds, 5, 120);
    }
}
