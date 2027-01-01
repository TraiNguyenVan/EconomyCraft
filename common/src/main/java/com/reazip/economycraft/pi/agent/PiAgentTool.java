package com.reazip.economycraft.pi.agent;

import com.google.gson.JsonObject;
import com.reazip.economycraft.pi.ai.PiToolDefinition;

/**
 * Executable tool contract ported from {@code AgentTool} in {@code @earendil-works/pi-agent-core}.
 */
public interface PiAgentTool {
    PiToolDefinition definition();

    ToolExecutionResult execute(JsonObject arguments);

    record ToolExecutionResult(String content, boolean isError) {
        public static ToolExecutionResult ok(String content) {
            return new ToolExecutionResult(content, false);
        }

        public static ToolExecutionResult error(String message) {
            return new ToolExecutionResult(message, true);
        }
    }
}
