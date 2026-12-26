package baritone.plus.ai;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.plus.BaritonePlusClient;
import baritone.plus.combat.RotationManager;
import baritone.plus.config.BaritonePlusConfig;
import baritone.plus.util.AutoCrafter;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Optional multi-provider (Gemini / Claude) atomic orchestrator embedded directly in Baritone+.
 * Uses pure atomic primitives with tick-paced GUI/inventory operations and
 * debounced Baritone completion checks to prevent server/client desyncs.
 */
public class AiAgentManager {

    private enum State {
        IDLE,
        WAITING_API,
        WAITING_ACTION,
        WAITING_CRAFT
    }

    private enum CraftPhase {
        OPEN_WAIT,
        CLEAR_INPUTS,
        PLACE_SLOT,
        TAKE_RESULT,
        SYNC_WAIT
    }

    private static final String SYSTEM_INSTRUCTION =
            "You are the autonomous atomic AI orchestrator embedded inside Baritone+ for Minecraft (Fabric).\n"
                    + "Rules:\n"
                    + "1. LANGUAGE: Always reply in the exact same language as the user's instruction "
                    + "(e.g. German prompt -> German replies, English prompt -> English replies).\n"
                    + "2. ATOMIC ORCHESTRATION: You replace a fixed orchestrator. Plan and execute every step atomically using: "
                    + "baritone_command, craft_grid, place_block, interact_nearby, click_gui_slot, close_gui, "
                    + "equip_item, set_combat_defense, send_chat, and stop_all.\n"
                    + "3. BARITONE NAVIGATION & BLOCK IDS: Baritone #mine requires valid Minecraft block IDs! "
                    + "To get cobblestone, mine 'stone deepslate' (NOT 'cobblestone'). "
                    + "To get wood logs, use concrete block IDs like 'oak_log birch_log spruce_log' (NOT 'log'). "
                    + "For ores, include deepslate variants (e.g. 'iron_ore deepslate_iron_ore', 'diamond_ore deepslate_diamond_ore'). "
                    + "NEVER pass exact coordinates of a crafting_table, furnace, or chest to 'goto x y z' (Baritone will break it to stand there); "
                    + "use 'goto crafting_table' or 'goto furnace' instead.\n"
                    + "4. CLEANUP: After finishing crafting or smelting and moving on, pick up your crafting_table / furnace "
                    + "(e.g. baritone_command('mine 1 crafting_table')) so you take them with you.\n"
                    + "5. STEP-BY-STEP VERIFICATION: After every tool call, inspect the returned live game state "
                    + "(inventory, position, openScreen, nearbyEntities, recentChat, health, combat) before choosing "
                    + "the next step. Check recentChat for any Baritone errors and recover if needed.\n"
                    + "6. PERSISTENT DEFENSE: Self-preservation (autoEat, autoShield, combat) runs independently of AI. "
                    + "Keep defensive functions active between tasks unless the user explicitly asks to disable them.\n"
                    + "7. OUTPUT: Keep chat messages concise. Only finish when the user's goal is complete or blocked.";

    private static final List<AiClient.ToolDefinition> TOOLS = buildTools();
    private static final int ACTION_TIMEOUT_TICKS = 2400; // 2 minutes at 20 TPS
    private static final int IDLE_DEBOUNCE_TICKS = 20;    // 1 second of continuous idle
    private static final int MAX_CONSECUTIVE_ERROR_TURNS = 4;

    private final Map<AiProvider, AiClient> clients = buildClients();
    private final Map<AiProvider, List<AiClient.ModelInfo>> cachedModels = new EnumMap<>(AiProvider.class);
    private final Map<AiProvider, Boolean> loadingModels = new EnumMap<>(AiProvider.class);
    private final Map<AiProvider, String> modelLoadErrors = new EnumMap<>(AiProvider.class);
    private volatile State state = State.IDLE;
    private volatile long runGeneration = 0L;
    private volatile CompletableFuture<?> activeRequest = null;

    private AiClient activeClient = null;
    private String activeApiKey = null;
    private String activeModel = null;
    private String activeThinkingLevel = null;
    private AiClient.UsageInfo sessionUsage = AiClient.UsageInfo.EMPTY;
    private int consecutiveErrorTurns = 0;
    private long lastChatSentMs = 0L;

    // Pending long-running Baritone action state
    private AiClient.ToolCall pendingActionCall = null;
    private String pendingActionSummary = null;
    private List<AiClient.ToolResult> pendingResults = null;
    private int actionGraceTicks = 0;
    private int actionWaitTicks = 0;
    private int consecutiveIdleTicks = 0;

    // Tick-paced craft_grid state
    private AiClient.ToolCall pendingCraftCall = null;
    private List<String> craftPattern = List.of();
    private int craftTotalBatches = 0;
    private int craftCompletedBatches = 0;
    private int craftSlotIndex = 0;
    private int craftDelayTicks = 0;
    private CraftPhase craftPhase = CraftPhase.OPEN_WAIT;

    private static Map<AiProvider, AiClient> buildClients() {
        EnumMap<AiProvider, AiClient> map = new EnumMap<>(AiProvider.class);
        map.put(AiProvider.GEMINI, new GeminiClient());
        map.put(AiProvider.CLAUDE, new ClaudeClient());
        return map;
    }

    private AiClient getConfiguredClient() {
        AiProvider provider = BaritonePlusConfig.get().aiBridge.provider;
        if (provider == null) provider = AiProvider.GEMINI;
        return clients.get(provider);
    }

    public boolean isRunning() {
        return state != State.IDLE;
    }

    public boolean hasMemory() {
        return getConfiguredClient().hasMemory();
    }

    public void resetMemory() {
        for (AiClient c : clients.values()) {
            c.resetMemory();
        }
        sessionUsage = AiClient.UsageInfo.EMPTY;
        clearRunState();
    }

    public AiClient.UsageInfo getSessionUsage() {
        return sessionUsage;
    }

    public List<AiClient.ModelInfo> getCachedModels(AiProvider provider) {
        if (provider == null) return List.of();
        synchronized (cachedModels) {
            return cachedModels.getOrDefault(provider, List.of());
        }
    }

    public AiClient.ModelInfo getModelInfo(AiProvider provider, String modelId) {
        if (provider == null || modelId == null || modelId.isBlank()) return null;
        for (AiClient.ModelInfo info : getCachedModels(provider)) {
            if (info.id().equals(modelId)) {
                return info;
            }
        }
        return null;
    }

    public List<String> getAvailableThinkingLevels(AiProvider provider, String modelId) {
        AiClient.ModelInfo info = getModelInfo(provider, modelId);
        if (info != null && info.thinkingLevels() != null && !info.thinkingLevels().isEmpty()) {
            return info.thinkingLevels();
        }
        return List.of("default");
    }

