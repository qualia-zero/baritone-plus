package baritone.plus.ai;

import com.google.gson.JsonObject;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Provider-agnostic async client contract for the embedded AI orchestrator.
 */
public interface AiClient {

    record ToolCall(String id, String name, JsonObject arguments) {}

    record ToolResult(String callId, String name, String output, boolean isError) {}

    record ToolDefinition(String name, String description, JsonObject properties, List<String> required) {}

    record UsageInfo(int totalInputTokens, int cachedReadTokens, int cacheWriteTokens, int outputTokens) {
        public static final UsageInfo EMPTY = new UsageInfo(0, 0, 0, 0);

        public boolean hasData() {
            return totalInputTokens > 0 || cachedReadTokens > 0 || cacheWriteTokens > 0 || outputTokens > 0;
        }

        public int cacheHitPercent() {
            if (totalInputTokens <= 0) return 0;
            return (int) Math.round((cachedReadTokens * 100.0) / totalInputTokens);
        }

        public UsageInfo add(UsageInfo other) {
            if (other == null) return this;
            return new UsageInfo(
                    totalInputTokens + other.totalInputTokens,
                    cachedReadTokens + other.cachedReadTokens,
                    cacheWriteTokens + other.cacheWriteTokens,
                    outputTokens + other.outputTokens
            );
        }
    }

    record TurnResponse(String outputText, List<ToolCall> toolCalls, String error, UsageInfo usage) {
        public TurnResponse(String outputText, List<ToolCall> toolCalls, String error) {
            this(outputText, toolCalls, error, null);
        }
    }

    record ModelInfo(String id, String displayName, List<String> thinkingLevels, int maxOutputTokens) {}

    record ModelsResult(List<ModelInfo> models, String error) {}

    AiProvider provider();

    CompletableFuture<ModelsResult> fetchModels(String apiKey);

    CompletableFuture<TurnResponse> sendUserMessage(
            String apiKey,
            String model,
            String thinkingLevel,
            String systemInstruction,
            String userPrompt,
            List<ToolDefinition> tools
    );

    CompletableFuture<TurnResponse> sendToolResults(
            String apiKey,
            String model,
            String thinkingLevel,
            String systemInstruction,
            List<ToolResult> results,
            List<ToolDefinition> tools
    );

    boolean hasMemory();

    void resetMemory();
}
