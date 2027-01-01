package com.reazip.economycraft.pi.ai;

import com.reazip.economycraft.gossip.GossipConfig;
import com.reazip.economycraft.pi.reprice.PricingAgentConfig;

import java.util.Locale;
import java.util.function.Function;

/**
 * Provider-agnostic model configuration ported from {@code @earendil-works/pi-ai}.
 */
public record PiModelConfig(
        Provider provider,
        String baseUrl,
        String model,
        String apiKey,
        double temperature,
        int maxTokens,
        int timeoutSeconds
) {
    public enum Provider {
        OPENAI_COMPATIBLE,
        ANTHROPIC,
        GEMINI
    }

    public static Provider detectProvider(String configuredProvider, String baseUrl, String model) {
        String p = configuredProvider == null ? "auto" : configuredProvider.trim().toLowerCase(Locale.ROOT);
        if (p.equals("openai")) return Provider.OPENAI_COMPATIBLE;
        if (p.equals("anthropic")) return Provider.ANTHROPIC;
        if (p.equals("gemini")) return Provider.GEMINI;

        String url = baseUrl == null ? "" : baseUrl.toLowerCase(Locale.ROOT);
        String mdl = model == null ? "" : model.toLowerCase(Locale.ROOT);
        if (url.contains("anthropic.com") || mdl.startsWith("claude")) {
            return Provider.ANTHROPIC;
        }
        if (url.contains("generativelanguage.googleapis.com")) {
            return Provider.GEMINI;
        }
        if (url.contains("openai") || url.contains("openrouter") || url.contains("groq")
                || url.contains("deepseek") || url.contains("ollama") || url.contains("/v1")) {
            return Provider.OPENAI_COMPATIBLE;
        }
        if (mdl.startsWith("gemini")) {
            return Provider.GEMINI;
        }
        return Provider.OPENAI_COMPATIBLE;
    }

    public static PiModelConfig resolve(PricingAgentConfig cfg, GossipConfig gossipFallback) {
        return resolve(cfg, gossipFallback, System::getenv);
    }

    public static PiModelConfig resolve(
            PricingAgentConfig cfg,
            GossipConfig gossipFallback,
            Function<String, String> envLookup
    ) {
        String baseUrl = !cfg.baseUrl.isBlank()
                ? cfg.baseUrl
                : (gossipFallback != null ? gossipFallback.baseUrl() : GossipConfig.DEFAULT_BASE_URL);
        if (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        String model = !cfg.model.isBlank()
                ? cfg.model
                : (gossipFallback != null ? gossipFallback.model() : GossipConfig.DEFAULT_MODEL);
        Provider provider = detectProvider(cfg.provider, baseUrl, model);

        String apiKey = cfg.apiKey;
        if (apiKey == null || apiKey.isBlank()) {
            apiKey = lookupEnvKey(provider, envLookup);
        }
        if ((apiKey == null || apiKey.isBlank()) && gossipFallback != null) {
            apiKey = gossipFallback.getEffectiveApiKey(envLookup);
        }
        if (apiKey == null) apiKey = "";

        return new PiModelConfig(
                provider,
                baseUrl,
                model,
                apiKey.trim(),
                cfg.temperature,
                cfg.maxTokens,
                cfg.timeoutSeconds
        );
    }

    private static String lookupEnvKey(Provider provider, Function<String, String> envLookup) {
        String keyName = switch (provider) {
            case ANTHROPIC -> "ANTHROPIC_API_KEY";
            case GEMINI -> "GEMINI_API_KEY";
            case OPENAI_COMPATIBLE -> "OPENAI_API_KEY";
        };
        String val = envLookup.apply(keyName);
        return (val == null) ? "" : val.trim();
    }
}
