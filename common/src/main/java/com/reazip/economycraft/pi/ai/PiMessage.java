package com.reazip.economycraft.pi.ai;

import com.google.gson.JsonObject;

import java.util.List;

/**
 * Unified conversation message model ported from {@code @earendil-works/pi-ai}.
 */
public sealed interface PiMessage permits
        PiMessage.System,
        PiMessage.User,
        PiMessage.Assistant,
        PiMessage.ToolResult {

    long timestamp();

    record System(String content, long timestamp) implements PiMessage {
        public static System of(String content) {
            return new System(content, System.currentTimeMillis());
        }
    }

    record User(String content, long timestamp) implements PiMessage {
        public static User of(String content) {
            return new User(content, System.currentTimeMillis());
        }
    }

    record ToolCall(String id, String name, JsonObject arguments) {
        public ToolCall {
            arguments = (arguments == null) ? new JsonObject() : arguments;
        }
    }

    record Usage(int inputTokens, int outputTokens) {
        public static final Usage ZERO = new Usage(0, 0);
    }

    record Assistant(
            String text,
            List<ToolCall> toolCalls,
            String stopReason,
            Usage usage,
            long timestamp
    ) implements PiMessage {
        public Assistant {
            text = (text == null) ? "" : text;
            toolCalls = (toolCalls == null) ? List.of() : List.copyOf(toolCalls);
            stopReason = (stopReason == null) ? "stop" : stopReason;
            usage = (usage == null) ? Usage.ZERO : usage;
        }

        public boolean hasToolCalls() {
            return !toolCalls.isEmpty();
        }
    }

    record ToolResult(
            String toolCallId,
            String toolName,
            String content,
            boolean isError,
            long timestamp
    ) implements PiMessage {
        public static ToolResult ok(String toolCallId, String toolName, String content) {
            return new ToolResult(toolCallId, toolName, content, false, System.currentTimeMillis());
        }

        public static ToolResult error(String toolCallId, String toolName, String errorMessage) {
            return new ToolResult(toolCallId, toolName, errorMessage, true, System.currentTimeMillis());
        }
    }
}
