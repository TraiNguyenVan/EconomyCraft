package com.reazip.economycraft.aipricing;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.reazip.economycraft.aipricing.AiPricingLlmClient.ConversationTurn;
import com.reazip.economycraft.aipricing.AiPricingLlmClient.ToolCall;
import com.reazip.economycraft.aipricing.AiPricingLlmClient.ToolSpec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AiPricingLlmClientTest {

    private static List<ToolSpec> sampleTools() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", new JsonObject());
        return List.of(new ToolSpec("get_p2p_market_summary", "summary", schema));
    }

    @Test
    void buildsAndParsesOpenAiToolCallTurn() {
        JsonObject args = new JsonObject();
        args.addProperty("limit", 10);
        List<ConversationTurn> history = List.of(
                ConversationTurn.user("Check market"),
                ConversationTurn.assistant(null, List.of(new ToolCall("call_1", "get_p2p_market_summary", args))),
                ConversationTurn.toolResult("call_1", "get_p2p_market_summary", "{\"items\":[]}")
        );

        String req = AiPricingLlmClient.buildOpenAiRequest("gpt-4o-mini", 0.2, "sys", history, sampleTools());
        JsonObject root = JsonParser.parseString(req).getAsJsonObject();
        assertEquals("gpt-4o-mini", root.get("model").getAsString());
        assertEquals(32_000, root.get("max_tokens").getAsInt());
        assertEquals("medium", root.getAsJsonObject("reasoning").get("effort").getAsString());
        assertEquals(4, root.getAsJsonArray("messages").size());
        assertEquals("tool", root.getAsJsonArray("messages").get(3).getAsJsonObject().get("role").getAsString());
        assertEquals(1, root.getAsJsonArray("tools").size());

        String resp = """
                {
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [{
                        "id": "call_abc",
                        "type": "function",
                        "function": {
                          "name": "propose_price_change",
                          "arguments": "{\\"market_key\\":\\"minecraft:diamond\\",\\"new_buy\\":110,\\"reason\\":\\"rising\\"}"
                        }
                      }]
                    }
                  }],
                  "usage": {
                    "prompt_tokens": 321,
                    "completion_tokens": 45
                  }
                }
                """;
        var parsed = AiPricingLlmClient.parseOpenAiResponse(resp);
        assertNull(parsed.error());
        assertEquals(321, parsed.inputTokens());
        assertEquals(45, parsed.outputTokens());
        assertEquals(1, parsed.toolCalls().size());
        assertEquals("call_abc", parsed.toolCalls().get(0).id());
        assertEquals("propose_price_change", parsed.toolCalls().get(0).name());
        assertEquals("minecraft:diamond", parsed.toolCalls().get(0).arguments().get("market_key").getAsString());
    }

    @Test
    void buildsAndParsesGeminiToolCallTurnIncludingThoughtSignature() {
        JsonObject args = new JsonObject();
        args.addProperty("limit", 5);
        List<ConversationTurn> history = List.of(
                ConversationTurn.user("Check market"),
                ConversationTurn.assistant(null, List.of(new ToolCall("g_1", "get_p2p_market_summary", args, "sig_123"))),
                ConversationTurn.toolResult("g_1", "get_p2p_market_summary", "{\"items\":[]}")
        );

        String req = AiPricingLlmClient.buildGeminiRequest(0.2, "sys", history, sampleTools());
        JsonObject root = JsonParser.parseString(req).getAsJsonObject();
        JsonArray contents = root.getAsJsonArray("contents");
        assertEquals(3, contents.size());
        JsonObject modelPart = contents.get(1).getAsJsonObject().getAsJsonArray("parts").get(0).getAsJsonObject();
        assertEquals("sig_123", modelPart.get("thoughtSignature").getAsString());
        assertTrue(contents.get(2).getAsJsonObject().getAsJsonArray("parts").get(0).getAsJsonObject()
                .has("functionResponse"));

        String resp = """
                {
                  "candidates": [{
                    "content": {
                      "parts": [{
                        "functionCall": {
                          "name": "get_p2p_market_summary",
                          "args": { "limit": 10 }
                        },
                        "thoughtSignature": "sig_next"
                      }]
                    }
                  }],
                  "usageMetadata": {
                    "promptTokenCount": 512,
                    "candidatesTokenCount": 64
                  }
                }
                """;
        var parsed = AiPricingLlmClient.parseGeminiResponse(resp);
        assertNull(parsed.error());
        assertEquals(512, parsed.inputTokens());
        assertEquals(64, parsed.outputTokens());
        assertEquals(1, parsed.toolCalls().size());
        assertEquals("sig_next", parsed.toolCalls().get(0).thoughtSignature());
        assertEquals(10, parsed.toolCalls().get(0).arguments().get("limit").getAsInt());
    }

    @Test
    void omitsReasoningFieldWhenEffortIsBlank() {
        String req = AiPricingLlmClient.buildOpenAiRequest("gpt-4o-mini", 0.2, "", "sys", List.of(), sampleTools());
        JsonObject root = JsonParser.parseString(req).getAsJsonObject();
        assertFalse(root.has("reasoning"));

        String reqHigh = AiPricingLlmClient.buildOpenAiRequest("gpt-4o-mini", 0.2, "high", "sys", List.of(), sampleTools());
        assertEquals("high", JsonParser.parseString(reqHigh).getAsJsonObject()
                .getAsJsonObject("reasoning").get("effort").getAsString());
    }

    @Test
    void reportsTruncationErrorWhenOutputLimitHit() {
        String openAi = "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"role\":\"assistant\",\"content\":null}}],\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":32000}}";
        var r1 = AiPricingLlmClient.parseOpenAiResponse(openAi);
        assertNotNull(r1.error());
        assertTrue(r1.error().contains("truncated"));
        assertEquals(120, r1.inputTokens());
        assertEquals(32000, r1.outputTokens());

        String gemini = "{\"candidates\":[{\"finishReason\":\"MAX_TOKENS\",\"content\":{\"parts\":[]}}],\"usageMetadata\":{\"promptTokenCount\":95,\"candidatesTokenCount\":32000}}";
        var r2 = AiPricingLlmClient.parseGeminiResponse(gemini);
        assertNotNull(r2.error());
        assertTrue(r2.error().contains("truncated"));
        assertEquals(95, r2.inputTokens());
        assertEquals(32000, r2.outputTokens());
    }

    @Test
    void circuitBreakerOpensAfterThreeFailuresAndResetsOnSuccess() {
        long[] now = {1_000L};
        AiPricingLlmClient client = new AiPricingLlmClient(java.net.http.HttpClient.newHttpClient(), () -> now[0]);
        assertFalse(client.isCircuitOpen());
        client.recordFailure(500, "err1");
        client.recordFailure(500, "err2");
        assertFalse(client.isCircuitOpen());
        client.recordFailure(500, "err3");
        assertTrue(client.isCircuitOpen());
        now[0] += 31 * 60 * 1000L;
        assertFalse(client.isCircuitOpen());
        client.recordSuccess();
        assertEquals(0, client.getConsecutiveFailures());
    }
}