    public boolean isLoadingModels(AiProvider provider) {
        if (provider == null) return false;
        synchronized (cachedModels) {
            return Boolean.TRUE.equals(loadingModels.get(provider));
        }
    }

    public String getModelLoadError(AiProvider provider) {
        if (provider == null) return null;
        synchronized (cachedModels) {
            return modelLoadErrors.get(provider);
        }
    }

    public void invalidateModelCache(AiProvider provider) {
        if (provider == null) return;
        synchronized (cachedModels) {
            cachedModels.remove(provider);
            modelLoadErrors.remove(provider);
            loadingModels.put(provider, false);
        }
    }

    public CompletableFuture<AiClient.ModelsResult> refreshModels(AiProvider provider, Runnable onUpdated) {
        if (provider == null) {
            return CompletableFuture.completedFuture(new AiClient.ModelsResult(List.of(), "Null provider"));
        }
        String apiKey = AiSecrets.getApiKey(provider);
        if (apiKey == null) {
            synchronized (cachedModels) {
                cachedModels.remove(provider);
                loadingModels.put(provider, false);
                modelLoadErrors.put(provider, "Missing API key");
            }
            if (onUpdated != null) onUpdated.run();
            return CompletableFuture.completedFuture(new AiClient.ModelsResult(List.of(), "Missing API key"));
        }

        synchronized (cachedModels) {
            loadingModels.put(provider, true);
            modelLoadErrors.remove(provider);
        }

        return clients.get(provider).fetchModels(apiKey).thenApply(res -> {
            synchronized (cachedModels) {
                loadingModels.put(provider, false);
                if (res.error() != null) {
                    modelLoadErrors.put(provider, res.error());
                } else {
                    modelLoadErrors.remove(provider);
                    cachedModels.put(provider, res.models());
                }
            }

            if (res.error() == null && !res.models().isEmpty()) {
                BaritonePlusConfig cfg = BaritonePlusConfig.get();
                if (cfg.aiBridge.provider == provider) {
                    boolean changed = false;
                    String currentModel = cfg.aiBridge.model;
                    boolean foundCurrent = false;
                    for (AiClient.ModelInfo m : res.models()) {
                        if (m.id().equals(currentModel)) {
                            foundCurrent = true;
                            break;
                        }
                    }
                    if (!foundCurrent && (currentModel == null || currentModel.isBlank() || !provider.matchesModel(currentModel))) {
                        cfg.aiBridge.model = res.models().get(0).id();
                        changed = true;
                    }
                    List<String> allowed = getAvailableThinkingLevels(provider, cfg.aiBridge.model);
                    if (!allowed.contains(cfg.aiBridge.thinkingLevel)) {
                        cfg.aiBridge.thinkingLevel = "default";
                        changed = true;
                    }
                    if (changed) {
                        BaritonePlusConfig.save();
                    }
                }
            }

            if (onUpdated != null) {
                onUpdated.run();
            }
            return res;
        });
    }

    public void stop() {
        clearRunState();
    }

    private void clearRunState() {
        runGeneration++;
        CompletableFuture<?> req = activeRequest;
        activeRequest = null;
        if (req != null) {
            req.cancel(true);
        }
        state = State.IDLE;
        activeClient = null;
        activeApiKey = null;
        activeModel = null;
        activeThinkingLevel = null;
        consecutiveErrorTurns = 0;
        pendingActionCall = null;
        pendingActionSummary = null;
        pendingResults = null;
        actionGraceTicks = 0;
        actionWaitTicks = 0;
        consecutiveIdleTicks = 0;
        pendingCraftCall = null;
        craftPattern = List.of();
        craftTotalBatches = 0;
        craftCompletedBatches = 0;
        craftSlotIndex = 0;
        craftDelayTicks = 0;
    }

    public void ask(Minecraft client, String prompt) {
        if (client == null) return;
        BaritonePlusConfig cfg = BaritonePlusConfig.get();
        if (!cfg.aiBridge.enabled) {
            AutoCrafter.log(client, "§eAI is disabled. Enable it via /bp ai on or in the AI (Opt.) tab.");
            return;
        }
        AiProvider provider = cfg.aiBridge.provider != null ? cfg.aiBridge.provider : AiProvider.GEMINI;
        String apiKey = AiSecrets.getApiKey(provider);
        if (apiKey == null) {
            AutoCrafter.log(client, "§cNo " + provider.displayName() + " API key found. Set "
                    + provider.envVar() + ", paste it in /bp gui (AI tab), or run /bp ai key <key>.");
            return;
        }
        if (state != State.IDLE) {
            AutoCrafter.log(client, "§eAI is already running a task. Use /bp stop to cancel.");
            return;
        }
        if (cfg.aiBridge.model == null || cfg.aiBridge.model.isBlank()) {
            List<AiClient.ModelInfo> cached = getCachedModels(provider);
            if (!cached.isEmpty()) {
                cfg.aiBridge.model = cached.get(0).id();
                BaritonePlusConfig.save();
            } else {
                AutoCrafter.log(client, "§eNo " + provider.displayName()
                        + " model selected yet. Fetching available models from API...");
                refreshModels(provider, () -> client.execute(() -> {
                    String err = getModelLoadError(provider);
                    if (err != null) {
                        AutoCrafter.log(client, "§c[AI] Failed to fetch models: " + err);
                    } else if (!cfg.aiBridge.model.isBlank()) {
                        AutoCrafter.log(client, "§a[AI] Loaded models. Selected §f" + cfg.aiBridge.model
                                + "§a. Please run your prompt again.");
                    }
                }));
                return;
            }
        }

        runGeneration++;
        state = State.WAITING_API;
        activeClient = clients.get(provider);
        activeApiKey = apiKey;
        activeModel = cfg.aiBridge.model;
        activeThinkingLevel = cfg.aiBridge.thinkingLevel;
        consecutiveErrorTurns = 0;
        JsonObject gameState = GameStateCollector.collect(client);
        AutoCrafter.log(client, "§d[AI] §7Thinking (" + provider.displayName() + " / " + activeModel + ")...");

        String fullInput = prompt + "\n\n[Live Game State]\n" + gameState;
        sendUserTurn(client, apiKey, fullInput);
    }

    public void tick(Minecraft client) {
        if (state == State.IDLE) {
            return;
        }
        if (client == null || client.player == null || client.level == null) {
            stop();
            return;
        }
        if (client.player.isDeadOrDying()) {
            AutoCrafter.log(client, "§e[AI] Stopped (player died).");
            stopBaritoneIfBusy();
            stop();
            return;
        }
        if (client.isPaused()) {
            return;
        }
        if (state == State.WAITING_ACTION) {
            tickWaitingAction(client);
        } else if (state == State.WAITING_CRAFT) {
            tickWaitingCraft(client);
        }
    }

