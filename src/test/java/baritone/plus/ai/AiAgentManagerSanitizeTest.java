package baritone.plus.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AiAgentManagerSanitizeTest {

    @Test
    void expandsCobblestoneAndLogsAndDeepslateOres() {
        assertEquals("mine 8 stone deepslate", MineCommandSanitizer.expandMineCommand("#mine 8 cobblestone"));
        assertTrue(MineCommandSanitizer.expandMineCommand("mine 4 log").contains("oak_log"));
        assertEquals("mine 4 iron_ore deepslate_iron_ore", MineCommandSanitizer.expandMineCommand("mine 4 iron_ore"));
        assertEquals("mine 4 iron_ore deepslate_iron_ore", MineCommandSanitizer.expandMineCommand("mine 4 iron_ore deepslate_iron_ore"));
    }

    @Test
    void masksApiKeysSafely() {
        assertEquals("", AiSecrets.maskKey(null));
        assertEquals("****", AiSecrets.maskKey("short"));
        assertEquals("AIza...6789", AiSecrets.maskKey("AIzaSy123456789"));
    }
}
