package baritone.plus.ai;

import java.util.Locale;

/**
 * Supported AI providers for the embedded Baritone+ orchestrator.
 */
public enum AiProvider {
    GEMINI(
            "gemini",
            "Gemini",
            "GEMINI_API_KEY",
            "gemini-4-hydrogen",
            "gemini-",
            new String[]{"gemini-4-hydrogen", "gemini-3.5-flash-lite", "gemini-4-neon"}
    ),
    CLAUDE(
            "claude",
            "Claude",
            "ANTHROPIC_API_KEY",
            "claude-sonnet-5-5",
            "claude-",
            new String[]{"claude-sonnet-5-5", "claude-haiku-5-5", "claude-opus-5-5"}
    );

    private final String id;
    private final String displayName;
    private final String envVar;
    private final String defaultModel;
    private final String modelPrefix;
    private final String[] suggestedModels;

    AiProvider(
            String id,
            String displayName,
            String envVar,
            String defaultModel,
            String modelPrefix,
            String[] suggestedModels
    ) {
        this.id = id;
        this.displayName = displayName;
        this.envVar = envVar;
        this.defaultModel = defaultModel;
        this.modelPrefix = modelPrefix;
        this.suggestedModels = suggestedModels;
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

    public String defaultModel() {
        return defaultModel;
    }

    public String[] suggestedModels() {
        return suggestedModels.clone();
    }

    public boolean matchesModel(String model) {
        if (model == null) return false;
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