    private void tickWaitingAction(Minecraft client) {
        actionWaitTicks++;
        if (actionGraceTicks > 0) {
            actionGraceTicks--;
            return;
        }

        boolean busy = isBaritoneBusy() || BaritonePlusClient.AUTO_EAT.isEating();
        boolean danger = BaritonePlusClient.COMBAT_CONTROLLER.isInDanger(client);
        boolean timedOut = actionWaitTicks >= ACTION_TIMEOUT_TICKS;

        if (busy) {
            consecutiveIdleTicks = 0;
        } else {
            consecutiveIdleTicks++;
        }

        boolean settledIdle = !busy && consecutiveIdleTicks >= IDLE_DEBOUNCE_TICKS;
        if (!settledIdle && !danger && !timedOut) {
            return;
        }

        if ((danger || timedOut) && isBaritoneBusy()) {
            stopBaritoneIfBusy();
        }
        if (client.gameMode != null && client.gameMode.isDestroying()) {
            client.gameMode.stopDestroyBlock();
        }

        String status = danger ? "interrupted_low_hp" : (timedOut ? "timeout" : "completed");
        JsonObject resultPayload = new JsonObject();
        resultPayload.addProperty("status", status);
        resultPayload.addProperty("action", pendingActionSummary != null ? pendingActionSummary : "");
        resultPayload.add("state", GameStateCollector.collect(client));

        AiClient.ToolResult fnResult = new AiClient.ToolResult(
                pendingActionCall.id(),
                pendingActionCall.name(),
                resultPayload.toString(),
                false
        );

        List<AiClient.ToolResult> toSend = pendingResults != null
                ? new ArrayList<>(pendingResults)
                : new ArrayList<>();
        toSend.add(fnResult);

        String key = activeApiKey;
        pendingActionCall = null;
        pendingActionSummary = null;
        pendingResults = null;
        actionGraceTicks = 0;
        actionWaitTicks = 0;
        consecutiveIdleTicks = 0;
        state = State.WAITING_API;

        sendToolResultsTurn(client, key, toSend);
    }

    private void tickWaitingCraft(Minecraft client) {
        if (client.player == null || client.gameMode == null || client.player.containerMenu == null) {
            finishCraftWithError(client, "Player or container menu closed unexpectedly.");
            return;
        }

        if (craftDelayTicks > 0) {
            craftDelayTicks--;
            return;
        }

        int pace = Math.max(2, BaritonePlusConfig.get().container.clickDelayTicks);
        int gridSize = craftPattern.size();
        boolean is3x3 = (gridSize == 9);
        boolean isCraftingScreen = AutoCrafter.isCraftingScreenOpen(client);

        if (is3x3 && !isCraftingScreen) {
            finishCraftWithError(client, "3x3 crafting table GUI was closed.");
            return;
        }

        int searchStart = isCraftingScreen ? 10 : 9;
        int searchEnd = isCraftingScreen ? 46 : 45;
        int syncId = client.player.containerMenu.containerId;

        switch (craftPhase) {
            case OPEN_WAIT -> {
                craftSlotIndex = 1;
                craftPhase = CraftPhase.CLEAR_INPUTS;
            }
            case CLEAR_INPUTS -> {
                while (craftSlotIndex <= gridSize
                        && client.player.containerMenu.getSlot(craftSlotIndex).getItem().isEmpty()) {
                    craftSlotIndex++;
                }
                if (craftSlotIndex <= gridSize) {
                    AutoCrafter.clickSlot(client, syncId, craftSlotIndex, 0, ContainerInput.QUICK_MOVE);
                    craftSlotIndex++;
                    craftDelayTicks = pace;
                } else {
                    craftSlotIndex = 0;
                    craftPhase = CraftPhase.PLACE_SLOT;
                }
            }
            case PLACE_SLOT -> {
                while (craftSlotIndex < gridSize && craftPattern.get(craftSlotIndex).isEmpty()) {
                    craftSlotIndex++;
                }
                if (craftSlotIndex < gridSize) {
                    String itemName = craftPattern.get(craftSlotIndex);
                    boolean placed = AutoCrafter.moveItemToSlot(client, itemName, searchStart, searchEnd, craftSlotIndex + 1);
                    if (!placed) {
                        // Clear partial inputs and abort cleanly
                        for (int s = 1; s <= gridSize; s++) {
                            if (!client.player.containerMenu.getSlot(s).getItem().isEmpty()) {
                                AutoCrafter.clickSlot(client, syncId, s, 0, ContainerInput.QUICK_MOVE);
                            }
                        }
                        finishCraftWithError(client, "Missing ingredient '" + itemName + "' after " + craftCompletedBatches + " crafts.");
                        return;
                    }
                    craftSlotIndex++;
                    craftDelayTicks = pace;
                } else {
                    craftPhase = CraftPhase.TAKE_RESULT;
                    craftDelayTicks = pace;
                }
            }
            case TAKE_RESULT -> {
                if (!client.player.containerMenu.getSlot(0).hasItem()) {
                    for (int s = 1; s <= gridSize; s++) {
                        if (!client.player.containerMenu.getSlot(s).getItem().isEmpty()) {
                            AutoCrafter.clickSlot(client, syncId, s, 0, ContainerInput.QUICK_MOVE);
                        }
                    }
                    finishCraftWithError(client, "No crafting result in slot 0 after placing pattern (check recipe).");
                    return;
                }
                AutoCrafter.takeResult(client, 0);
                craftCompletedBatches++;
                if (craftCompletedBatches < craftTotalBatches) {
                    craftSlotIndex = 0;
                    craftPhase = CraftPhase.PLACE_SLOT;
                    craftDelayTicks = pace;
                } else {
                    craftPhase = CraftPhase.SYNC_WAIT;
                    craftDelayTicks = 5;
                }
            }
            case SYNC_WAIT -> {
                JsonObject res = new JsonObject();
                res.addProperty("craftedBatches", craftCompletedBatches);
                res.add("state", GameStateCollector.collect(client));

                AiClient.ToolResult fnResult = new AiClient.ToolResult(
                        pendingCraftCall.id(),
                        pendingCraftCall.name(),
                        res.toString(),
                        false
                );

                finishCraftAndContinue(client, fnResult);
            }
        }
    }

    private void finishCraftWithError(Minecraft client, String error) {
        AutoCrafter.log(client, "§c[AI] craft_grid failed: " + error);
        finishCraftAndContinue(client, new AiClient.ToolResult(
                pendingCraftCall.id(), pendingCraftCall.name(), error, true));
    }

