package baritone.plus.ai;

import baritone.plus.config.BaritonePlusConfig;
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
import java.util.concurrent.CompletableFuture;

/**
 * Lightweight async REST client for Anthropic's Claude Messages API (POST /v1/messages).
 * Maintains thread-safe client-side conversation history and supports adaptive thinking + tool use.
 */
public class ClaudeClient implements AiClient {

    private static final String MESSAGES_URL = "https://api.anthropic.com/v1/messages";
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final int MAX_HISTORY_MESSAGES = 40;

    private static final Gson GSON = new Gson();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private final Object historyLock = new Object();
    private final List<JsonObject> history = new ArrayList<>();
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
    public CompletableFuture<TurnResponse> sendUserMessage(
            String apiKey,
            String model,
            BaritonePlusConfig.ThinkingLevel thinkingLevel,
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
            BaritonePlusConfig.ThinkingLevel thinkingLevel,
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
            BaritonePlusConfig.ThinkingLevel thinkingLevel,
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

        boolean includeThinking = thinkingLevel == BaritonePlusConfig.ThinkingLevel.LOW
                || thinkingLevel == BaritonePlusConfig.ThinkingLevel.MEDIUM
                || thinkingLevel == BaritonePlusConfig.ThinkingLevel.HIGH;

        JsonObject body = buildRequestBody(model, thinkingLevel, systemInstruction, messagesSnapshot, tools, includeThinking);

        return sendHttp(apiKey, body).thenCompose(resp -> {
            if (includeThinking && resp.statusCode() == 400 && isThinkingUnsupportedError(resp.body())) {
                JsonObject fallbackBody = buildRequestBody(
                        model, thinkingLevel, systemInstruction, messagesSnapshot, tools, false);
                return sendHttp(apiKey, fallbackBody);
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

    private static JsonObject buildRequestBody(
            String model,
            BaritonePlusConfig.ThinkingLevel thinkingLevel,
            String systemInstruction,
            JsonArray messages,
            List<ToolDefinition> tools,
            boolean includeThinking
    ) {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);

        int maxTokens = switch (thinkingLevel == null ? BaritonePlusConfig.ThinkingLevel.LOW : thinkingLevel) {
            case DEFAULT, MINIMAL -> 2048;
            case LOW -> 4096;
            case MEDIUM -> 8192;
            case HIGH -> 16384;
        };
        body.addProperty("max_tokens", maxTokens);

        if (includeThinking && thinkingLevel != null) {
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", "adaptive");
            body.add("thinking", thinking);

            JsonObject outputConfig = new JsonObject();
            outputConfig.addProperty("effort", thinkingLevel.name().toLowerCase(Locale.ROOT));
            body.add("output_config", outputConfig);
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

            return new TurnResponse(textOut.toString().trim(), calls, null);
        } catch (Exception e) {
            return new TurnResponse(null, List.of(), "Parse error: " + e.getMessage());
        }
    }

    private void trimHistoryLocked() {
        while (history.size() > MAX_HISTORY_MESSAGES) {
            // Remove oldest user+assistant pair (2 messages)
            if (history.size() >= 2) {
                history.remove(0);
                history.remove(0);
            } else {
                break;
            }
        }
        // Ensure history starts with a plain text user message (never an orphaned tool_result)
        while (!history.isEmpty() && !isPlainTextUserMessage(history.get(0))) {
            history.remove(0);
        }
    }

    private static boolean isPlainTextUserMessage(JsonObject msg) {
        if (!msg.has("role") || !"user".equals(msg.get("role").getAsString())) {
            return false;
        }
        return msg.has("content") && msg.get("content").isJsonPrimitive();
    }
}
