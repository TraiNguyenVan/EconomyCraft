package com.reazip.economycraft.aipricing;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import com.reazip.economycraft.time.WallClock;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Multi-turn tool-calling HTTP/2 LLM client supporting both Google Gemini
 * ({@code functionDeclarations}) and OpenAI-compatible ({@code tools} / {@code tool_calls})
 * endpoints. Reuses the same dialect detection and 3-failure / 30-minute circuit breaker pattern
 * as {@code GossipApiClient}, with its own isolated breaker state.
 */
public final class AiPricingLlmClient {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final long QUIET_PERIOD_MILLIS = 30 * 60 * 1000L;
    private static final int FAILURE_THRESHOLD = 3;

    private final HttpClient httpClient;
    private final WallClock clock;
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicLong circuitOpenUntilMillis = new AtomicLong(0L);

    public AiPricingLlmClient() {
        this(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10))
                .build(),
                WallClock.SYSTEM);
    }

    public AiPricingLlmClient(HttpClient httpClient, WallClock clock) {
        this.httpClient = httpClient;
        this.clock = clock;
    }

    public boolean isCircuitOpen() {
        return consecutiveFailures.get() >= FAILURE_THRESHOLD && clock.millis() < circuitOpenUntilMillis.get();
    }

    public int getConsecutiveFailures() {
        return consecutiveFailures.get();
    }

    public long getCircuitOpenUntilMillis() {
        return circuitOpenUntilMillis.get();
    }

    public void recordSuccess() {
        consecutiveFailures.set(0);
        circuitOpenUntilMillis.set(0L);
    }

    public void recordFailure(int statusCode, String reason) {
        int failures = consecutiveFailures.incrementAndGet();
        if (failures >= FAILURE_THRESHOLD) {
            circuitOpenUntilMillis.set(clock.millis() + QUIET_PERIOD_MILLIS);
            LOGGER.warn("[EconomyCraft-AiPricing] Circuit breaker opened after {} failures (last status: {}, reason: {}). Pausing for 30m.",
                    failures, statusCode, reason);
        } else {
            LOGGER.warn("[EconomyCraft-AiPricing] LLM call failed ({}/{}, status: {}, reason: {}).",
                    failures, FAILURE_THRESHOLD, statusCode, reason);
        }
    }

    public CompletableFuture<TurnResult> sendTurn(
            AiPricingConfig.ResolvedEndpoint endpoint,
            double temperature,
            String systemInstruction,
            List<ConversationTurn> history,
            List<ToolSpec> tools
    ) {
        return sendTurn(endpoint, temperature, AiPricingConfig.DEFAULT_REASONING_EFFORT,
                systemInstruction, history, tools);
    }

    public CompletableFuture<TurnResult> sendTurn(
            AiPricingConfig.ResolvedEndpoint endpoint,
            double temperature,
            String reasoningEffort,
            String systemInstruction,
            List<ConversationTurn> history,
            List<ToolSpec> tools
    ) {
        if (!endpoint.hasCredentials()) {
            return CompletableFuture.completedFuture(TurnResult.error("Missing LLM credentials (base_url/api_key/model)."));
        }
        if (isCircuitOpen()) {
            return CompletableFuture.completedFuture(TurnResult.error("Circuit breaker is open."));
        }

        boolean isOpenAi = endpoint.openAiCompatible();
        String url;
        String body;
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json");

        if (isOpenAi) {
            url = endpoint.baseUrl().endsWith("/chat/completions")
                    ? endpoint.baseUrl()
                    : endpoint.baseUrl() + "/chat/completions";
            body = buildOpenAiRequest(endpoint.model(), temperature, reasoningEffort, systemInstruction, history, tools);
            reqBuilder.header("Authorization", "Bearer " + endpoint.apiKey());
        } else {
            url = String.format("%s/v1beta/models/%s:generateContent", endpoint.baseUrl(), endpoint.model());
            body = buildGeminiRequest(temperature, systemInstruction, history, tools);
            reqBuilder.header("x-goog-api-key", endpoint.apiKey());
        }

        HttpRequest request = reqBuilder
                .uri(URI.create(url))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> {
                    if (response.statusCode() != 200) {
                        recordFailure(response.statusCode(), "HTTP " + response.statusCode());
                        return TurnResult.error("LLM HTTP " + response.statusCode());
                    }
                    try {
                        TurnResult parsed = isOpenAi
                                ? parseOpenAiResponse(response.body())
                                : parseGeminiResponse(response.body());
                        if (parsed.error() != null) {
                            recordFailure(200, parsed.error());
                        } else {
                            recordSuccess();
                        }
                        return parsed;
                    } catch (RuntimeException e) {
                        recordFailure(200, "Malformed response: " + e.getMessage());
                        return TurnResult.error("Malformed LLM response: " + e.getMessage());
                    }
                })
                .exceptionally(ex -> {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    String msg = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
                    recordFailure(-1, msg);
                    return TurnResult.error(msg);
                });
    }

    static final int MAX_OUTPUT_TOKENS = 32_000;

    static String buildOpenAiRequest(
            String model,
            double temperature,
            String systemInstruction,
            List<ConversationTurn> history,
            List<ToolSpec> tools
    ) {
        return buildOpenAiRequest(model, temperature, AiPricingConfig.DEFAULT_REASONING_EFFORT,
                systemInstruction, history, tools);
    }

    static String buildOpenAiRequest(
            String model,
            double temperature,
            String reasoningEffort,
            String systemInstruction,
            List<ConversationTurn> history,
            List<ToolSpec> tools
    ) {
        JsonObject root = new JsonObject();
        root.addProperty("model", model);
        root.addProperty("temperature", Math.clamp(temperature, 0.0, 1.5));
        root.addProperty("max_tokens", MAX_OUTPUT_TOKENS);
        if (reasoningEffort != null && !reasoningEffort.isBlank()) {
            JsonObject reasoning = new JsonObject();
            reasoning.addProperty("effort", reasoningEffort.trim().toLowerCase(java.util.Locale.ROOT));
            root.add("reasoning", reasoning);
        }

        JsonArray messages = new JsonArray();
        JsonObject sys = new JsonObject();
        sys.addProperty("role", "system");
        sys.addProperty("content", systemInstruction);
        messages.add(sys);

        for (ConversationTurn turn : history) {
            switch (turn.role()) {
                case USER -> {
                    JsonObject msg = new JsonObject();
                    msg.addProperty("role", "user");
                    msg.addProperty("content", turn.text() != null ? turn.text() : "");
                    messages.add(msg);
                }
                case ASSISTANT -> {
                    JsonObject msg = new JsonObject();
                    msg.addProperty("role", "assistant");
                    if (turn.text() != null && !turn.text().isBlank()) {
                        msg.addProperty("content", turn.text());
                    }
                    if (!turn.toolCalls().isEmpty()) {
                        JsonArray calls = new JsonArray();
                        for (ToolCall call : turn.toolCalls()) {
                            JsonObject fn = new JsonObject();
                            fn.addProperty("name", call.name());
                            fn.addProperty("arguments", call.arguments().toString());
                            JsonObject callObj = new JsonObject();
                            callObj.addProperty("id", call.id());
                            callObj.addProperty("type", "function");
                            callObj.add("function", fn);
                            calls.add(callObj);
                        }
                        msg.add("tool_calls", calls);
                    }
                    messages.add(msg);
                }
                case TOOL -> {
                    JsonObject msg = new JsonObject();
                    msg.addProperty("role", "tool");
                    msg.addProperty("tool_call_id", turn.toolCallId() != null ? turn.toolCallId() : "");
                    msg.addProperty("name", turn.toolName() != null ? turn.toolName() : "");
                    msg.addProperty("content", turn.text() != null ? turn.text() : "{}");
                    messages.add(msg);
                }
            }
        }
        root.add("messages", messages);

        if (!tools.isEmpty()) {
            JsonArray toolArr = new JsonArray();
            for (ToolSpec tool : tools) {
                JsonObject fn = new JsonObject();
                fn.addProperty("name", tool.name());
                fn.addProperty("description", tool.description());
                fn.add("parameters", tool.parametersSchema());
                JsonObject wrap = new JsonObject();
                wrap.addProperty("type", "function");
                wrap.add("function", fn);
                toolArr.add(wrap);
            }
            root.add("tools", toolArr);
            root.addProperty("tool_choice", "auto");
        }
        return root.toString();
    }

    static String buildGeminiRequest(
            double temperature,
            String systemInstruction,
            List<ConversationTurn> history,
            List<ToolSpec> tools
    ) {
        JsonObject root = new JsonObject();

        JsonObject sysPart = new JsonObject();
        sysPart.addProperty("text", systemInstruction);
        JsonArray sysParts = new JsonArray();
        sysParts.add(sysPart);
        JsonObject sysObj = new JsonObject();
        sysObj.add("parts", sysParts);
        root.add("systemInstruction", sysObj);

        JsonObject genConfig = new JsonObject();
        genConfig.addProperty("temperature", Math.clamp(temperature, 0.0, 1.5));
        genConfig.addProperty("maxOutputTokens", MAX_OUTPUT_TOKENS);
        root.add("generationConfig", genConfig);

        if (!tools.isEmpty()) {
            JsonArray decls = new JsonArray();
            for (ToolSpec tool : tools) {
                JsonObject decl = new JsonObject();
                decl.addProperty("name", tool.name());
                decl.addProperty("description", tool.description());
                decl.add("parameters", tool.parametersSchema());
                decls.add(decl);
            }
            JsonObject toolWrap = new JsonObject();
            toolWrap.add("functionDeclarations", decls);
            JsonArray toolArr = new JsonArray();
            toolArr.add(toolWrap);
            root.add("tools", toolArr);
        }

        JsonArray contents = new JsonArray();
        for (int i = 0; i < history.size(); i++) {
            ConversationTurn turn = history.get(i);
            switch (turn.role()) {
                case USER -> {
                    JsonObject part = new JsonObject();
                    part.addProperty("text", turn.text() != null ? turn.text() : "");
                    contents.add(geminiContent("user", part));
                }
                case ASSISTANT -> {
                    JsonArray parts = new JsonArray();
                    if (turn.text() != null && !turn.text().isBlank()) {
                        JsonObject textPart = new JsonObject();
                        textPart.addProperty("text", turn.text());
                        parts.add(textPart);
                    }
                    for (ToolCall call : turn.toolCalls()) {
                        JsonObject fc = new JsonObject();
                        fc.addProperty("name", call.name());
                        fc.add("args", call.arguments());
                        JsonObject part = new JsonObject();
                        part.add("functionCall", fc);
                        if (call.thoughtSignature() != null && !call.thoughtSignature().isBlank()) {
                            part.addProperty("thoughtSignature", call.thoughtSignature());
                        }
                        parts.add(part);
                    }
                    JsonObject content = new JsonObject();
                    content.addProperty("role", "model");
                    content.add("parts", parts);
                    contents.add(content);
                }
                case TOOL -> {
                    // Group consecutive tool responses into one user content turn for Gemini.
                    JsonArray parts = new JsonArray();
                    int j = i;
                    while (j < history.size() && history.get(j).role() == Role.TOOL) {
                        ConversationTurn toolTurn = history.get(j);
                        JsonObject responseObj = new JsonObject();
                        try {
                            JsonElement parsed = JsonParser.parseString(toolTurn.text() != null ? toolTurn.text() : "{}");
                            if (parsed.isJsonObject()) {
                                responseObj = parsed.getAsJsonObject();
                            } else {
                                responseObj.add("result", parsed);
                            }
                        } catch (RuntimeException e) {
                            responseObj.addProperty("result", toolTurn.text());
                        }
                        JsonObject fr = new JsonObject();
                        fr.addProperty("name", toolTurn.toolName() != null ? toolTurn.toolName() : "");
                        fr.add("response", responseObj);
                        JsonObject part = new JsonObject();
                        part.add("functionResponse", fr);
                        parts.add(part);
                        j++;
                    }
                    i = j - 1;
                    JsonObject content = new JsonObject();
                    content.addProperty("role", "user");
                    content.add("parts", parts);
                    contents.add(content);
                }
            }
        }
        root.add("contents", contents);
        return root.toString();
    }

    private static JsonObject geminiContent(String role, JsonObject singlePart) {
        JsonArray parts = new JsonArray();
        parts.add(singlePart);
        JsonObject content = new JsonObject();
        content.addProperty("role", role);
        content.add("parts", parts);
        return content;
    }

    static TurnResult parseOpenAiResponse(String body) {
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        JsonArray choices = root.getAsJsonArray("choices");
        if (choices == null || choices.isEmpty()) {
            return TurnResult.error("OpenAI response had no choices.");
        }
        JsonObject choice = choices.get(0).getAsJsonObject();
        int inputTokens = 0;
        int outputTokens = 0;
        if (root.has("usage") && root.get("usage").isJsonObject()) {
            JsonObject usage = root.getAsJsonObject("usage");
            inputTokens = getIntOrZero(usage, "prompt_tokens");
            outputTokens = getIntOrZero(usage, "completion_tokens");
        }
        String finishReason = choice.has("finish_reason") && !choice.get("finish_reason").isJsonNull()
                ? choice.get("finish_reason").getAsString()
                : null;
        if ("length".equalsIgnoreCase(finishReason)) {
            return new TurnResult(null, List.of(),
                    "OpenAI response truncated at max_tokens (" + MAX_OUTPUT_TOKENS + ").",
                    inputTokens, outputTokens);
        }
        JsonObject message = choice.getAsJsonObject("message");
        if (message == null) {
            return TurnResult.error("OpenAI response had no message.");
        }
        String text = null;
        if (message.has("content") && !message.get("content").isJsonNull()) {
            text = message.get("content").getAsString();
        }
        List<ToolCall> calls = new ArrayList<>();
        if (message.has("tool_calls") && message.get("tool_calls").isJsonArray()) {
            int idx = 0;
            for (JsonElement el : message.getAsJsonArray("tool_calls")) {
                JsonObject obj = el.getAsJsonObject();
                String id = obj.has("id") ? obj.get("id").getAsString() : "call_" + idx++;
                JsonObject fn = obj.getAsJsonObject("function");
                if (fn == null) continue;
                String name = fn.get("name").getAsString();
                JsonObject args = new JsonObject();
                if (fn.has("arguments") && !fn.get("arguments").isJsonNull()) {
                    JsonElement argEl = fn.get("arguments");
                    if (argEl.isJsonObject()) {
                        args = argEl.getAsJsonObject();
                    } else {
                        String rawArgs = argEl.getAsString();
                        if (!rawArgs.isBlank()) {
                            args = JsonParser.parseString(rawArgs).getAsJsonObject();
                        }
                    }
                }
                calls.add(new ToolCall(id, name, args));
            }
        }
        return new TurnResult(text, List.copyOf(calls), null, inputTokens, outputTokens);
    }

    static TurnResult parseGeminiResponse(String body) {
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        JsonArray candidates = root.getAsJsonArray("candidates");
        if (candidates == null || candidates.isEmpty()) {
            return TurnResult.error("Gemini response had no candidates.");
        }
        JsonObject candidate = candidates.get(0).getAsJsonObject();
        int inputTokens = 0;
        int outputTokens = 0;
        if (root.has("usageMetadata") && root.get("usageMetadata").isJsonObject()) {
            JsonObject usage = root.getAsJsonObject("usageMetadata");
            inputTokens = getIntOrZero(usage, "promptTokenCount");
            outputTokens = getIntOrZero(usage, "candidatesTokenCount");
        }
        String finishReason = candidate.has("finishReason") && !candidate.get("finishReason").isJsonNull()
                ? candidate.get("finishReason").getAsString()
                : null;
        if ("MAX_TOKENS".equalsIgnoreCase(finishReason)) {
            return new TurnResult(null, List.of(),
                    "Gemini response truncated at maxOutputTokens (" + MAX_OUTPUT_TOKENS + ").",
                    inputTokens, outputTokens);
        }
        JsonObject content = candidate.getAsJsonObject("content");
        if (content == null || !content.has("parts")) {
            return TurnResult.error("Gemini response had no content parts.");
        }
        StringBuilder textBuf = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        int idx = 0;
        for (JsonElement el : content.getAsJsonArray("parts")) {
            JsonObject part = el.getAsJsonObject();
            if (part.has("text") && !part.get("text").isJsonNull()) {
                textBuf.append(part.get("text").getAsString());
            }
            if (part.has("functionCall") && part.get("functionCall").isJsonObject()) {
                JsonObject fc = part.getAsJsonObject("functionCall");
                String name = fc.get("name").getAsString();
                JsonObject args = fc.has("args") && fc.get("args").isJsonObject()
                        ? fc.getAsJsonObject("args")
                        : new JsonObject();
                String thoughtSig = part.has("thoughtSignature") && !part.get("thoughtSignature").isJsonNull()
                        ? part.get("thoughtSignature").getAsString()
                        : null;
                calls.add(new ToolCall("gemini_call_" + idx++, name, args, thoughtSig));
            }
        }
        String text = textBuf.isEmpty() ? null : textBuf.toString();
        return new TurnResult(text, List.copyOf(calls), null, inputTokens, outputTokens);
    }

    private static int getIntOrZero(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return 0;
        try {
            return Math.max(0, obj.get(key).getAsInt());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    public enum Role {
        USER,
        ASSISTANT,
        TOOL
    }

    public record ToolSpec(String name, String description, JsonObject parametersSchema) {}

    public record ToolCall(String id, String name, JsonObject arguments, @Nullable String thoughtSignature) {
        public ToolCall(String id, String name, JsonObject arguments) {
            this(id, name, arguments, null);
        }
    }

    public record ConversationTurn(
            Role role,
            @Nullable String text,
            List<ToolCall> toolCalls,
            @Nullable String toolCallId,
            @Nullable String toolName
    ) {
        public static ConversationTurn user(String text) {
            return new ConversationTurn(Role.USER, text, List.of(), null, null);
        }

        public static ConversationTurn assistant(@Nullable String text, List<ToolCall> toolCalls) {
            return new ConversationTurn(Role.ASSISTANT, text, toolCalls != null ? toolCalls : List.of(), null, null);
        }

        public static ConversationTurn toolResult(String callId, String toolName, String jsonText) {
            return new ConversationTurn(Role.TOOL, jsonText, List.of(), callId, toolName);
        }
    }

    public record TurnResult(
            @Nullable String text,
            List<ToolCall> toolCalls,
            @Nullable String error,
            int inputTokens,
            int outputTokens
    ) {
        static TurnResult error(String message) {
            return new TurnResult(null, List.of(), message, 0, 0);
        }
    }
}
