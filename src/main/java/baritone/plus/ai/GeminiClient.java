package baritone.plus.ai;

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
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * Lightweight async REST client for the Gemini v1 Interactions API & v1beta Models API.
 * Uses Java's built-in HttpClient and Minecraft's bundled Gson (zero extra dependencies).
 */
public class GeminiClient implements AiClient {

    private static final String INTERACTIONS_URL =
            "https://generativelanguage.googleapis.com/v1/interactions";
    private static final String MODELS_URL =
            "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100";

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
    public CompletableFuture<ModelsResult> fetchModels(String apiKey) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(MODELS_URL))
                .timeout(Duration.ofSeconds(20))
                .header("x-goog-api-key", apiKey)
                .GET()
                .build();

        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(GeminiClient::parseModelsResponse)
                .exceptionally(ex -> new ModelsResult(List.of(), ex.getMessage()));
    }

    static ModelsResult parseModelsResponse(HttpResponse<String> response) {
        return parseModelsJson(response.statusCode(), response.body());
    }

    static ModelsResult parseModelsJson(int code, String rawBody) {
        String raw = rawBody == null ? "" : rawBody;
        if (code < 200 || code >= 300) {
            String snippet = raw.length() > 300 ? raw.substring(0, 300) + "..." : raw;
            return new ModelsResult(List.of(), "HTTP " + code + ": " + snippet);
        }
        try {
            JsonObject json = JsonParser.parseString(raw).getAsJsonObject();
            List<ModelInfo> result = new ArrayList<>();
            if (json.has("models") && json.get("models").isJsonArray()) {
                for (JsonElement el : json.getAsJsonArray("models")) {
                    if (!el.isJsonObject()) continue;
                    JsonObject m = el.getAsJsonObject();
                    String fullName = m.has("name") && !m.get("name").isJsonNull() ? m.get("name").getAsString() : "";
                    String id = fullName.startsWith("models/") ? fullName.substring("models/".length()) : fullName;
                    if (id.isBlank() || !isChatAgentModel(id, m)) continue;

                    String displayName = m.has("displayName") && !m.get("displayName").isJsonNull()
                            ? m.get("displayName").getAsString() : id;
                    int maxOut = m.has("outputTokenLimit") && !m.get("outputTokenLimit").isJsonNull()
                            ? m.get("outputTokenLimit").getAsInt() : 0;
                    List<String> levels = resolveThinkingLevels(id, m);
                    result.add(new ModelInfo(id, displayName, levels, maxOut));
                }
            }
            result.sort(Comparator.comparingInt((ModelInfo m) -> modelPriority(m.id())).reversed());
            return new ModelsResult(List.copyOf(result), null);
        } catch (Exception e) {
            return new ModelsResult(List.of(), "Parse error: " + e.getMessage());
        }
    }

    private static boolean isChatAgentModel(String id, JsonObject m) {
        boolean supportsGenerateContent = false;
        if (m.has("supportedGenerationMethods") && m.get("supportedGenerationMethods").isJsonArray()) {
            for (JsonElement method : m.getAsJsonArray("supportedGenerationMethods")) {
                if ("generateContent".equals(method.getAsString())) {
                    supportsGenerateContent = true;
                    break;
                }
            }
        }
        if (!supportsGenerateContent) return false;

        String lower = id.toLowerCase(Locale.ROOT);
        return !(lower.contains("embedding")
                || lower.contains("imagen")
                || lower.contains("veo")
                || lower.contains("aqa")
                || lower.contains("tts")
                || lower.contains("audio")
                || lower.contains("image")
                || lower.contains("robotics")
                || lower.contains("live")
                || lower.contains("lyria")
                || lower.contains("genie"));
    }

    private static List<String> resolveThinkingLevels(String id, JsonObject m) {
        if (!m.has("thinking") || m.get("thinking").isJsonNull() || !m.get("thinking").getAsBoolean()) {
            return List.of("default");
        }
        if (m.has("supportedThinkingLevels") && m.get("supportedThinkingLevels").isJsonArray()) {
            List<String> levels = new ArrayList<>();
            levels.add("default");
            for (JsonElement el : m.getAsJsonArray("supportedThinkingLevels")) {
                if (el.isJsonPrimitive()) {
                    String lvl = el.getAsString().trim().toLowerCase(Locale.ROOT);
                    if (!lvl.isEmpty() && !levels.contains(lvl)) {
                        levels.add(lvl);
                    }
                }
            }
            return List.copyOf(levels);
        }
        String lower = id.toLowerCase(Locale.ROOT);
        if (lower.startsWith("gemini-4-hydrogen") || lower.startsWith("gemini-4-neon")) {
            return List.of("default", "low", "medium", "high", "xhigh");
        }
        if (lower.startsWith("gemini-4-") || lower.startsWith("gemini-3.8-")) {
            return List.of("default", "low", "medium", "high");
        }
        return List.of("default", "minimal", "low", "medium", "high");
    }

    private static int modelPriority(String id) {
        String lower = id.toLowerCase(Locale.ROOT);
        if (lower.startsWith("gemini-4-")) return 40;
        if (lower.startsWith("gemini-3.8")) return 38;
        if (lower.startsWith("gemini-3.6")) return 36;
        if (lower.startsWith("gemini-3.5")) return 35;
        if (lower.startsWith("gemini-3")) return 30;
        if (lower.startsWith("gemini-2.5")) return 25;
        return 10;
    }

    @Override
    public CompletableFuture<TurnResponse> sendUserMessage(
            String apiKey,
            String model,
            String thinkingLevel,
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
            String thinkingLevel,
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
            String thinkingLevel,
            String systemInstruction,
            JsonElement input,
            List<ToolDefinition> tools
    ) {
        final long reqGen = memoryGen;
        final String prevId = lastInteractionId;
        String level = (thinkingLevel == null || thinkingLevel.isBlank())
                ? "default" : thinkingLevel.trim().toLowerCase(Locale.ROOT);
        boolean sendThinking = !"default".equals(level);

        JsonObject body = buildInteractionBody(model, level, sendThinking, systemInstruction, input, prevId, tools);

        return sendHttp(apiKey, body).thenCompose(resp -> {
            if (sendThinking && resp.statusCode() == 400 && isThinkingError(resp.body())) {
                JsonObject fallbackBody = buildInteractionBody(
                        model, "default", false, systemInstruction, input, prevId, tools);
                return sendHttp(apiKey, fallbackBody);
            }
            return CompletableFuture.completedFuture(resp);
        }).thenApply(resp -> parseResponse(resp, reqGen))
                .exceptionally(ex -> new TurnResponse(null, List.of(), ex.getMessage()));
    }

    private CompletableFuture<HttpResponse<String>> sendHttp(String apiKey, JsonObject body) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(INTERACTIONS_URL))
                .timeout(Duration.ofSeconds(75))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
                .build();
        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject buildInteractionBody(
            String model,
            String level,
            boolean sendThinking,
            String systemInstruction,
            JsonElement input,
            String prevId,
            List<ToolDefinition> tools
    ) {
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
        int maxTokens = ("xhigh".equals(level) || "high".equals(level)) ? 8192
                : ("medium".equals(level) ? 4096 : 2048);
        genConfig.addProperty("max_output_tokens", maxTokens);
        if (sendThinking) {
            genConfig.addProperty("thinking_level", level);
        }
        body.add("generation_config", genConfig);
        body.addProperty("store", true);
        return body;
    }

    private static boolean isThinkingError(String rawBody) {
        if (rawBody == null) return false;
        return rawBody.toLowerCase(Locale.ROOT).contains("thinking");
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
                        String callId = step.has("id") && !step.get("id").isJsonNull()
                                ? step.get("id").getAsString() : "";
                        String name = step.has("name") && !step.get("name").isJsonNull()
                                ? step.get("name").getAsString() : "";
                        JsonObject args = step.has("arguments") && step.get("arguments").isJsonObject()
                                ? step.getAsJsonObject("arguments") : new JsonObject();
                        calls.add(new ToolCall(callId, name, args));
                    } else if ("model_output".equals(type) && step.has("content") && step.get("content").isJsonArray()) {
                        for (JsonElement cEl : step.getAsJsonArray("content")) {
                            if (!cEl.isJsonObject()) continue;
                            JsonObject cObj = cEl.getAsJsonObject();
                            String cType = cObj.has("type") && !cObj.get("type").isJsonNull()
                                    ? cObj.get("type").getAsString() : "";
                            if ("text".equals(cType) && cObj.has("text") && !cObj.get("text").isJsonNull()) {
                                if (!textOut.isEmpty()) textOut.append("\n");
                                textOut.append(cObj.get("text").getAsString());
                            }
                        }
                    } else if ("text".equals(type) && step.has("text") && !step.get("text").isJsonNull()) {
                        if (!textOut.isEmpty()) textOut.append("\n");
                        textOut.append(step.get("text").getAsString());
                    }
                }
            }

            if (id != null && !id.isBlank() && memoryGen == reqGen) {
                lastInteractionId = id;
            }

            UsageInfo usage = parseUsage(json);
            return new TurnResponse(textOut.toString().trim(), calls, null, usage);
        } catch (Exception e) {
            return new TurnResponse(null, List.of(), "Parse error: " + e.getMessage());
        }
    }

    static UsageInfo parseUsage(JsonObject json) {
        if (json == null || !json.has("usage") || !json.get("usage").isJsonObject()) {
            return null;
        }
        JsonObject u = json.getAsJsonObject("usage");
        int totalInput = firstInt(u, "total_input_tokens", "input_tokens");
        int cachedRead = firstInt(u, "total_cached_tokens", "cached_tokens");
        int cacheWrite = firstInt(u, "total_cache_write_tokens", "cache_write_tokens");
        int output = firstInt(u, "total_output_tokens", "output_tokens");
        UsageInfo info = new UsageInfo(totalInput, cachedRead, cacheWrite, output);
        return info.hasData() ? info : null;
    }

    private static int firstInt(JsonObject obj, String primary, String fallback) {
        if (obj.has(primary) && !obj.get(primary).isJsonNull() && obj.get(primary).isJsonPrimitive()) {
            return Math.max(0, obj.get(primary).getAsInt());
        }
        if (obj.has(fallback) && !obj.get(fallback).isJsonNull() && obj.get(fallback).isJsonPrimitive()) {
            return Math.max(0, obj.get(fallback).getAsInt());
        }
        return 0;
    }
}
