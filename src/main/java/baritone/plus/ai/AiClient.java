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

    record TurnResponse(String outputText, List<ToolCall> toolCalls, String error) {}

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
