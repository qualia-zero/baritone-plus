package baritone.plus.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AiProviderTest {

    @Test
    void parsesAliasesCaseInsensitively() {
        assertEquals(AiProvider.GEMINI, AiProvider.fromString("gemini"));
        assertEquals(AiProvider.GEMINI, AiProvider.fromString("Google"));
        assertEquals(AiProvider.CLAUDE, AiProvider.fromString("claude"));
        assertEquals(AiProvider.CLAUDE, AiProvider.fromString("  ANTHROPIC  "));
    }

    @Test
    void rejectsBlankOrUnknownProvider() {
        assertThrows(IllegalArgumentException.class, () -> AiProvider.fromString(""));
        assertThrows(IllegalArgumentException.class, () -> AiProvider.fromString("openai"));
    }

    @Test
    void matchesModelPrefixes() {
        assertTrue(AiProvider.GEMINI.matchesModel("gemini-4-argon"));
        assertFalse(AiProvider.GEMINI.matchesModel("claude-sonnet-4"));
        assertTrue(AiProvider.CLAUDE.matchesModel("claude-opus-4"));
        assertFalse(AiProvider.CLAUDE.matchesModel(null));
    }
}
