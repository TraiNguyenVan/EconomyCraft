package com.reazip.economycraft.pi;

import com.google.gson.JsonObject;
import com.reazip.economycraft.pi.agent.PiAgentConfig;
import com.reazip.economycraft.pi.agent.PiAgentLoop;
import com.reazip.economycraft.pi.agent.PiAgentTool;
import com.reazip.economycraft.pi.ai.PiLlmClient;
import com.reazip.economycraft.pi.ai.PiModelConfig;
import com.reazip.economycraft.pi.ai.PiToolDefinition;
import com.reazip.economycraft.pi.reprice.RepricingGuardrails;
import com.reazip.economycraft.time.MutableClock;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PiAgentLoopTest {
    private HttpServer server;
    private int port;
    private final AtomicInteger calls = new AtomicInteger(0);
    private String[] responses = new String[0];

    @BeforeEach
    void setUp() throws IOException {
        calls.set(0);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/", exchange -> {
            int idx = Math.min(calls.getAndIncrement(), responses.length - 1);
            byte[] bytes = responses[idx].getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void openAiMultiTurnToolLoopExecutesToolAndReturnsFinalAnswer() {
        responses = new String[] {
                """
                {
                  "choices": [{
                    "finish_reason": "tool_calls",
                    "message": {
                      "role": "assistant",
                      "content": null,
                      "tool_calls": [{
                        "id": "call_1",
                        "type": "function",
                        "function": { "name": "get_price", "arguments": "{\\"key\\":\\"minecraft:diamond\\"}" }
                      }]
                    }
                  }],
                  "usage": { "prompt_tokens": 50, "completion_tokens": 20 }
                }
                """,
                """
                {
                  "choices": [{
                    "finish_reason": "stop",
                    "message": {
                      "role": "assistant",
                      "content": "Repriced minecraft:diamond to 900."
                    }
                  }],
                  "usage": { "prompt_tokens": 80, "completion_tokens": 12 }
                }
                """
        };

        PiLlmClient client = new PiLlmClient(HttpClient.newHttpClient(), new MutableClock(1_000L));
        PiAgentLoop loop = new PiAgentLoop(client);
        PiModelConfig model = new PiModelConfig(
                PiModelConfig.Provider.OPENAI_COMPATIBLE,
                "http://127.0.0.1:" + port + "/v1",
                "gpt-4o-mini",
                "test-key",
                0.2,
                512,
                10
        );

        AtomicInteger toolExecs = new AtomicInteger(0);
        PiAgentTool getPrice = new PiAgentTool() {
            @Override
            public PiToolDefinition definition() {
                return new PiToolDefinition("get_price", "Get item price", PiToolDefinition.emptyObjectSchema());
            }

            @Override
            public ToolExecutionResult execute(JsonObject arguments) {
                toolExecs.incrementAndGet();
                return ToolExecutionResult.ok("{\"key\":\"minecraft:diamond\",\"unit_buy\":800}");
            }
        };

        PiAgentLoop.RunResult res = loop.run(
                "Check diamond price",
                List.of(getPrice),
                new PiAgentConfig(model, "You are a pricing agent.", 4, PiAgentConfig.ToolExecutionMode.SEQUENTIAL, null),
                new AtomicBoolean(false),
                null
        );

        assertEquals(2, res.turnsExecuted());
        assertEquals(1, toolExecs.get());
        assertEquals(130, res.totalInputTokens());
        assertEquals(32, res.totalOutputTokens());
        assertFalse(res.aborted());
        assertTrue(res.finalText().contains("900"));
    }

    @Test
    void guardrailsClampDeltaAndPreventArbitrage() {
        RepricingGuardrails guardrails = new RepricingGuardrails(0.25, 1L, 1_000_000L, 10);

        assertFalse(guardrails.validate(false, 100, 50, 120, 60, 0).allowed());

        RepricingGuardrails.ValidationResult res = guardrails.validate(true, 100, 50, 200, 150, 0);
        assertTrue(res.allowed());
        assertEquals(125L, res.clampedBuy());
        assertEquals(63L, res.clampedSell());

        RepricingGuardrails.ValidationResult arb = guardrails.validate(true, 100, 100, 80, 120, 0);
        assertTrue(arb.allowed());
        assertEquals(80L, arb.clampedBuy());
        assertEquals(80L, arb.clampedSell());

        assertFalse(guardrails.validate(true, 100, 50, 110, 55, 10).allowed());
    }
}
