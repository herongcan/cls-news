package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.function.Consumer;

public interface ResearchLlm {

    Turn chat(List<Message> messages, JsonNode tools) throws Exception;

    default Turn chat(List<Message> messages, JsonNode tools, Consumer<String> onDelta) throws Exception {
        return chat(messages, tools);
    }

    default ProviderProbe probeTools() {
        return null;
    }

    default ProviderProbe lastProbe() {
        return null;
    }

    boolean ready();

    String modelName();

    record Turn(String content, List<ToolCall> toolCalls,
                int tokensIn, int tokensOut, long latencyMs) {
        public boolean wantsTools() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }

    record ToolCall(String id, String name, String arguments) {
    }

    record Message(String role, String content, List<ToolCall> toolCalls, String toolCallId) {

        public static Message system(String content) {
            return new Message("system", content, null, null);
        }

        public static Message user(String content) {
            return new Message("user", content, null, null);
        }

        public static Message assistantTools(List<ToolCall> calls) {
            return new Message("assistant", null, calls, null);
        }

        public static Message tool(String toolCallId, String result) {
            return new Message("tool", result, null, toolCallId);
        }
    }
}
