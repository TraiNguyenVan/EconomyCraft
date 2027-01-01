package com.reazip.economycraft.pi.ai;

import com.google.gson.*;
import com.mojang.logging.LogUtils;
import com.reazip.economycraft.time.WallClock;
import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-dependency unified multi-provider LLM client ported from {@code @earendil-works/pi-ai}.
 *
 * <p>Supports OpenAI-compatible {@code /chat/completions}, Anthropic {@code /v1/messages},
 * and Google Gemini {@code :generateContent} with normalized tool calling and a 3-failure circuit breaker.
 */
public class PiLlmClient {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new Gson();
    private static final int FAILURE_THRESHOLD = 3;
    private static final long QUIET_PERIOD_MILLIS = 10 * 60 * 1000L;

    static {
        try {
            System.setProperty("java.net.preferIPv6Addresses", "false");
        } catch (Throwable ignored) {}
    }

    private final HttpClient httpClient;
    private final WallClock clock;
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicLong circuitOpenUntilMillis = new AtomicLong(0L);

    public PiLlmClient() {
        this(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10))
                .build(), WallClock.SYSTEM);
    }

    public PiLlmClient(HttpClient httpClient, WallClock clock) {
        this.httpClient = httpClient;
        this.clock = clock;
    }

    public boolean isCircuitOpen() {
        return consecutiveFailures.get() >= FAILURE_THRESHOLD
                && clock.millis() < circuitOpenUntilMillis.get();
    }

    public CompletableFuture<PiMessage.Assistant> complete(
            PiModelConfig config,
            List<PiMessage> messages,
            List<PiToolDefinition> tools
    ) {
        if (config.apiKey().isBlank() && !isLocalEndpoint(config.baseUrl())) {
            return CompletableFuture.failedFuture(new IllegalStateException("No API key configured for " + config.provider()));
        }
        if (isCircuitOpen()) {
            return CompletableFuture.failedFuture(new IllegalStateException("LLM circuit breaker is open"));
        }

        HttpRequest request = buildRequest(config, messages, tools);
        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> {
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        recordFailure(response.statusCode(), truncate(response.body(), 240));
                        throw new RuntimeException("LLM HTTP " + response.statusCode() + ": " + truncate(response.body(), 240));
                    }
                    PiMessage.Assistant assistant = switch (config.provider()) {
                        case OPENAI_COMPATIBLE -> parseOpenAiResponse(response.body());
                        case ANTHROPIC -> parseAnthropicResponse(response.body());
                        case GEMINI -> parseGeminiResponse(response.body());
                    };
                    recordSuccess();
                    return assistant;
                });
    }

    private HttpRequest buildRequest(PiModelConfig config, List<PiMessage> messages, List<PiToolDefinition> tools) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .timeout(Duration.ofSeconds(config.timeoutSeconds()))
                .header("Content-Type", "application/json");

        String url;
        String body;
        switch (config.provider()) {
            case OPENAI_COMPATIBLE -> {
                url = config.baseUrl().endsWith("/chat/completions")
                        ? config.baseUrl()
                        : config.baseUrl() + "/chat/completions";
                if (!config.apiKey().isBlank()) {
                    builder.header("Authorization", "Bearer " + config.apiKey());
                }
                body = buildOpenAiBody(config, messages, tools);
            }
            case ANTHROPIC -> {
                url = config.baseUrl().endsWith("/v1/messages")
                        ? config.baseUrl()
                        : config.baseUrl() + "/v1/messages";
                builder.header("x-api-key", config.apiKey());
                builder.header("anthropic-version", "2023-06-01");
                body = buildAnthropicBody(config, messages, tools);
            }
            case GEMINI -> {
                url = String.format("%s/v1beta/models/%s:generateContent", config.baseUrl(), config.model());
                builder.header("x-goog-api-key", config.apiKey());
                body = buildGeminiBody(config, messages, tools);
            }
            default -> throw new IllegalStateException("Unsupported provider: " + config.provider());
        }

        return builder.uri(URI.create(url))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private String buildOpenAiBody(PiModelConfig config, List<PiMessage> messages, List<PiToolDefinition> tools) {
        JsonObject root = new JsonObject();
        root.addProperty("model", config.model());
        root.addProperty("temperature", config.temperature());
        root.addProperty("max_tokens", config.maxTokens());

        JsonArray msgArray = new JsonArray();
        for (PiMessage msg : messages) {
            if (msg instanceof PiMessage.System sys) {
                JsonObject obj = new JsonObject();
                obj.addProperty("role", "system");
                obj.addProperty("content", sys.content());
                msgArray.add(obj);
            } else if (msg instanceof PiMessage.User usr) {
                JsonObject obj = new JsonObject();
                obj.addProperty("role", "user");
                obj.addProperty("content", usr.content());
                msgArray.add(obj);
            } else if (msg instanceof PiMessage.Assistant asst) {
                JsonObject obj = new JsonObject();
                obj.addProperty("role", "assistant");
                obj.addProperty("content", asst.text().isEmpty() ? null : asst.text());
                if (asst.hasToolCalls()) {
                    JsonArray calls = new JsonArray();
                    for (PiMessage.ToolCall tc : asst.toolCalls()) {
                        JsonObject callObj = new JsonObject();
                        callObj.addProperty("id", tc.id());
                        callObj.addProperty("type", "function");
                        JsonObject fn = new JsonObject();
                        fn.addProperty("name", tc.name());
                        fn.addProperty("arguments", GSON.toJson(tc.arguments()));
                        callObj.add("function", fn);
                        calls.add(callObj);
                    }
                    obj.add("tool_calls", calls);
                }
                msgArray.add(obj);
            } else if (msg instanceof PiMessage.ToolResult tr) {
                JsonObject obj = new JsonObject();
                obj.addProperty("role", "tool");
                obj.addProperty("tool_call_id", tr.toolCallId());
                obj.addProperty("content", tr.content());
                msgArray.add(obj);
            }
        }
        root.add("messages", msgArray);

        if (!tools.isEmpty()) {
            JsonArray toolArray = new JsonArray();
            for (PiToolDefinition t : tools) {
                JsonObject wrapper = new JsonObject();
                wrapper.addProperty("type", "function");
                JsonObject fn = new JsonObject();
                fn.addProperty("name", t.name());
                fn.addProperty("description", t.description());
                fn.add("parameters", t.parametersSchema());
                wrapper.add("function", fn);
                toolArray.add(wrapper);
            }
            root.add("tools", toolArray);
            root.addProperty("tool_choice", "auto");
        }
        return GSON.toJson(root);
    }

    private PiMessage.Assistant parseOpenAiResponse(String body) {
        JsonObject root = GSON.fromJson(body, JsonObject.class);
        JsonArray choices = root.getAsJsonArray("choices");
        if (choices == null || choices.isEmpty()) {
            throw new IllegalStateException("OpenAI response had no choices");
        }
        JsonObject choice = choices.get(0).getAsJsonObject();
        String stopReason = choice.has("finish_reason") && !choice.get("finish_reason").isJsonNull()
                ? choice.get("finish_reason").getAsString() : "stop";
        JsonObject msg = choice.getAsJsonObject("message");
        String text = (msg.has("content") && !msg.get("content").isJsonNull())
                ? msg.get("content").getAsString() : "";

        List<PiMessage.ToolCall> toolCalls = new ArrayList<>();
        if (msg.has("tool_calls") && msg.get("tool_calls").isJsonArray()) {
            for (JsonElement el : msg.getAsJsonArray("tool_calls")) {
                JsonObject tc = el.getAsJsonObject();
                String id = tc.has("id") ? tc.get("id").getAsString() : UUID.randomUUID().toString();
                JsonObject fn = tc.getAsJsonObject("function");
                String name = fn.get("name").getAsString();
                JsonObject args = parseJsonObjectSafe(fn.has("arguments") ? fn.get("arguments").getAsString() : "{}");
                toolCalls.add(new PiMessage.ToolCall(id, name, args));
            }
        }

        PiMessage.Usage usage = PiMessage.Usage.ZERO;
        if (root.has("usage") && root.get("usage").isJsonObject()) {
            JsonObject u = root.getAsJsonObject("usage");
            int in = u.has("prompt_tokens") ? u.get("prompt_tokens").getAsInt() : 0;
            int out = u.has("completion_tokens") ? u.get("completion_tokens").getAsInt() : 0;
            usage = new PiMessage.Usage(in, out);
        }
        return new PiMessage.Assistant(text, toolCalls, stopReason, usage, clock.millis());
    }

    private String buildAnthropicBody(PiModelConfig config, List<PiMessage> messages, List<PiToolDefinition> tools) {
        JsonObject root = new JsonObject();
        root.addProperty("model", config.model());
        root.addProperty("max_tokens", config.maxTokens());
        root.addProperty("temperature", config.temperature());

        StringBuilder sysBuf = new StringBuilder();
        JsonArray msgArray = new JsonArray();
        for (PiMessage msg : messages) {
            if (msg instanceof PiMessage.System sys) {
                if (!sysBuf.isEmpty()) sysBuf.append("\n\n");
                sysBuf.append(sys.content());
            } else if (msg instanceof PiMessage.User usr) {
                JsonObject obj = new JsonObject();
                obj.addProperty("role", "user");
                obj.addProperty("content", usr.content());
                msgArray.add(obj);
            } else if (msg instanceof PiMessage.Assistant asst) {
                JsonObject obj = new JsonObject();
                obj.addProperty("role", "assistant");
                JsonArray content = new JsonArray();
                if (!asst.text().isEmpty()) {
                    JsonObject tb = new JsonObject();
                    tb.addProperty("type", "text");
                    tb.addProperty("text", asst.text());
                    content.add(tb);
                }
                for (PiMessage.ToolCall tc : asst.toolCalls()) {
                    JsonObject tu = new JsonObject();
                    tu.addProperty("type", "tool_use");
                    tu.addProperty("id", tc.id());
                    tu.addProperty("name", tc.name());
                    tu.add("input", tc.arguments());
                    content.add(tu);
                }
                obj.add("content", content);
                msgArray.add(obj);
            } else if (msg instanceof PiMessage.ToolResult tr) {
                JsonObject obj = new JsonObject();
                obj.addProperty("role", "user");
                JsonArray content = new JsonArray();
                JsonObject block = new JsonObject();
                block.addProperty("type", "tool_result");
                block.addProperty("tool_use_id", tr.toolCallId());
                block.addProperty("content", tr.content());
                if (tr.isError()) block.addProperty("is_error", true);
                content.add(block);
                obj.add("content", content);
                msgArray.add(obj);
            }
        }
        if (!sysBuf.isEmpty()) {
            root.addProperty("system", sysBuf.toString());
        }
        root.add("messages", msgArray);

        if (!tools.isEmpty()) {
            JsonArray toolArray = new JsonArray();
            for (PiToolDefinition t : tools) {
                JsonObject td = new JsonObject();
                td.addProperty("name", t.name());
                td.addProperty("description", t.description());
                td.add("input_schema", t.parametersSchema());
                toolArray.add(td);
            }
            root.add("tools", toolArray);
        }
        return GSON.toJson(root);
    }

    private PiMessage.Assistant parseAnthropicResponse(String body) {
        JsonObject root = GSON.fromJson(body, JsonObject.class);
        String stopReason = root.has("stop_reason") && !root.get("stop_reason").isJsonNull()
                ? root.get("stop_reason").getAsString() : "end_turn";
        StringBuilder text = new StringBuilder();
        List<PiMessage.ToolCall> toolCalls = new ArrayList<>();
        if (root.has("content") && root.get("content").isJsonArray()) {
            for (JsonElement el : root.getAsJsonArray("content")) {
                JsonObject block = el.getAsJsonObject();
                String type = block.has("type") ? block.get("type").getAsString() : "";
                if ("text".equals(type) && block.has("text")) {
                    text.append(block.get("text").getAsString());
                } else if ("tool_use".equals(type)) {
                    String id = block.get("id").getAsString();
                    String name = block.get("name").getAsString();
                    JsonObject input = block.has("input") && block.get("input").isJsonObject()
                            ? block.getAsJsonObject("input") : new JsonObject();
                    toolCalls.add(new PiMessage.ToolCall(id, name, input));
                }
            }
        }
        PiMessage.Usage usage = PiMessage.Usage.ZERO;
        if (root.has("usage") && root.get("usage").isJsonObject()) {
            JsonObject u = root.getAsJsonObject("usage");
            int in = u.has("input_tokens") ? u.get("input_tokens").getAsInt() : 0;
            int out = u.has("output_tokens") ? u.get("output_tokens").getAsInt() : 0;
            usage = new PiMessage.Usage(in, out);
        }
        return new PiMessage.Assistant(text.toString(), toolCalls, stopReason, usage, clock.millis());
    }

    private String buildGeminiBody(PiModelConfig config, List<PiMessage> messages, List<PiToolDefinition> tools) {
        JsonObject root = new JsonObject();
        StringBuilder sysBuf = new StringBuilder();
        JsonArray contents = new JsonArray();

        for (PiMessage msg : messages) {
            if (msg instanceof PiMessage.System sys) {
                if (!sysBuf.isEmpty()) sysBuf.append("\n\n");
                sysBuf.append(sys.content());
            } else if (msg instanceof PiMessage.User usr) {
                JsonObject content = new JsonObject();
                content.addProperty("role", "user");
                JsonArray parts = new JsonArray();
                JsonObject p = new JsonObject();
                p.addProperty("text", usr.content());
                parts.add(p);
                content.add("parts", parts);
                contents.add(content);
            } else if (msg instanceof PiMessage.Assistant asst) {
                JsonObject content = new JsonObject();
                content.addProperty("role", "model");
                JsonArray parts = new JsonArray();
                if (!asst.text().isEmpty()) {
                    JsonObject p = new JsonObject();
                    p.addProperty("text", asst.text());
                    parts.add(p);
                }
                for (PiMessage.ToolCall tc : asst.toolCalls()) {
                    JsonObject fc = new JsonObject();
                    fc.addProperty("name", tc.name());
                    fc.add("args", tc.arguments());
                    JsonObject p = new JsonObject();
                    p.add("functionCall", fc);
                    parts.add(p);
                }
                content.add("parts", parts);
                contents.add(content);
            } else if (msg instanceof PiMessage.ToolResult tr) {
                JsonObject content = new JsonObject();
                content.addProperty("role", "user");
                JsonArray parts = new JsonArray();
                JsonObject fr = new JsonObject();
                fr.addProperty("name", tr.toolName());
                JsonObject respObj = new JsonObject();
                respObj.addProperty("result", tr.content());
                respObj.addProperty("is_error", tr.isError());
                fr.add("response", respObj);
                JsonObject p = new JsonObject();
                p.add("functionResponse", fr);
                parts.add(p);
                content.add("parts", parts);
                contents.add(content);
            }
        }

        if (!sysBuf.isEmpty()) {
            JsonObject sysObj = new JsonObject();
            JsonArray sysParts = new JsonArray();
            JsonObject sp = new JsonObject();
            sp.addProperty("text", sysBuf.toString());
            sysParts.add(sp);
            sysObj.add("parts", sysParts);
            root.add("system_instruction", sysObj);
        }
        root.add("contents", contents);

        if (!tools.isEmpty()) {
            JsonArray decls = new JsonArray();
            for (PiToolDefinition t : tools) {
                JsonObject fd = new JsonObject();
                fd.addProperty("name", t.name());
                fd.addProperty("description", t.description());
                fd.add("parameters", t.parametersSchema());
                decls.add(fd);
            }
            JsonObject toolGroup = new JsonObject();
            toolGroup.add("functionDeclarations", decls);
            JsonArray toolArr = new JsonArray();
            toolArr.add(toolGroup);
            root.add("tools", toolArr);
        }

        JsonObject genConfig = new JsonObject();
        genConfig.addProperty("temperature", config.temperature());
        genConfig.addProperty("maxOutputTokens", config.maxTokens());
        root.add("generationConfig", genConfig);
        return GSON.toJson(root);
    }

    private PiMessage.Assistant parseGeminiResponse(String body) {
        JsonObject root = GSON.fromJson(body, JsonObject.class);
        JsonArray candidates = root.getAsJsonArray("candidates");
        if (candidates == null || candidates.isEmpty()) {
            throw new IllegalStateException("Gemini response had no candidates");
        }
        JsonObject first = candidates.get(0).getAsJsonObject();
        String stopReason = first.has("finishReason") ? first.get("finishReason").getAsString() : "STOP";
        StringBuilder text = new StringBuilder();
        List<PiMessage.ToolCall> toolCalls = new ArrayList<>();

        if (first.has("content") && first.getAsJsonObject("content").has("parts")) {
            for (JsonElement el : first.getAsJsonObject("content").getAsJsonArray("parts")) {
                JsonObject part = el.getAsJsonObject();
                if (part.has("text") && !part.get("text").isJsonNull()) {
                    text.append(part.get("text").getAsString());
                } else if (part.has("functionCall") && part.get("functionCall").isJsonObject()) {
                    JsonObject fc = part.getAsJsonObject("functionCall");
                    String name = fc.get("name").getAsString();
                    JsonObject args = fc.has("args") && fc.get("args").isJsonObject()
                            ? fc.getAsJsonObject("args") : new JsonObject();
                    toolCalls.add(new PiMessage.ToolCall("gemini-" + UUID.randomUUID(), name, args));
                }
            }
        }

        PiMessage.Usage usage = PiMessage.Usage.ZERO;
        if (root.has("usageMetadata") && root.get("usageMetadata").isJsonObject()) {
            JsonObject u = root.getAsJsonObject("usageMetadata");
            int in = u.has("promptTokenCount") ? u.get("promptTokenCount").getAsInt() : 0;
            int out = u.has("candidatesTokenCount") ? u.get("candidatesTokenCount").getAsInt() : 0;
            usage = new PiMessage.Usage(in, out);
        }
        return new PiMessage.Assistant(text.toString(), toolCalls, stopReason, usage, clock.millis());
    }

    private void recordSuccess() {
        consecutiveFailures.set(0);
        circuitOpenUntilMillis.set(0L);
    }

    private void recordFailure(int status, String detail) {
        int count = consecutiveFailures.incrementAndGet();
        if (count >= FAILURE_THRESHOLD) {
            circuitOpenUntilMillis.set(clock.millis() + QUIET_PERIOD_MILLIS);
            LOGGER.warn("[EconomyCraft-Pi] Circuit breaker opened after {} failures (HTTP {}): {}", count, status, detail);
        } else {
            LOGGER.warn("[EconomyCraft-Pi] LLM call failed ({}/{}): HTTP {} {}", count, FAILURE_THRESHOLD, status, detail);
        }
    }

    private static boolean isLocalEndpoint(String baseUrl) {
        if (baseUrl == null) return false;
        String lower = baseUrl.toLowerCase();
        return lower.contains("localhost") || lower.contains("127.0.0.1") || lower.contains("::1");
    }

    private static JsonObject parseJsonObjectSafe(String raw) {
        try {
            JsonElement el = JsonParser.parseString(raw);
            return el.isJsonObject() ? el.getAsJsonObject() : new JsonObject();
        } catch (Exception e) {
            return new JsonObject();
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