    private void finishCraftAndContinue(Minecraft client, AiClient.ToolResult fnResult) {
        List<AiClient.ToolResult> toSend = pendingResults != null
                ? new ArrayList<>(pendingResults)
                : new ArrayList<>();
        toSend.add(fnResult);

        String key = activeApiKey;
        pendingCraftCall = null;
        pendingResults = null;
        craftPattern = List.of();
        state = State.WAITING_API;
        sendToolResultsTurn(client, key, toSend);
    }

    private void sendUserTurn(Minecraft client, String apiKey, String prompt) {
        BaritonePlusConfig cfg = BaritonePlusConfig.get();
        AiClient ai = activeClient != null ? activeClient : getConfiguredClient();
        String model = (activeModel != null && !activeModel.isBlank()) ? activeModel : cfg.aiBridge.model;
        String thinking = (activeThinkingLevel != null && !activeThinkingLevel.isBlank())
                ? activeThinkingLevel : cfg.aiBridge.thinkingLevel;
        final long gen = runGeneration;
        activeRequest = ai.sendUserMessage(
                apiKey,
                model,
                thinking,
                SYSTEM_INSTRUCTION,
                prompt,
                TOOLS
        ).thenAccept(resp -> client.execute(() -> handleResponse(client, apiKey, gen, resp)));
    }

    private void sendToolResultsTurn(Minecraft client, String apiKey, List<AiClient.ToolResult> results) {
        BaritonePlusConfig cfg = BaritonePlusConfig.get();
        AiClient ai = activeClient != null ? activeClient : getConfiguredClient();
        String model = (activeModel != null && !activeModel.isBlank()) ? activeModel : cfg.aiBridge.model;
        String thinking = (activeThinkingLevel != null && !activeThinkingLevel.isBlank())
                ? activeThinkingLevel : cfg.aiBridge.thinkingLevel;
        final long gen = runGeneration;
        activeRequest = ai.sendToolResults(
                apiKey,
                model,
                thinking,
                SYSTEM_INSTRUCTION,
                results,
                TOOLS
        ).thenAccept(resp -> client.execute(() -> handleResponse(client, apiKey, gen, resp)));
    }

    private void handleResponse(Minecraft client, String apiKey, long gen, AiClient.TurnResponse resp) {
        if (gen != runGeneration || state != State.WAITING_API) {
            return;
        }
        if (client == null || client.player == null || client.level == null || client.player.isDeadOrDying()) {
            clearRunState();
            return;
        }

        if (resp.error() != null) {
            AutoCrafter.log(client, "§c[AI Error] " + resp.error());
            stopBaritoneIfBusy();
            clearRunState();
            return;
        }

        if (resp.usage() != null && resp.usage().hasData()) {
            AiClient.UsageInfo u = resp.usage();
            sessionUsage = sessionUsage.add(u);
            BaritonePlusClient.LOGGER.info(
                    "AI turn usage: input={} (cached={} [{}%], write={}), output={}",
                    u.totalInputTokens(), u.cachedReadTokens(), u.cacheHitPercent(),
                    u.cacheWriteTokens(), u.outputTokens());
        }

        if (resp.outputText() != null && !resp.outputText().isBlank()) {
            AutoCrafter.log(client, "§d[AI] §f" + resp.outputText());
        }

        List<AiClient.ToolCall> calls = resp.toolCalls();
        if (calls.isEmpty()) {
            stopBaritoneIfBusy();
            clearRunState();
            return;
        }

        List<AiClient.ToolResult> syncResults = new ArrayList<>();
        AiClient.ToolCall longRunningCall = null;
        String longRunningSummary = null;
        AiClient.ToolCall craftCall = null;
        boolean hadAnySuccess = false;

        for (AiClient.ToolCall fc : calls) {
            if (longRunningCall == null && craftCall == null && isLongRunningCall(fc)) {
                try {
                    longRunningSummary = startBaritoneCommand(client, fc.arguments());
                    longRunningCall = fc;
                    hadAnySuccess = true;
                } catch (Exception e) {
                    syncResults.add(new AiClient.ToolResult(fc.id(), fc.name(), "Tool error: " + e.getMessage(), true));
                }
            } else if (longRunningCall == null && craftCall == null && "craft_grid".equals(fc.name())) {
                try {
                    startTickPacedCraft(client, fc);
                    craftCall = fc;
                    hadAnySuccess = true;
                } catch (Exception e) {
                    AutoCrafter.log(client, "§c[AI] craft_grid: " + e.getMessage());
                    syncResults.add(new AiClient.ToolResult(fc.id(), fc.name(), "Tool error: " + e.getMessage(), true));
                }
            } else {
                AiClient.ToolResult toolRes = executeSyncTool(client, fc);
                if (!toolRes.isError()) {
                    hadAnySuccess = true;
                }
                syncResults.add(toolRes);
            }
        }

        if (hadAnySuccess) {
            consecutiveErrorTurns = 0;
        } else {
            consecutiveErrorTurns++;
            if (consecutiveErrorTurns >= MAX_CONSECUTIVE_ERROR_TURNS) {
                AutoCrafter.log(client, "§c[AI] Stopped after repeated errors.");
                stopBaritoneIfBusy();
                clearRunState();
                return;
            }
        }

        if (craftCall != null) {
            this.activeApiKey = apiKey;
            this.pendingCraftCall = craftCall;
            this.pendingResults = syncResults;
            this.state = State.WAITING_CRAFT;
        } else if (longRunningCall != null) {
            this.activeApiKey = apiKey;
            this.pendingActionCall = longRunningCall;
            this.pendingActionSummary = longRunningSummary;
            this.pendingResults = syncResults;
            this.actionGraceTicks = 25;
            this.actionWaitTicks = 0;
            this.consecutiveIdleTicks = 0;
            this.state = State.WAITING_ACTION;
        } else {
            sendToolResultsTurn(client, apiKey, syncResults);
        }
    }

