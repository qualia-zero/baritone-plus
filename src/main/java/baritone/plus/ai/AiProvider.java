package baritone.plus.ai;

import java.util.Locale;

/**
 * Supported AI providers for the embedded Baritone+ orchestrator.
 */
public enum AiProvider {
    GEMINI("gemini", "Gemini", "GEMINI_API_KEY", "gemini-"),
    CLAUDE("claude", "Claude", "ANTHROPIC_API_KEY", "claude-");

    private final String id;
    private final String displayName;
    private final String envVar;
    private final String modelPrefix;

    AiProvider(String id, String displayName, String envVar, String modelPrefix) {
        this.id = id;
        this.displayName = displayName;
        this.envVar = envVar;
        this.modelPrefix = modelPrefix;
    }

    public String id() {
        return id;
    }

    public String displayName() {
        return displayName;
    }

    public String envVar() {
        return envVar;
    }

    public boolean matchesModel(String model) {
        if (model == null || model.isBlank()) return false;
        return model.trim().toLowerCase(Locale.ROOT).startsWith(modelPrefix);
    }

    public static AiProvider fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Provider cannot be blank");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if ("anthropic".equals(norm)) return CLAUDE;
        if ("google".equals(norm)) return GEMINI;
        for (AiProvider p : values()) {
            if (p.id.equals(norm) || p.name().toLowerCase(Locale.ROOT).equals(norm)) {
                return p;
            }
        }
        throw new IllegalArgumentException("Unknown AI provider: " + raw + " (use gemini or claude)");
    }
}
