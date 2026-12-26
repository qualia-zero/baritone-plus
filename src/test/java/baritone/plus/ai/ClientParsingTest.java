package baritone.plus.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ClientParsingTest {

    @Test
    void geminiParseModelsFiltersNonChatModelsAndReadsThinkingLevels() {
        String json = """
                {
                  "models": [
                    {
                      "name": "models/gemini-4-hydrogen",
                      "displayName": "Gemini 4 Hydrogen",
                      "supportedGenerationMethods": ["generateContent"],
                      "thinking": true,
                      "supportedThinkingLevels": ["LOW", "HIGH"],
                      "outputTokenLimit": 8192
                    },
                    {
                      "name": "models/text-embedding-004",
                      "displayName": "Embedding",
                      "supportedGenerationMethods": ["generateContent"]
                    }
                  ]
                }
                """;
        AiClient.ModelsResult res = GeminiClient.parseModelsJson(200, json);
        assertNull(res.error());
        assertEquals(1, res.models().size());
        AiClient.ModelInfo m = res.models().get(0);
        assertEquals("gemini-4-hydrogen", m.id());
        assertEquals(List.of("default", "low", "high"), m.thinkingLevels());
        assertEquals(8192, m.maxOutputTokens());
    }

    @Test
    void claudeParseModelsReadsCapabilitiesAndMaxTokens() {
        String json = """
                {
                  "data": [
                    {
                      "id": "claude-sonnet-4-6",
                      "display_name": "Claude Sonnet 4.6",
                      "max_tokens": 16384,
                      "capabilities": {
                        "thinking": { "types": { "adaptive": { "supported": true }, "disabled": { "supported": true } } },
                        "effort": { "low": true, "medium": true, "high": { "supported": true } }
                      }
                    }
                  ]
                }
                """;
        AiClient.ModelsResult res = ClaudeClient.parseModelsJson(200, json);
        assertNull(res.error());
        assertEquals(1, res.models().size());
        AiClient.ModelInfo m = res.models().get(0);
        assertEquals("claude-sonnet-4-6", m.id());
        assertEquals(16384, m.maxOutputTokens());
        assertEquals(List.of("default", "off", "low", "medium", "high"), m.thinkingLevels());
    }

    @Test
    void claudeTrimHistoryPreservesInitialUserPromptDuringLongToolChains() {
        List<JsonObject> history = new ArrayList<>();
        JsonObject initialUser = new JsonObject();
        initialUser.addProperty("role", "user");
        initialUser.addProperty("content", "Mine 10 iron");
        history.add(initialUser);

        for (int i = 0; i < 6; i++) {
            JsonObject assistant = new JsonObject();
            assistant.addProperty("role", "assistant");
            assistant.add("content", new JsonArray());
            history.add(assistant);

            JsonObject toolResultUser = new JsonObject();
            toolResultUser.addProperty("role", "user");
            toolResultUser.add("content", new JsonArray());
            history.add(toolResultUser);
        }

        // Total 13 messages, trim down to 7
        ClaudeClient.trimHistory(history, 7);

        assertFalse(history.isEmpty());
        assertTrue(history.size() <= 7);
        assertEquals("user", history.get(0).get("role").getAsString());
        assertEquals("Mine 10 iron", history.get(0).get("content").getAsString());
    }
}
