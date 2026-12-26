package baritone.plus.ai;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight async REST client for Anthropic's Claude Messages & Models APIs.
 * Maintains thread-safe client-side conversation history and supports dynamic capabilities + tool use.
 */
public class ClaudeClient implements AiClient {

    private static final String MESSAGES_URL = "https://api.anthropic.com/v1/messages";
    private static final String MODELS_URL = "https://api.anthropic.com/v1/models?limit=100";
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final int MAX_HISTORY_MESSAGES = 40;
    private static final List<String> EFFORT_ORDER = List.of("low", "medium", "high", "xhigh", "max");

    private static final Gson GSON = new Gson();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private final Object historyLock = new Object();
    private final List<JsonObject> history = new ArrayList<>();
    private final Map<String, Integer> modelMaxTokens = new ConcurrentHashMap<>();
    private long memoryGen = 0L;

    @Override
    public AiProvider provider() {
        return AiProvider.CLAUDE;
    }

    @Override
    public boolean hasMemory() {
        synchronized (historyLock) {
            return !history.isEmpty();
        }
    }

    @Override
    public void resetMemory() {
        synchronized (historyLock) {
            memoryGen++;
            history.clear();
        }
    }

    @Override
    public CompletableFuture<ModelsResult> fetchModels(String apiKey) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(MODELS_URL))
                .timeout(Duration.ofSeconds(20))
                .header("x-api-key", apiKey)
                .header("anthropic-version", ANTHROPIC_VERSION)
                .GET()
                .build();

        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(ClaudeClient::parseModelsResponse)
                .thenApply(res -> {
                    if (res.error() == null) {
                        for (ModelInfo info : res.models()) {
                            if (info.maxOutputTokens() > 0) {
                                modelMaxTokens.put(info.id(), info.maxOutputTokens());
                            }
                        }
                    }
                    return res;
                })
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
            if (json.has("data") && json.get("data").isJsonArray()) {
                for (JsonElement el : json.getAsJsonArray("data")) {
                    if (!el.isJsonObject()) continue;
                    JsonObject m = el.getAsJsonObject();
                    String id = m.has("id") && !m.get("id").isJsonNull() ? m.get("id").getAsString() : "";
                    if (id.isBlank()) continue;

                    String displayName = m.has("display_name") && !m.get("display_name").isJsonNull()
                            ? m.get("display_name").getAsString() : id;
                    int maxTokens = m.has("max_tokens") && !m.get("max_tokens").isJsonNull()
                            ? m.get("max_tokens").getAsInt() : 0;

                    List<String> levels = parseCapabilitiesThinkingLevels(m);
                    result.add(new ModelInfo(id, displayName, levels, maxTokens));
                }
            }
            return new ModelsResult(List.copyOf(result), null);
        } catch (Exception e) {
            return new ModelsResult(List.of(), "Parse error: " + e.getMessage());
        }
    }

    private static List<String> parseCapabilitiesThinkingLevels(JsonObject modelObj) {
        List<String> levels = new ArrayList<>();
        levels.add("default");
        if (!modelObj.has("capabilities") || !modelObj.get("capabilities").isJsonObject()) {
            return List.copyOf(levels);
        }
        JsonObject caps = modelObj.getAsJsonObject("capabilities");

        boolean supportsAdaptive = false;
        boolean supportsDisabled = false;
        if (caps.has("thinking") && caps.get("thinking").isJsonObject()) {
            JsonObject thinking = caps.getAsJsonObject("thinking");
            if (thinking.has("types") && thinking.get("types").isJsonObject()) {
                JsonObject types = thinking.getAsJsonObject("types");
                supportsAdaptive = isCapabilitySupported(types.get("adaptive"));
                supportsDisabled = isCapabilitySupported(types.get("disabled"));
            }
        }
        if (supportsDisabled && supportsAdaptive) {
            levels.add("off");
        }
        if (caps.has("effort") && caps.get("effort").isJsonObject()) {
            JsonObject effort = caps.getAsJsonObject("effort");
            for (String key : EFFORT_ORDER) {
                if (isCapabilitySupported(effort.get(key))) {
                    levels.add(key);
                }
            }
        }
        return List.copyOf(levels);
    }

    private static boolean isCapabilitySupported(JsonElement el) {
        if (el == null || el.isJsonNull()) return false;
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean()) {
            return el.getAsBoolean();
        }
        if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            return obj.has("supported") && !obj.get("supported").isJsonNull() && obj.get("supported").getAsBoolean();
        }
        return false;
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
        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.addProperty("content", userPrompt);
        return sendMessage(apiKey, model, thinkingLevel, systemInstruction, userMsg, tools);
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
        JsonArray content = new JsonArray();
        for (ToolResult r : results) {
            JsonObject block = new JsonObject();
            block.addProperty("type", "tool_result");
            block.addProperty("tool_use_id", r.callId());
            block.addProperty("content", r.output());
            if (r.isError()) {
                block.addProperty("is_error", true);
            }
            content.add(block);
        }
        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.add("content", content);
        return sendMessage(apiKey, model, thinkingLevel, systemInstruction, userMsg, tools);
    }

    private CompletableFuture<TurnResponse> sendMessage(
            String apiKey,
            String model,
            String thinkingLevel,
            String systemInstruction,
            JsonObject pendingUserMsg,
            List<ToolDefinition> tools
    ) {
        final long reqGen;
        final JsonArray messagesSnapshot = new JsonArray();
        synchronized (historyLock) {
            reqGen = memoryGen;
            for (JsonObject msg : history) {
                messagesSnapshot.add(msg);
            }
            messagesSnapshot.add(pendingUserMsg);
        }

        String level = (thinkingLevel == null || thinkingLevel.isBlank())
                ? "default" : thinkingLevel.trim().toLowerCase(Locale.ROOT);
        boolean includeThinking = !"default".equals(level);
        boolean includeCacheControl = true;

        JsonObject body = buildRequestBody(
                model, level, systemInstruction, messagesSnapshot, tools, includeThinking,
                includeCacheControl, modelMaxTokens.getOrDefault(model, 0));

        return sendHttp(apiKey, body).thenCompose(resp -> {
            if (resp.statusCode() == 400) {
                boolean dropThinking = includeThinking && isThinkingUnsupportedError(resp.body());
                boolean dropCache = includeCacheControl && isCacheControlUnsupportedError(resp.body());
                if (dropThinking || dropCache) {
                    JsonObject fallbackBody = buildRequestBody(
                            model,
                            dropThinking ? "default" : level,
                            systemInstruction,
                            messagesSnapshot,
                            tools,
                            includeThinking && !dropThinking,
                            !dropCache,
                            modelMaxTokens.getOrDefault(model, 0));
                    return sendHttp(apiKey, fallbackBody);
                }
            }
            return CompletableFuture.completedFuture(resp);
        }).thenApply(resp -> parseResponse(resp, reqGen, pendingUserMsg))
                .exceptionally(ex -> new TurnResponse(null, List.of(), ex.getMessage()));
    }

    private CompletableFuture<HttpResponse<String>> sendHttp(String apiKey, JsonObject body) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(MESSAGES_URL))
                .timeout(Duration.ofSeconds(75))
                .header("Content-Type", "application/json")
                .header("x-api-key", apiKey)
                .header("anthropic-version", ANTHROPIC_VERSION)
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
                .build();
        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    static JsonObject buildRequestBody(
            String model,
            String thinkingLevel,
            String systemInstruction,
            JsonArray messages,
            List<ToolDefinition> tools,
            boolean includeThinking,
            boolean includeCacheControl,
            int modelMaxOutputTokens
    ) {
        String level = (thinkingLevel == null || thinkingLevel.isBlank())
                ? "default" : thinkingLevel.trim().toLowerCase(Locale.ROOT);

        JsonObject body = new JsonObject();
        body.addProperty("model", model);

        int maxTokens = switch (level) {
            case "off" -> 2048;
            case "low", "default" -> 4096;
            case "medium" -> 8192;
            case "high" -> 16384;
            default -> 32768; // xhigh, max
        };
        if (modelMaxOutputTokens > 0 && maxTokens > modelMaxOutputTokens) {
            maxTokens = modelMaxOutputTokens;
        }
        body.addProperty("max_tokens", maxTokens);

        if (includeThinking && !"default".equals(level)) {
            if ("off".equals(level)) {
                JsonObject thinking = new JsonObject();
                thinking.addProperty("type", "disabled");
                body.add("thinking", thinking);
            } else {
                JsonObject thinking = new JsonObject();
                thinking.addProperty("type", "adaptive");
                body.add("thinking", thinking);

                JsonObject outputConfig = new JsonObject();
                outputConfig.addProperty("effort", level);
                body.add("output_config", outputConfig);
            }
        }

        if (includeCacheControl) {
            JsonObject cacheControl = new JsonObject();
            cacheControl.addProperty("type", "ephemeral");
            body.add("cache_control", cacheControl);
        }

        if (systemInstruction != null && !systemInstruction.isBlank()) {
            body.addProperty("system", systemInstruction);
        }

        if (tools != null && !tools.isEmpty()) {
            body.add("tools", buildToolsJson(tools));
        }

        body.add("messages", messages);
        return body;
    }

    private static JsonArray buildToolsJson(List<ToolDefinition> tools) {
        JsonArray arr = new JsonArray();
        for (ToolDefinition def : tools) {
            JsonObject tool = new JsonObject();
            tool.addProperty("name", def.name());
            tool.addProperty("description", def.description());

            JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", def.properties());
            if (def.required() != null && !def.required().isEmpty()) {
                JsonArray req = new JsonArray();
                def.required().forEach(req::add);
                schema.add("required", req);
            }
            tool.add("input_schema", schema);
            arr.add(tool);
        }
        return arr;
    }

    private static boolean isThinkingUnsupportedError(String rawBody) {
        if (rawBody == null) return false;
        String lower = rawBody.toLowerCase(Locale.ROOT);
        return lower.contains("thinking") || lower.contains("output_config");
    }

    private static boolean isCacheControlUnsupportedError(String rawBody) {
        if (rawBody == null) return false;
        return rawBody.toLowerCase(Locale.ROOT).contains("cache_control");
    }

    static UsageInfo parseUsage(JsonObject json) {
        if (json == null || !json.has("usage") || !json.get("usage").isJsonObject()) {
            return null;
        }
        JsonObject u = json.getAsJsonObject("usage");
        int uncachedInput = getInt(u, "input_tokens");
        int cacheRead = getInt(u, "cache_read_input_tokens");
        int cacheWrite = getInt(u, "cache_creation_input_tokens");
        int output = getInt(u, "output_tokens");
        int totalInput = uncachedInput + cacheRead + cacheWrite;
        UsageInfo info = new UsageInfo(totalInput, cacheRead, cacheWrite, output);
        return info.hasData() ? info : null;
    }

    private static int getInt(JsonObject obj, String key) {
        if (obj.has(key) && !obj.get(key).isJsonNull() && obj.get(key).isJsonPrimitive()) {
            return Math.max(0, obj.get(key).getAsInt());
        }
        return 0;
    }

    private TurnResponse parseResponse(HttpResponse<String> response, long reqGen, JsonObject pendingUserMsg) {
        int code = response.statusCode();
        String raw = response.body() == null ? "" : response.body();
        if (code < 200 || code >= 300) {
            String snippet = raw.length() > 300 ? raw.substring(0, 300) + "..." : raw;
            return new TurnResponse(null, List.of(), "HTTP " + code + ": " + snippet);
        }

        try {
            JsonObject json = JsonParser.parseString(raw).getAsJsonObject();
            JsonArray rawContent = json.has("content") && json.get("content").isJsonArray()
                    ? json.getAsJsonArray("content")
                    : new JsonArray();

            StringBuilder textOut = new StringBuilder();
            List<ToolCall> calls = new ArrayList<>();

            for (JsonElement el : rawContent) {
                if (!el.isJsonObject()) continue;
                JsonObject block = el.getAsJsonObject();
                String type = block.has("type") && !block.get("type").isJsonNull()
                        ? block.get("type").getAsString() : "";

                if ("text".equals(type) && block.has("text") && !block.get("text").isJsonNull()) {
                    if (!textOut.isEmpty()) textOut.append("\n");
                    textOut.append(block.get("text").getAsString());
                } else if ("tool_use".equals(type)) {
                    String id = block.has("id") && !block.get("id").isJsonNull() ? block.get("id").getAsString() : "";
                    String name = block.has("name") && !block.get("name").isJsonNull() ? block.get("name").getAsString() : "";
                    JsonObject input = block.has("input") && block.get("input").isJsonObject()
                            ? block.getAsJsonObject("input") : new JsonObject();
                    calls.add(new ToolCall(id, name, input));
                }
            }

            JsonObject assistantMsg = new JsonObject();
            assistantMsg.addProperty("role", "assistant");
            assistantMsg.add("content", rawContent);

            synchronized (historyLock) {
                if (memoryGen == reqGen) {
                    history.add(pendingUserMsg);
                    history.add(assistantMsg);
                    trimHistoryLocked();
                }
            }

            UsageInfo usage = parseUsage(json);
            return new TurnResponse(textOut.toString().trim(), calls, null, usage);
        } catch (Exception e) {
            return new TurnResponse(null, List.of(), "Parse error: " + e.getMessage());
        }
    }

    static void trimHistory(List<JsonObject> history, int maxMessages) {
        while (history.size() > maxMessages) {
            if (history.size() <= 2) {
                break;
            }
            // Keep the opening plain-text user goal when trimming a long tool-call chain
            if (isPlainTextUserMessage(history.get(0)) && !isPlainTextUserMessage(history.get(2))) {
                history.remove(1);
                history.remove(1);
            } else {
                history.remove(0);
                history.remove(0);
            }
        }
        while (!history.isEmpty() && !isPlainTextUserMessage(history.get(0))) {
            history.remove(0);
        }
    }

    private void trimHistoryLocked() {
        trimHistory(history, MAX_HISTORY_MESSAGES);
    }

    private static boolean isPlainTextUserMessage(JsonObject msg) {
        if (!msg.has("role") || !"user".equals(msg.get("role").getAsString())) {
            return false;
        }
        return msg.has("content") && msg.get("content").isJsonPrimitive();
    }
}