    private void startTickPacedCraft(Minecraft client, AiClient.ToolCall fc) {
        if (client.player == null || client.gameMode == null) {
            throw new IllegalStateException("Player is not in game.");
        }
        JsonObject args = fc.arguments();
        List<String> parsed;
        int gridSize;

        if (args.has("slots") && args.get("slots").isJsonObject()) {
            int reqSize = args.has("grid_size") ? args.get("grid_size").getAsInt() : 2;
            if (reqSize != 2 && reqSize != 3) {
                throw new IllegalArgumentException("'grid_size' must be 2 or 3, got " + reqSize);
            }
            gridSize = reqSize * reqSize;
            parsed = new ArrayList<>(gridSize);
            for (int i = 0; i < gridSize; i++) parsed.add("");
            JsonObject slotsObj = args.getAsJsonObject("slots");
            for (var entry : slotsObj.entrySet()) {
                int slotNum;
                try {
                    slotNum = Integer.parseInt(entry.getKey().trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Invalid slot key: " + entry.getKey());
                }
                if (slotNum < 1 || slotNum > gridSize) {
                    throw new IllegalArgumentException("Slot index " + slotNum + " out of range 1.." + gridSize);
                }
                String val = entry.getValue().isJsonNull() ? "" : entry.getValue().getAsString().trim();
                parsed.set(slotNum - 1, val);
            }
        } else if (args.has("pattern") && args.get("pattern").isJsonArray()) {
            JsonArray patternArr = args.getAsJsonArray("pattern");
            gridSize = patternArr.size();
            if (gridSize != 4 && gridSize != 9) {
                throw new IllegalArgumentException("'pattern' must have length 4 (2x2) or 9 (3x3), got " + gridSize);
            }
            parsed = new ArrayList<>(gridSize);
            for (int i = 0; i < gridSize; i++) {
                parsed.add(patternArr.get(i).isJsonNull() ? "" : patternArr.get(i).getAsString().trim());
            }
        } else {
            throw new IllegalArgumentException("Missing 'slots' object (with 'grid_size' 2 or 3).");
        }

        stopBaritoneIfBusy();

        boolean is3x3 = (gridSize == 9);
        boolean isCraftingScreen = AutoCrafter.isCraftingScreenOpen(client);
        if (is3x3 && !isCraftingScreen) {
            throw new IllegalStateException("3x3 recipe requires an open crafting_table GUI. Place and interact with a crafting_table first.");
        }

        this.craftPattern = parsed;
        this.craftTotalBatches = args.has("count") ? Math.max(1, Math.min(64, args.get("count").getAsInt())) : 1;
        this.craftCompletedBatches = 0;
        this.craftSlotIndex = 0;

        if (!is3x3 && !isCraftingScreen && !(client.gui.screen() instanceof InventoryScreen)) {
            client.gui.setScreen(new InventoryScreen(client.player));
            this.craftPhase = CraftPhase.OPEN_WAIT;
            this.craftDelayTicks = 6;
        } else {
            this.craftPhase = CraftPhase.CLEAR_INPUTS;
            this.craftDelayTicks = 2;
        }

        AutoCrafter.log(client, "§d[AI] §7Crafting (" + (is3x3 ? "3x3" : "2x2") + ", " + craftTotalBatches + "x)...");
    }

    private boolean isLongRunningCall(AiClient.ToolCall fc) {
        if (!"baritone_command".equals(fc.name())) {
            return false;
        }
        String cmd = getStringArg(fc.arguments(), "command");
        if (cmd == null) return false;
        String clean = cmd.trim().toLowerCase();
        if (clean.startsWith("#")) clean = clean.substring(1).trim();
        return !(clean.startsWith("stop") || clean.startsWith("pause"));
    }

    private String startBaritoneCommand(Minecraft client, JsonObject args) {
        String cmd = getStringArg(args, "command");
        if (cmd == null || cmd.isBlank()) {
            throw new IllegalArgumentException("Missing 'command'");
        }
        String clean = sanitizeBaritoneCommand(client, cmd);
        AutoCrafter.log(client, "§d[AI] §7Baritone: §f#" + clean);
        BaritoneAPI.getProvider().getPrimaryBaritone().getCommandManager().execute(clean);
        return "baritone_command #" + clean;
    }

    private String sanitizeBaritoneCommand(Minecraft client, String raw) {
        String clean = raw.trim();
        if (clean.startsWith("#")) clean = clean.substring(1).trim();

        String[] tokens = clean.split("\\s+");
        if (tokens.length == 0) {
            return clean;
        }

        // Prevent Baritone from breaking utility blocks when AI passes their exact coordinates to 'goto x y z'
        if (tokens[0].equalsIgnoreCase("goto") && tokens.length == 4 && client != null && client.level != null) {
            try {
                int gx = Integer.parseInt(tokens[1]);
                int gy = Integer.parseInt(tokens[2]);
                int gz = Integer.parseInt(tokens[3]);
                BlockState targetState = client.level.getBlockState(new BlockPos(gx, gy, gz));
                String blockId = BuiltInRegistries.BLOCK.getKey(targetState.getBlock()).getPath();
                if (blockId.equals("crafting_table") || blockId.equals("furnace")
                        || blockId.equals("blast_furnace") || blockId.equals("smoker")
                        || blockId.equals("chest") || blockId.equals("trapped_chest")
                        || blockId.equals("barrel")) {
                    return "goto " + blockId;
                }
            } catch (NumberFormatException ignored) {
                // Not integer coords, keep original command
            }
        }

        if (!tokens[0].equalsIgnoreCase("mine")) {
            return clean;
        }
        return MineCommandSanitizer.expandMineCommand(clean, tokens);
    }

    private void stopBaritoneIfBusy() {
        if (!isBaritoneBusy()) {
            return;
        }
        IBaritone baritone = BaritoneAPI.getProvider().getPrimaryBaritone();
        if (baritone != null) {
            baritone.getCommandManager().execute("stop");
            baritone.getPathingBehavior().cancelEverything();
            baritone.getInputOverrideHandler().clearAllKeys();
        }
    }

    private AiClient.ToolResult executeSyncTool(Minecraft client, AiClient.ToolCall fc) {
        try {
            return switch (fc.name()) {
                case "get_game_state" -> new AiClient.ToolResult(
                        fc.id(), fc.name(), GameStateCollector.collect(client).toString(), false);
                case "baritone_command" -> new AiClient.ToolResult(
                        fc.id(), fc.name(), startBaritoneCommand(client, fc.arguments()), false);
                case "place_block" -> new AiClient.ToolResult(
                        fc.id(), fc.name(), toolPlaceBlock(client, fc.arguments()), false);
                case "equip_item" -> new AiClient.ToolResult(
                        fc.id(), fc.name(), toolEquipItem(client, fc.arguments()), false);
                case "set_combat_defense" -> new AiClient.ToolResult(
                        fc.id(), fc.name(), toolSetCombatDefense(client, fc.arguments()), false);
                case "interact_nearby" -> new AiClient.ToolResult(
                        fc.id(), fc.name(), toolInteractNearby(client, fc.arguments()), false);
                case "click_gui_slot" -> new AiClient.ToolResult(
                        fc.id(), fc.name(), toolClickGuiSlot(client, fc.arguments()), false);
                case "close_gui" -> new AiClient.ToolResult(
                        fc.id(), fc.name(), toolCloseGui(client), false);
                case "send_chat" -> new AiClient.ToolResult(
                        fc.id(), fc.name(), toolSendChat(client, fc.arguments()), false);
                case "stop_all" -> {
                    BaritonePlusClient.TASK_MANAGER.cancelTask();
                    stopBaritoneIfBusy();
                    yield new AiClient.ToolResult(
                            fc.id(), fc.name(), "Stopped all Baritone+ tasks and Baritone.", false);
                }
                default -> new AiClient.ToolResult(
                        fc.id(), fc.name(), "Unknown tool: " + fc.name(), true);
            };
        } catch (Exception e) {
            AutoCrafter.log(client, "§c[AI] " + fc.name() + ": " + e.getMessage());
            return new AiClient.ToolResult(fc.id(), fc.name(), "Tool error: " + e.getMessage(), true);
        }
    }

    private String toolPlaceBlock(Minecraft client, JsonObject args) {
        if (client.player == null || client.level == null || client.gameMode == null) {
            throw new IllegalStateException("Player is not in game.");
        }
        stopBaritoneIfBusy();

        String itemName = getStringArg(args, "item");
        if (itemName == null || itemName.isBlank()) {
            throw new IllegalArgumentException("Missing 'item'.");
        }
        Item targetItem = AutoCrafter.getItem(itemName.trim());
        if (targetItem == null) {
            throw new IllegalArgumentException("Unknown item: " + itemName);
        }

        int hotbarSlot = -1;
        for (int i = 0; i < 9; i++) {
            if (client.player.getInventory().getItem(i).is(targetItem)) {
                hotbarSlot = i;
                break;
            }
        }
        if (hotbarSlot == -1) {
            int invSlot = -1;
            for (int i = 9; i < 36; i++) {
                if (client.player.getInventory().getItem(i).is(targetItem)) {
                    invSlot = i;
                    break;
                }
            }
            if (invSlot == -1) {
                throw new IllegalStateException("Item not found in inventory: " + itemName);
            }
            int targetHotbar = 8;
            for (int i = 0; i < 9; i++) {
                if (client.player.getInventory().getItem(i).isEmpty()) {
                    targetHotbar = i;
                    break;
                }
            }
            AutoCrafter.clickSlot(client, client.player.inventoryMenu.containerId, invSlot, targetHotbar, ContainerInput.SWAP);
            hotbarSlot = targetHotbar;
        }

        BlockPos playerPos = client.player.blockPosition();
        Vec3 eyePos = client.player.getEyePosition();
        BlockPos supportPos = null;
        Vec3 bestHitVec = null;

        for (int r = 1; r <= 3 && supportPos == null; r++) {
            for (int dx = -r; dx <= r && supportPos == null; dx++) {
                for (int dz = -r; dz <= r && supportPos == null; dz++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        BlockPos candidate = playerPos.offset(dx, dy, dz);
                        if (candidate.equals(playerPos) || candidate.equals(playerPos.above())) continue;
                        BlockPos below = candidate.below();
                        BlockState belowState = client.level.getBlockState(below);
                        if (!client.level.getBlockState(candidate).canBeReplaced()
                                || !belowState.isFaceSturdy(client.level, below, Direction.UP)) {
                            continue;
                        }
                        // Never click interactive blocks (crafting_table/furnace/chest) without sneaking
                        if (belowState.is(Blocks.CRAFTING_TABLE) || belowState.is(Blocks.FURNACE)
                                || belowState.is(Blocks.CHEST) || belowState.getMenuProvider(client.level, below) != null) {
                            continue;
                        }
                        Vec3 hitVec = new Vec3(below.getX() + 0.5, below.getY() + 1.0, below.getZ() + 0.5);
                        if (eyePos.distanceToSqr(hitVec) > 4.5 * 4.5) continue;

                        BlockHitResult clip = client.level.clip(new ClipContext(
                                eyePos, hitVec, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, client.player));
                        if (clip.getType() == HitResult.Type.BLOCK
                                && clip.getBlockPos().equals(below)
                                && clip.getDirection() == Direction.UP) {
                            supportPos = below;
                            bestHitVec = hitVec;
                            break;
                        }
                    }
                }
            }
        }
        if (supportPos == null || bestHitVec == null) {
            throw new IllegalStateException("No unobstructed placement spot found near player.");
        }

        client.player.getInventory().setSelectedSlot(hotbarSlot);
        RotationManager.rotateTowards(client, bestHitVec, 180.0);
        BlockHitResult hit = new BlockHitResult(bestHitVec, Direction.UP, supportPos, false);
        InteractionResult res = client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND, hit);
        if (!res.consumesAction()) {
            throw new IllegalStateException("Failed to place " + itemName + " at " + supportPos.above().toShortString());
        }
        AutoCrafter.swingMainHand(client);
        AutoCrafter.log(client, "§d[AI] §7Placed " + itemName + " at " + supportPos.above().toShortString());
        return "Placed " + itemName + " at " + supportPos.above().toShortString();
    }

    private String toolEquipItem(Minecraft client, JsonObject args) {
        if (client.player == null || client.gameMode == null) {
            throw new IllegalStateException("Player is not in game.");
        }
        stopBaritoneIfBusy();

        String itemName = getStringArg(args, "item");
        String slot = getStringArg(args, "slot");
        if (itemName == null || itemName.isBlank()) {
            throw new IllegalArgumentException("Missing 'item'.");
        }
        if (slot == null || slot.isBlank()) slot = "mainhand";

        Item targetItem = AutoCrafter.getItem(itemName.trim());
        if (targetItem == null) {
            throw new IllegalArgumentException("Unknown item: " + itemName);
        }

        int foundInvIdx = -1;
        for (int i = 0; i < 36; i++) {
            if (client.player.getInventory().getItem(i).is(targetItem)) {
                foundInvIdx = i;
                break;
            }
        }
        if (foundInvIdx == -1) {
            throw new IllegalStateException("Item not found in inventory: " + itemName);
        }

        int syncId = client.player.inventoryMenu.containerId;
        int menuSlot = (foundInvIdx < 9) ? (36 + foundInvIdx) : foundInvIdx;

        switch (slot.toLowerCase()) {
            case "mainhand" -> {
                if (foundInvIdx < 9) {
                    client.player.getInventory().setSelectedSlot(foundInvIdx);
                } else {
                    int activeHotbar = client.player.getInventory().getSelectedSlot();
                    AutoCrafter.clickSlot(client, syncId, menuSlot, activeHotbar, ContainerInput.SWAP);
                }
                AutoCrafter.log(client, "§d[AI] §7Equipped " + itemName + " (mainhand)");
                return "Equipped " + itemName + " in mainhand.";
            }
            case "offhand" -> {
                AutoCrafter.clickSlot(client, syncId, menuSlot, 40, ContainerInput.SWAP);
                AutoCrafter.log(client, "§d[AI] §7Equipped " + itemName + " (offhand)");
                return "Equipped " + itemName + " in offhand.";
            }
            case "armor" -> {
                AutoCrafter.clickSlot(client, syncId, menuSlot, 0, ContainerInput.QUICK_MOVE);
                AutoCrafter.log(client, "§d[AI] §7Equipped " + itemName + " (armor)");
                return "Equipped armor item: " + itemName;
            }
            default -> throw new IllegalArgumentException("slot must be 'mainhand', 'offhand', or 'armor'.");
        }
    }

    private String toolSetCombatDefense(Minecraft client, JsonObject args) {
        BaritonePlusConfig cfg = BaritonePlusConfig.get();
        if (!cfg.aiBridge.allowCombatOverride) {
            throw new IllegalStateException("allowCombatOverride is disabled in config.");
        }
        if (args.has("enabled") && !args.get("enabled").isJsonNull()) {
            cfg.combat.enabled = args.get("enabled").getAsBoolean();
        }
        if (args.has("auto_shield") && !args.get("auto_shield").isJsonNull()) {
            cfg.combat.autoShield = args.get("auto_shield").getAsBoolean();
        }
        if (args.has("auto_eat") && !args.get("auto_eat").isJsonNull()) {
            cfg.autoEat.enabled = args.get("auto_eat").getAsBoolean();
        }
        if (args.has("target_hostiles") && !args.get("target_hostiles").isJsonNull()) {
            cfg.combat.targetHostiles = args.get("target_hostiles").getAsBoolean();
        }
        if (args.has("target_players") && !args.get("target_players").isJsonNull()) {
            cfg.combat.targetPlayers = args.get("target_players").getAsBoolean();
        }
        BaritonePlusConfig.save();
        AutoCrafter.log(client, "§d[AI] §7Defense updated: combat=" + cfg.combat.enabled
                + ", autoShield=" + cfg.combat.autoShield + ", autoEat=" + cfg.autoEat.enabled);
        return "Combat/Defense config updated and saved.";
    }

    private String toolInteractNearby(Minecraft client, JsonObject args) {
        if (client.player == null || client.level == null || client.gameMode == null) {
            throw new IllegalStateException("Player is not in game.");
        }
        stopBaritoneIfBusy();

        String targetType = getStringArg(args, "target_type");
        String query = getStringArg(args, "query");
        if (targetType == null || query == null || query.isBlank()) {
            throw new IllegalArgumentException("Missing 'target_type' or 'query'.");
        }
        String q = query.trim().toLowerCase();

        if ("entity".equalsIgnoreCase(targetType)) {
            Entity best = null;
            double bestDistSq = 4.5 * 4.5;
            for (Entity e : client.level.entitiesForRendering()) {
                if (e == client.player || !e.isAlive()) continue;
                double dSq = client.player.distanceToSqr(e);
                if (dSq > bestDistSq) continue;
                String typeName = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().toLowerCase();
                String displayName = e.getName().getString().toLowerCase();
                if (typeName.contains(q) || displayName.contains(q)) {
                    bestDistSq = dSq;
                    best = e;
                }
            }
            if (best == null) {
                throw new IllegalStateException("No matching entity within 4.5 blocks for: " + query);
            }
            RotationManager.rotateTowards(client, best.getBoundingBox().getCenter(), 180.0);
            client.gameMode.interact(client.player, best, new EntityHitResult(best), InteractionHand.MAIN_HAND);
            AutoCrafter.swingMainHand(client);
            AutoCrafter.log(client, "§d[AI] §7Interacted with entity: " + best.getName().getString());
            return "Interacted with entity: " + best.getName().getString() + " (" + GameStateCollector.collect(client) + ")";
        }

        if ("block".equalsIgnoreCase(targetType)) {
            Vec3 eyePos = client.player.getEyePosition();
            BlockPos playerPos = client.player.blockPosition();
            BlockPos bestPos = null;
            BlockHitResult bestHit = null;
            double bestDistSq = 4.5 * 4.5;
            for (int dx = -4; dx <= 4; dx++) {
                for (int dy = -3; dy <= 4; dy++) {
                    for (int dz = -4; dz <= 4; dz++) {
                        BlockPos pos = playerPos.offset(dx, dy, dz);
                        BlockState bs = client.level.getBlockState(pos);
                        if (bs.isAir()) continue;
                        String blockId = BuiltInRegistries.BLOCK.getKey(bs.getBlock()).getPath().toLowerCase();
                        if (blockId.contains(q)) {
                            Vec3 center = new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
                            double dSq = eyePos.distanceToSqr(center);
                            if (dSq > bestDistSq) continue;
                            BlockHitResult clip = client.level.clip(new ClipContext(
                                    eyePos, center, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, client.player));
                            if (clip.getType() == HitResult.Type.BLOCK && clip.getBlockPos().equals(pos)) {
                                bestDistSq = dSq;
                                bestPos = pos;
                                bestHit = clip;
                            }
                        }
                    }
                }
            }
            if (bestPos == null || bestHit == null) {
                throw new IllegalStateException("No unobstructed matching block within 4.5 blocks for: " + query);
            }
            RotationManager.rotateTowards(client, bestHit.getLocation(), 180.0);
            InteractionResult res = client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND, bestHit);
            if (!res.consumesAction()) {
                throw new IllegalStateException("Interaction failed for block at " + bestPos.toShortString());
            }
            AutoCrafter.swingMainHand(client);
            AutoCrafter.log(client, "§d[AI] §7Interacted with block at " + bestPos.toShortString());
            return "Interacted with block at " + bestPos.toShortString();
        }

        throw new IllegalArgumentException("target_type must be 'block' or 'entity'.");
    }

    private String toolClickGuiSlot(Minecraft client, JsonObject args) {
        if (!BaritonePlusConfig.get().aiBridge.allowGuiInteraction) {
            throw new IllegalStateException("allowGuiInteraction is disabled in config.");
        }
        if (!(client.gui.screen() instanceof AbstractContainerScreen<?>)
                || client.player == null || client.player.containerMenu == null || client.gameMode == null) {
            throw new IllegalStateException("No open container menu.");
        }
        stopBaritoneIfBusy();

        int slot = args.get("slot").getAsInt();
        int totalSlots = client.player.containerMenu.slots.size();
        if (slot < 0 || slot >= totalSlots) {
            throw new IllegalArgumentException("Slot " + slot + " out of range 0.." + (totalSlots - 1));
        }
        int button = args.has("button") ? args.get("button").getAsInt() : 0;
        boolean quickMove = args.has("quick_move") && args.get("quick_move").getAsBoolean();
        ContainerInput action = quickMove ? ContainerInput.QUICK_MOVE : ContainerInput.PICKUP;
        AutoCrafter.clickSlot(client, client.player.containerMenu.containerId, slot, button, action);
        return "Clicked slot " + slot + " (button=" + button + ", quick_move=" + quickMove + ")";
    }

    private String toolCloseGui(Minecraft client) {
        if (client.player != null) {
            client.player.closeContainer();
        }
        client.gui.setScreen(null);
        return "Closed active GUI/container.";
    }

    private String toolSendChat(Minecraft client, JsonObject args) {
        BaritonePlusConfig cfg = BaritonePlusConfig.get();
        if (!cfg.aiBridge.allowChatSend) {
            throw new IllegalStateException("allowChatSend is disabled in config.");
        }
        if (client.player == null || client.player.connection == null) {
            throw new IllegalStateException("Player is not connected.");
        }
        long now = System.currentTimeMillis();
        if (now - lastChatSentMs < cfg.chat.minSendIntervalMs) {
            throw new IllegalStateException("Chat rate limit active, try again shortly.");
        }
        String message = getStringArg(args, "message");
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("Missing 'message'");
        }
        lastChatSentMs = now;
        String clean = message.trim();
        if (clean.startsWith("/")) {
            client.player.connection.sendCommand(clean.substring(1));
        } else {
            client.player.connection.sendChat(clean);
        }
        return "Sent: " + clean;
    }

    private boolean isBaritoneBusy() {
        return AutoCrafter.isBaritoneBusy();
    }

    private static String getStringArg(JsonObject args, String key) {
        return args != null && args.has(key) && !args.get(key).isJsonNull()
                ? args.get(key).getAsString()
                : null;
    }

    private static List<AiClient.ToolDefinition> buildTools() {
        List<AiClient.ToolDefinition> tools = new ArrayList<>();
        tools.add(new AiClient.ToolDefinition(
                "get_game_state",
                "Reads current player position, health, inventory, nearby entities, recent chat, scoreboard, and open GUI slots.",
                new JsonObject(), List.of()));

        JsonObject baritoneProps = new JsonObject();
        baritoneProps.add("command", prop("string", "Baritone command without #, e.g. 'mine 8 stone deepslate', 'mine 4 diamond_ore deepslate_diamond_ore', 'goto 100 64 -200', 'stop'"));
        tools.add(new AiClient.ToolDefinition(
                "baritone_command",
                "Executes a Baritone command and waits until it finishes (except stop/pause), then returns the updated game state.",
                baritoneProps, List.of("command")));

        JsonObject gridProps = new JsonObject();
        gridProps.add("grid_size", prop("integer", "2 for 2x2 inventory grid (slots 1..4) or 3 for 3x3 crafting table grid (slots 1..9)"));
        JsonObject slotsProp = new JsonObject();
        slotsProp.addProperty("type", "object");
        slotsProp.addProperty("description", "Map of slot number ('1'..'4' or '1'..'9') to item name, e.g. {'1':'oak_log'} for planks, {'1':'oak_planks','3':'oak_planks'} for sticks, {'1':'oak_planks','2':'oak_planks','3':'oak_planks','5':'stick','8':'stick'} for wooden_pickaxe");
        gridProps.add("slots", slotsProp);
        gridProps.add("count", prop("integer", "Number of craft batches to execute (1-64, default 1)"));
        tools.add(new AiClient.ToolDefinition(
                "craft_grid",
                "Crafts any 2x2 or 3x3 recipe directly in the crafting grid (tick-paced to prevent desyncs) and returns the updated game state.",
                gridProps, List.of("grid_size", "slots")));

        JsonObject placeProps = new JsonObject();
        placeProps.add("item", prop("string", "Block item name in inventory, e.g. 'crafting_table', 'furnace', 'chest'"));
        tools.add(new AiClient.ToolDefinition(
                "place_block",
                "Places a block from inventory onto a nearby solid surface.",
                placeProps, List.of("item")));

        JsonObject equipProps = new JsonObject();
        equipProps.add("item", prop("string", "Item name in inventory, e.g. 'iron_pickaxe', 'shield', 'iron_chestplate'"));
        equipProps.add("slot", prop("string", "'mainhand', 'offhand', or 'armor'"));
        tools.add(new AiClient.ToolDefinition(
                "equip_item",
                "Equips an item from inventory to mainhand, offhand, or armor slot.",
                equipProps, List.of("item")));

        JsonObject combatProps = new JsonObject();
        combatProps.add("enabled", prop("boolean", "Enable/disable melee combat attacker"));
        combatProps.add("auto_shield", prop("boolean", "Auto-block incoming arrows/creepers/melee with offhand shield"));
        combatProps.add("auto_eat", prop("boolean", "Enable/disable standalone Auto-Eat"));
        combatProps.add("target_hostiles", prop("boolean", "Attack nearby hostile monsters"));
        combatProps.add("target_players", prop("boolean", "Attack nearby players"));
        tools.add(new AiClient.ToolDefinition(
                "set_combat_defense",
                "Toggles persistent combat, Auto-Shield, and Auto-Eat settings (remain active between tasks).",
                combatProps, List.of()));

        JsonObject interactProps = new JsonObject();
        interactProps.add("target_type", prop("string", "'block' or 'entity'"));
        interactProps.add("query", prop("string", "Partial block or entity name, e.g. 'chest', 'villager', 'crafting_table'"));
        tools.add(new AiClient.ToolDefinition(
                "interact_nearby",
                "Right-clicks the nearest matching block or entity within 4.5 blocks (e.g. open crafting_table/furnace/chest or talk to NPC).",
                interactProps, List.of("target_type", "query")));

        JsonObject guiProps = new JsonObject();
        guiProps.add("slot", prop("integer", "Container slot index"));
        guiProps.add("button", prop("integer", "Mouse button (0=left, 1=right)"));
        guiProps.add("quick_move", prop("boolean", "True for shift-click quick move"));
        tools.add(new AiClient.ToolDefinition(
                "click_gui_slot",
                "Clicks a slot in the currently open chest, furnace, or server GUI menu.",
                guiProps, List.of("slot")));

        tools.add(new AiClient.ToolDefinition(
                "close_gui",
                "Closes the currently open chest, crafting table, or server GUI menu.",
                new JsonObject(), List.of()));

        JsonObject chatProps = new JsonObject();
        chatProps.add("message", prop("string", "Chat message or /command to send"));
        tools.add(new AiClient.ToolDefinition(
                "send_chat",
                "Sends a chat message or /command if allowChatSend is enabled.",
                chatProps, List.of("message")));

        tools.add(new AiClient.ToolDefinition(
                "stop_all",
                "Cancels all active Baritone+ tasks and stops Baritone.",
                new JsonObject(), List.of()));

        return List.copyOf(tools);
    }

    private static JsonObject prop(String type, String description) {
        JsonObject p = new JsonObject();
        p.addProperty("type", type);
        p.addProperty("description", description);
        return p;
    }
}
