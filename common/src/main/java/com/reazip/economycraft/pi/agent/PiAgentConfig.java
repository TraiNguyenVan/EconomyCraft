package com.reazip.economycraft.pi.agent;

import com.reazip.economycraft.pi.ai.PiMessage;
import com.reazip.economycraft.pi.ai.PiModelConfig;

import java.util.function.Function;

/**
 * Configuration for a {@link PiAgentLoop} run, mirroring {@code AgentLoopConfig} in {@code @earendil-works/pi-agent-core}.
 */
public record PiAgentConfig(
        PiModelConfig modelConfig,
        String systemPrompt,
        int maxTurns,
        ToolExecutionMode toolExecutionMode,
        Function<PiMessage.ToolCall, String> beforeToolCallGuard
) {
    public enum ToolExecutionMode {
        SEQUENTIAL,
        PARALLEL
    }

    public PiAgentConfig {
        maxTurns = Math.max(1, maxTurns);
        toolExecutionMode = (toolExecutionMode == null) ? ToolExecutionMode.SEQUENTIAL : toolExecutionMode;
        beforeToolCallGuard = (beforeToolCallGuard == null) ? tc -> null : beforeToolCallGuard;
    }
}
