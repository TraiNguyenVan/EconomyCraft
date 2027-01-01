package com.reazip.economycraft.pi.agent;

import com.reazip.economycraft.pi.ai.PiMessage;

import java.util.List;

/**
 * Lifecycle events emitted by {@link PiAgentLoop}, mirroring {@code AgentEvent} in {@code @earendil-works/pi-agent-core}.
 */
public sealed interface PiAgentEvent permits
        PiAgentEvent.AgentStart,
        PiAgentEvent.TurnStart,
        PiAgentEvent.AssistantResponse,
        PiAgentEvent.ToolExecutionStart,
        PiAgentEvent.ToolExecutionEnd,
        PiAgentEvent.TurnEnd,
        PiAgentEvent.AgentEnd {

    record AgentStart() implements PiAgentEvent {}
    record TurnStart(int turnNumber) implements PiAgentEvent {}
    record AssistantResponse(PiMessage.Assistant message) implements PiAgentEvent {}
    record ToolExecutionStart(PiMessage.ToolCall toolCall) implements PiAgentEvent {}
    record ToolExecutionEnd(PiMessage.ToolCall toolCall, PiMessage.ToolResult result) implements PiAgentEvent {}
    record TurnEnd(int turnNumber, PiMessage.Assistant assistant, List<PiMessage.ToolResult> toolResults) implements PiAgentEvent {}
    record AgentEnd(List<PiMessage> transcript, boolean aborted, String finalText) implements PiAgentEvent {}
}
