package baritone.plus.ai;

import baritone.plus.config.BaritonePlusConfig;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Lightweight async REST client for the Gemini v1 Interactions API.
 * Uses Java's built-in HttpClient and Minecraft's bundled Gson (zero extra dependencies).
 */
public class GeminiClient implements AiClient {

    private static final String INTERACTIONS_URL =
            "https://generativelanguage.googleapis.com/v1/interactions";

    private static final Gson GSON = new Gson();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private volatile String lastInteractionId = null;
    private volatile long memoryGen = 0L;

    @Override
    public AiProvider provider() {
        return AiProvider.GEMINI;
    }

    @Override
    public boolean hasMemory() {
        return lastInteractionId != null && !lastInteractionId.isBlank();
    }

    @Override
    public void resetMemory() {
        memoryGen++;
        lastInteractionId = null;
    }

    @Override
    public CompletableFuture<TurnResponse> sendUserMessage(
            String apiKey,
            String model,
            BaritonePlusConfig.ThinkingLevel thinkingLevel,
            String systemInstruction,
            String userPrompt,
            List<ToolDefinition> tools
    ) {
        return createInteraction(
                apiKey,
                model,
                thinkingLevel,
                systemInstruction,
                new JsonPrimitive(userPrompt),
                tools
        );
    }

    @Override
    public CompletableFuture<TurnResponse> sendToolResults(
            String apiKey,
            String model,
            BaritonePlusConfig.ThinkingLevel thinkingLevel,
            String systemInstruction,
            List<ToolResult> results,
            List<ToolDefinition> tools
    ) {
        JsonArray arr = new JsonArray();
        for (ToolResult r : results) {
            JsonObject obj = new JsonObject();
            obj.addProperty("type", "function_result");
            obj.addProperty("call_id", r.callId());
            obj.addProperty("name", r.name());
            obj.addProperty("result", r.output());
            if (r.isError()) {
                obj.addProperty("is_error", true);
            }
            arr.add(obj);
        }
        return createInteraction(
                apiKey,
                model,
                thinkingLevel,
                systemInstruction,
                arr,
                tools
        );
    }

    private CompletableFuture<TurnResponse> createInteraction(
            String apiKey,
            String model,
            BaritonePlusConfig.ThinkingLevel thinkingLevel,
            String systemInstruction,
            JsonElement input,
            List<ToolDefinition> tools
    ) {
        final long reqGen = memoryGen;
        final String prevId = lastInteractionId;

        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        if (systemInstruction != null && !systemInstruction.isBlank()) {
            body.addProperty("system_instruction", systemInstruction);
        }
        body.add("input", input);
        if (tools != null && !tools.isEmpty()) {
            body.add("tools", buildToolsJson(tools));
        }
        if (prevId != null && !prevId.isBlank()) {
            body.addProperty("previous_interaction_id", prevId);
        }

        JsonObject genConfig = new JsonObject();
        int maxTokens = (thinkingLevel == BaritonePlusConfig.ThinkingLevel.MEDIUM
                || thinkingLevel == BaritonePlusConfig.ThinkingLevel.HIGH) ? 4096 : 1536;
        genConfig.addProperty("max_output_tokens", maxTokens);
        if (thinkingLevel != null && thinkingLevel != BaritonePlusConfig.ThinkingLevel.DEFAULT) {
            genConfig.addProperty("thinking_level", thinkingLevel.name().toLowerCase());
        }
        body.add("generation_config", genConfig);

        body.addProperty("store", true);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(INTERACTIONS_URL))
                .timeout(Duration.ofSeconds(75))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
                .build();

        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(resp -> parseResponse(resp, reqGen))
                .exceptionally(ex -> new TurnResponse(null, List.of(), ex.getMessage()));
    }

    private static JsonArray buildToolsJson(List<ToolDefinition> tools) {
        JsonArray arr = new JsonArray();
        for (ToolDefinition def : tools) {
            JsonObject fn = new JsonObject();
            fn.addProperty("type", "function");
            fn.addProperty("name", def.name());
            fn.addProperty("description", def.description());

            JsonObject params = new JsonObject();
            params.addProperty("type", "object");
            params.add("properties", def.properties());
            if (def.required() != null && !def.required().isEmpty()) {
                JsonArray req = new JsonArray();
                def.required().forEach(req::add);
                params.add("required", req);
            }
            fn.add("parameters", params);
            arr.add(fn);
        }
        return arr;
    }

    private TurnResponse parseResponse(HttpResponse<String> response, long reqGen) {
        int code = response.statusCode();
        String raw = response.body() == null ? "" : response.body();
        if (code < 200 || code >= 300) {
            String snippet = raw.length() > 300 ? raw.substring(0, 300) + "..." : raw;
            return new TurnResponse(null, List.of(), "HTTP " + code + ": " + snippet);
        }

        try {
            JsonObject json = JsonParser.parseString(raw).getAsJsonObject();
            String id = json.has("id") && !json.get("id").isJsonNull() ? json.get("id").getAsString() : null;

            StringBuilder textOut = new StringBuilder();
            List<ToolCall> calls = new ArrayList<>();

            if (json.has("steps") && json.get("steps").isJsonArray()) {
                for (JsonElement el : json.getAsJsonArray("steps")) {
                    if (!el.isJsonObject()) continue;
                    JsonObject step = el.getAsJsonObject();
                    String type = step.has("type") && !step.get("type").isJsonNull()
                            ? step.get("type").getAsString() : "";

                    if ("function_call".equals(type)) {
                        String callId = step.has("id") ? step.get("id").getAsString() : "";
                        String name = step.has("name") ? step.get("name").getAsString() : "";
                        JsonObject args = step.has("arguments") && step.get("arguments").isJsonObject()
                                ? step.getAsJsonObject("arguments") : new JsonObject();
                        calls.add(new ToolCall(callId, name, args));
                    } else if ("model_output".equals(type) && step.has("content") && step.get("content").isJsonArray()) {
                        for (JsonElement cEl : step.getAsJsonArray("content")) {
                            if (!cEl.isJsonObject()) continue;
                            JsonObject cObj = cEl.getAsJsonObject();
                            String cType = cObj.has("type") ? cObj.get("type").getAsString() : "";
                            if ("text".equals(cType) && cObj.has("text")) {
                                if (!textOut.isEmpty()) textOut.append("\n");
                                textOut.append(cObj.get("text").getAsString());
                            }
                        }
                    } else if ("text".equals(type) && step.has("text")) {
                        if (!textOut.isEmpty()) textOut.append("\n");
                        textOut.append(step.get("text").getAsString());
                    }
                }
            }

            if (id != null && !id.isBlank() && memoryGen == reqGen) {
                lastInteractionId = id;
            }

            return new TurnResponse(textOut.toString().trim(), calls, null);
        } catch (Exception e) {
            return new TurnResponse(null, List.of(), "Parse error: " + e.getMessage());
        }
    }
}
