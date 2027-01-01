package com.reazip.economycraft.pi.agent;

import com.reazip.economycraft.pi.ai.PiLlmClient;
import com.reazip.economycraft.pi.ai.PiMessage;
import com.reazip.economycraft.pi.ai.PiToolDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Native Java port of {@code runLoop} from {@code earendil-works/pi/packages/agent/src/agent-loop.ts}.
 */
public final class PiAgentLoop {
    private final PiLlmClient llmClient;

    public PiAgentLoop(PiLlmClient llmClient) {
        this.llmClient = llmClient;
    }

    public record RunResult(
            List<PiMessage> transcript,
            String finalText,
            int turnsExecuted,
            int totalInputTokens,
            int totalOutputTokens,
            boolean aborted
    ) {}

    public RunResult run(
            String userPrompt,
            List<PiAgentTool> tools,
            PiAgentConfig config,
            AtomicBoolean abortSignal,
            Consumer<PiAgentEvent> eventSink
    ) {
        Consumer<PiAgentEvent> sink = (eventSink == null) ? e -> {} : eventSink;
        AtomicBoolean signal = (abortSignal == null) ? new AtomicBoolean(false) : abortSignal;

        Map<String, PiAgentTool> toolMap = new LinkedHashMap<>();
        List<PiToolDefinition> toolDefs = new ArrayList<>(tools.size());
        for (PiAgentTool tool : tools) {
            PiToolDefinition def = tool.definition();
            toolMap.put(def.name(), tool);
            toolDefs.add(def);
        }

        List<PiMessage> transcript = new ArrayList<>();
        if (config.systemPrompt() != null && !config.systemPrompt().isBlank()) {
            transcript.add(PiMessage.System.of(config.systemPrompt()));
        }
        transcript.add(PiMessage.User.of(userPrompt));

        sink.accept(new PiAgentEvent.AgentStart());

        int turns = 0;
        int totalIn = 0;
        int totalOut = 0;
        String finalText = "";
        boolean aborted = false;

        while (turns < config.maxTurns()) {
            if (signal.get()) {
                aborted = true;
                break;
            }
            turns++;
            sink.accept(new PiAgentEvent.TurnStart(turns));

            PiMessage.Assistant assistant = llmClient.complete(config.modelConfig(), transcript, toolDefs).join();
            transcript.add(assistant);
            totalIn += assistant.usage().inputTokens();
            totalOut += assistant.usage().outputTokens();
            if (!assistant.text().isBlank()) {
                finalText = assistant.text();
            }
            sink.accept(new PiAgentEvent.AssistantResponse(assistant));

            if (!assistant.hasToolCalls()) {
                sink.accept(new PiAgentEvent.TurnEnd(turns, assistant, List.of()));
                break;
            }

            List<PiMessage.ToolResult> results = executeToolCalls(
                    assistant.toolCalls(), toolMap, config, signal, sink);
            transcript.addAll(results);
            sink.accept(new PiAgentEvent.TurnEnd(turns, assistant, results));

            if (signal.get()) {
                aborted = true;
                break;
            }
        }

        List<PiMessage> immutableTranscript = List.copyOf(transcript);
        sink.accept(new PiAgentEvent.AgentEnd(immutableTranscript, aborted, finalText));
        return new RunResult(immutableTranscript, finalText, turns, totalIn, totalOut, aborted);
    }

    private List<PiMessage.ToolResult> executeToolCalls(
            List<PiMessage.ToolCall> calls,
            Map<String, PiAgentTool> toolMap,
            PiAgentConfig config,
            AtomicBoolean abortSignal,
            Consumer<PiAgentEvent> sink
    ) {
        if (config.toolExecutionMode() == PiAgentConfig.ToolExecutionMode.PARALLEL && calls.size() > 1) {
            List<CompletableFuture<PiMessage.ToolResult>> futures = new ArrayList<>(calls.size());
            for (PiMessage.ToolCall call : calls) {
                futures.add(CompletableFuture.supplyAsync(() -> runSingleTool(call, toolMap, config, abortSignal, sink)));
            }
            List<PiMessage.ToolResult> ordered = new ArrayList<>(calls.size());
            for (CompletableFuture<PiMessage.ToolResult> f : futures) {
                ordered.add(f.join());
            }
            return ordered;
        }

        List<PiMessage.ToolResult> results = new ArrayList<>(calls.size());
        for (PiMessage.ToolCall call : calls) {
            if (abortSignal.get()) {
                results.add(PiMessage.ToolResult.error(call.id(), call.name(), "Aborted before execution"));
                continue;
            }
            results.add(runSingleTool(call, toolMap, config, abortSignal, sink));
        }
        return results;
    }

    private PiMessage.ToolResult runSingleTool(
            PiMessage.ToolCall call,
            Map<String, PiAgentTool> toolMap,
            PiAgentConfig config,
            AtomicBoolean abortSignal,
            Consumer<PiAgentEvent> sink
    ) {
        sink.accept(new PiAgentEvent.ToolExecutionStart(call));
        PiMessage.ToolResult result;
        if (abortSignal.get()) {
            result = PiMessage.ToolResult.error(call.id(), call.name(), "Aborted");
        } else {
            String blockedReason = config.beforeToolCallGuard().apply(call);
            if (blockedReason != null && !blockedReason.isBlank()) {
                result = PiMessage.ToolResult.error(call.id(), call.name(), "Blocked: " + blockedReason);
            } else {
                PiAgentTool tool = toolMap.get(call.name());
                if (tool == null) {
                    result = PiMessage.ToolResult.error(call.id(), call.name(), "Unknown tool: " + call.name());
                } else {
                    try {
                        PiAgentTool.ToolExecutionResult exec = tool.execute(call.arguments());
                        result = exec.isError()
                                ? PiMessage.ToolResult.error(call.id(), call.name(), exec.content())
                                : PiMessage.ToolResult.ok(call.id(), call.name(), exec.content());
                    } catch (Exception ex) {
                        result = PiMessage.ToolResult.error(call.id(), call.name(),
                                "Tool failed: " + (ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName()));
                    }
                }
            }
        }
        sink.accept(new PiAgentEvent.ToolExecutionEnd(call, result));
        return result;
    }
}
